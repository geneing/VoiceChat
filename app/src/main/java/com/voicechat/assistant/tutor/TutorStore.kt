package com.voicechat.assistant.tutor

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.voicechat.assistant.cloud.SyncRecorder
import com.voicechat.assistant.data.model.Message
import com.voicechat.assistant.data.model.MessageRole
import com.voicechat.assistant.sync.SyncMapper
import com.voicechat.assistant.sync.SyncRecord
import com.voicechat.assistant.sync.VersionStamp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject

private val Context.tutorDataStore by preferencesDataStore("spanish_tutor_progress")

/**
 * Independent from assistant facts and from the lifetime of any single lesson/chat.
 *
 * The record also carries its own version (when and by which device the learning
 * record last changed) so it can be synced as one document. A tombstone marker
 * exists because the record is cleared from Settings and that clear has to
 * travel, like every other delete in the app.
 */
class TutorStore internal constructor(
    private val data: DataStore<Preferences>,
    private val sync: SyncRecorder? = null,
) {
    constructor(context: Context) : this(context.applicationContext.tutorDataStore)

    constructor(context: Context, sync: SyncRecorder?) :
        this(context.applicationContext.tutorDataStore, sync)

    private val key = stringPreferencesKey("progress")
    private val updatedAtKey = longPreferencesKey("progress_updated_at")
    private val updatedByKey = stringPreferencesKey("progress_updated_by")
    private val deletedKey = booleanPreferencesKey("progress_deleted")

    val progress = data.data.map { prefs ->
        if (prefs[deletedKey] == true) {
            TutorProgress()
        } else {
            prefs[key]?.let { TutorProgress.json.decodeFromString<TutorProgress>(it) } ?: TutorProgress()
        }
    }

    suspend fun snapshot(): TutorProgress = progress.first()

    suspend fun update(args: JsonObject, turnId: String? = null) {
        val stamp = sync?.stamp()
        var updated: TutorProgress? = null
        data.edit { prefs ->
            val old = prefs[key]?.let { TutorProgress.json.decodeFromString<TutorProgress>(it) } ?: TutorProgress()
            val evaluated = turnId ?: old.recentDialog.lastOrNull { it.role == "user" }?.id
            if (evaluated != null && evaluated in old.evaluatedTurnIds) return@edit
            val merged = old.updated(args, System.currentTimeMillis())
            updated = merged.copy(
                evaluatedTurnIds = if (evaluated == null) {
                    old.evaluatedTurnIds
                } else {
                    (old.evaluatedTurnIds + evaluated).takeLast(60)
                },
            )
            prefs[key] = TutorProgress.json.encodeToString(updated)
            markWritten(prefs, stamp)
        }
        updated?.let { sync?.tutorProgress(it, stamp ?: VersionStamp(0, "")) }
    }

    suspend fun record(message: Message) {
        if (message.role != MessageRole.USER && message.role != MessageRole.ASSISTANT) return
        val stamp = sync?.stamp()
        var updated: TutorProgress? = null
        data.edit { prefs ->
            val old = prefs[key]?.let { TutorProgress.json.decodeFromString<TutorProgress>(it) } ?: TutorProgress()
            val merged = old.withTurn(
                TutorTurn(message.id, message.role.name.lowercase(), message.text),
            )
            updated = merged
            prefs[key] = TutorProgress.json.encodeToString(merged)
            markWritten(prefs, stamp)
        }
        updated?.let { sync?.tutorProgress(it, stamp ?: VersionStamp(0, "")) }
    }

    suspend fun clear() {
        val stamp = sync?.stamp() ?: VersionStamp(System.currentTimeMillis(), "")
        data.edit { prefs ->
            prefs.remove(key)
            prefs[deletedKey] = true
            prefs[updatedAtKey] = stamp.updatedAt
            prefs[updatedByKey] = stamp.updatedBy
        }
        sync?.tutorProgressDeleted(stamp)
    }

    // --- sync --------------------------------------------------------------

    /**
     * The learning record as a synced document.
     *
     * A cleared record keeps its marker: `clear()` and a remote tombstone both
     * remove the JSON, so returning null for the missing value would make the
     * tombstone invisible and neither the local row nor the remote document could
     * ever be purged.
     */
    suspend fun syncRecord(): SyncRecord? {
        val prefs = data.data.first()
        val deleted = prefs[deletedKey] == true
        val json = prefs[key]
        if (json == null && !deleted) return null
        val progress = json?.let { TutorProgress.json.decodeFromString<TutorProgress>(it) }
            ?: TutorProgress()
        return SyncMapper.tutorProgress(
            progress,
            VersionStamp(
                updatedAt = prefs[updatedAtKey] ?: 0L,
                updatedBy = prefs[updatedByKey].orEmpty(),
                deleted = deleted,
            ),
        )
    }

    /** Applies a remote version without enqueueing it again (that would loop). */
    suspend fun applyRemote(record: SyncRecord) {
        data.edit { prefs ->
            prefs[updatedAtKey] = record.updatedAt
            prefs[updatedByKey] = record.updatedBy
            prefs[deletedKey] = record.deleted
            if (record.deleted) {
                prefs.remove(key)
            } else {
                val decoded = SyncMapper.tutorProgress(record, TutorProgress())
                if (decoded != null) {
                    prefs[key] = TutorProgress.json.encodeToString(decoded)
                }
            }
        }
    }

    /** Tombstone purged: forget the row entirely. */
    suspend fun dropRemoteCopy() {
        data.edit { prefs ->
            prefs.remove(key)
            prefs.remove(deletedKey)
            prefs.remove(updatedAtKey)
            prefs.remove(updatedByKey)
        }
    }

    private fun markWritten(
        prefs: androidx.datastore.preferences.core.MutablePreferences,
        stamp: VersionStamp?,
    ) {
        prefs[deletedKey] = false
        prefs[updatedAtKey] = stamp?.updatedAt ?: System.currentTimeMillis()
        stamp?.let { prefs[updatedByKey] = it.updatedBy }
    }
}
