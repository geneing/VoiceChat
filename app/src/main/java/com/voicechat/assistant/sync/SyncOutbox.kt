package com.voicechat.assistant.sync

import kotlinx.serialization.json.JsonObject

enum class OutboxOp {
    UPSERT,
    DELETE,
}

/**
 * One pending local change. It carries the same version stamp as the local row so
 * the server can order it, and [payload] is the document body (null for a
 * delete; a tombstone is uploaded as the record's metadata only).
 */
data class OutboxEntry(
    val key: SyncKey,
    val op: OutboxOp,
    val updatedAt: Long,
    val updatedBy: String,
    val payload: JsonObject? = null,
    val enqueuedAt: Long = updatedAt,
    val attempts: Int = 0,
    val lastError: String? = null,
) {
    val stamp: VersionStamp
        get() = VersionStamp(updatedAt = updatedAt, updatedBy = updatedBy, deleted = op == OutboxOp.DELETE)
}

enum class EnqueueResult {
    ADDED,
    REPLACED,
    /** An equal or newer version of this record is already queued. */
    IGNORED_STALE,
    /** The record was deleted locally; a later edit must not resurrect it. */
    KEPT_TOMBSTONE,
    /** The queue is at its cap; the caller must surface this, not drop it. */
    REJECTED_FULL,
}

enum class AckResult {
    FLUSHED,
    /** A newer local change was queued while the flushed one was in flight. */
    KEPT_NEWER,
    MISSING,
}

/**
 * The upload queue: a map keyed by the record it changes, not a log.
 *
 * Coalescing is the point. Typing one message enqueues a write per keystroke if
 * the caller is naive; here the key `(collection, mode, record, field)` keeps
 * exactly one entry, the newest version of that record. The rules:
 *
 * - A newer `updatedAt` replaces an older entry for the same key. An older one
 *   never replaces a newer entry, so a slow writer cannot roll the queue back.
 * - `DELETE` is terminal for a record id, because ids are client-generated UUIDs
 *   and are never reused. An `UPSERT` queued after a `DELETE` of the same id is
 *   kept as the tombstone ([EnqueueResult.KEPT_TOMBSTONE]).
 * - [pending] orders the queue by [SyncCollection.flushOrder] and then by age, so
 *   chats are uploaded before their messages and the oldest version of a record
 *   lands before the newest one.
 * - [acknowledge] removes an entry only if it is still the one that was sent. A
 *   message that kept streaming during the upload stays queued
 *   ([AckResult.KEPT_NEWER]) instead of being silently lost.
 *
 * Not thread-safe on purpose: phase 2 runs it under the sync coordinator's
 * mutex (and persists [snapshot] to a `sync_outbox` table), so a JVM test can
 * drive it directly.
 */
class SyncOutbox(
    initial: List<OutboxEntry> = emptyList(),
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {

    companion object {
        /** A few thousand records is months of offline use; beyond that the user must sync. */
        const val DEFAULT_MAX_ENTRIES = 5_000
    }

    private val entries = LinkedHashMap<SyncKey, OutboxEntry>()

    init {
        initial.forEach { entry -> entries[entry.key] = entry }
    }

    val size: Int get() = entries.size

    fun get(key: SyncKey): OutboxEntry? = entries[key]

    fun enqueue(entry: OutboxEntry): EnqueueResult {
        val existing = entries[entry.key]
        if (existing == null) {
            if (entries.size >= maxEntries) return EnqueueResult.REJECTED_FULL
            entries[entry.key] = entry
            return EnqueueResult.ADDED
        }
        if (existing.op == OutboxOp.DELETE && entry.op == OutboxOp.UPSERT) {
            return EnqueueResult.KEPT_TOMBSTONE
        }
        if (entry.updatedAt < existing.updatedAt) {
            return EnqueueResult.IGNORED_STALE
        }
        if (entry.updatedAt == existing.updatedAt) {
            // Same millisecond: a delete is the stronger intent, and between two
            // edits the greater device id is the winner, so both devices keep the
            // same version (and the ack can tell them apart).
            return when {
                entry.op == OutboxOp.DELETE && existing.op == OutboxOp.UPSERT -> {
                    entries[entry.key] = entry
                    EnqueueResult.REPLACED
                }
                // A newer local edit by the same device in the same millisecond is
                // still newer: replace it instead of losing the second write.
                entry.updatedBy >= existing.updatedBy -> {
                    entries[entry.key] = entry
                    EnqueueResult.REPLACED
                }
                else -> EnqueueResult.IGNORED_STALE
            }
        }
        entries[entry.key] = entry
        return EnqueueResult.REPLACED
    }

    /** Everything still to upload, parents first, oldest version first within a record. */
    fun pending(): List<OutboxEntry> = entries.values.sortedWith(
        compareBy<OutboxEntry> { it.key.collection.flushOrder }
            .thenBy { it.key.mode?.ordinal ?: -1 }
            .thenBy { it.updatedAt }
            .thenBy { it.key.fieldName() },
    )

    /**
     * Called after the server accepted [sent]. Removes it only when it is still
     * the queued version; otherwise a newer change is kept for the next flush.
     */
    fun acknowledge(sent: OutboxEntry): AckResult {
        val current = entries[sent.key] ?: return AckResult.MISSING
        // The device id is part of the version: two devices can write the same
        // millisecond with the same op, and acking one must not remove the other.
        val same = current.updatedAt == sent.updatedAt &&
            current.op == sent.op &&
            current.updatedBy == sent.updatedBy
        if (!same) return AckResult.KEPT_NEWER
        entries.remove(sent.key)
        return AckResult.FLUSHED
    }

    /** Records a failed attempt without touching a newer version of the same record. */
    fun markFailed(sent: OutboxEntry, error: String?) {
        val current = entries[sent.key] ?: return
        if (current.updatedAt != sent.updatedAt ||
            current.op != sent.op ||
            current.updatedBy != sent.updatedBy
        ) {
            return
        }
        entries[sent.key] = current.copy(attempts = current.attempts + 1, lastError = error)
    }

    /**
     * Removes a pending local change that lost to a newer remote version. Returns
     * the removed entry so the engine can report what was superseded.
     */
    fun dropSuperseded(key: SyncKey, remoteUpdatedAt: Long): OutboxEntry? {
        val current = entries[key] ?: return null
        if (current.updatedAt > remoteUpdatedAt) return null
        entries.remove(key)
        return current
    }

    fun remove(key: SyncKey): OutboxEntry? = entries.remove(key)

    fun snapshot(): List<OutboxEntry> = entries.values.toList()
}
