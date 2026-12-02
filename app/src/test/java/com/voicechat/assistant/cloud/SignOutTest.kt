package com.voicechat.assistant.cloud

import com.voicechat.assistant.sync.OutboxEntry
import com.voicechat.assistant.sync.OutboxOp
import com.voicechat.assistant.sync.SyncCollection
import com.voicechat.assistant.sync.SyncKey
import com.voicechat.assistant.sync.SyncRecord
import com.voicechat.assistant.sync.VersionStamp
import com.voicechat.assistant.tutor.ConversationMode
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sign-out is a system, not one field at a time.
 *
 * The seed hands rows to the queue (bounded at 5 000) and the flush uploads 200 per
 * cycle, so a first seed of a real library sits in the outbox for many cycles. A
 * sign-out discards the queue; the cursors must be rewound past exactly those rows
 * or they are never uploaded and nothing is pending.
 */
class SignOutTest {

    private fun record(collection: SyncCollection, id: String, updatedAt: Long): SyncRecord = SyncRecord(
        key = SyncKey.record(collection, ConversationMode.ASSISTANT, id),
        stamp = VersionStamp(updatedAt, "device-a"),
        payload = JsonObject(emptyMap()),
    )

    private fun entry(collection: SyncCollection, id: String, updatedAt: Long): OutboxEntry = OutboxEntry(
        key = SyncKey.record(collection, ConversationMode.ASSISTANT, id),
        op = OutboxOp.UPSERT,
        updatedAt = updatedAt,
        updatedBy = "device-a",
    )

    private class Store(rows: List<SyncRecord>) {
        private val byKey = rows.groupBy { it.key.mode to it.key.collection }

        suspend fun page(
            mode: ConversationMode,
            collection: SyncCollection,
            cursor: SeedCursor,
            limit: Int,
        ): List<SyncRecord> = byKey[mode to collection].orEmpty()
            .filter { cursor.isBefore(it) }
            .sortedWith(compareBy({ it.updatedAt }, { it.key.recordId }))
            .take(limit)
    }

    private fun seeder(store: Store, queued: MutableList<SyncRecord>) = SyncSeeder(
        batchSize = 100,
        gateOpen = { true },
        page = { mode, collection, cursor, limit -> store.page(mode, collection, cursor, limit) },
        enqueue = { _, record ->
            queued += record
            SyncSeeder.SeedEnqueue.QUEUED
        },
    )

    /**
     * The whole path: seed a library, let only part of it flush, sign out (the
     * queue is drained), sign in again and seed from the stored cursors. Every row
     * must have been handed to the queue at least once.
     */
    @Test
    fun `a sign-out during a seeded flush re-seeds the discarded tail`() = runTest {
        val rows = (1..10).map { record(SyncCollection.CHATS, "chat-%02d".format(it), it.toLong()) }
        val store = Store(rows)
        val queued = mutableListOf<SyncRecord>()

        // First sign-in: the seed walks the whole library and hands all ten to the
        // queue; only the first six are flushed before the user signs out.
        val first = seeder(store, queued).seed(SeedCursors.EMPTY)
        assertEquals(10, first.queued)
        val flushed = rows.take(6).map { it.key.recordId }.toSet()
        val discarded = queued
            .filter { it.key.recordId !in flushed }
            .map { entry(it.key.collection, it.key.recordId, it.updatedAt) }
        assertEquals(4, discarded.size)

        // Sign-out: the queue is drained, the cursors are rewound past the tail.
        val afterSignOut = SignOut.rewoundCursors(first.cursors, discarded)
        discarded.forEach { entry ->
            assertTrue(
                "cursor must be in front of the discarded ${entry.key.recordId}",
                afterSignOut.get(entry.key.mode, entry.key.collection)
                    .isBefore(record(entry.key.collection, entry.key.recordId, entry.updatedAt)),
            )
        }

        // Sign back in: the seed re-walks the tail and nothing else.
        val requeued = mutableListOf<SyncRecord>()
        val second = seeder(store, requeued).seed(afterSignOut)
        assertEquals("only the four discarded rows", 4, second.queued)
        assertEquals(
            setOf("chat-07", "chat-08", "chat-09", "chat-10"),
            requeued.map { it.key.recordId }.toSet(),
        )
    }

    /**
     * The order that survives a kill: the cursors are persisted **before** the
     * queue is removed. A process that dies after the drain but before the persist
     * loses the tail; the other order only causes an idempotent re-walk.
     */
    @Test
    fun `cursors are rewritten before the queue is drained`() = runTest {
        val queued = listOf(entry(SyncCollection.CHATS, "chat-3", 30))
        val cursors = SeedCursors.EMPTY
            .with(ConversationMode.ASSISTANT, SyncCollection.CHATS, SeedCursor(50, "chat-5"))
        val events = mutableListOf<String>()

        SignOut.discardQueue(
            cursors = cursors,
            snapshot = { events += "snapshot"; queued },
            drain = { events += "drain" },
            persist = { cursorsNow ->
                events += "persist:" + cursorsNow.get(ConversationMode.ASSISTANT, SyncCollection.CHATS).recordId
            },
        )

        val rewoundPersist = events.indexOfFirst { it == "persist:" }
        val firstDrain = events.indexOf("drain")
        assertTrue("the drain must happen", firstDrain >= 0)
        assertTrue(
            "the rewound cursors must be written before the queue disappears: $events",
            rewoundPersist in 0 until firstDrain,
        )
    }

