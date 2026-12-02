package com.voicechat.assistant.cloud

import com.voicechat.assistant.sync.SyncRecord
import com.voicechat.assistant.tutor.ConversationMode
import kotlinx.serialization.Serializable

/**
 * A position in the seed walk, ordered by `(updatedAt, id)`.
 *
 * The id is what makes a run of rows that share one millisecond pageable: deleting
 * a 600-message chat stamps every tombstone with the same time, and a cursor that
 * only knew the time would either re-queue the same page or skip the tail.
 */
@Serializable
data class SeedCursor(
    val updatedAt: Long = 0L,
    val recordId: String = "",
) {

    /** True when [record] sorts after this cursor. */
    fun isBefore(record: SyncRecord): Boolean =
        record.updatedAt > updatedAt ||
            (record.updatedAt == updatedAt && record.key.recordId > recordId)

    companion object {
        val START = SeedCursor()
    }
}

/**
 * The seed: everything this device had before sign-in (and everything written
 * while signed out) is queued once, so the Settings promise "signing in backs up
 * this device" is true.
 *
 * It pages forward with a `(updatedAt, id)` keyset, so a library larger than one
 * batch is walked completely and a burst of rows sharing one millisecond is not
 * cut in half. The gate is checked before anything: the recorders refuse to queue
 * while signed out, and a seed that queued nothing must not move the cursor.
 *
 * A **full outbox stops the walk**. The cursor only moves to the last row the
 * queue actually accepted, so the next cycle resumes exactly there instead of
 * leaving the refused tail behind for good.
 */
class SyncSeeder(
    private val batchSize: Int = DEFAULT_BATCH,
    private val gateOpen: () -> Boolean,
    private val page: suspend (ConversationMode, com.voicechat.assistant.sync.SyncCollection, SeedCursor, Int) -> List<SyncRecord>,
    /** Returns false when the queue refused the row (it is full). */
    private val enqueue: suspend (ConversationMode, SyncRecord) -> Boolean,
) {

    data class Result(
        val queued: Int = 0,
        val cursor: SeedCursor = SeedCursor.START,
        /** False when the gate was closed, so the caller must not move the cursor. */
        val advanced: Boolean = false,
        /** True when the outbox filled up and the walk stopped before the end. */
        val stoppedByFullQueue: Boolean = false,
    )

    suspend fun seed(cursor: SeedCursor): Result {
        // A worker can win the race against the auth listener; queueing nothing
        // and moving the cursor would silently lose the library.
        if (!gateOpen()) return Result(queued = 0, cursor = cursor, advanced = false)

        var current = cursor
        var queued = 0
        var stopped = false

        walk@ for (mode in ConversationMode.entries) {
            for (collection in SyncPlan.recordCollections) {
                while (true) {
                    val page = page(mode, collection, current, batchSize)
                    if (page.isEmpty()) break
                    for (record in page) {
                        if (!current.isBefore(record)) continue
                        if (!enqueue(mode, record)) {
                            stopped = true
                            break@walk
                        }
                        queued++
                        current = SeedCursor(record.updatedAt, record.key.recordId)
                    }
                    if (page.size < batchSize) break
                }
            }
        }
        return Result(queued = queued, cursor = current, advanced = true, stoppedByFullQueue = stopped)
    }

    companion object {
        const val DEFAULT_BATCH = 500
    }
}
