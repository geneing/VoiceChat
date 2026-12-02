package com.voicechat.assistant.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/**
 * Reads are filtered to live rows here, not in the UI: a tombstone must be
 * invisible to history, search, rename and counts, and keeping that rule in the
 * SQL is the only way it cannot be forgotten at a call site.
 */
@Dao
interface ChatDao {

    @Query(ChatQueries.LIST_LIVE)
    fun observeAll(): Flow<List<ChatEntity>>

    @Query(ChatQueries.FIND_LIVE)
    suspend fun find(id: String): ChatEntity?

    /** Unfiltered: only the sync adapter may look at a tombstone. */
    @Query(ChatQueries.FIND_ANY)
    suspend fun findRow(id: String): ChatEntity?

    @Query(ChatQueries.UPDATED_AFTER)
    suspend fun updatedAfter(since: Long, limit: Int): List<ChatEntity>

    @Query(ChatQueries.SAME_MILLIS_AFTER)
    suspend fun sameMillisAfter(at: Long, afterId: String, limit: Int): List<ChatEntity>

    @Query(ChatQueries.TOMBSTONES)
    suspend fun tombstones(limit: Int): List<ChatEntity>

    @Query(ChatQueries.TOMBSTONES_OLDER)
    suspend fun tombstonesBefore(cutoff: Long, limit: Int): List<ChatEntity>

    @Query(ChatQueries.COUNT_LIVE)
    suspend fun count(): Int

    /**
     * Never `@Insert(REPLACE)`: REPLACE deletes the row first, and the messages
     * cascade on that delete. Re-writing a pulled chat used to erase its history.
     */
    @Upsert
    suspend fun upsert(chat: ChatEntity)

    /** Updates an existing row without touching its children; 0 when it is new. */
    @Update
    suspend fun update(chat: ChatEntity): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(chat: ChatEntity): Long

    @Query(ChatQueries.RENAME_LIVE)
    suspend fun rename(id: String, title: String, updatedAt: Long, updatedBy: String)

    @Query(ChatQueries.TOUCH_LIVE)
    suspend fun touch(id: String, updatedAt: Long, preview: String, updatedBy: String)

    @Query(ChatQueries.TOMBSTONE)
    suspend fun tombstone(id: String, updatedAt: Long, updatedBy: String)

    @Query(ChatQueries.DELETE_TOMBSTONE)
    suspend fun deleteTombstone(id: String)

    /** Hard delete, used only by the tombstone purge once every device has seen it. */
    @Query("DELETE FROM chats WHERE id = :id")
    suspend fun delete(id: String)
}

@Dao
interface MessageDao {

    @Query(MessageQueries.LIST_LIVE)
    fun observeForChat(chatId: String): Flow<List<MessageEntity>>

    @Query(MessageQueries.FIND_LIVE)
    suspend fun find(id: String): MessageEntity?

    /** Unfiltered: only the sync adapter may look at a tombstone. */
    @Query(MessageQueries.FIND_ANY)
    suspend fun findRow(id: String): MessageEntity?

    @Query(MessageQueries.LAST_LIVE)
    suspend fun lastForChat(chatId: String): MessageEntity?

    @Query(MessageQueries.UPDATED_AFTER)
    suspend fun updatedAfter(since: Long, limit: Int): List<MessageEntity>

    @Query(MessageQueries.SAME_MILLIS_AFTER)
    suspend fun sameMillisAfter(at: Long, afterId: String, limit: Int): List<MessageEntity>

    @Query(MessageQueries.TOMBSTONES)
    suspend fun tombstones(limit: Int): List<MessageEntity>

    @Query(MessageQueries.TOMBSTONES_OLDER)
    suspend fun tombstonesBefore(cutoff: Long, limit: Int): List<MessageEntity>

    @Query(MessageQueries.IDS_FOR_CHAT)
    suspend fun idsForChat(chatId: String): List<String>

    @Upsert
    suspend fun upsert(message: MessageEntity)

    @Query(MessageQueries.TOMBSTONE)
    suspend fun tombstone(id: String, updatedAt: Long, updatedBy: String)

    @Query(MessageQueries.TOMBSTONE_CHAT)
    suspend fun tombstoneChat(chatId: String, updatedAt: Long, updatedBy: String)

    @Query(MessageQueries.DELETE_TOMBSTONE)
    suspend fun deleteTombstone(id: String)

