package com.voicechat.assistant.data.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voicechat.assistant.cloud.RoomSyncLocalSource
import com.voicechat.assistant.sync.SyncCollection
import com.voicechat.assistant.sync.SyncKey
import com.voicechat.assistant.sync.SyncMapper
import com.voicechat.assistant.sync.VersionStamp
import com.voicechat.assistant.tutor.ConversationMode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Behaviour of the real schema on a real SQLite database.
 *
 * These are the tests that a string-asserting query test cannot replace: the
 * `INSERT OR REPLACE` cascade, the tombstone filters and the unique
 * `(kind, subject)` index are all SQLite behaviour. Run with
 * `:app:connectedDebugAndroidTest` on the emulator.
 */
@RunWith(AndroidJUnit4::class)
class SyncDaoTest {

    private lateinit var db: AppDatabase
    private val mode = ConversationMode.ASSISTANT

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun chat(
        id: String = "chat-1",
        updatedAt: Long = 1_000,
        deleted: Boolean = false,
    ) = ChatEntity(
        id = id,
        title = "Groceries",
        createdAt = 100,
        updatedAt = updatedAt,
        preview = "milk",
        deleted = deleted,
        updatedBy = "device-a",
    )

    private fun message(id: String, chatId: String = "chat-1", updatedAt: Long = 1_000) =
        MessageEntity(
            id = id,
            chatId = chatId,
            role = "USER",
            kind = "TEXT",
            text = "hello",
            createdAt = updatedAt,
            updatedAt = updatedAt,
            updatedBy = "device-a",
        )

    /**
     * BLOCKER 1: re-writing a pulled chat must not delete its messages. The row
     * is re-written on every pull of that chat, and the message watermark has
     * already passed, so the messages would be gone forever.
     */
    @Test
    fun rewritingAPulledChatKeepsItsMessages() = runBlocking {
        db.chatDao().upsert(chat())
        db.messageDao().upsert(message("m1"))
        db.messageDao().upsert(message("m2"))

        // Exactly what a pull does when the same chat arrives again.
        val source = RoomSyncLocalSource(db, mode)
        source.write(SyncMapper.chat(mode, chat(updatedAt = 2_000)))

        val messages = db.messageDao().observeForChat("chat-1").first()
        assertEquals("re-writing the parent row must not cascade", 2, messages.size)
        assertEquals(2_000L, db.chatDao().findRow("chat-1")?.updatedAt)
    }

    @Test
    fun aChatTombstoneDropsItsLocalMessages() = runBlocking {
        db.chatDao().upsert(chat())
        db.messageDao().upsert(message("m1"))

        val tombstone = SyncMapper.chat(mode, chat(updatedAt = 3_000, deleted = true))
        RoomSyncLocalSource(db, mode).write(tombstone)

        assertEquals(0, db.messageDao().observeForChat("chat-1").first().size)
        assertTrue(db.chatDao().findRow("chat-1")!!.deleted)
    }

    /** BLOCKER 8's neighbour: a message must never be stored under a tombstoned chat. */
    @Test
    fun aLiveMessageForATombstonedChatIsNotStored() = runBlocking {
        db.chatDao().upsert(chat(deleted = true))
        val incoming = SyncMapper.message(mode, message("m1"))
        RoomSyncLocalSource(db, mode).write(incoming)
        assertNull(db.messageDao().findRow("m1"))
    }

    @Test
    fun tombstonedChatsAreHiddenFromEveryRead() = runBlocking {
        db.chatDao().upsert(chat(id = "live", updatedAt = 100))
        db.chatDao().upsert(chat(id = "gone", updatedAt = 200))
        db.chatDao().tombstone("gone", 300, "device-a")

        assertEquals(listOf("live"), db.chatDao().observeAll().first().map { it.id })
        assertNull(db.chatDao().find("gone"))
        assertNotNull("the sync adapter still sees it", db.chatDao().findRow("gone"))
        assertEquals(1, db.chatDao().count())
        db.chatDao().rename("gone", "x", 400, "device-a")
        db.chatDao().touch("gone", 400, "preview", "device-a")
        assertEquals("Groceries", db.chatDao().findRow("gone")?.title)
    }

