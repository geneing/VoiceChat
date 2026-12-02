package com.voicechat.assistant.cloud

import com.voicechat.assistant.sync.SyncRecord
import com.voicechat.assistant.tutor.ConversationMode

/**
 * The seed: everything this device had before sign-in (and everything written
 * while signed out) is queued once, so the Settings promise "signing in backs up
 * this device" is true.
 *
 * It pages forward from the account's cursor — `since` moves to the last row of
 * each page — instead of asking for the oldest N rows once, which would upload
 * only the first page of a large library and then move the cursor past the rest.
 * A page shorter than the batch is the end.
 *
 * The gate is checked before anything: the recorders refuse to queue while signed
 * out, and a seed that queued nothing must not advance the cursor, or the rows it
 * skipped would never be seeded at all.
 */
class SyncSeeder(
    private val batchSize: Int = DEFAULT_BATCH,
    private val gateOpen: () -> Boolean,
    private val fetch: suspend (ConversationMode, com.voicechat.assistant.sync.SyncCollection, Long, Int) -> List<SyncRecord>,
    private val enqueue: suspend (ConversationMode, SyncRecord) -> Unit,
) {

    data class Result(
        val queued: Int = 0,
        /** False when the gate was closed, so the caller must not move the cursor. */
        val advanced: Boolean = false,
    )

    suspend fun seed(cursor: Long): Result {
        // A worker can win the race against the auth listener; queueing nothing
        // and moving the cursor would silently lose the library.
        if (!gateOpen()) return Result(queued = 0, advanced = false)

        var queued = 0
        ConversationMode.entries.forEach { mode ->
            SyncPlan.recordCollections.forEach { collection ->
                var since = cursor
                while (true) {
                    val page = fetch(mode, collection, since, batchSize)
                    page.forEach { record ->
                        enqueue(mode, record)
                        queued++
                    }
                    if (page.size < batchSize) break
                    val next = page.last().updatedAt
                    // A page that does not move the cursor would loop forever when
                    // more than [batchSize] rows share one millisecond.
                    if (next <= since) break
                    since = next
                }
            }
        }
        return Result(queued = queued, advanced = true)
    }

    companion object {
        const val DEFAULT_BATCH = 500
    }
}
