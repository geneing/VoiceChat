package com.voicechat.assistant.cloud

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.voicechat.assistant.sync.PreferenceValue
import com.voicechat.assistant.sync.SyncCollection
import com.voicechat.assistant.sync.SyncPaths
import com.voicechat.assistant.tutor.ConversationMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.util.UUID

private val Context.cloudStateStore by preferencesDataStore("cloud_sync_state")

/**
 * Everything the sync layer must remember across a process death, apart from the
 * records themselves and the outbox (which live in Room).
 */
data class CloudState(
    /** Install id; generated on first use, independent of sign-in. */
    val deviceId: String = "",
    /** Editable in Settings; defaults to the device model. */
    val deviceName: String = "",
    /** Last server write time seen per `collection/mode`, for the incremental pull. */
    val watermarks: Map<String, Long> = emptyMap(),
    /** Per-field settings clocks, so an offline edit is not overwritten by an older remote one. */
    val settingsStamps: Map<String, PreferenceValue> = emptyMap(),
    val lastSyncAt: Long = 0L,
    /** How far each account has been seeded, keyed by uid; each account has one position per collection. */
    val seededCursors: Map<String, SeedCursors> = emptyMap(),
)

/**
 * Storage for [CloudState]. Deliberately not part of `AppSettings`: settings are
 * synced (and the synced subset is an allowlist), while this is bookkeeping that
 * must never travel, and putting it there would also make every sync-cycle write
 * rewrite the whole settings document.
 */
class CloudStateStore internal constructor(private val data: DataStore<Preferences>) {

    constructor(context: Context) : this(context.applicationContext.cloudStateStore)

    private companion object {
        val deviceIdKey = stringPreferencesKey("device_id")
        val deviceNameKey = stringPreferencesKey("device_name")
        val watermarksKey = stringPreferencesKey("watermarks")
        val settingsStampsKey = stringPreferencesKey("settings_stamps")
        val lastSyncKey = stringPreferencesKey("last_sync_at")
        val seededCursorsKey = stringPreferencesKey("seeded_cursors")
        val lastUidKey = stringPreferencesKey("last_uid")
    }

    val state: Flow<CloudState> = data.data.map { prefs ->
        CloudState(
            deviceId = prefs[deviceIdKey].orEmpty(),
            deviceName = prefs[deviceNameKey].orEmpty(),
            watermarks = CloudStateCodec.decodeWatermarks(prefs[watermarksKey]),
            settingsStamps = CloudStateCodec.decodeStamps(prefs[settingsStampsKey]),
            lastSyncAt = prefs[lastSyncKey]?.toLongOrNull() ?: 0L,
            seededCursors = CloudStateCodec.decodeSeedCursors(prefs[seededCursorsKey]),
        )
    }

    suspend fun snapshot(): CloudState = state.first()

    /**
     * Returns the device id and name, creating both on first use. The name
     * defaults to [defaultName] (the device model) and is only set once, so a
     * name the user typed is never overwritten by a later model change.
     */
    suspend fun ensureDevice(defaultName: String): CloudState {
        var created: CloudState? = null
        data.edit { prefs ->
            var id = prefs[deviceIdKey]
            if (id.isNullOrBlank()) {
                id = UUID.randomUUID().toString()
                prefs[deviceIdKey] = id
            }
            if (prefs[deviceNameKey].isNullOrBlank()) {
                prefs[deviceNameKey] = defaultName.trim().ifBlank { "Android device" }
            }
            created = CloudState(
                deviceId = id,
                deviceName = prefs[deviceNameKey].orEmpty(),
                watermarks = CloudStateCodec.decodeWatermarks(prefs[watermarksKey]),
                settingsStamps = CloudStateCodec.decodeStamps(prefs[settingsStampsKey]),
                lastSyncAt = prefs[lastSyncKey]?.toLongOrNull() ?: 0L,
                seededCursors = CloudStateCodec.decodeSeedCursors(prefs[seededCursorsKey]),
            )
        }
        return created ?: snapshot()
    }

    suspend fun setDeviceName(name: String) {
        val clean = name.trim().take(40)
        if (clean.isBlank()) return
        data.edit { it[deviceNameKey] = clean }
    }

    suspend fun setWatermarks(values: Map<String, Long>) {
        data.edit { it[watermarksKey] = CloudStateCodec.encodeWatermarks(values) }
    }

    suspend fun setSettingsStamps(values: Map<String, com.voicechat.assistant.sync.PreferenceValue>) {
        data.edit { it[settingsStampsKey] = CloudStateCodec.encodeStamps(values) }
    }