    @Test
    fun tombstonedMessagesAndFactsAreHidden() = runBlocking {
        db.chatDao().upsert(chat())
        db.messageDao().upsert(message("live", updatedAt = 100))
        db.messageDao().upsert(message("gone", updatedAt = 200))
        db.messageDao().tombstone("gone", 300, "device-a")

        assertEquals(listOf("live"), db.messageDao().observeForChat("chat-1").first().map { it.id })
        assertNull(db.messageDao().find("gone"))
        assertNotNull(db.messageDao().findRow("gone"))

        // A fact that is tombstoned still occupies (kind, subject) unless it is
        // removed, which is why the pull dedupe deletes the loser row.
        val fact = MemoryFactEntity(
            id = "f1",
            kind = "LOCATION",
            subject = "home",
            text = "Berlin",
            createdAt = 10,
            updatedAt = 10,
        )
        db.memoryDao().upsert(fact)
        db.memoryDao().tombstone("f1", 20, "device-a")

        assertEquals(0, db.memoryDao().all().size)
        assertNull(db.memoryDao().find("f1"))
        assertNull(db.memoryDao().findBySubject("LOCATION", "home"))
        assertNotNull(db.memoryDao().findBySubjectRow("LOCATION", "home"))
        assertEquals(0, db.memoryDao().count())
        db.memoryDao().edit("f1", "Paris", "", 30, "device-a")
        assertEquals("Berlin", db.memoryDao().findRow("f1")?.text)
    }

    @Test
    fun theMemoryUniqueIndexStillRejectsATwin() = runBlocking {
        db.memoryDao().upsert(
            MemoryFactEntity(
                id = "f1",
                kind = "LOCATION",
                subject = "home",
                text = "Berlin",
                createdAt = 10,
                updatedAt = 10,
            ),
        )
        // A second row with the same (kind, subject) must never replace the first:
        // REPLACE used to delete it, which is how a pulled duplicate silently lost
        // the local fact. @Upsert falls back to an update by primary key, affects
        // zero rows for the twin and leaves the store consistent — the twin is
        // dropped. The pull dedupe removes the loser explicitly before inserting.
        runCatching {
            db.memoryDao().upsert(
                MemoryFactEntity(
                    id = "f2",
                    kind = "LOCATION",
                    subject = "home",
                    text = "Paris",
                    createdAt = 11,
                    updatedAt = 11,
                ),
            )
        }
        val survivor = db.memoryDao().findBySubject("LOCATION", "home")
        assertNotNull("the existing fact must survive a duplicate insert", survivor)
        assertEquals("Berlin", survivor?.text)
        assertEquals("the twin was dropped, not stored", 1, db.memoryDao().all().size)
        assertNull(db.memoryDao().findRow("f2"))
    }

    @Test
    fun theOutboxTableCoalescesOnItsKey() = runBlocking {
        val row = SyncOutboxEntity(
            collection = "chats",
            mode = "assistant",
            recordId = "chat-1",
            field = "",
            op = "UPSERT",
            updatedAt = 10,
            updatedBy = "device-a",
            payloadJson = "{}",
            enqueuedAt = 10,
        )
        db.syncOutboxDao().insertAll(listOf(row))
        db.syncOutboxDao().insertAll(listOf(row.copy(op = "DELETE", updatedAt = 20, payloadJson = null)))

        val rows = db.syncOutboxDao().all()
        assertEquals(1, rows.size)
        assertEquals("DELETE", rows.single().op)
        assertNull(rows.single().payloadJson)
        assertFalse(rows.single().updatedAt < 20)
    }

    @Test
    fun theTombstoneQueryIgnoresLiveRows() = runBlocking {
        db.chatDao().upsert(chat(id = "live-1", updatedAt = 10))
        db.chatDao().upsert(chat(id = "live-2", updatedAt = 20))
        db.chatDao().upsert(chat(id = "gone", updatedAt = 30))
        db.chatDao().tombstone("gone", 40, "device-a")

        val tombstones = db.chatDao().tombstones(100)
        assertEquals(listOf("gone"), tombstones.map { it.id })
    }

