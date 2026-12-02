package com.voicechat.assistant.cloud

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
 * The seed walk: every collection starts from its own cursor, a library larger
 * than one batch is uploaded completely, a run of rows sharing one millisecond is
 * not cut in half, a closed gate never advances a cursor, and a **full queue**
 * stops the walk with the cursor on the last accepted row.
 *
 * The multi-collection cases are the ones that catch a shared position: chats and
 * messages are written together, so one collection's cursor sitting ahead of
 * another's rows silently skipped everything after chats.
 */
class SyncSeederTest {

    private fun record(
        collection: SyncCollection,
        id: String,
        updatedAt: Long,
        mode: ConversationMode = ConversationMode.ASSISTANT,
    ): SyncRecord = SyncRecord(
        key = SyncKey.record(collection, mode, id),
        stamp = VersionStamp(updatedAt, "device-a"),
        payload = JsonObject(emptyMap()),
    )

    /** Rows per (mode, collection), behaving like the `(updatedAt, id)` page. */
    private class Store(rows: List<SyncRecord>) {
        private val byKey = rows.groupBy { it.key.mode to it.key.collection }
        val cursors = mutableListOf<Pair<SyncCollection, SeedCursor>>()

        suspend fun page(
            mode: ConversationMode,
            collection: SyncCollection,
            cursor: SeedCursor,
            limit: Int,
        ): List<SyncRecord> {
            cursors += collection to cursor
            return byKey[mode to collection].orEmpty()
                .filter { cursor.isBefore(it) }
                .sortedWith(compareBy({ it.updatedAt }, { it.key.recordId }))
                .take(limit)
        }
    }

    private fun seeder(
        store: Store,
        gate: Boolean = true,
        batch: Int = 3,
        enqueue: suspend (ConversationMode, SyncRecord) -> SyncSeeder.SeedEnqueue =
            { _, _ -> SyncSeeder.SeedEnqueue.QUEUED },
    ) = SyncSeeder(
        batchSize = batch,
        gateOpen = { gate },
        page = { mode, collection, cursor, limit -> store.page(mode, collection, cursor, limit) },
        enqueue = enqueue,
    )

    @Test
    fun `every collection is seeded from its own cursor`() = runTest {
        // A chat touched after its messages: the chat clock is ahead of theirs, so a
        // shared position would start the messages walk past their own rows.
        val rows = listOf(
            record(SyncCollection.CHATS, "chat-1", 20),
            record(SyncCollection.MESSAGES, "msg-1", 10),
            record(SyncCollection.MESSAGES, "msg-2", 15),
            record(SyncCollection.MEMORY, "fact-1", 30),
        )
        val store = Store(rows)
        val queued = mutableListOf<SyncRecord>()
        val result = seeder(store, batch = 10) { _, record -> queued += record; SyncSeeder.SeedEnqueue.QUEUED }
            .seed(SeedCursors.EMPTY)

        assertEquals(
            "chats, both messages and the fact must all be seeded",
            setOf("chat-1", "msg-1", "msg-2", "fact-1"),
            queued.map { it.key.recordId }.toSet(),
        )
        assertEquals(4, result.queued)
        assertEquals(20L, result.cursors.get(ConversationMode.ASSISTANT, SyncCollection.CHATS).updatedAt)
        assertEquals(15L, result.cursors.get(ConversationMode.ASSISTANT, SyncCollection.MESSAGES).updatedAt)
        assertEquals(30L, result.cursors.get(ConversationMode.ASSISTANT, SyncCollection.MEMORY).updatedAt)
    }

    @Test
    fun `a chat and its message sharing one stamp both seed`() = runTest {
        // `addMessage` stamps the message and touches the chat in the same
        // millisecond; whether the message survives a shared cursor then depends on
        // UUID order, which is exactly what must not matter.
        val rows = listOf(
            record(SyncCollection.CHATS, "z-chat", 10),
            record(SyncCollection.MESSAGES, "a-message", 10),
        )
        val store = Store(rows)
        val queued = mutableListOf<SyncRecord>()
        val result = seeder(store, batch = 10) { _, record -> queued += record; SyncSeeder.SeedEnqueue.QUEUED }
            .seed(SeedCursors.EMPTY)

        assertEquals(
            "the message sorts before the chat id but must still be seeded",
            setOf("z-chat", "a-message"),
            queued.map { it.key.recordId }.toSet(),
        )
        assertEquals(2, result.queued)
    }

    @Test
    fun `a library larger than one batch is seeded completely`() = runTest {
        val rows = (1..7).map { record(SyncCollection.CHATS, "chat-$it", it.toLong()) }
        val store = Store(rows)
        val queued = mutableListOf<SyncRecord>()
        val result = seeder(store, batch = 3) { _, record -> queued += record; SyncSeeder.SeedEnqueue.QUEUED }
            .seed(SeedCursors.EMPTY)

        assertEquals("all seven rows must be seeded, not just the first page", 7, queued.size)
        assertEquals(7, result.queued)
        assertTrue(result.advanced)
        assertEquals("chat-7", result.cursors.get(ConversationMode.ASSISTANT, SyncCollection.CHATS).recordId)
    }

