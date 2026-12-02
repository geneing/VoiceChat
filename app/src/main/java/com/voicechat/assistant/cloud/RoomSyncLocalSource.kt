package com.voicechat.assistant.cloud

import com.voicechat.assistant.core.AppLog
import com.voicechat.assistant.core.LogCategory
import com.voicechat.assistant.data.db.AppDatabase
import com.voicechat.assistant.sync.SyncCollection
import com.voicechat.assistant.sync.SyncKey
import com.voicechat.assistant.sync.SyncMapper
import com.voicechat.assistant.sync.SyncRecord
import com.voicechat.assistant.sync.SyncLocalSource
import com.voicechat.assistant.tutor.ConversationMode

/**
 * The Room side of one database. Chat and message rows are the same table in both
 * databases, so the same class serves the assistant and the tutor; [mode] decides
 * the remote path and nothing else.
 *
 * Tombstones are written like any other version (the mapper turns them into a
 * `deleted = 1` row) and the row is never hard-deleted here except by the
 * tombstone purge. Two rules the engine cannot know:
 *
 * - a chat tombstone also drops that chat's local messages (they are useless
 *   without their parent and must not be uploaded again);
 * - a memory fact is deduplicated on `(kind, subject)` before it is stored, since
 *   the table's unique index would otherwise reject a fact another device
 *   created under a different id ([MemoryDedupe]).
 */
class RoomSyncLocalSource(
    private val db: AppDatabase,
    val mode: ConversationMode,
    /** Queues a `DELETE` for a record that lost a duplicate, so the server converges. */
    private val onQueueDelete: suspend (SyncKey) -> Unit = {},
) : SyncLocalSource {

    override suspend fun read(key: SyncKey): SyncRecord? = when (key.collection) {
        SyncCollection.CHATS -> db.chatDao().findRow(key.recordId)
            ?.let { SyncMapper.chat(mode, it) }

        SyncCollection.MESSAGES -> db.messageDao().findRow(key.recordId)
            ?.let { SyncMapper.message(mode, it) }

        SyncCollection.MEMORY -> db.memoryDao().findRow(key.recordId)
            ?.let { SyncMapper.memoryFact(mode, it) }

        else -> null
    }

    override suspend fun write(record: SyncRecord) {
        when (record.key.collection) {
            SyncCollection.CHATS -> writeChat(record)
            SyncCollection.MESSAGES -> writeMessage(record)
            SyncCollection.MEMORY -> writeMemory(record)
            else -> Unit
        }
    }

    private suspend fun writeChat(record: SyncRecord) {
        val local = db.chatDao().findRow(record.key.recordId)
        val entity = SyncMapper.chatEntity(record, local)
        // Update a pulled chat in place: an upsert that replaces the row would
        // cascade-delete its messages, which are far behind the message watermark
        // and would never come back.
        if (db.chatDao().update(entity) == 0) {
            db.chatDao().insert(entity)
        }
        if (record.deleted) {
            // A deleted chat's messages are gone for good; keeping them would let a
            // later message pull re-create a history nobody can open.
            db.messageDao().deleteForChat(record.key.recordId)
        }
    }

    private suspend fun writeMessage(record: SyncRecord) {
        val local = db.messageDao().findRow(record.key.recordId)
        val chatId = SyncMapper.messageEntity(record, local).chatId
        val parent = db.chatDao().findRow(chatId)
        if (parent == null) {
            // The parent chat has not been pulled yet (or was purged). Skipping is
            // safe: the chat is pulled before messages in the same cycle.
            AppLog.debug(LogCategory.SYNC, "Skipped a message without its chat", record.key.recordId)
            return
        }
        if (parent.deleted) {
            // A live message under a tombstoned chat would resurrect history the
            // user deleted; drop it (the remote copy is tombstoned separately).
            AppLog.debug(LogCategory.SYNC, "Skipped a message under a deleted chat", record.key.recordId)
            return
        }
        db.messageDao().upsert(SyncMapper.messageEntity(record, local))
    }

    private suspend fun writeMemory(record: SyncRecord) {
        val dao = db.memoryDao()
        val local = dao.findRow(record.key.recordId)
        val incoming = SyncMapper.memoryFactEntity(record, local)
        val twin = dao.findBySubjectRow(incoming.kind, incoming.subject)
        val decision = MemoryDedupe.decide(record, twin)
        if (decision.deleteLocalId != null) {
            dao.deleteRow(decision.deleteLocalId)
        }
        if (decision.writeIncoming) {
            dao.upsert(incoming)
        }
        if (decision.deleteRemoteId != null) {
            onQueueDelete(SyncKey.record(SyncCollection.MEMORY, mode, decision.deleteRemoteId))
        }
    }

    override suspend fun list(
        collection: SyncCollection,
        mode: ConversationMode?,
        since: Long,
        limit: Int,
    ): List<SyncRecord> = when (collection) {
        SyncCollection.CHATS -> db.chatDao().updatedAfter(since, limit)
            .map { SyncMapper.chat(this.mode, it) }

        SyncCollection.MESSAGES -> db.messageDao().updatedAfter(since, limit)
            .map { SyncMapper.message(this.mode, it) }

        SyncCollection.MEMORY -> db.memoryDao().updatedAfter(since, limit)
            .map { SyncMapper.memoryFact(this.mode, it) }

        else -> emptyList()
    }

    /**
     * The seed page, exact: the tail of the cursor's millisecond by id, then the
     * rows after it. Two queries because a plain `updatedAt >` would skip the rest
     * of a millisecond a page boundary fell in.
     */
    override suspend fun page(
        collection: SyncCollection,
        mode: ConversationMode?,
        cursor: com.voicechat.assistant.cloud.SeedCursor,
        limit: Int,
    ): List<SyncRecord> {
        fun <T> List<T>.takeRest() = take(limit)

        return when (collection) {
            SyncCollection.CHATS -> {
                val tail = db.chatDao().sameMillisAfter(cursor.updatedAt, cursor.recordId, limit)
                val rest = db.chatDao().updatedAfter(cursor.updatedAt, limit - tail.size)
                (tail + rest).takeRest().map { SyncMapper.chat(this.mode, it) }
            }

            SyncCollection.MESSAGES -> {
                val tail = db.messageDao().sameMillisAfter(cursor.updatedAt, cursor.recordId, limit)
                val rest = db.messageDao().updatedAfter(cursor.updatedAt, limit - tail.size)
                (tail + rest).takeRest().map { SyncMapper.message(this.mode, it) }
            }

            SyncCollection.MEMORY -> {
                val tail = db.memoryDao().sameMillisAfter(cursor.updatedAt, cursor.recordId, limit)
                val rest = db.memoryDao().updatedAfter(cursor.updatedAt, limit - tail.size)
                (tail + rest).takeRest().map { SyncMapper.memoryFact(this.mode, it) }
            }

            else -> emptyList()
        }
    }

    /** The purge asks for tombstones, so a page of live rows cannot starve it. */
    override suspend fun tombstones(
        collection: SyncCollection,
        mode: ConversationMode?,
        limit: Int,
    ): List<SyncRecord> = when (collection) {
        SyncCollection.CHATS -> db.chatDao().tombstones(limit)
            .map { SyncMapper.chat(this.mode, it) }

        SyncCollection.MESSAGES -> db.messageDao().tombstones(limit)
            .map { SyncMapper.message(this.mode, it) }

        SyncCollection.MEMORY -> db.memoryDao().tombstones(limit)
            .map { SyncMapper.memoryFact(this.mode, it) }

        else -> emptyList()
    }

    override suspend fun tombstonesBefore(
        collection: SyncCollection,
        mode: ConversationMode?,
        cutoff: Long,
        limit: Int,
    ): List<SyncRecord> = when (collection) {
        SyncCollection.CHATS -> db.chatDao().tombstonesBefore(cutoff, limit)
            .map { SyncMapper.chat(this.mode, it) }

        SyncCollection.MESSAGES -> db.messageDao().tombstonesBefore(cutoff, limit)
            .map { SyncMapper.message(this.mode, it) }

        SyncCollection.MEMORY -> db.memoryDao().tombstonesBefore(cutoff, limit)
            .map { SyncMapper.memoryFact(this.mode, it) }

        else -> emptyList()
    }

    override suspend fun purge(key: SyncKey) {
        when (key.collection) {
            SyncCollection.CHATS -> db.chatDao().deleteTombstone(key.recordId)
            SyncCollection.MESSAGES -> db.messageDao().deleteTombstone(key.recordId)
            SyncCollection.MEMORY -> db.memoryDao().deleteTombstone(key.recordId)
            else -> Unit
        }
    }
}