    @Test
    fun theSeedPageWalksARunOfRowsSharingOneMillisecond() = runBlocking {
        // A deleted 600-message chat stamps them all with one time; the seed must
        // page through the run by id instead of re-reading or losing its tail.
        repeat(600) { index ->
            db.chatDao().upsert(chat(id = "chat-%03d".format(index), updatedAt = 5_000))
            db.chatDao().tombstone("chat-%03d".format(index), 5_000, "device-a")
        }
        val source = RoomSyncLocalSource(db, mode)
        val seen = mutableSetOf<String>()
        var cursor = com.voicechat.assistant.cloud.SeedCursor.START
        while (true) {
            val page = source.page(SyncCollection.CHATS, mode, cursor, limit = 100)
            if (page.isEmpty()) break
            page.forEach { record ->
                assertTrue("a row was paged twice: ${record.key.recordId}", seen.add(record.key.recordId))
                cursor = com.voicechat.assistant.cloud.SeedCursor(record.updatedAt, record.key.recordId)
            }
            if (page.size < 100) break
        }
        assertEquals(600, seen.size)
        assertEquals("chat-599", cursor.recordId)
    }

    @Test
    fun thePurgeBackstopQueryFindsOldTombstonesBehindFreshOnes() = runBlocking {
        // The purge has two sources: tombstones every device has seen, and the ones
        // past the retention window. A page of fresh tombstones must not hide an
        // expired one.
        repeat(120) { index ->
            db.chatDao().upsert(chat(id = "fresh-$index", updatedAt = 1_000L + index))
            db.chatDao().tombstone("fresh-$index", 2_000L + index, "device-a")
        }
        db.chatDao().upsert(chat(id = "expired", updatedAt = 100))
        db.chatDao().tombstone("expired", 500, "device-a")

        // The backstop query is age-based, so the number of fresh tombstones
        // cannot hide an expired one from it.
        val older = db.chatDao().tombstonesBefore(cutoff = 1_000, limit = 10)
        assertEquals(listOf("expired"), older.map { it.id })
        // The presence-ordered query is oldest-first, so its first page also
        // contains the expired one; both sources agree.
        assertTrue(db.chatDao().tombstones(10).any { it.id == "expired" })
    }

    @Test
    fun memoryRowsAreReadBackInUpdateOrderForThePull() = runBlocking {
        listOf(30L, 10L, 20L).forEachIndexed { index, at ->
            db.memoryDao().upsert(
                MemoryFactEntity(
                    id = "f$index",
                    kind = "NOTE",
                    subject = "s$index",
                    text = "t",
                    createdAt = at,
                    updatedAt = at,
                ),
            )
        }
        assertEquals(
            listOf(10L, 20L, 30L),
            db.memoryDao().updatedAfter(0, 10).map { it.updatedAt },
        )
        // A watermark skips what was already pulled.
        assertEquals(
            listOf("f2", "f0"),
            db.memoryDao().updatedAfter(10, 10).map { it.id },
        )
    }

    @Test
    fun theSyncKeyMatchesTheStoredCollection() {
        // The outbox row and the record key must agree, or a flush uploads into
        // the wrong collection path.
        val key = SyncKey.record(SyncCollection.CHATS, mode, "chat-1")
        val entry = com.voicechat.assistant.sync.OutboxEntry(
            key = key,
            op = com.voicechat.assistant.sync.OutboxOp.UPSERT,
            updatedAt = 1,
            updatedBy = "d",
        )
        val row = com.voicechat.assistant.cloud.OutboxMapping.toEntity(entry)
        assertEquals(key, com.voicechat.assistant.cloud.OutboxMapping.toEntry(row)?.key)
        assertEquals(VersionStamp(1, "d").updatedAt, row.updatedAt)
    }
}
