package com.voicechat.assistant.cloud

import com.voicechat.assistant.core.AppLog
import com.voicechat.assistant.core.LogCategory
import com.voicechat.assistant.data.db.ChatEntity
import com.voicechat.assistant.data.db.MemoryFactEntity
import com.voicechat.assistant.data.db.MessageEntity
import com.voicechat.assistant.data.prefs.AppSettings
import com.voicechat.assistant.sync.EnqueueResult
import com.voicechat.assistant.sync.OutboxEntry
import com.voicechat.assistant.sync.OutboxOp
import com.voicechat.assistant.sync.PreferenceValue
import com.voicechat.assistant.sync.SettingsPayload
import com.voicechat.assistant.sync.SettingsSync
import com.voicechat.assistant.sync.SkewClock
import com.voicechat.assistant.sync.SyncCollection
import com.voicechat.assistant.sync.SyncKey
import com.voicechat.assistant.sync.SyncMapper
import com.voicechat.assistant.sync.SyncRecord
import com.voicechat.assistant.sync.VersionStamp
import com.voicechat.assistant.tutor.ConversationMode
import com.voicechat.assistant.tutor.TutorProgress

/**
 * Writes a local change into the outbox, stamped with the skew-corrected clock
 * and this device's id.
 *
 * It is called from the repositories on the path that already writes Room, so a
 * chat that is saved is queued in the same coroutine, and offline is just a queue
 * that is not drained yet. It never talks to Firestore.
 *
 * The [enabled] gate is what keeps a signed-out install identical to the app
 * before cloud sync: writes are still stamped, but nothing is queued and the
 * outbox cannot grow to its cap. [CloudSyncService] flips it with the account
 * state, and the seed step uploads what was written while it was off.
 *
 * One recorder per conversation mode, because every record's remote path carries
 * the mode. The [SkewClock] is shared with the service, so the offset learned
 * from a pull applies to the next local edit.
 */
