package com.voicechat.assistant.cloud

import com.voicechat.assistant.sync.OutboxEntry

/**
 * What sign-out does to the seed cursors.
 *
 * The queue is cleared on sign-out (it belongs to the account, and uploading one
 * person's changes into another would be a leak), but the cursors say how much of
 * the local library has been *handed to the queue*, not how much has been
 * uploaded. A first seed of a few thousand rows is flushed 200 per cycle, so a
 * sign-out in that window used to discard the unflushed tail while every cursor
 * still sat past it: those rows were never uploaded and nothing was pending. The
 * UI said "in sync".
 *
 * So the cursors are rewound to just in front of the earliest discarded row of
 * each collection. Rows that were already uploaded keep their progress; only the
 * unflushed tail is walked again. With no discarded rows the cursors are untouched.
 */
object SignOut {

    /** How many snapshot/rewind/drain passes one sign-out makes for late writers. */
    const val MAX_ROUNDS = 5

    /**
     * The sign-out sequence, in the only order that survives a process kill:
     * **rewind the cursors first, remove the queue second**.
     *
     * If the process dies after the queue is drained but before the cursors are
     * rewritten, the tail is gone and nothing is pending. The other order is
     * benign: a kill leaves the queue intact and the cursors in front of it, so the
     * next sign-in re-walks those rows (idempotent).
     *
     * A repository write that was already inside `outbox.enqueue` when the gate
     * closed can land after the first drain; each extra round rewinds for it
     * before removing it. [maxRounds] bounds the loop if a writer is pathological.
     */
    suspend fun discardQueue(
        cursors: SeedCursors,
        snapshot: suspend () -> List<OutboxEntry>,
        drain: suspend () -> Unit,
        persist: suspend (SeedCursors) -> Unit,
        maxRounds: Int = MAX_ROUNDS,
    ): SeedCursors {
        var current = cursors
        // Also writes the account-state reset (watermarks, last sync) for an empty queue.
        persist(current)
        for (round in 0 until maxRounds) {
            val batch = snapshot()
            if (batch.isEmpty()) break
            val rewound = rewoundCursors(current, batch)
            if (rewound != current) {
                current = rewound
                persist(current)
            }
            drain()
        }
        return current
    }

    /**
     * A different account is signing in while the previous account's queue still has
     * entries: a sign-out that was killed between its cursor rewind and its drain
     * leaves exactly that residue, with the previous cursors already past those
     * rows. Clearing the queue to keep it out of the new account must therefore
     * rewind the **previous** account's cursors first, or its rows are lost with
     * nothing pointing at them. No new state is involved: this is the same rewind,
     * applied because the drain that would normally justify it never happened.
     */
    suspend fun discardPreviousResidue(
        previousUid: String?,
        cursors: SeedCursors,
        snapshot: suspend () -> List<OutboxEntry>,
        persist: suspend (SeedCursors) -> Unit,
        clear: suspend () -> Unit,
    ) {
        if (!previousUid.isNullOrBlank()) {
            val residue = snapshot()
            if (residue.isNotEmpty()) {
                persist(rewoundCursors(cursors, residue))
            }
        }
        clear()
    }

    fun rewoundCursors(cursors: SeedCursors, discarded: List<OutboxEntry>): SeedCursors {
        // The earliest discarded row per collection is the one to resume before.
        val earliest = mutableMapOf<Pair<com.voicechat.assistant.tutor.ConversationMode?, com.voicechat.assistant.sync.SyncCollection>, Long>()
        discarded.forEach { entry ->
            val mode = entry.key.mode
            val collection = entry.key.collection
            if (!cursors.get(mode, collection).covers(entry.updatedAt, entry.key.recordId)) {
                return@forEach
            }
            val position = mode to collection
            earliest[position] = minOf(earliest[position] ?: Long.MAX_VALUE, entry.updatedAt)
        }
        var result = cursors
        earliest.forEach { (position, updatedAt) ->
            // An empty id means "before every row of that millisecond", so the
            // discarded row itself is visited again.
            result = result.with(position.first, position.second, SeedCursor(updatedAt, ""))
        }
        return result
    }
}
