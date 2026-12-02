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
 * The seed walk: a library larger than one batch must be uploaded completely, a
 * run of rows sharing one millisecond must not be cut in half, a closed gate must
 * never advance the cursor, and a **full queue** must stop the walk with the
 * cursor on the last accepted row so the next cycle resumes there.
 */
class SyncSeederTest {

    private fun record(id: String, updatedAt: Long): SyncRecord = SyncRecord(
        key = SyncKey.record(SyncCollection.CHATS, ConversationMode.ASSISTANT, id),
        stamp = VersionStamp(updatedAt, "device-a"),
        payload = JsonObject(emptyMap()),
    )

    /** Rows per (mode, collection), behaving like the `(updatedAt, id)` page. */
    private class Store(rows: List<SyncRecord>) {
        private val byKey = rows.groupBy { it.key.mode to it.key.collection }
        val cursors = mutableListOf<SeedCursor>()

        suspend fun page(
            mode: ConversationMode,
            collection: SyncCollection,
            cursor: SeedCursor,
            limit: Int,
        ): List<SyncRecord> {
            cursors += cursor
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
        enqueue: suspend (ConversationMode, SyncRecord) -> Boolean = { _, _ -> true },
    ) = SyncSeeder(
        batchSize = batch,
        gateOpen = { gate },
        page = { mode, collection, cursor, limit -> store.page(mode, collection, cursor, limit) },
        enqueue = enqueue,
    )

    @Test
    fun `a library larger than one batch is seeded completely`() = runTest {
        val rows = (1..7).map { record("chat-$it", it.toLong()) }
        val store = Store(rows)
        val queued = mutableListOf<SyncRecord>()
        val result = seeder(store, batch = 3) { _, record -> queued += record; true }.seed(SeedCursor.START)

        assertEquals("all seven rows must be seeded, not just the first page", 7, queued.size)
        assertEquals(7, result.queued)
        assertTrue(result.advanced)
        assertEquals("chat-7", result.cursor.recordId)
        assertTrue("the keyset moved between pages", store.cursors.any { it.recordId.isNotEmpty() })
    }

    @Test
    fun `a run of rows sharing one millisecond is seeded exactly, not cut at the page`() = runTest {
        // Deleting a 600-message chat stamps every tombstone with one time; a cursor
        // that only knew the time would re-read the same page or lose the tail.
        val rows = (1..600).map { record("msg-%03d".format(it), 5_000) }
        val store = Store(rows)
        val queued = mutableListOf<SyncRecord>()
        val result = seeder(store, batch = 100) { _, record -> queued += record; true }
            .seed(SeedCursor.START)

        assertEquals(600, result.queued)
        assertEquals(600, queued.size)
        assertEquals("every row exactly once", 600, queued.distinctBy { it.key }.size)
        assertEquals("msg-600", result.cursor.recordId)
        assertEquals(5_000L, result.cursor.updatedAt)
    }

    @Test
    fun `a closed gate queues nothing and does not advance the cursor`() = runTest {
        val store = Store(listOf(record("chat-1", 1)))
        val queued = mutableListOf<SyncRecord>()
        val result = seeder(store, gate = false) { _, record -> queued += record; true }
            .seed(SeedCursor.START)

        assertTrue(queued.isEmpty())
        assertEquals(0, result.queued)
        assertFalse("a seed that queued nothing must not mark the library done", result.advanced)
        assertEquals(SeedCursor.START, result.cursor)
        assertTrue(store.cursors.isEmpty())
    }

    @Test
    fun `a second run reads from the cursor, not from zero`() = runTest {
        val rows = (1..4).map { record("chat-$it", it.toLong()) }
        val store = Store(rows)
        val queued = mutableListOf<SyncRecord>()
        val start = SeedCursor(updatedAt = 2, recordId = "chat-2")
        val result = seeder(store, batch = 10) { _, record -> queued += record; true }.seed(start)

        assertTrue(result.advanced)
        assertEquals("only the rows behind the cursor", 2, queued.size)
        assertEquals("the first read starts at the cursor", start, store.cursors.first())
    }

    @Test
    fun `a full queue stops the walk and the next run resumes exactly there`() = runTest {
        // The full outbox must not let the cursor jump past rows that were never
        // queued: that is how a library over the cap never finishes backing up.
        val rows = (1..10).map { record("chat-$it", it.toLong()) }
        val store = Store(rows)
        val queued = mutableListOf<String>()
        var capacity = 4
        val enqueue: suspend (ConversationMode, SyncRecord) -> Boolean = { _, record ->
            if (queued.size >= capacity) {
                false
            } else {
                queued += record.key.recordId
                true
            }
        }

        val first = seeder(store, batch = 3, enqueue = enqueue).seed(SeedCursor.START)
        assertEquals("only what the queue accepted", 4, first.queued)
        assertTrue(first.stoppedByFullQueue)
        assertEquals("chat-4", first.cursor.recordId)
        assertEquals(4L, first.cursor.updatedAt)

        capacity = 100
        val second = seeder(store, batch = 3, enqueue = enqueue).seed(first.cursor)
        assertEquals("the refused tail is resumed", 6, second.queued)
        assertEquals(10, queued.distinct().size)
        assertEquals("chat-10", second.cursor.recordId)
        assertFalse(second.stoppedByFullQueue)
    }
}