    @Test
    fun `a run of rows sharing one millisecond is seeded exactly, not cut at the page`() = runTest {
        // Deleting a 600-message chat stamps every tombstone with one time; a cursor
        // that only knew the time would re-read the same page or lose the tail.
        val rows = (1..600).map { record(SyncCollection.MESSAGES, "msg-%03d".format(it), 5_000) }
        val store = Store(rows)
        val queued = mutableListOf<SyncRecord>()
        val result = seeder(store, batch = 100) { _, record -> queued += record; SyncSeeder.SeedEnqueue.QUEUED }
            .seed(SeedCursors.EMPTY)

        assertEquals(600, result.queued)
        assertEquals(600, queued.size)
        assertEquals("every row exactly once", 600, queued.distinctBy { it.key }.size)
        assertEquals(
            "msg-600",
            result.cursors.get(ConversationMode.ASSISTANT, SyncCollection.MESSAGES).recordId,
        )
    }

    @Test
    fun `a closed gate queues nothing and does not advance the cursor`() = runTest {
        val store = Store(listOf(record(SyncCollection.CHATS, "chat-1", 1)))
        val queued = mutableListOf<SyncRecord>()
        val result = seeder(store, gate = false) { _, record -> queued += record; SyncSeeder.SeedEnqueue.QUEUED }
            .seed(SeedCursors.EMPTY)

        assertTrue(queued.isEmpty())
        assertEquals(0, result.queued)
        assertFalse("a seed that queued nothing must not mark the library done", result.advanced)
        assertEquals(SeedCursors.EMPTY, result.cursors)
        assertTrue(store.cursors.isEmpty())
    }

    @Test
    fun `a second run reads from the cursor, not from zero`() = runTest {
        val rows = (1..4).map { record(SyncCollection.CHATS, "chat-$it", it.toLong()) }
        val store = Store(rows)
        val queued = mutableListOf<SyncRecord>()
        val start = SeedCursors.EMPTY.with(
            ConversationMode.ASSISTANT,
            SyncCollection.CHATS,
            SeedCursor(updatedAt = 2, recordId = "chat-2"),
        )
        val result = seeder(store, batch = 10) { _, record -> queued += record; SyncSeeder.SeedEnqueue.QUEUED }.seed(start)

        assertTrue(result.advanced)
        assertEquals("only the rows behind the cursor", 2, queued.size)
        assertEquals(
            "the first chat read starts at the stored cursor",
            SeedCursor(2, "chat-2"),
            store.cursors.first { it.first == SyncCollection.CHATS }.second,
        )
    }

    @Test
    fun `a sign-out during the walk stops it and advances nothing`() = runTest {
        // The gate closes mid-seed (Sign out, or an auth change): the rows were not
        // queued, so the library must not look sealed. The old code treated it as
        // "accepted", walked on and marked every collection at its end.
        val rows = (1..6).map { record(SyncCollection.CHATS, "chat-$it", it.toLong()) }
        val store = Store(rows)
        var accepted = 0
        val result = seeder(store, batch = 3) { _, _ ->
            accepted++
            if (accepted > 2) SyncSeeder.SeedEnqueue.GATE_CLOSED else SyncSeeder.SeedEnqueue.QUEUED
        }.seed(SeedCursors.EMPTY)

        assertEquals("two rows were queued before the gate closed", 2, result.queued)
        assertTrue(result.stoppedByGate)
        assertFalse("nothing may be marked as seeded", result.advanced)
        assertEquals("the cursors are unchanged", SeedCursors.EMPTY, result.cursors)
    }

    @Test
    fun `a full queue stops the walk and the next run resumes exactly there`() = runTest {
        // The full outbox must not let a cursor jump past rows that were never
        // queued: that is how a library over the cap never finishes backing up.
        val rows = (1..10).map { record(SyncCollection.CHATS, "chat-$it", it.toLong()) } +
            listOf(record(SyncCollection.MESSAGES, "msg-1", 50))
        val store = Store(rows)
        val queued = mutableListOf<String>()
        var capacity = 4
        val enqueue: suspend (ConversationMode, SyncRecord) -> SyncSeeder.SeedEnqueue = { _, record ->
            if (queued.size >= capacity) {
                SyncSeeder.SeedEnqueue.QUEUE_FULL
            } else {
                queued += record.key.recordId
                SyncSeeder.SeedEnqueue.QUEUED
            }
        }

        val first = seeder(store, batch = 3, enqueue = enqueue).seed(SeedCursors.EMPTY)
        assertEquals("only what the queue accepted", 4, first.queued)
        assertTrue(first.stoppedByFullQueue)
        assertEquals(
            "chat-4",
            first.cursors.get(ConversationMode.ASSISTANT, SyncCollection.CHATS).recordId,
        )
        assertEquals(
            "the collection that was not reached keeps its old cursor",
            SeedCursor.START,
            first.cursors.get(ConversationMode.ASSISTANT, SyncCollection.MESSAGES),
        )

        capacity = 100
        val second = seeder(store, batch = 3, enqueue = enqueue).seed(first.cursors)
        assertEquals("the refused tail is resumed", 7, second.queued)
        assertEquals(11, queued.distinct().size)
        assertTrue(queued.contains("msg-1"))
        assertFalse(second.stoppedByFullQueue)
    }
}