    /** Hard delete, used only by the tombstone purge. */
    @Query("DELETE FROM messages WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM messages WHERE chatId = :chatId")
    suspend fun deleteForChat(chatId: String)
}

@Dao
interface MemoryDao {

    @Query(MemoryQueries.LIST_LIVE)
    fun observeAll(): Flow<List<MemoryFactEntity>>

    @Query(MemoryQueries.LIST_LIVE)
    suspend fun all(): List<MemoryFactEntity>

    @Query(MemoryQueries.FIND_LIVE)
    suspend fun find(id: String): MemoryFactEntity?

    /** Unfiltered: only the sync adapter may look at a tombstone. */
    @Query(MemoryQueries.FIND_ANY)
    suspend fun findRow(id: String): MemoryFactEntity?

    @Query(MemoryQueries.FIND_BY_SUBJECT_LIVE)
    suspend fun findBySubject(kind: String, subject: String): MemoryFactEntity?

    /** Includes a tombstoned twin, which the pull dedupe needs to see. */
    @Query(MemoryQueries.FIND_BY_SUBJECT_ANY)
    suspend fun findBySubjectRow(kind: String, subject: String): MemoryFactEntity?

    @Query(MemoryQueries.UPDATED_AFTER)
    suspend fun updatedAfter(since: Long, limit: Int): List<MemoryFactEntity>

    @Query(MemoryQueries.SAME_MILLIS_AFTER)
    suspend fun sameMillisAfter(at: Long, afterId: String, limit: Int): List<MemoryFactEntity>

    @Query(MemoryQueries.TOMBSTONES)
    suspend fun tombstones(limit: Int): List<MemoryFactEntity>

    @Query(MemoryQueries.TOMBSTONES_OLDER)
    suspend fun tombstonesBefore(cutoff: Long, limit: Int): List<MemoryFactEntity>

    @Query(MemoryQueries.LIVE_IDS)
    suspend fun liveIds(): List<String>

    @Query(MemoryQueries.COUNT_LIVE)
    suspend fun count(): Int

    /**
     * `@Upsert`, not REPLACE: REPLACE would satisfy the unique `(kind, subject)`
     * index by deleting the other row, silently losing a fact the pull dedupe was
     * supposed to resolve.
     */
    @Upsert
    suspend fun upsert(fact: MemoryFactEntity)

    @Query(MemoryQueries.EDIT_LIVE)
    suspend fun edit(id: String, text: String, keywords: String, updatedAt: Long, updatedBy: String)

    @Query(MemoryQueries.MARK_USED)
    suspend fun markUsed(ids: List<String>, now: Long)

    @Query(MemoryQueries.TOMBSTONE)
    suspend fun tombstone(id: String, updatedAt: Long, updatedBy: String)

    @Query(MemoryQueries.TOMBSTONE_ALL)
    suspend fun tombstoneAll(updatedAt: Long, updatedBy: String)

    @Query(MemoryQueries.DELETE_TOMBSTONE)
    suspend fun deleteTombstone(id: String)

    /** Hard delete, used only by the tombstone purge. */
    @Query("DELETE FROM memory_facts WHERE id = :id")
    suspend fun delete(id: String)

    /** Hard delete of a live duplicate the pull dedupe resolved in favour of another row. */
    @Query("DELETE FROM memory_facts WHERE id = :id")
    suspend fun deleteRow(id: String)
}

/**
 * The outbox table. Reads are whole-table on purpose: the queue is small, the
 * coalescing logic is the pure `sync/SyncOutbox`, and every mutation rewrites
 * the table in one transaction through [OutboxStore].
 */
@Dao
interface SyncOutboxDao {

    @Query("SELECT * FROM sync_outbox")
    fun observeAll(): Flow<List<SyncOutboxEntity>>

    @Query("SELECT * FROM sync_outbox")
    suspend fun all(): List<SyncOutboxEntity>

    @Query("SELECT COUNT(*) FROM sync_outbox")
    suspend fun count(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(rows: List<SyncOutboxEntity>)

    @Query("DELETE FROM sync_outbox")
    suspend fun deleteAll()

    @Transaction
    suspend fun replaceAll(rows: List<SyncOutboxEntity>) {
        deleteAll()
        if (rows.isNotEmpty()) insertAll(rows)
    }
}