class SyncRecorder(
    private val outbox: OutboxStore,
    private val state: CloudStateStore,
    val mode: ConversationMode,
    private val clock: SkewClock = SkewClock(),
    private val defaultDeviceName: () -> String = { "Android device" },
    /**
     * True only while a configured account is signed in. It starts closed: a
     * write before sign-in is restored must not queue, and the seed picks it up.
     */
    @Volatile var enabled: Boolean = false,
) {

    /** The stamp a write should carry; also ensures the install has a device id. */
    suspend fun stamp(): VersionStamp {
        val device = state.ensureDevice(defaultDeviceName())
        return VersionStamp(updatedAt = clock.now(), updatedBy = device.deviceId)
    }

    suspend fun chat(chat: ChatEntity) {
        queue(SyncMapper.chat(mode, chat))
    }

    suspend fun chatDeleted(id: String, stamp: VersionStamp) {
        queueDelete(SyncKey.record(SyncCollection.CHATS, mode, id), stamp)
    }

    suspend fun message(message: MessageEntity) {
        queue(SyncMapper.message(mode, message))
    }

    suspend fun messageDeleted(id: String, stamp: VersionStamp) {
        queueDelete(SyncKey.record(SyncCollection.MESSAGES, mode, id), stamp)
    }

    suspend fun memoryFact(fact: MemoryFactEntity) {
        queue(SyncMapper.memoryFact(mode, fact))
    }

    suspend fun memoryFactDeleted(id: String, stamp: VersionStamp) {
        queueDelete(SyncKey.record(SyncCollection.MEMORY, mode, id), stamp)
    }

    /**
     * The tutor learning record is one document keyed by the mode, not by a row,
     * so it is always written whole.
     */
    suspend fun tutorProgress(progress: TutorProgress, stamp: VersionStamp) {
        queue(SyncMapper.tutorProgress(progress, stamp, mode))
    }

    suspend fun tutorProgressDeleted(stamp: VersionStamp) {
        queueDelete(SyncKey.progress(mode), stamp)
    }

    /**
     * One queue entry per preference that actually changed, each with its own
     * stamp. The stamp map is persisted even when the queue is closed, so a value
     * changed while signed out is still recognised as local by the next seed and
     * pull.
     */
    suspend fun settingsChanged(
        before: AppSettings,
        after: AppSettings,
        stamp: VersionStamp,
    ): List<String> {
        val changes = SettingsSync.changes(before, after)
        if (changes.isEmpty()) return emptyList()
        val updated = state.snapshot().settingsStamps.toMutableMap()
        changes.forEach { change ->
            val value = PreferenceValue(change.value, stamp.updatedAt, stamp.updatedBy)
            updated[change.preference.wire] = value
            if (enabled) {
                enqueueSettingsField(change.preference.wire, value)
            }
        }
        state.setSettingsStamps(updated)
        return changes.map { it.preference.wire }
    }

    /** Records the stamps of remote values that were applied, so they are not re-pushed. */
    suspend fun settingsApplied(applied: Map<String, PreferenceValue>) {
        if (applied.isEmpty()) return
        val stamps = state.snapshot().settingsStamps.toMutableMap()
        stamps.putAll(applied)
        state.setSettingsStamps(stamps)
    }

    /**
     * Queues a value the account has never seen (or one changed while signed out),
     * used by the seed. It also records the stamp so a later pull compares against
     * this version instead of an older one.
     */
    suspend fun seedSetting(wire: String, value: String, stamp: VersionStamp) {
        val preference = PreferenceValue(value, stamp.updatedAt, stamp.updatedBy)
        val stamps = state.snapshot().settingsStamps.toMutableMap()
        stamps[wire] = preference
        state.setSettingsStamps(stamps)
        enqueueSettingsField(wire, preference, force = true)
    }

    /** Queues a record that already exists locally (the seed step). */
    suspend fun seed(record: SyncRecord) {
        if (!enabled) return
        enqueue(record, force = true)
    }

    private suspend fun queue(record: SyncRecord) {
        enqueue(record)
    }

    private suspend fun enqueue(record: SyncRecord, force: Boolean = false) {
        if (!enabled && !force) return
        val entry = if (record.deleted) {
            OutboxEntry(
                key = record.key,
                op = OutboxOp.DELETE,
                updatedAt = record.updatedAt,
                updatedBy = record.updatedBy,
                payload = null,
                enqueuedAt = record.updatedAt,
            )
        } else {
            OutboxEntry(
                key = record.key,
                op = OutboxOp.UPSERT,
                updatedAt = record.updatedAt,
                updatedBy = record.updatedBy,
                payload = record.payload,
                enqueuedAt = record.updatedAt,
            )
        }
        accept(outbox.enqueue(entry), record.key)
    }

    private suspend fun queueDelete(key: SyncKey, stamp: VersionStamp) {
        if (!enabled) return
        accept(
            outbox.enqueue(
                OutboxEntry(
                    key = key,
                    op = OutboxOp.DELETE,
                    updatedAt = stamp.updatedAt,
                    updatedBy = stamp.updatedBy,
                    payload = null,
                    enqueuedAt = stamp.updatedAt,
                ),
            ),
            key,
        )
    }

    private suspend fun enqueueSettingsField(
        wire: String,
        value: PreferenceValue,
        force: Boolean = false,
    ) {
        if (!enabled && !force) return
        val key = SyncKey.settings(wire)
        accept(
            outbox.enqueue(
                OutboxEntry(
                    key = key,
                    op = OutboxOp.UPSERT,
                    updatedAt = value.t,
                    updatedBy = value.d,
                    payload = SyncMapper.encode(SettingsPayload(fields = mapOf(wire to value))),
                    enqueuedAt = value.t,
                ),
            ),
            key,
        )
    }

    /**
     * A full queue is a real failure: the change is not queued and the user should
     * know rather than lose it silently. A tombstone winning over a later upsert is
     * the intended rule and only logged at debug level.
     */
    private fun accept(result: EnqueueResult, key: SyncKey) {
        when (result) {
            EnqueueResult.REJECTED_FULL -> AppLog.error(
                LogCategory.SYNC,
                "Outbox is full; a change is not queued",
                key.fieldName(),
            )
            EnqueueResult.KEPT_TOMBSTONE -> AppLog.debug(
                LogCategory.SYNC,
                "Keeping the tombstone for a deleted record",
                key.fieldName(),
            )
            else -> Unit
        }
    }
}
