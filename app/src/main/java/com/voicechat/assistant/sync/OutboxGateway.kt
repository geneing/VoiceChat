package com.voicechat.assistant.sync

/**
 * What the engine needs from the queue.
 *
 * The phase-1 engine took the in-memory [SyncOutbox] directly, which was fine
 * while every test drove the queue itself. The real app keeps the queue in Room,
 * so the engine talks to this seam instead: [OutboxStore] implements it with a
 * suspend transaction per call, and [SyncOutboxGateway] wraps the in-memory
 * rules for tests.
 */
interface OutboxGateway {

    suspend fun pending(limit: Int = Int.MAX_VALUE): List<OutboxEntry>

    suspend fun acknowledge(sent: OutboxEntry): AckResult

    suspend fun markFailed(sent: OutboxEntry, error: String?)

    suspend fun get(key: SyncKey): OutboxEntry?

    /** Removes a pending change that lost to a newer remote version, and returns it. */
    suspend fun dropSuperseded(key: SyncKey, remoteUpdatedAt: Long): OutboxEntry?
}

/** Adapter for the in-memory queue, used by the JVM tests. */
class SyncOutboxGateway(private val queue: SyncOutbox) : OutboxGateway {

    constructor() : this(SyncOutbox())

    val size: Int get() = queue.size

    fun enqueue(entry: OutboxEntry): EnqueueResult = queue.enqueue(entry)

    fun snapshot(): List<OutboxEntry> = queue.snapshot()

    override suspend fun pending(limit: Int): List<OutboxEntry> = queue.pending().take(limit)

    override suspend fun acknowledge(sent: OutboxEntry): AckResult = queue.acknowledge(sent)

    override suspend fun markFailed(sent: OutboxEntry, error: String?) = queue.markFailed(sent, error)

    override suspend fun get(key: SyncKey): OutboxEntry? = queue.get(key)

    override suspend fun dropSuperseded(key: SyncKey, remoteUpdatedAt: Long): OutboxEntry? =
        queue.dropSuperseded(key, remoteUpdatedAt)
}
