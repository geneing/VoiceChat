package com.voicechat.assistant.cloud

import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
import com.voicechat.assistant.sync.DevicePresence
import com.voicechat.assistant.sync.MergeResolver
import com.voicechat.assistant.sync.MergeWinner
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
import com.voicechat.assistant.sync.SyncRemoteException
import com.voicechat.assistant.sync.SyncRemoteFailure
import com.voicechat.assistant.sync.VersionStamp
import com.voicechat.assistant.tutor.ConversationMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await
import kotlinx.serialization.json.JsonObject
import java.util.Date

/**
 * Firestore behind the phase-1 [SyncRemote] interface.
 *
 * Every upload runs in a transaction that re-applies the merge rule against the
 * document as it is at write time, so a phone that was offline for a week cannot
 * clobber a newer edit.
 *
 * Failures are translated to [SyncRemoteException] here, once, so the engine can
 * count attempts and tell a retryable network problem from a document the server
 * will never accept. A raw Firestore exception never escapes this class.
 */
class FirestoreSyncRemote(
    private val firestore: FirebaseFirestore,
    private val uid: String,
) : SyncRemote {

    companion object {
        const val SERVER_UPDATED_AT = "serverUpdatedAt"

        /**
         * The keys every document carries. The security rules' `hasSyncMetadata`
         * is the contract for a metadata-only tombstone.
         */
        val metadataKeys: Set<String> =
            setOf("id", "updatedAt", "updatedBy", "deleted", "schemaVersion", SERVER_UPDATED_AT)

        /** The profile document, as written by [touchDevice]. */
        fun profileFields(
            email: String?,
            displayName: String?,
            existing: Map<String, Any?>?,
            deviceId: String,
            deviceName: String,
            now: Long,
        ): Map<String, Any?> {
            val devices = mutableMapOf<String, Any?>()
            (existing?.get("devices") as? Map<*, *>)?.forEach { (key, value) ->
                if (key is String) devices[key] = value
            }
            val previous = devices[deviceId] as? Map<*, *>
            // Server timestamps, because the retention rule compares these with the
            // tombstone's server write time; a device clock would make the two
            // incomparable.
            devices[deviceId] = mapOf(
                "name" to deviceName,
                "platform" to "android",
                "registeredAt" to (previous?.get("registeredAt") ?: FieldValue.serverTimestamp()),
                "lastSeenAt" to FieldValue.serverTimestamp(),
            )
            val document = mutableMapOf<String, Any?>()
            document.putAll(existing.orEmpty())
            email?.takeIf { it.isNotBlank() }?.let { document["email"] = it }
            displayName?.takeIf { it.isNotBlank() }?.let { document["displayName"] = it }
            document["createdAt"] = (existing?.get("createdAt") as? Number)?.toLong() ?: now
            document["lastSeenAt"] = FieldValue.serverTimestamp()
            document["devices"] = devices
            return document
        }

        /**
         * The document body for a queued entry. A delete is metadata only; a live
         * write carries the payload plus the same metadata.
         */
        fun documentFields(entry: OutboxEntry): Map<String, Any?> {
            val document = if (entry.op == OutboxOp.DELETE) {
                mutableMapOf()
            } else {
                entry.payload
                    ?.let { FirestoreDocuments.toFirestoreMap(it).toMutableMap() }
                    ?: mutableMapOf()
            }
            document["id"] = entry.key.recordId
            document["updatedAt"] = entry.updatedAt
            document["updatedBy"] = entry.updatedBy
            document["deleted"] = entry.op == OutboxOp.DELETE
            document["schemaVersion"] = PayloadSchema.VERSION
            document[SERVER_UPDATED_AT] = FieldValue.serverTimestamp()
            return document
        }

        /**
         * How a Firestore failure must be handled. The three groups are not
         * interchangeable: a permission denial is not a bad document, and treating
         * it as one would skip the whole queue and report success.
         */
        fun failureFor(codeName: String): SyncRemoteFailure = when (codeName) {
            // The server named this document: retrying the same bytes cannot work.
            "INVALID_ARGUMENT",
            "NOT_FOUND",
            "FAILED_PRECONDITION",
            "ALREADY_EXISTS",
            "OUT_OF_RANGE",
            "DATA_LOSS",
            -> SyncRemoteFailure.DOCUMENT_REJECTED

            "PERMISSION_DENIED",
            "UNAUTHENTICATED",
            -> SyncRemoteFailure.ACCOUNT_DENIED

            // Everything else — UNAVAILABLE, DEADLINE_EXCEEDED, INTERNAL, ABORTED,
            // RESOURCE_EXHAUSTED, CANCELLED, UNKNOWN and any future code — is
            // treated as transient. Skipping it as a rejected document would burn
            // the entry (and retry it forever) on a failure that is not about the
            // document at all.
            else -> SyncRemoteFailure.TRANSIENT
        }
    }

    // --- SyncRemote --------------------------------------------------------

    override suspend fun write(entry: OutboxEntry): Long = guarded("write") {
        // Settings are one document with per-field clocks, so a queued field is
        // merged into it instead of replacing it.
        if (entry.key.collection == SyncCollection.SETTINGS) {
            val payload = entry.payload?.let { SyncMapper.decode<SettingsPayload>(it) }
                ?: throw SyncRemoteException(
                    "unreadable settings payload",
                    SyncRemoteFailure.DOCUMENT_REJECTED,
                )
            writeSettings(payload.fields, entry.updatedBy)
            return@guarded 0L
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
                transaction.set(ref, documentFields(entry))
            }
            true
        }.await()
        // The server's own write time is only known from a later read; the flush
        // does not need it (it only feeds the skew clock, which pulls correct).
        0L
    }

    override suspend fun read(key: SyncKey): SyncRecord? = guarded("read") {
        firestore.document(SyncPaths.path(uid, key)).get().await().toRecord(key)
    }

    override suspend fun list(
        collection: SyncCollection,
        mode: ConversationMode?,
        since: Long,
        limit: Int,
    ): List<SyncRecord> = guarded("list") {
        // Settings are merged per field and written by the coordinator, never as a
        // whole document.
        if (collection == SyncCollection.SETTINGS) return@guarded emptyList()
        if (collection == SyncCollection.TUTOR_PROGRESS) {
            val key = SyncKey.progress(mode ?: ConversationMode.SPANISH_TUTOR)
            val record = firestore.document(SyncPaths.path(uid, key)).get().await().toRecord(key)
                ?: return@guarded emptyList()
            return@guarded if ((record.serverTime ?: 0L) > since) listOf(record) else emptyList()
        }

        val query: Query = firestore
            .collection(SyncPaths.collectionPath(uid, collection, mode))
            .whereGreaterThan(SERVER_UPDATED_AT, Timestamp(Date(since)))
            .orderBy(SERVER_UPDATED_AT)
            .limit(limit.coerceIn(1, 500).toLong())
        query.get().await().documents.mapNotNull { it.toRecord(collection, mode) }
    }

    override suspend fun purge(key: SyncKey, updatedAt: Long) = guarded("purge") {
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
        Unit
    }

    // --- settings ----------------------------------------------------------

    /** The current settings document, or null when the account has none yet. */
    suspend fun readSettings(): SettingsPayload? = guarded("readSettings") {
        val snapshot = firestore.document(settingsPath).get().await()
        val map = snapshot.data ?: return@guarded null
        SyncMapper.decode<SettingsPayload>(FirestoreDocuments.fromFirestoreMap(map))
    }

    /**
     * Writes only the fields this device's clock wins, in one transaction, so two
     * phones editing different preferences both keep their change.
     */
    suspend fun writeSettings(stamps: Map<String, PreferenceValue>, updatedBy: String): Long =
        guarded("writeSettings") {
            if (stamps.isEmpty()) return@guarded 0L
            val ref = firestore.document(settingsPath)
            firestore.runTransaction { transaction ->
                val existing = transaction.get(ref).data
                val remote = existing
                    ?.get("fields")
                    ?.let { fields ->
                        SyncMapper.decode<SettingsPayload>(
                            FirestoreDocuments.fromFirestoreMap(fields as Map<*, *>),
                        )
                    }
                    ?.fields
                    .orEmpty()
                val writes = stamps.filter { (wire, local) ->
                    SettingsSync.fieldWins(local, remote[wire])
                }
                if (writes.isEmpty()) {
                    return@runTransaction true
                }
                val merged = (existing ?: emptyMap<String, Any?>()).toMutableMap()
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
            0L
        }

    // --- profile and devices ----------------------------------------------

    /**
     * Adds or refreshes this device's entry in the account document and stamps
     * `lastSeenAt`, which the tombstone retention uses. Email and display name are
     * written too: the security rules require an account document to look like a
     * profile, and a missing field would deny the first call of every cycle.
     */
    suspend fun touchDevice(
        deviceId: String,
        deviceName: String,
        email: String?,
        displayName: String?,
        now: Long,
    ) = guarded("touchDevice") {
        val ref = firestore.document(profilePath)
        firestore.runTransaction { transaction ->
            val snapshot = transaction.get(ref)
            val document = profileFields(
                email = email,
                displayName = displayName,
                existing = snapshot.data,
                deviceId = deviceId,
                deviceName = deviceName,
                now = now,
            )
            // Merge, so a field another client added is not dropped by this write.
            transaction.set(ref, document)
            true
        }.await()
        Unit
    }

    /** The account's device list, for the tombstone retention rule. */
    suspend fun devices(): List<DevicePresence> = guarded("devices") {
        val data = firestore.document(profilePath).get().await().data ?: return@guarded emptyList()
        val devices = data["devices"] as? Map<*, *> ?: return@guarded emptyList()
        devices.mapNotNull { (key, value) ->
            if (key !is String) return@mapNotNull null
            val entry = value as? Map<*, *> ?: return@mapNotNull null
            DevicePresence(
                deviceId = key,
                registeredAt = serverMillis(entry["registeredAt"]),
                lastSeenAt = serverMillis(entry["lastSeenAt"]),
            )
        }
    }

    /** A Firestore Timestamp or a number, as milliseconds. */
    private fun serverMillis(value: Any?): Long = when (value) {
        is com.google.firebase.Timestamp -> value.toDate().time
        is Number -> value.toLong()
        else -> 0L
    }

    private val settingsPath: String
        get() = SyncPaths.path(uid, SyncKey.settings(SyncKey.SETTINGS_RECORD_ID))

    private val profilePath: String
        get() = "users/$uid"

    // --- listeners ---------------------------------------------------------

    /** Live document changes for one collection, already converted. */
    fun listen(
        collection: SyncCollection,
        mode: ConversationMode?,
        onChange: (List<SyncRecord>) -> Unit,
        onError: (String?) -> Unit,
    ): ListenerRegistration = when (collection) {
        SyncCollection.SETTINGS -> firestore.document(settingsPath)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    onError(error.message)
                    return@addSnapshotListener
                }
                val data = snapshot?.data ?: return@addSnapshotListener
                val payload = SyncMapper.decode<SettingsPayload>(
                    FirestoreDocuments.fromFirestoreMap(data),
                )
                if (payload != null) {
                    val key = SyncKey.settings(SyncKey.SETTINGS_RECORD_ID)
                    onChange(
                        listOf(
                            SyncRecord(
                                key,
                                VersionStamp(payload.updatedAt, payload.updatedBy),
                                SyncMapper.encode(payload),
                            ),
                        ),
                    )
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

    // --- conversion --------------------------------------------------------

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

    /**
     * One translation point for every Firestore failure. A cancellation is the
     * coroutine's, not ours, and must keep propagating.
     */
    private suspend inline fun <T> guarded(operation: String, crossinline block: suspend () -> T): T = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: FirebaseFirestoreException) {
        throw SyncRemoteException(
            message = "$operation: ${error.message ?: error.code.name}",
            failure = failureFor(error.code.name),
            code = error.code.name,
            cause = error,
        )
    } catch (error: IllegalStateException) {
        // No default FirebaseApp: a build/configuration problem, not a retry.
        throw SyncRemoteException(
            message = "$operation: ${error.message ?: "Firebase is not initialised"}",
            failure = SyncRemoteFailure.MISCONFIGURED,
            cause = error,
        )
    }
}
