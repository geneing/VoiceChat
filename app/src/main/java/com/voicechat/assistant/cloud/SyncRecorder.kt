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
import com.voicechat.assistant.sync.SyncLimits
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
        reportCap(chat.id, chat.title, SyncLimits.CHAT_TITLE, "chat title")
        reportCap(chat.id, chat.preview, SyncLimits.CHAT_PREVIEW, "chat preview")
        queue(SyncMapper.chat(mode, chat))
    }

    suspend fun chatDeleted(id: String, stamp: VersionStamp) {
        queueDelete(SyncKey.record(SyncCollection.CHATS, mode, id), stamp)
    }

    suspend fun message(message: MessageEntity) {
        reportCap(message.id, message.text, SyncLimits.MESSAGE_TEXT, "message text")
        queue(SyncMapper.message(mode, message))
    }

    suspend fun messageDeleted(id: String, stamp: VersionStamp) {
        queueDelete(SyncKey.record(SyncCollection.MESSAGES, mode, id), stamp)
    }

    suspend fun memoryFact(fact: MemoryFactEntity) {
        reportCap(fact.id, fact.text, SyncLimits.MEMORY_TEXT, "memory fact text")
        reportCap(fact.id, fact.keywords, SyncLimits.MEMORY_KEYWORDS, "memory keywords")
        reportCap(fact.id, fact.subject, SyncLimits.MEMORY_SUBJECT, "memory subject")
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
        val json = TutorProgress.json.encodeToString(TutorProgress.serializer(), progress)
        if (SyncLimits.overflows(json, SyncLimits.TUTOR_PROGRESS_JSON)) {
            // Truncating would produce a document no device can parse, so the
            // record stays local and the failure is visible instead.
            AppLog.error(
                LogCategory.SYNC,
                "Tutor record too large to sync (${json.length} chars)",
                "kept on this device",
            )
            return
        }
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
    suspend fun seedSetting(wire: String, value: String, stamp: VersionStamp): SyncSeeder.SeedEnqueue {
        if (!enabled) return SyncSeeder.SeedEnqueue.GATE_CLOSED
        val preference = PreferenceValue(value, stamp.updatedAt, stamp.updatedBy)
        val stamps = state.snapshot().settingsStamps.toMutableMap()
        stamps[wire] = preference
        state.setSettingsStamps(stamps)
        return enqueueSettingsField(wire, preference, force = true).toSeedEnqueue()
    }

    /**
     * Queues a record that already exists locally (the seed step) and reports
     * whether the queue accepted it: a full outbox must stop the walk instead of
     * letting the cursor jump past rows that were never queued.
     */
    suspend fun seed(record: SyncRecord): SyncSeeder.SeedEnqueue {
        // A closed gate is not "stale": the seed must stop and advance nothing, or
        // the library looks sealed while the rows were never queued.
        if (!enabled) return SyncSeeder.SeedEnqueue.GATE_CLOSED
        // A seeded row goes through the same cap reporting as a live write.
        reportSeedCaps(record)
        return enqueue(record, force = true).toSeedEnqueue()
    }

    private fun EnqueueResult.toSeedEnqueue(): SyncSeeder.SeedEnqueue = when (this) {
        EnqueueResult.REJECTED_FULL -> SyncSeeder.SeedEnqueue.QUEUE_FULL
        else -> SyncSeeder.SeedEnqueue.QUEUED
    }

    /** The cap guard for a row that is already a payload (the seed path). */
    private fun reportSeedCaps(record: SyncRecord) {
        fun value(field: String): String? =
            (record.payload[field] as? kotlinx.serialization.json.JsonPrimitive)
                ?.takeIf { it.isString }
                ?.content

        when (record.key.collection) {
            SyncCollection.CHATS -> {
                value("title")?.let {
                    reportCap(record.key.recordId, it, SyncLimits.CHAT_TITLE, "chat title")
                }
                value("preview")?.let {
                    reportCap(record.key.recordId, it, SyncLimits.CHAT_PREVIEW, "chat preview")
                }
            }
            SyncCollection.MESSAGES -> value("text")?.let {
                reportCap(record.key.recordId, it, SyncLimits.MESSAGE_TEXT, "message text")
            }
            SyncCollection.MEMORY -> {
                value("text")?.let {
                    reportCap(record.key.recordId, it, SyncLimits.MEMORY_TEXT, "memory fact text")
                }
                value("keywords")?.let {
                    reportCap(record.key.recordId, it, SyncLimits.MEMORY_KEYWORDS, "memory keywords")
                }
                value("subject")?.let {
                    reportCap(record.key.recordId, it, SyncLimits.MEMORY_SUBJECT, "memory subject")
                }
            }
            else -> Unit
        }
    }

    private suspend fun queue(record: SyncRecord) {
        enqueue(record)
    }

    private suspend fun enqueue(record: SyncRecord, force: Boolean = false): EnqueueResult {
        if (!enabled && !force) return EnqueueResult.IGNORED_STALE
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
        val result = outbox.enqueue(entry)
        accept(result, record.key)
        return result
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
    ): EnqueueResult {
        if (!enabled && !force) return EnqueueResult.IGNORED_STALE
        val key = SyncKey.settings(wire)
        val result = outbox.enqueue(
            OutboxEntry(
                key = key,
                op = OutboxOp.UPSERT,
                updatedAt = value.t,
                updatedBy = value.d,
                payload = SyncMapper.encode(SettingsPayload(fields = mapOf(wire to value))),
                enqueuedAt = value.t,
            ),
        )
        accept(result, key)
        return result
    }

    /**
     * The caps are a guard far above anything a real value reaches, but a value
     * that does hit one is reported with the record id instead of being truncated
     * in silence: a shortened message would look like a different version of the
     * same record on every other device.
     */
    private fun reportCap(id: String, value: String, max: Int, field: String) {
        if (!SyncLimits.overflows(value, max)) return
        AppLog.warn(
            LogCategory.SYNC,
            "$field capped at $max characters",
            "record=$id dropped=${value.length - max}",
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