    suspend fun setLastSync(at: Long) {
        data.edit { it[lastSyncKey] = at.toString() }
    }

    /**
     * How far this device's data has been seeded into [uid], one position per
     * collection. Per account, so switching back to a previous account resumes
     * instead of re-uploading the whole library.
     *
     * A cursor written by the retired single-cursor build is deliberately **not**
     * migrated: that value described one shared position (the newest assistant
     * chat), so applying it to messages, memory and the tutor database would start
     * them at the top of their libraries and their older rows would never be
     * visited. One extra idempotent walk is the cheaper mistake, so a device with
     * only the old value starts at [SeedCursors.EMPTY].
     */
    suspend fun seedCursors(uid: String): SeedCursors =
        CloudStateCodec.decodeSeedCursors(data.data.first()[seededCursorsKey])[uid]
            ?: SeedCursors.EMPTY

    /** The last account this device used, so a different one can be confirmed first. */
    suspend fun lastUid(): String = data.data.first()[lastUidKey].orEmpty()

    suspend fun setLastUid(uid: String) {
        data.edit { it[lastUidKey] = uid }
    }

    suspend fun markSeeded(uid: String, cursors: SeedCursors) {
        data.edit { prefs ->
            val all = CloudStateCodec.decodeSeedCursors(prefs[seededCursorsKey]).toMutableMap()
            all[uid] = cursors
            prefs[seededCursorsKey] = CloudStateCodec.encodeSeedCursors(all)
        }
    }

    /**
     * Sign-out keeps everything that describes **this device** (its id, its name,
     * its per-field settings stamps) and forgets what describes the **account's
     * server state** (the pull watermarks and the last sync time).
     *
     * The seed cursors are rewound in front of every row whose queue entry is about
     * to be discarded: they track what was handed to the queue, not what was
     * uploaded, so keeping them past a discarded tail loses those rows for good.
     * See [SignOut].
     */
    suspend fun applySignOut(uid: String, discarded: List<com.voicechat.assistant.sync.OutboxEntry>) {
        data.edit { prefs ->
            prefs.remove(watermarksKey)
            prefs.remove(lastSyncKey)
            val all = CloudStateCodec.decodeSeedCursors(prefs[seededCursorsKey]).toMutableMap()
            val current = all[uid] ?: SeedCursors.EMPTY
            all[uid] = SignOut.rewoundCursors(current, discarded)
            prefs[seededCursorsKey] = CloudStateCodec.encodeSeedCursors(all)
        }
    }
}

/**
 * Wire format of the state maps. Pure, so a JVM test can check that a corrupt
 * value degrades to "no cursor" instead of failing the next sync forever.
 */
object CloudStateCodec {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** `collection/mode` — the mode part is empty for account-level collections. */
    fun watermarkKey(collection: SyncCollection, mode: ConversationMode?): String =
        "${collection.wire}/${SyncPaths.modeKey(mode)}"

    fun encodeWatermarks(values: Map<String, Long>): String =
        json.encodeToString(mapSerializer(), values)

    fun decodeWatermarks(text: String?): Map<String, Long> {
        if (text.isNullOrBlank()) return emptyMap()
        return runCatching {
            json.decodeFromString(mapSerializer(), text)
                .filterKeys { it.isNotBlank() }
                .filterValues { it > 0L }
        }.getOrDefault(emptyMap())
    }

    fun encodeStamps(values: Map<String, PreferenceValue>): String =
        json.encodeToString(stampSerializer(), values)

    fun decodeStamps(text: String?): Map<String, PreferenceValue> {
        if (text.isNullOrBlank()) return emptyMap()
        return runCatching {
            json.decodeFromString(stampSerializer(), text)
                .filterKeys { it.isNotBlank() }
                .filterValues { it.t > 0L }
        }.getOrDefault(emptyMap())
    }

    private fun mapSerializer() = MapSerializer(String.serializer(), Long.serializer())

    fun encodeSeedCursors(values: Map<String, SeedCursors>): String =
        json.encodeToString(seedCursorSerializer(), values)

    fun decodeSeedCursors(text: String?): Map<String, SeedCursors> {
        if (text.isNullOrBlank()) return emptyMap()
        return runCatching {
            json.decodeFromString(seedCursorSerializer(), text).filterKeys { it.isNotBlank() }
        }.getOrDefault(emptyMap())
    }

    private fun seedCursorSerializer() = MapSerializer(String.serializer(), SeedCursors.serializer())

    private fun stampSerializer() = MapSerializer(String.serializer(), PreferenceValue.serializer())
}
