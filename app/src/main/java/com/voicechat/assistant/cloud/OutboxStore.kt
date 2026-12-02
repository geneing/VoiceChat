package com.voicechat.assistant.cloud

import com.voicechat.assistant.data.db.SyncOutboxDao
import com.voicechat.assistant.data.db.SyncOutboxEntity
import com.voicechat.assistant.sync.AckResult
import com.voicechat.assistant.sync.EnqueueResult
import com.voicechat.assistant.sync.OutboxEntry
import com.voicechat.assistant.sync.OutboxGateway
import com.voicechat.assistant.sync.OutboxOp
import com.voicechat.assistant.sync.SyncCollection
import com.voicechat.assistant.sync.SyncKey
import com.voicechat.assistant.sync.SyncOutbox
import com.voicechat.assistant.sync.SyncPaths
import com.voicechat.assistant.tutor.ConversationMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * The durable outbox: the pure [SyncOutbox] rules on top of the `sync_outbox`
 * table.
 *
 * Everything is read, mutated and written back under one mutex, because the
 * coalescing rule needs to see the whole queue and two writers (a chat save and a
 * sync flush acknowledging a record) must not overwrite each other. Volume is
 * small — one row per record waiting to be uploaded, not a log — so rewriting the
 * table is cheap and keeps the rules in one tested place.
 *
 * The table is what makes an offline write survive process death: the record is
 * already in Room and the queue entry is too, so the next start uploads it.
 */
class OutboxStore(private val dao: SyncOutboxDao) : OutboxGateway {

    private val mutex = Mutex()

    /** Live pending count for the Settings screen. */
    val pending: Flow<Int> = dao.observeAll().map { it.size }

    suspend fun pendingCount(): Int = dao.count()

    suspend fun enqueue(entry: OutboxEntry): EnqueueResult = withQueue { it.enqueue(entry) }

    override suspend fun pending(limit: Int): List<OutboxEntry> =
        withQueueRead { it.pending().take(limit) }

    override suspend fun acknowledge(sent: OutboxEntry): AckResult = withQueue { queue ->
        queue.acknowledge(sent)
    }

    override suspend fun markFailed(sent: OutboxEntry, error: String?) = withQueue { queue ->
        queue.markFailed(sent, error)
        Unit
    }

    override suspend fun dropSuperseded(key: SyncKey, remoteUpdatedAt: Long): OutboxEntry? =
        withQueue { it.dropSuperseded(key, remoteUpdatedAt) }

    override suspend fun get(key: SyncKey): OutboxEntry? = withQueueRead { it.get(key) }

    suspend fun contains(key: SyncKey): Boolean = get(key) != null

    suspend fun snapshot(): List<OutboxEntry> = withQueueRead { it.snapshot() }

    /** Sign-out: the queue belongs to the account, so it stops being uploaded with it. */
    suspend fun clear() {
        mutex.withLock { dao.replaceAll(emptyList()) }
    }

    /**
     * Removes and returns everything queued, atomically. Sign-out uses it so the
     * rows it is about to discard are exactly the rows it can rewind the seed
     * cursors past.
     */
    suspend fun drain(): List<OutboxEntry> = mutex.withLock {
        val pending = load().snapshot()
        dao.replaceAll(emptyList())
        pending
    }

    private suspend fun <T> withQueueRead(block: (SyncOutbox) -> T): T = mutex.withLock {
        block(load())
    }

    private suspend fun <T> withQueue(block: (SyncOutbox) -> T): T = mutex.withLock {
        val queue = load()
        val result = block(queue)
        save(queue)
        result
    }

    private suspend fun load(): SyncOutbox = SyncOutbox(dao.all().mapNotNull { OutboxMapping.toEntry(it) })

    private suspend fun save(queue: SyncOutbox) {
        dao.replaceAll(queue.snapshot().map { OutboxMapping.toEntity(it) })
    }
}

/**
 * Row <-> queue entry. Kept in one place and pure so the JVM test can check that
 * a delete loses its body and that the key survives a round trip.
 */
object OutboxMapping {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun toEntity(entry: OutboxEntry): SyncOutboxEntity = SyncOutboxEntity(
        collection = entry.key.collection.wire,
        mode = SyncPaths.modeKey(entry.key.mode),
        recordId = entry.key.recordId,
        field = entry.key.field.orEmpty(),
        op = entry.op.name,
        updatedAt = entry.updatedAt,
        updatedBy = entry.updatedBy,
        payloadJson = entry.payload?.toString(),
        enqueuedAt = entry.enqueuedAt,
        attempts = entry.attempts,
        lastError = entry.lastError,
    )

    /**
     * Returns null for a row written by a build this one cannot understand (an
     * unknown collection or op): dropping that row is the only safe move, because
     * uploading a record we cannot build would be worse than re-enqueuing it on
     * the next local edit.
     */
    fun toEntry(row: SyncOutboxEntity): OutboxEntry? {
        val collection = SyncCollection.fromWire(row.collection) ?: return null
        val mode = if (row.mode.isBlank()) null else SyncPaths.modeFromKey(row.mode) ?: return null
        val op = runCatching { OutboxOp.valueOf(row.op) }.getOrNull() ?: return null
        val field = row.field.takeIf { it.isNotBlank() }
        if ((collection == SyncCollection.SETTINGS) != (field != null)) return null
        // Rows written before the tutor document gained its `state` id point at a
        // path that is no longer a document reference; dropping them is safer than
        // uploading a record under the wrong id.
        if (collection == SyncCollection.TUTOR_PROGRESS && row.recordId != SyncKey.PROGRESS_RECORD_ID) {
            return null
        }
        val key = runCatching {
            SyncKey(collection, mode, row.recordId, field)
        }.getOrNull() ?: return null
        return OutboxEntry(
            key = key,
            op = op,
            updatedAt = row.updatedAt,
            updatedBy = row.updatedBy,
            payload = row.payloadJson?.let(::parsePayload),
            enqueuedAt = row.enqueuedAt,
            attempts = row.attempts,
            lastError = row.lastError,
        )
    }

    private fun parsePayload(text: String): JsonObject? = runCatching {
        json.parseToJsonElement(text).jsonObject
    }.getOrNull()
}