    @Test
    fun `a kill before the drain leaves the queue and rewound cursors`() = runTest {
        // Simulates the process dying inside the drain: the queue is still there, so
        // the persisted cursors must sit in front of every queued row.
        val rows = (7..10).map {
            entry(SyncCollection.CHATS, "chat-%02d".format(it), it.toLong())
        }
        val start = SeedCursors.EMPTY
            .with(ConversationMode.ASSISTANT, SyncCollection.CHATS, SeedCursor(10, "chat-10"))
        var persisted = start
        val queue = rows.toMutableList()

        val failure = runCatching {
            SignOut.discardQueue(
                cursors = start,
                snapshot = { queue.toList() },
                drain = { error("killed before the drain") },
                persist = { persisted = it },
            )
        }
        assertTrue("the drain failure must propagate", failure.isFailure)

        queue.forEach { row ->
            assertFalse(
                "the cursor must not skip the still-queued ${row.key.recordId}",
                persisted.get(ConversationMode.ASSISTANT, SyncCollection.CHATS)
                    .covers(row.updatedAt, row.key.recordId),
            )
        }
        assertEquals("the queue is untouched", rows.size, queue.size)
    }

    /**
     * The killed sign-out leaves the previous account's queue with its cursors
     * already past those rows. When a different account then signs in and the
     * residue is cleared, the previous cursors must be rewound first, or the rows
     * are lost with nothing pointing at them. With the old code (clear only) the
     * cursors stay ahead.
     */
    @Test
    fun `a different account rewinds the previous cursors before clearing the residue`() = runTest {
        val residue = (7..10).map { entry(SyncCollection.CHATS, "chat-%02d".format(it), it.toLong()) }
        val previousCursors = SeedCursors.EMPTY
            .with(ConversationMode.ASSISTANT, SyncCollection.CHATS, SeedCursor(10, "chat-10"))
        var persisted = previousCursors
        var cleared = false

        SignOut.discardPreviousResidue(
            previousUid = "uid-a",
            cursors = previousCursors,
            snapshot = { residue },
            persist = { persisted = it },
            clear = { cleared = true },
        )

        assertTrue("the residue must be cleared out of the new account", cleared)
        residue.forEach { row ->
            assertFalse(
                "the previous account's cursor must not skip ${row.key.recordId}",
                persisted.get(ConversationMode.ASSISTANT, SyncCollection.CHATS)
                    .covers(row.updatedAt, row.key.recordId),
            )
        }
    }

    @Test
    fun `the first account on a device clears an empty residue without a rewind`() = runTest {
        var persisted: SeedCursors? = null
        var cleared = false

        SignOut.discardPreviousResidue(
            previousUid = "",
            cursors = SeedCursors.EMPTY,
            snapshot = { emptyList() },
            persist = { persisted = it },
            clear = { cleared = true },
        )

        assertTrue(cleared)
        assertEquals("no previous account, nothing to rewind", null, persisted)
    }

    @Test
    fun `an empty queue leaves every cursor where it was`() {
        val cursors = SeedCursors.EMPTY
            .with(ConversationMode.ASSISTANT, SyncCollection.CHATS, SeedCursor(50, "chat-5"))
            .with(ConversationMode.ASSISTANT, SyncCollection.MESSAGES, SeedCursor(90, "msg-9"))

        assertEquals(cursors, SignOut.rewoundCursors(cursors, emptyList()))
    }

    @Test
    fun `only the collection with a discarded row is rewound`() {
        val cursors = SeedCursors.EMPTY
            .with(ConversationMode.ASSISTANT, SyncCollection.CHATS, SeedCursor(50, "chat-5"))
            .with(ConversationMode.ASSISTANT, SyncCollection.MESSAGES, SeedCursor(90, "msg-9"))

        val after = SignOut.rewoundCursors(cursors, listOf(entry(SyncCollection.CHATS, "chat-3", 30)))

        assertTrue(
            after.get(ConversationMode.ASSISTANT, SyncCollection.CHATS)
                .isBefore(record(SyncCollection.CHATS, "chat-3", 30)),
        )
        assertEquals(
            "messages were fully flushed and keep their position",
            SeedCursor(90, "msg-9"),
            after.get(ConversationMode.ASSISTANT, SyncCollection.MESSAGES),
        )
    }

    @Test
    fun `a discarded row the cursor does not cover changes nothing`() {
        // A row older than the cursor that is still queued (a user edit) is not a
        // seed regression: the tail it belongs to was already walked.
        val cursors = SeedCursors.EMPTY
            .with(ConversationMode.ASSISTANT, SyncCollection.CHATS, SeedCursor(10, "chat-1"))
        val after = SignOut.rewoundCursors(cursors, listOf(entry(SyncCollection.CHATS, "chat-9", 90)))

        assertEquals(cursors, after)
    }
}