/**
 * Dispatches a record to the source that owns its collection. The two mode
 * databases are separate instances, so a tutor record can never reach the
 * assistant one.
 */
class CompositeSyncLocalSource(
    private val byMode: Map<ConversationMode, SyncLocalSource>,
    private val progress: SyncLocalSource,
) : SyncLocalSource {

    private fun source(key: SyncKey): SyncLocalSource = when (key.collection) {
        // Settings are merged per field by the coordinator, never as a record.
        SyncCollection.SETTINGS -> error("settings are applied by the coordinator")
        SyncCollection.TUTOR_PROGRESS -> progress
        else -> byMode[key.mode ?: ConversationMode.ASSISTANT]
            ?: error("no local source for ${key.mode}")
    }

    override suspend fun read(key: SyncKey): SyncRecord? = source(key).read(key)

    override suspend fun write(record: SyncRecord) = source(record.key).write(record)

    override suspend fun list(
        collection: SyncCollection,
        mode: ConversationMode?,
        since: Long,
        limit: Int,
    ): List<SyncRecord> = when (collection) {
        SyncCollection.SETTINGS -> emptyList()
        SyncCollection.TUTOR_PROGRESS -> progress.list(collection, mode, since, limit)
        else -> byMode[mode ?: ConversationMode.ASSISTANT]
            ?.list(collection, mode, since, limit)
            .orEmpty()
    }

    override suspend fun tombstones(
        collection: SyncCollection,
        mode: ConversationMode?,
        limit: Int,
    ): List<SyncRecord> = when (collection) {
        SyncCollection.SETTINGS -> emptyList()
        SyncCollection.TUTOR_PROGRESS -> progress.tombstones(collection, mode, limit)
        else -> byMode[mode ?: ConversationMode.ASSISTANT]
            ?.tombstones(collection, mode, limit)
            .orEmpty()
    }

    override suspend fun tombstonesBefore(
        collection: SyncCollection,
        mode: ConversationMode?,
        cutoff: Long,
        limit: Int,
    ): List<SyncRecord> = when (collection) {
        SyncCollection.SETTINGS -> emptyList()
        SyncCollection.TUTOR_PROGRESS -> progress.tombstonesBefore(collection, mode, cutoff, limit)
        else -> byMode[mode ?: ConversationMode.ASSISTANT]
            ?.tombstonesBefore(collection, mode, cutoff, limit)
            .orEmpty()
    }

    override suspend fun purge(key: SyncKey) = source(key).purge(key)
}
