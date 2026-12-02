package com.voicechat.assistant.cloud

import com.voicechat.assistant.sync.SyncCollection
import com.voicechat.assistant.sync.SyncPaths
import com.voicechat.assistant.sync.SyncRecord
import com.voicechat.assistant.tutor.ConversationMode
import kotlinx.serialization.Serializable

/**
 * A position in the seed walk of one collection, ordered by `(updatedAt, id)`.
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

    /**
     * True when this cursor is at or past [record], i.e. the row would be skipped.
     * A sign-out rewinds every cursor that covers a row it is about to discard.
     */
    fun covers(recordUpdatedAt: Long, recordId: String): Boolean =
        recordUpdatedAt < updatedAt ||
            (recordUpdatedAt == updatedAt && recordId <= this.recordId)

    companion object {
        val START = SeedCursor()
    }
}

/**
 * One seed position **per collection and mode**: chats, messages and memory of
 * each mode, the tutor record and the settings document.
 *
 * A single position cannot describe a library. Chats and messages are written
 * together, so their clocks interleave; carrying the chat position into the
 * messages walk started that walk past its own rows, and the collections after it
 * were skipped the same way — the first sign-in uploaded chats only and then
 * stored a cursor ahead of everything else.
 */
@Serializable
data class SeedCursors(
    val positions: Map<String, SeedCursor> = emptyMap(),
) {

    fun get(mode: ConversationMode?, collection: SyncCollection): SeedCursor =
        positions[key(mode, collection)] ?: SeedCursor.START

    fun with(mode: ConversationMode?, collection: SyncCollection, cursor: SeedCursor): SeedCursors =
        SeedCursors(positions + (key(mode, collection) to cursor))

    companion object {
        val EMPTY = SeedCursors()

        fun key(mode: ConversationMode?, collection: SyncCollection): String =
            "${collection.wire}/${SyncPaths.modeKey(mode)}"

        /** Every position at [cursor], used when migrating the retired single cursor. */
        fun allAt(cursor: SeedCursor): SeedCursors {
            var result = EMPTY
            ConversationMode.entries.forEach { mode ->
                SyncPlan.recordCollections.forEach { collection ->
                    result = result.with(mode, collection, cursor)
                }
            }
            result = result.with(ConversationMode.SPANISH_TUTOR, SyncCollection.TUTOR_PROGRESS, cursor)
            return result.with(null, SyncCollection.SETTINGS, cursor)
        }
    }
}

/**
 * The seed: everything this device had before sign-in (and everything written
 * while signed out) is queued once, so the Settings promise "signing in backs up
 * this device" is true.
 *
 * Each collection walks from its own cursor with a `(updatedAt, id)` keyset, so a
 * library larger than one batch is walked completely, a burst of rows sharing one
 * millisecond is not cut in half, and one collection's position cannot hide
 * another's rows. The gate is checked before anything: the recorders refuse to
 * queue while signed out, and a seed that queued nothing must not move a cursor.
 *
 * A **full outbox stops the walk**. Only the collection being walked records the
 * last row the queue accepted; the next cycle resumes exactly there, and the
 * collections that were not reached keep their old cursors.
 *
 * A **closed gate stops the walk without advancing anything**: the user signed out
 * mid-seed, so the rows were not queued and the library must not look sealed.
 */
class SyncSeeder(
    private val batchSize: Int = DEFAULT_BATCH,
    private val gateOpen: () -> Boolean,
    private val page: suspend (ConversationMode, SyncCollection, SeedCursor, Int) -> List<SyncRecord>,
    private val enqueue: suspend (ConversationMode, SyncRecord) -> SeedEnqueue,
) {

    /** What the queue did with one seeded row. */
    enum class SeedEnqueue {
        QUEUED,

        /** The account went away (sign-out, auth change): stop, advance nothing. */
        GATE_CLOSED,

        /** The outbox is full: stop, keep the position at the last accepted row. */
        QUEUE_FULL,
    }

    data class Result(
        val queued: Int = 0,
        val cursors: SeedCursors = SeedCursors.EMPTY,
        /** False when the gate was closed, so the caller must not move the cursor. */
        val advanced: Boolean = false,
        /** True when the outbox filled up and the walk stopped before the end. */
        val stoppedByFullQueue: Boolean = false,
        /** True when the account went away mid-walk. */
        val stoppedByGate: Boolean = false,
    )

    suspend fun seed(cursors: SeedCursors): Result {
        // A worker can win the race against the auth listener; queueing nothing
        // and moving the cursor would silently lose the library.
        if (!gateOpen()) return Result(queued = 0, cursors = cursors, advanced = false)

        var positions = cursors
        var queued = 0
        var stopped = false

        walk@ for (mode in ConversationMode.entries) {
            for (collection in SyncPlan.recordCollections) {
                // Reset per sequence: a chat's position says nothing about messages.
                var current = cursors.get(mode, collection)
                while (true) {
                    val page = page(mode, collection, current, batchSize)
                    if (page.isEmpty()) break
                    for (record in page) {
                        if (!current.isBefore(record)) continue
                        when (enqueue(mode, record)) {
                            SeedEnqueue.QUEUED -> Unit
                            SeedEnqueue.GATE_CLOSED -> {
                                // Nothing was queued for the rest of the library: do not
                                // record any progress, the next sign-in starts over.
                                return Result(
                                    queued = queued,
                                    cursors = cursors,
                                    advanced = false,
                                    stoppedByGate = true,
                                )
                            }
                            SeedEnqueue.QUEUE_FULL -> {
                                // Remember how far this collection got (the last row it
                                // accepted) and leave the others where they were.
                                positions = positions.with(mode, collection, current)
                                stopped = true
                                break@walk
                            }
                        }
                        queued++
                        current = SeedCursor(record.updatedAt, record.key.recordId)
                    }
                    if (page.size < batchSize) break
                }
                positions = positions.with(mode, collection, current)
            }
        }

        return Result(queued = queued, cursors = positions, advanced = true, stoppedByFullQueue = stopped)
    }

    companion object {
        const val DEFAULT_BATCH = 500
    }
}
