package com.voicechat.assistant.cloud

import com.voicechat.assistant.sync.SyncCollection
import com.voicechat.assistant.sync.SyncKey
import com.voicechat.assistant.sync.SyncRecord
import com.voicechat.assistant.sync.VersionStamp
import com.voicechat.assistant.tutor.ConversationMode
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The seed walk: a library larger than one batch must be uploaded completely, a
 * closed gate must never advance the cursor, and a second run must not re-read
 * what the first one already seeded.
 */
class SyncSeederTest {

    private fun record(id: String, updatedAt: Long): SyncRecord = SyncRecord(
        key = SyncKey.record(SyncCollection.CHATS, ConversationMode.ASSISTANT, id),
        stamp = VersionStamp(updatedAt, "device-a"),
        payload = JsonObject(emptyMap()),
    )

    private data class Read(
        val mode: ConversationMode,
        val collection: SyncCollection,
        val since: Long,
        val limit: Int,
    )

    /** Rows per (mode, collection), behaving like `updatedAfter`. */
    private class Store(rows: List<SyncRecord>) {
        private val byKey = rows.groupBy { it.key.mode to it.key.collection }
        val reads = mutableListOf<Read>()

        suspend fun fetch(
            mode: ConversationMode,
            collection: SyncCollection,
            since: Long,
            limit: Int,
        ): List<SyncRecord> {
            reads += Read(mode, collection, since, limit)
            return byKey[mode to collection].orEmpty()
                .filter { it.updatedAt > since }
                .sortedBy { it.updatedAt }
                .take(limit)
        }
    }

    private fun seeder(
        store: Store,
        gate: Boolean = true,
        batch: Int = 3,
        queued: MutableList<SyncRecord> = mutableListOf(),
    ) = SyncSeeder(
        batchSize = batch,
        gateOpen = { gate },
        fetch = { mode, collection, since, limit -> store.fetch(mode, collection, since, limit) },
        enqueue = { _, record -> queued += record },
    )

    @Test
    fun `a library larger than one batch is seeded completely`() = runTest {
        val rows = (1..7).map { record("chat-$it", it.toLong()) }
        val store = Store(rows)
        val queued = mutableListOf<SyncRecord>()
        val result = seeder(store, batch = 3, queued = queued).seed(cursor = 0)

        assertEquals("all seven rows must be seeded, not just the first page", 7, queued.size)
        assertEquals(7, result.queued)
        assertTrue(result.advanced)
        // Three pages for seven rows at three per page, and the cursor moved
        // forward between them instead of always asking from zero.
        val chatReads = store.reads.filter {
            it.mode == ConversationMode.ASSISTANT && it.collection == SyncCollection.CHATS
        }
        assertEquals("seven rows at three per page is three reads", 3, chatReads.size)
        assertTrue("the cursor moved between pages", store.reads.any { it.since > 0 })
    }

    @Test
    fun `a closed gate queues nothing and does not advance the cursor`() = runTest {
        val store = Store(listOf(record("chat-1", 1)))
        val queued = mutableListOf<SyncRecord>()
        val result = seeder(store, gate = false, queued = queued).seed(cursor = 0)

        assertTrue(queued.isEmpty())
        assertEquals(0, result.queued)
        assertFalse("a seed that queued nothing must not mark the library done", result.advanced)
        assertTrue(store.reads.isEmpty())
    }

    @Test
    fun `a second run reads from the cursor, not from zero`() = runTest {
        val rows = (1..4).map { record("chat-$it", it.toLong()) }
        val store = Store(rows)
        val queued = mutableListOf<SyncRecord>()
        val result = seeder(store, batch = 10, queued = queued).seed(cursor = 2)

        assertTrue(result.advanced)
        assertEquals("only the rows behind the cursor", 2, queued.size)
        assertTrue("every read starts at the cursor", store.reads.all { it.since == 2L })
    }

    @Test
    fun `rows sharing one millisecond are seeded once and the walk terminates`() = runTest {
        val rows = (1..5).map { record("chat-$it", 10) }
        val store = Store(rows)
        val queued = mutableListOf<SyncRecord>()
        val result = seeder(store, batch = 2, queued = queued).seed(cursor = 0)

        assertTrue(result.advanced)
        assertTrue("the walk must terminate", queued.size <= 5)
        assertEquals("a row is queued at most once per run", queued.size, queued.distinctBy { it.key }.size)
    }
}
