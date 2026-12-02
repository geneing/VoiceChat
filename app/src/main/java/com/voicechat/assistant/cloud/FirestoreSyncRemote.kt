package com.voicechat.assistant.cloud

import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import com.voicechat.assistant.sync.MergeResolver
import com.voicechat.assistant.sync.MergeWinner
import com.voicechat.assistant.sync.DevicePresence
import com.voicechat.assistant.sync.OutboxEntry
import com.voicechat.assistant.sync.OutboxOp
import com.voicechat.assistant.sync.PayloadSchema
import com.voicechat.assistant.sync.PreferenceValue
import com.voicechat.assistant.sync.SettingsPayload
import com.voicechat.assistant.sync.SettingsSync
import com.voicechat.assistant.sync.SyncCollection
import com.voicechat.assistant.sync.SyncKey
import com.voicechat.assistant.sync.SyncMapper
import com.voicechat.assistant.sync.SyncPaths
import com.voicechat.assistant.sync.SyncRecord
import com.voicechat.assistant.sync.SyncRemote
import com.voicechat.assistant.sync.VersionStamp
import com.voicechat.assistant.tutor.ConversationMode
import kotlinx.coroutines.tasks.await
import kotlinx.serialization.json.JsonObject
import java.util.Date

/**
 * Firestore behind the phase-1 [SyncRemote] interface.
 *
 * Every upload runs in a transaction that re-applies the merge rule against the
 * document as it is at write time, so a phone that was offline for a week cannot
 * clobber a newer edit: the decision is the same one the pull made, only against
 * fresher data. A delete writes metadata only, which keeps tombstones small.
 *
 * `serverUpdatedAt` is written with `FieldValue.serverTimestamp()` and is what
 * the incremental pull queries, because Firestore cannot filter on a document's
 * `updateTime` metadata.
 */
