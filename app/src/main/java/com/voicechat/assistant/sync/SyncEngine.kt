package com.voicechat.assistant.sync

import com.voicechat.assistant.tutor.ConversationMode

/**
 * A failure talking to the cloud. Phase 2 wraps Firebase exceptions into this
 * type so the engine never sees a Firestore class and the JVM tests can throw it
 * deliberately.
 *
 * [retryable] is false for a signed-out account or a rejected rule: retrying
 * those only burns battery.
 */
class SyncRemoteException(
    message: String,
    val retryable: Boolean = true,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * The server side of sync, deliberately free of Firebase types: documents are
 * [SyncRecord]s with a JSON body, which is exactly what a Firestore document is
 * once the adapter has converted it.
 */
interface SyncRemote {

    /** Writes [entry] and returns the server's write time in milliseconds. */
    suspend fun write(entry: OutboxEntry): Long

    suspend fun read(key: SyncKey): SyncRecord?

    /** Documents whose server write time is after [since], oldest first. */
    suspend fun list(
        collection: SyncCollection,
        mode: ConversationMode?,
        since: Long,
        limit: Int,
    ): List<SyncRecord>

    /** Removes a tombstone that every device has had a chance to see. */
    suspend fun purge(key: SyncKey, updatedAt: Long)
}

/**
 * The device side of sync: the Room tables behind the same shape. Chat, message,
 * memory and progress rows are converted by `SyncMapper`, so the engine never
 * touches an entity and the mapping is unit tested on its own.
 */
interface SyncLocalSource {

    suspend fun read(key: SyncKey): SyncRecord?

    suspend fun write(record: SyncRecord)

    /** Local rows whose client `updatedAt` is after [since], oldest first. */
    suspend fun list(
        collection: SyncCollection,
        mode: ConversationMode?,
        since: Long,
        limit: Int,
    ): List<SyncRecord>

    /**
     * Local rows whose client `updatedAt` is after [since], oldest first.
     *
     * The default implementation filters a page of [list], which is only right
     * for small fakes: the Room source overrides it with the tombstone query, so
     * a purge cannot be starved by a page of live rows.
     */
    suspend fun tombstones(
        collection: SyncCollection,
        mode: ConversationMode?,
        limit: Int,
    ): List<SyncRecord> = list(collection, mode, since = 0L, limit = limit).filter { it.deleted }

    suspend fun purge(key: SyncKey)
}

data class FlushReport(
    val attempted: Int = 0,
    val written: Int = 0,
    val keptNewer: Int = 0,
    /** Entries the server will never accept; they stay queued with an attempt counted. */
    val skipped: Int = 0,
    val failed: Int = 0,
    val stoppedEarly: Boolean = false,
    val lastError: String? = null,
)

data class PullReport(
    val collection: SyncCollection,
    val mode: ConversationMode? = null,
    val applied: Int = 0,
    val tombstones: Int = 0,
    val supersededLocal: Int = 0,
    val keptLocal: Int = 0,
    val nextWatermark: Long? = null,
)

data class PurgeReport(
    val purged: Int = 0,
    val failed: Int = 0,
    /** True when the device list could not be read and the purge was abandoned. */
    val skipped: Boolean = false,
)

/**
 * Push and pull, without knowing what Firebase is.
 *
 * The engine has one job per direction:
 *
 * - [flush] sends the outbox in collection order (chats before messages) and
 *   stops at the first failure instead of hammering a dead network. An entry that
 *   changed while it was being uploaded stays queued.
 * - [pull] compares every server document with its local row through
 *   [MergeResolver], applies the winner, and removes a pending local change that
 *   lost to a newer remote version, counting it in
 *   [PullReport.supersededLocal] so it is a visible decision rather than a silent
 *   loss. Tombstones are applied like any other version, which is what stops a
 *   deleted chat from coming back.
 * - [purgeTombstones] drops tombstones once [TombstonePolicy] says every other
 *   device has seen them.
 *
 * Phase 2 owns scheduling (start, foreground, network available, WorkManager) and
 * the per-collection watermarks; the engine only does the work one call at a
 * time.
 */
class SyncEngine(
    private val remote: SyncRemote,
    private val local: SyncLocalSource,
    private val outbox: OutboxGateway,
    private val clock: SkewClock,
    private val tombstonePolicy: TombstonePolicy = TombstonePolicy(),
    private val now: () -> Long = System::currentTimeMillis,
) {

    suspend fun flush(limit: Int = DEFAULT_BATCH): FlushReport {
        val pending = outbox.pending(limit)
        var report = FlushReport(attempted = pending.size)
        for (entry in pending) {
            val serverTime = try {
                remote.write(entry)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: SyncRemoteException) {
                outbox.markFailed(entry, error.message)
                if (error.retryable) {
                    // The network is gone: stop hammering it, the entry stays queued.
                    report = report.copy(
                        failed = report.failed + 1,
                        stoppedEarly = true,
                        lastError = error.message,
                    )
                    break
                } else {
                    // The server will never take this document (too long, invalid
                    // path, unreadable payload). Skip it and count it so it cannot
                    // block every later change behind it.
                    report = report.copy(
                        skipped = report.skipped + 1,
                        lastError = error.message,
                    )
                    continue
                }
            }
            clock.observe(serverTime)
            when (outbox.acknowledge(entry)) {
                AckResult.FLUSHED -> report = report.copy(written = report.written + 1)
                AckResult.KEPT_NEWER -> report = report.copy(keptNewer = report.keptNewer + 1)
                AckResult.MISSING -> Unit
            }
        }
        return report
    }

    suspend fun pull(
        collection: SyncCollection,
        mode: ConversationMode? = null,
        since: Long = 0L,
        limit: Int = DEFAULT_BATCH,
    ): PullReport {
        val records = remote.list(collection, mode, since, limit)
        return apply(records, collection, mode)
    }

    /**
     * Applies documents that arrived from somewhere other than [pull] — the
     * Firestore snapshot listeners — through exactly the same merge. Keeping one
     * path is what stops a live update from behaving differently than a
     * catch-up pull.
     */
    suspend fun apply(
        records: List<SyncRecord>,
        collection: SyncCollection? = null,
        mode: ConversationMode? = null,
    ): PullReport {
        var report = PullReport(
            collection = collection ?: records.firstOrNull()?.key?.collection
                ?: SyncCollection.SETTINGS,
            mode = mode,
            nextWatermark = null,
        )
        for (record in records) {
            clock.observe(record.updatedAt)
            report = report.copy(
                nextWatermark = maxOf(
                    report.nextWatermark ?: Long.MIN_VALUE,
                    record.serverTime ?: record.updatedAt,
                ),
            )
            val localRecord = local.read(record.key)
            val pending = outbox.get(record.key) != null
            val decision = MergeResolver.decide(localRecord, record, pending)
            when {
                decision.applyRemote && record.deleted -> {
                    if (localRecord != null) local.write(record)
                    report = report.copy(tombstones = report.tombstones + 1)
                    if (decision.dropPendingLocal && supersede(record)) {
                        report = report.copy(supersededLocal = report.supersededLocal + 1)
                    }
                }
                decision.applyRemote -> {
                    local.write(record)
                    report = report.copy(applied = report.applied + 1)
                    if (decision.dropPendingLocal && supersede(record)) {
                        report = report.copy(supersededLocal = report.supersededLocal + 1)
                    }
                }
                decision.winner == MergeWinner.LOCAL -> {
                    report = report.copy(keptLocal = report.keptLocal + 1)
                }
                else -> Unit
            }
        }
        return report
    }

    /**
     * Removes tombstones the account has finished with.
     *
     * [devices] is the account's device list as read at the start of the cycle.
     * `null` means the list could not be read, and the purge is then abandoned:
     * an empty list is a single-device account and may purge, an unknown list may
     * be hiding an offline device that would re-upload the deleted rows.
     *
     * It asks for tombstones only ([SyncLocalSource.tombstones]), never for "the
     * oldest N rows", which are usually live and would make this a no-op.
     */
    suspend fun purgeTombstones(
        collection: SyncCollection,
        mode: ConversationMode? = null,
        devices: List<DevicePresence>?,
        limit: Int = DEFAULT_BATCH,
    ): PurgeReport {
        if (devices == null) return PurgeReport(skipped = true)
        val tombstones = local.tombstones(collection, mode, limit)
            .filter { it.deleted && tombstonePolicy.shouldPurge(it.stamp, devices, now()) }
        var report = PurgeReport()
        for (tombstone in tombstones) {
            try {
                remote.purge(tombstone.key, tombstone.updatedAt)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: SyncRemoteException) {
                report = report.copy(failed = report.failed + 1)
                if (!error.retryable) break else continue
            }
            local.purge(tombstone.key)
            report = report.copy(purged = report.purged + 1)
        }
        return report
    }

    private suspend fun supersede(record: SyncRecord): Boolean =
        outbox.dropSuperseded(record.key, record.updatedAt) != null

    companion object {
        const val DEFAULT_BATCH = 200
    }
}
