package com.voicechat.assistant.cloud

import com.voicechat.assistant.data.db.ChatEntity
import com.voicechat.assistant.data.db.MemoryFactEntity
import com.voicechat.assistant.data.db.MessageEntity
import com.voicechat.assistant.data.prefs.AppSettings
import com.voicechat.assistant.sync.OutboxEntry
import com.voicechat.assistant.sync.OutboxOp
import com.voicechat.assistant.sync.SettingsSync
import com.voicechat.assistant.sync.SyncKey
import com.voicechat.assistant.sync.SyncMapper
import com.voicechat.assistant.sync.SyncPaths
import com.voicechat.assistant.sync.SkewClock
import com.voicechat.assistant.sync.VersionStamp
import com.voicechat.assistant.tutor.ConversationMode
import com.voicechat.assistant.tutor.TutorProgress

/**
 * Writes a local change into the outbox, stamped with the skew-corrected clock
 * and this device's id.
 *
 * It is called from the repositories on the path that already writes Room, so a
 * chat that is saved is queued in the same coroutine, and offline is just a
 * queue that is not drained yet. It never talks to Firestore: signing out leaves
 * a queue that is only read when a signed-in cycle runs.
 *
 * One recorder per conversation mode, because every record's remote path carries
 * the mode.
 */
class SyncRecorder(
    private val outbox: OutboxStore,
    private val state: CloudStateStore,
    val mode: ConversationMode,
    private val clock: SkewClock = SkewClock(),
    private val defaultDeviceName: () -> String = { "Android device" },
) {

    /** The stamp a write should carry; also ensures the install has a device id. */
    suspend fun stamp(): VersionStamp {
        val device = state.ensureDevice(defaultDeviceName())
        return VersionStamp(updatedAt = clock.now(), updatedBy = device.deviceId)
    }

    suspend fun chat(chat: ChatEntity) {
        enqueue(SyncMapper.chat(mode, chat))
    }

    suspend fun chatDeleted(id: String, stamp: VersionStamp) {
        enqueueDelete(SyncKey.record(com.voicechat.assistant.sync.SyncCollection.CHATS, mode, id), stamp)
    }

    suspend fun message(message: MessageEntity) {
        enqueue(SyncMapper.message(mode, message))
    }

    suspend fun messageDeleted(id: String, stamp: VersionStamp) {
        enqueueDelete(
            SyncKey.record(com.voicechat.assistant.sync.SyncCollection.MESSAGES, mode, id),
            stamp,
        )
    }

    suspend fun memoryFact(fact: MemoryFactEntity) {
        enqueue(SyncMapper.memoryFact(mode, fact))
    }

    suspend fun memoryFactDeleted(id: String, stamp: VersionStamp) {
        enqueueDelete(
            SyncKey.record(com.voicechat.assistant.sync.SyncCollection.MEMORY, mode, id),
            stamp,
        )
    }

    /**
     * The tutor learning record is one document keyed by the mode, not by a row,
     * so it is always written whole.
     */
    suspend fun tutorProgress(progress: TutorProgress, stamp: VersionStamp) {
        enqueue(SyncMapper.tutorProgress(progress, stamp, mode))
    }

    suspend fun tutorProgressDeleted(stamp: VersionStamp) {
        enqueueDelete(SyncKey.progress(mode), stamp)
    }

    /**
     * One queue entry per preference that actually changed, each with its own
     * stamp, and the stamp map is persisted so a later pull can tell a local edit
     * from a remote one. Returns the preferences that were queued.
     */
    suspend fun settingsChanged(
        before: AppSettings,
        after: AppSettings,
        stamp: VersionStamp,
    ): List<String> {
        val changes = SettingsSync.changes(before, after)
        if (changes.isEmpty()) return emptyList()
        val previous = state.snapshot().settingsStamps
        val updated = previous.toMutableMap()
        changes.forEach { change ->
            val value = com.voicechat.assistant.sync.PreferenceValue(
                v = change.value,
                t = stamp.updatedAt,
                d = stamp.updatedBy,
            )
            updated[change.preference.wire] = value
            outbox.enqueue(
                OutboxEntry(
                    key = SyncKey.settings(change.preference.wire),
                    op = OutboxOp.UPSERT,
                    updatedAt = stamp.updatedAt,
                    updatedBy = stamp.updatedBy,
                    payload = SyncMapper.encode(
                        com.voicechat.assistant.sync.SettingsPayload(
                            fields = mapOf(change.preference.wire to value),
                        ),
                    ),
                    enqueuedAt = stamp.updatedAt,
                ),
            )
        }
        state.setSettingsStamps(updated)
        return changes.map { it.preference.wire }
    }

    /** Records the stamps of remote values that were applied, so they are not re-pushed. */
    suspend fun settingsApplied(applied: Map<String, com.voicechat.assistant.sync.PreferenceValue>) {
        if (applied.isEmpty()) return
        val stamps = state.snapshot().settingsStamps.toMutableMap()
        stamps.putAll(applied)
        state.setSettingsStamps(stamps)
    }

    private suspend fun enqueue(record: com.voicechat.assistant.sync.SyncRecord) {
        outbox.enqueue(
            OutboxEntry(
                key = record.key,
                op = OutboxOp.UPSERT,
                updatedAt = record.updatedAt,
                updatedBy = record.updatedBy,
                payload = record.payload,
                enqueuedAt = record.updatedAt,
                // A tombstone is uploaded as metadata only.
            ).let { if (record.deleted) it.copy(payload = null, op = OutboxOp.DELETE) else it },
        )
    }

    private suspend fun enqueueDelete(key: SyncKey, stamp: VersionStamp) {
        outbox.enqueue(
            OutboxEntry(
                key = key,
                op = OutboxOp.DELETE,
                updatedAt = stamp.updatedAt,
                updatedBy = stamp.updatedBy,
                payload = null,
                enqueuedAt = stamp.updatedAt,
            ),
        )
    }

    companion object {
        fun watermarkKey(collection: com.voicechat.assistant.sync.SyncCollection, mode: ConversationMode?) =
            CloudStateCodec.watermarkKey(collection, mode)

        fun modeKey(mode: ConversationMode): String = SyncPaths.modeKey(mode)
    }
}