class FirestoreSyncRemote(
    private val firestore: FirebaseFirestore,
    private val uid: String,
) : SyncRemote {

    companion object {
        const val SERVER_UPDATED_AT = "serverUpdatedAt"
    }

    override suspend fun write(entry: OutboxEntry): Long {
        // Settings are one document with per-field clocks, so a queued field is
        // merged into it instead of replacing it.
        if (entry.key.collection == SyncCollection.SETTINGS) {
            val payload = entry.payload?.let { SyncMapper.decode<SettingsPayload>(it) }
                ?: return 0L
            writeSettings(payload.fields, entry.updatedBy)
            return 0L
        }
        val ref = firestore.document(SyncPaths.path(uid, entry.key))
        firestore.runTransaction { transaction ->
            val remote = transaction.get(ref).toRecord(entry.key)
            val local = SyncRecord(
                key = entry.key,
                stamp = entry.stamp,
                payload = entry.payload ?: JsonObject(emptyMap()),
            )
            val decision = MergeResolver.decide(local, remote, localPending = true)
            if (remote == null || decision.winner == MergeWinner.LOCAL) {
                transaction.set(ref, body(entry))
            }
            true
        }.await()
        // The server's own write time is only known from a later read; the flush
        // does not need it (it only feeds the skew clock, which pulls correct).
        return 0L
    }

    override suspend fun read(key: SyncKey): SyncRecord? =
        firestore.document(SyncPaths.path(uid, key)).get().await().toRecord(key)

    override suspend fun list(
        collection: SyncCollection,
        mode: ConversationMode?,
        since: Long,
        limit: Int,
    ): List<SyncRecord> {
        // Settings are merged per field and written by the coordinator, never as a
        // whole document.
        if (collection == SyncCollection.SETTINGS) return emptyList()
        if (collection == SyncCollection.TUTOR_PROGRESS) {
            val key = SyncKey.progress(mode ?: ConversationMode.SPANISH_TUTOR)
            val record = read(key) ?: return emptyList()
            return if ((record.serverTime ?: 0L) > since) listOf(record) else emptyList()
        }

        val query: Query = firestore
            .collection(SyncPaths.collectionPath(uid, collection, mode))
            .whereGreaterThan(SERVER_UPDATED_AT, Timestamp(Date(since)))
            .orderBy(SERVER_UPDATED_AT)
            .limit(limit.coerceIn(1, 500).toLong())
        return query.get().await().documents.mapNotNull { it.toRecord(collection, mode) }
    }

    override suspend fun purge(key: SyncKey, updatedAt: Long) {
        val ref = firestore.document(SyncPaths.path(uid, key))
        firestore.runTransaction { transaction ->
            val snapshot = transaction.get(ref)
            val data = snapshot.data
            if (data != null &&
                data["deleted"] == true &&
                (data["updatedAt"] as? Number)?.toLong() == updatedAt
            ) {
                transaction.delete(ref)
            }
            true
        }.await()
    }

    // --- settings ----------------------------------------------------------

    /** The current settings document, or null when the account has none yet. */
    suspend fun readSettings(): SettingsPayload? {
        val snapshot = firestore.document(SETTINGS_PATH).get().await()
        val map = snapshot.data ?: return null
        return SyncMapper.decode<SettingsPayload>(FirestoreDocuments.fromFirestoreMap(map))
    }

    /**
     * Writes only the fields this device's clock wins, in one transaction, so two
     * phones editing different preferences both keep their change.
     */
    suspend fun writeSettings(stamps: Map<String, PreferenceValue>, updatedBy: String): Long {
        if (stamps.isEmpty()) return 0L
        val ref = firestore.document(SETTINGS_PATH)
        firestore.runTransaction { transaction ->
            val existing = transaction.get(ref).data
            val remote = SettingsPayload(
                fields = (existing?.get("fields") as? Map<*, *>)
                    ?.let { FirestoreDocuments.fromFirestoreMap(it) }
                    ?.let { SyncMapper.decode<SettingsPayload>(it) }
                    ?.fields
                    .orEmpty(),
            )
            val writes = stamps.filter { (wire, local) ->
                SettingsSync.fieldWins(local, remote.fields[wire])
            }
            if (writes.isEmpty()) {
                return@runTransaction true
            }
            val merged = fm(existing).toMutableMap()
            val fields = mutableMapOf<String, Any?>()
            (merged["fields"] as? Map<*, *>)?.forEach { (key, value) ->
                if (key is String) fields[key] = value
            }
            merged["fields"] = fields
            writes.forEach { (wire, local) ->
                fields[wire] = mapOf("v" to local.v, "t" to local.t, "d" to local.d)
            }
            merged["updatedAt"] = writes.values.maxOf { it.t }
            merged["updatedBy"] = updatedBy
            merged["schemaVersion"] = PayloadSchema.VERSION
            merged[SERVER_UPDATED_AT] = FieldValue.serverTimestamp()
            transaction.set(ref, merged)
            true
        }.await()
        return 0L
    }

    // --- listeners ---------------------------------------------------------

    /** Live document changes for one collection, already converted. */
    fun listen(
        collection: SyncCollection,
        mode: ConversationMode?,
        onChange: (List<SyncRecord>) -> Unit,
        onError: (String?) -> Unit,
    ): com.google.firebase.firestore.ListenerRegistration = when (collection) {
        SyncCollection.SETTINGS -> firestore.document(SETTINGS_PATH).addSnapshotListener { snapshot, error ->
            if (error != null) {
                onError(error.message)
                return@addSnapshotListener
            }
            val data = snapshot?.data ?: return@addSnapshotListener
            val payload = SyncMapper.decode<SettingsPayload>(FirestoreDocuments.fromFirestoreMap(data))
            if (payload != null) {
                val key = SyncKey.settings(SyncKey.SETTINGS_RECORD_ID)
                onChange(listOf(SyncRecord(key, VersionStamp(payload.updatedAt, payload.updatedBy), SyncMapper.encode(payload))))
            }
        }
        SyncCollection.TUTOR_PROGRESS -> {
            val key = SyncKey.progress(mode ?: ConversationMode.SPANISH_TUTOR)
            firestore.document(SyncPaths.path(uid, key)).addSnapshotListener { snapshot, error ->
                if (error != null) {
                    onError(error.message)
                    return@addSnapshotListener
                }
                val record = snapshot?.toRecord(key)
                if (record != null) onChange(listOf(record))
            }
        }
        else -> firestore
            .collection(SyncPaths.collectionPath(uid, collection, mode))
            .addSnapshotListener { snapshots, error ->
                if (error != null) {
                    onError(error.message)
                    return@addSnapshotListener
                }
                val records = snapshots?.documents
                    ?.mapNotNull { it.toRecord(collection, mode) }
                    .orEmpty()
                if (records.isNotEmpty()) onChange(records)
            }
    }

    // --- profile and devices ----------------------------------------------

    /**
     * Adds or refreshes this device's entry in the account document and stamps
     * `lastSeenAt`, which the tombstone retention uses. A transaction, because the
     * map is shared by every device of the account.
     */
    suspend fun touchDevice(deviceId: String, name: String, now: Long) {
        val ref = firestore.document(PROFILE_PATH)
        firestore.runTransaction { transaction ->
            val snapshot = transaction.get(ref)
            val existing = snapshot.data.orEmpty()
            val devices = mutableMapOf<String, Any?>()
            (existing["devices"] as? Map<*, *>)?.forEach { (key, value) ->
                if (key is String) devices[key] = value
            }
            val previous = devices[deviceId] as? Map<*, *>
            val registeredAt = (previous?.get("registeredAt") as? Number)?.toLong() ?: now
            devices[deviceId] = mapOf(
                "name" to name,
                "platform" to "android",
                "registeredAt" to registeredAt,
                "lastSeenAt" to now,
            )
            val document = mutableMapOf<String, Any?>()
            document.putAll(existing)
            document["createdAt"] = (existing["createdAt"] as? Number)?.toLong() ?: now
            document["lastSeenAt"] = now
            document["devices"] = devices
            transaction.set(ref, document)
            true
        }.await()
    }

    /** The account's device list, for the tombstone retention rule. */
    suspend fun devices(): List<DevicePresence> {
        val data = firestore.document(PROFILE_PATH).get().await().data ?: return emptyList()
        val devices = data["devices"] as? Map<*, *> ?: return emptyList()
        return devices.mapNotNull { (key, value) ->
            if (key !is String) return@mapNotNull null
            val entry = value as? Map<*, *> ?: return@mapNotNull null
            DevicePresence(
                deviceId = key,
                registeredAt = (entry["registeredAt"] as? Number)?.toLong() ?: 0L,
                lastSeenAt = (entry["lastSeenAt"] as? Number)?.toLong() ?: 0L,
            )
        }
    }

    private val PROFILE_PATH: String
        get() = "users/$uid"

    // --- conversion --------------------------------------------------------

    private val SETTINGS_PATH: String
        get() = SyncPaths.path(uid, SyncKey.settings(SyncKey.SETTINGS_RECORD_ID))

    /** Null when the document does not exist or carries no version at all. */
    internal fun DocumentSnapshot.toRecord(key: SyncKey): SyncRecord? {
        val data = data ?: return null
        val updatedAt = (data["updatedAt"] as? Number)?.toLong() ?: 0L
        if (updatedAt <= 0L) return null
        val serverTime = getTimestamp(SERVER_UPDATED_AT)?.toDate()?.time
        return SyncRecord(
            key = key,
            stamp = VersionStamp(
                updatedAt = updatedAt,
                updatedBy = data["updatedBy"] as? String ?: "",
                deleted = data["deleted"] as? Boolean ?: false,
                serverTime = serverTime,
            ),
            payload = FirestoreDocuments.fromFirestoreMap(data),
        )
    }

    internal fun DocumentSnapshot.toRecord(
        collection: SyncCollection,
        mode: ConversationMode?,
    ): SyncRecord? {
        if (id.isBlank()) return null
        val key = when (collection) {
            SyncCollection.SETTINGS -> SyncKey.settings(SyncKey.SETTINGS_RECORD_ID)
            SyncCollection.TUTOR_PROGRESS -> SyncKey.progress(mode ?: ConversationMode.SPANISH_TUTOR)
            else -> SyncKey.record(collection, mode, id)
        }
        return toRecord(key)
    }

    private fun body(entry: OutboxEntry): Map<String, Any?> {
        val document = if (entry.op == OutboxOp.DELETE) {
            mutableMapOf()
        } else {
            entry.payload
                ?.let { FirestoreDocuments.toFirestoreMap(it).toMutableMap() }
                ?: mutableMapOf()
        }
        // Metadata wins over anything a stale payload might still contain, and a
        // tombstone carries nothing else.
        document["id"] = entry.key.recordId
        document["updatedAt"] = entry.updatedAt
        document["updatedBy"] = entry.updatedBy
        document["deleted"] = entry.op == OutboxOp.DELETE
        document["schemaVersion"] = PayloadSchema.VERSION
        document[SERVER_UPDATED_AT] = FieldValue.serverTimestamp()
        return document
    }

    @Suppress("UNCHECKED_CAST")
    private fun fm(value: Any?): Map<String, Any?> = value as? Map<String, Any?> ?: emptyMap()
}
