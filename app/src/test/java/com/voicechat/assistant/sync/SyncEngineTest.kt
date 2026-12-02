package com.voicechat.assistant.sync

import com.voicechat.assistant.tutor.ConversationMode
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The engine against an in-memory server and device: what gets uploaded, in what
 * order, and what a pull does to the local row and the outbox.
 */
class SyncEngineTest {

    private val mode = ConversationMode.ASSISTANT

    private class FakeRemote : SyncRemote {
        val documents = LinkedHashMap<SyncKey, SyncRecord>()
        val writes = mutableListOf<SyncKey>()
        val purged = mutableListOf<SyncKey>()
        var failure: SyncRemoteException? = null
        /** Per-record rejection, e.g. a document the server will never accept. */
        val rejected = mutableSetOf<SyncKey>()
        /** The account may not write at all (permission denied, stale sign-in). */
        var denied: SyncRemoteException? = null
        var onWrite: ((OutboxEntry) -> Unit)? = null
        private var serverClock = 1_000L

        override suspend fun write(entry: OutboxEntry): Long {
            onWrite?.invoke(entry)
            failure?.let { throw it }
            if (entry.key in rejected) {
                throw SyncRemoteException(
                    "this document is not accepted",
                    SyncRemoteFailure.DOCUMENT_REJECTED,
                )
            }
            denied?.let { throw it }
            writes += entry.key
            val time = ++serverClock
            documents[entry.key] = SyncRecord(
                key = entry.key,
                stamp = entry.stamp.copy(serverTime = time),
                payload = entry.payload ?: JsonObject(emptyMap()),
            )
            return time
        }

        override suspend fun read(key: SyncKey): SyncRecord? = documents[key]

        override suspend fun list(
            collection: SyncCollection,
            mode: ConversationMode?,
            since: Long,
            limit: Int,
        ): List<SyncRecord> = documents.values
            .filter { it.key.collection == collection && it.key.mode == mode }
            .filter { (it.serverTime ?: 0L) > since }
            .sortedBy { it.serverTime ?: 0L }
            .take(limit)

        override suspend fun purge(key: SyncKey, updatedAt: Long) {
            purged += key
            documents.remove(key)
        }
    }

    private class FakeLocal : SyncLocalSource {
        val rows = LinkedHashMap<SyncKey, SyncRecord>()
        val writes = mutableListOf<SyncKey>()
        val purged = mutableListOf<SyncKey>()

        override suspend fun read(key: SyncKey): SyncRecord? = rows[key]

        override suspend fun write(record: SyncRecord) {
            rows[record.key] = record
            writes += record.key
        }

        override suspend fun list(
            collection: SyncCollection,
            mode: ConversationMode?,
            since: Long,
            limit: Int,
        ): List<SyncRecord> = rows.values
            .filter { it.key.collection == collection && it.key.mode == mode }
            .filter { it.updatedAt > since }
            .sortedBy { it.updatedAt }
            .take(limit)

        override suspend fun tombstonesBefore(
            collection: SyncCollection,
            mode: ConversationMode?,
            cutoff: Long,
            limit: Int,
        ): List<SyncRecord> = rows.values
            .filter { it.key.collection == collection && it.key.mode == mode && it.deleted }
            .filter { it.updatedAt < cutoff }
            .sortedBy { it.updatedAt }
            .take(limit)

        /** The purge asks for tombstones directly, so live rows cannot starve it. */
        override suspend fun tombstones(
            collection: SyncCollection,
            mode: ConversationMode?,
            limit: Int,
        ): List<SyncRecord> = rows.values
            .filter { it.key.collection == collection && it.key.mode == mode && it.deleted }
            .sortedBy { it.updatedAt }
            .take(limit)

        override suspend fun purge(key: SyncKey) {
            rows.remove(key)
            purged += key
        }
    }

    private fun engine(
        remote: FakeRemote = FakeRemote(),
        local: FakeLocal = FakeLocal(),
        outbox: SyncOutbox = SyncOutbox(),
        clock: SkewClock = SkewClock(deviceClock = { 1_000 }),
        now: () -> Long = { System.currentTimeMillis() },
        policy: TombstonePolicy = TombstonePolicy(),
    ) = SyncEngine(remote, local, SyncOutboxGateway(outbox), clock, policy, now)

    @Test
    fun `flush uploads a chat before its messages`() = runTest {
        val remote = FakeRemote()
        val outbox = SyncOutbox()
        outbox.enqueue(outboxEntry(key = MESSAGE_KEY, updatedAt = 50))
        outbox.enqueue(outboxEntry(key = CHAT_KEY, updatedAt = 100))
        val report = engine(remote = remote, outbox = outbox).flush()

        assertEquals(listOf(CHAT_KEY, MESSAGE_KEY), remote.writes)
        assertEquals(2, report.written)
        assertEquals(0, outbox.size)
    }

    @Test
    fun `flush stops at the first retryable failure and keeps the queue`() = runTest {
        val remote = FakeRemote().apply { failure = SyncRemoteException("offline") }
        val outbox = SyncOutbox()
        outbox.enqueue(outboxEntry(key = CHAT_KEY, updatedAt = 100))
        outbox.enqueue(outboxEntry(key = MESSAGE_KEY, updatedAt = 200))
        val report = engine(remote = remote, outbox = outbox).flush()

        assertEquals(1, report.failed)
        assertTrue(report.stoppedEarly)
        assertEquals("offline", report.lastError)
        assertEquals(2, outbox.size)
        assertEquals(1, outbox.get(CHAT_KEY)?.attempts)
        assertTrue(remote.writes.isEmpty())
    }

    @Test
    fun `an edit made while its upload is in flight stays queued`() = runTest {
        val remote = FakeRemote()
        val outbox = SyncOutbox()
        outbox.enqueue(outboxEntry(updatedAt = 100))
        remote.onWrite = { entry ->
            if (entry.key == CHAT_KEY && entry.updatedAt == 100L) {
                outbox.enqueue(outboxEntry(updatedAt = 200))
            }
        }
        val report = engine(remote = remote, outbox = outbox).flush()

        assertEquals(1, report.keptNewer)
        assertEquals(0, report.written)
        assertEquals(200L, outbox.get(CHAT_KEY)?.updatedAt)
    }

    @Test
    fun `pull applies a newer remote record and drops the superseded local change`() = runTest {
        val remote = FakeRemote()
        val local = FakeLocal()
        val outbox = SyncOutbox()
        val key = CHAT_KEY
        local.rows[key] = record(updatedAt = 100, updatedBy = DEVICE_A)
        outbox.enqueue(outboxEntry(updatedAt = 100, updatedBy = DEVICE_A))
        remote.documents[key] = record(
            updatedAt = 500,
            updatedBy = DEVICE_B,
            serverTime = 5_000,
            body = payload("remote"),
        )

        val report = engine(remote = remote, local = local, outbox = outbox).pull(SyncCollection.CHATS, mode)

        assertEquals(1, report.applied)
        assertEquals(1, report.supersededLocal)
        assertEquals(500L, local.rows[key]?.updatedAt)
        assertEquals("remote", local.rows[key]?.payload?.get("text")?.toString()?.trim('"'))
        assertEquals("the losing local change is not left in the queue", 0, outbox.size)
        assertEquals(5_000L, report.nextWatermark)
    }

    @Test
    fun `pull applies a tombstone and counts it`() = runTest {
        val remote = FakeRemote()
        val local = FakeLocal()
        local.rows[CHAT_KEY] = record(updatedAt = 100)
        remote.documents[CHAT_KEY] = record(updatedAt = 500, deleted = true, serverTime = 7_000)

        val report = engine(remote = remote, local = local).pull(SyncCollection.CHATS, mode)

        assertEquals(1, report.tombstones)
        assertEquals(0, report.applied)
        assertTrue(local.rows[CHAT_KEY]!!.deleted)
    }

    @Test
    fun `pull keeps a pending local edit that is newer than the server version`() = runTest {
        val remote = FakeRemote()
        val local = FakeLocal()
        val outbox = SyncOutbox()
        local.rows[CHAT_KEY] = record(updatedAt = 900, updatedBy = DEVICE_A)
        outbox.enqueue(outboxEntry(updatedAt = 900))
        remote.documents[CHAT_KEY] = record(updatedAt = 500, updatedBy = DEVICE_B, serverTime = 5_000)

        val report = engine(remote = remote, local = local, outbox = outbox).pull(SyncCollection.CHATS, mode)

        assertEquals(1, report.keptLocal)
        assertEquals(900L, local.rows[CHAT_KEY]?.updatedAt)
        assertNotNull("a newer local change stays queued for the next flush", outbox.get(CHAT_KEY))
        assertTrue(local.writes.isEmpty())
    }

    @Test
    fun `pull learns the clock skew from a server record`() = runTest {
        val remote = FakeRemote()
        val local = FakeLocal()
        val clock = SkewClock(deviceClock = { 1_000 })
        remote.documents[CHAT_KEY] = record(updatedAt = 601_000, updatedBy = DEVICE_B, serverTime = 5_000)

        engine(remote = remote, local = local, clock = clock).pull(SyncCollection.CHATS, mode)

        assertEquals(600_000L, clock.offsetMs)
        assertEquals(601_000L, clock.now())
    }

    @Test
    fun `an untouched local row is not rewritten`() = runTest {
        val remote = FakeRemote()
        val local = FakeLocal()
        local.rows[CHAT_KEY] = record(updatedAt = 100, updatedBy = DEVICE_A)
        remote.documents[CHAT_KEY] = record(updatedAt = 100, updatedBy = DEVICE_A, serverTime = 5_000)

        val report = engine(remote = remote, local = local).pull(SyncCollection.CHATS, mode)

        assertEquals(0, report.applied)
        assertEquals(0, report.keptLocal)
        assertTrue(local.writes.isEmpty())
    }

    @Test
    fun `purge removes a tombstone every device has seen`() = runTest {
        val fixedNow = 1_000_000L
        val remote = FakeRemote()
        val local = FakeLocal()
        val tombstone = record(updatedAt = fixedNow - 1_000, deleted = true)
        local.rows[CHAT_KEY] = tombstone
        val devices = listOf(
            DevicePresence(DEVICE_A, registeredAt = 10, lastSeenAt = fixedNow),
            DevicePresence(DEVICE_B, registeredAt = 10, lastSeenAt = fixedNow),
        )

        val report = engine(remote = remote, local = local, now = { fixedNow })
            .purgeTombstones(SyncCollection.CHATS, mode, devices)

        assertEquals(1, report.purged)
        assertEquals(listOf(CHAT_KEY), remote.purged)
        assertEquals(listOf(CHAT_KEY), local.purged)
        assertFalse(local.rows.containsKey(CHAT_KEY))
    }

    @Test
    fun `purge keeps a tombstone a device has not seen yet`() = runTest {
        val fixedNow = 1_000_000L
        val remote = FakeRemote()
        val local = FakeLocal()
        local.rows[CHAT_KEY] = record(updatedAt = fixedNow - 1_000, deleted = true)
        val devices = listOf(DevicePresence(DEVICE_B, registeredAt = 10, lastSeenAt = fixedNow - 500_000))

        val report = engine(remote = remote, local = local, now = { fixedNow })
            .purgeTombstones(SyncCollection.CHATS, mode, devices)

        assertEquals(0, report.purged)
        assertTrue(local.rows.containsKey(CHAT_KEY))
    }

    @Test
    fun `a rejected entry is skipped so later uploads still run`() = runTest {
        // One document the server will never take (a message over the length cap)
        // must not block every later change behind it.
        val remote = FakeRemote().apply { rejected += CHAT_KEY }
        val outbox = SyncOutbox()
        outbox.enqueue(outboxEntry(key = CHAT_KEY, updatedAt = 100))
        outbox.enqueue(outboxEntry(key = MESSAGE_KEY, updatedAt = 200))
        val report = engine(remote = remote, outbox = outbox).flush()

        assertEquals(1, report.skipped)
        assertEquals(0, report.failed)
        assertEquals(listOf(MESSAGE_KEY), remote.writes)
        assertEquals(1, outbox.get(CHAT_KEY)?.attempts)
        assertNotNull("the rejected entry stays visible instead of vanishing", outbox.get(CHAT_KEY))
    }

    @Test
    fun `a permission failure aborts the batch and is surfaced`() = runTest {
        // Skipping it like a bad document would report success while nothing
        // uploads, and the pending count would grow with no message.
        val remote = FakeRemote().apply {
            denied = SyncRemoteException(
                "write: Missing or insufficient permissions.",
                SyncRemoteFailure.ACCOUNT_DENIED,
                code = "PERMISSION_DENIED",
            )
        }
        val outbox = SyncOutbox()
        outbox.enqueue(outboxEntry(key = CHAT_KEY, updatedAt = 100))
        outbox.enqueue(outboxEntry(key = MESSAGE_KEY, updatedAt = 200))
        val report = engine(remote = remote, outbox = outbox).flush()

        assertTrue(report.denied)
        assertEquals(1, report.failed)
        assertEquals(0, report.skipped)
        assertEquals(0, report.written)
        assertEquals("PERMISSION_DENIED", report.failureCode)
        assertEquals("the rest of the queue is untouched", 2, outbox.size)
        assertTrue(remote.writes.isEmpty())
    }

    @Test
    fun `a watermark only advances on a server time`() = runTest {
        // The cursor is queried by server write time; a device clock would skip
        // records the server considers newer.
        val remote = FakeRemote()
        remote.documents[CHAT_KEY] = record(updatedAt = 5_000, serverTime = null)
        val local = FakeLocal()
        val withoutServerTime = engine(remote = remote, local = local)
            .pull(SyncCollection.CHATS, mode)
        assertEquals(null, withoutServerTime.nextWatermark)

        remote.documents[CHAT_KEY] = record(updatedAt = 5_000, serverTime = 9_000)
        val withServerTime = engine(remote = remote, local = local)
            .pull(SyncCollection.CHATS, mode)
        assertEquals(9_000L, withServerTime.nextWatermark)
    }

    @Test
    fun `purge reaches an expired tombstone behind a page of fresh ones`() = runTest {
        // A burst of tombstones nobody has seen yet must not hide the one whose
        // retention window has passed.
        val fixedNow = 100L * 24 * 60 * 60 * 1000
        val remote = FakeRemote()
        val local = FakeLocal()
        local.rows[CHAT_KEY] = record(updatedAt = fixedNow - TombstonePolicy.DEFAULT_RETAIN_MS - 1, deleted = true)
        repeat(150) { index ->
            local.rows[SyncKey.record(SyncCollection.CHATS, mode, "fresh-$index")] =
                record(updatedAt = fixedNow - 1_000 + index, deleted = true)
        }
        // No device has seen anything, so only the backstop can purge.
        val devices = listOf(DevicePresence("device-b", registeredAt = 1, lastSeenAt = 1))

        val report = engine(remote = remote, local = local, now = { fixedNow })
            .purgeTombstones(SyncCollection.CHATS, mode, devices, limit = 100)

        assertEquals(1, report.purged)
        assertEquals(listOf(CHAT_KEY), remote.purged)
    }

    @Test
    fun `purge is abandoned when the device list could not be read`() = runTest {
        // An unreadable list is not an empty one: an offline device could still
        // hold the row and re-upload it.
        val fixedNow = 1_000_000L
        val remote = FakeRemote()
        val local = FakeLocal()
        local.rows[CHAT_KEY] = record(updatedAt = fixedNow - 1_000, deleted = true)

        val report = engine(remote = remote, local = local, now = { fixedNow })
            .purgeTombstones(SyncCollection.CHATS, mode, devices = null)

        assertTrue(report.skipped)
        assertEquals(0, report.purged)
        assertTrue(remote.purged.isEmpty())
        assertTrue(local.rows.containsKey(CHAT_KEY))
    }

    @Test
    fun `purge finds a tombstone behind a page of live rows`() = runTest {
        // The purge used to ask for the oldest 200 rows, which are live ones, so
        // the tombstone was never reached.
        val fixedNow = 1_000_000L
        val remote = FakeRemote()
        val local = FakeLocal()
        local.rows[CHAT_KEY] = record(updatedAt = fixedNow - 5_000, deleted = true)
        repeat(300) { index ->
            local.rows[SyncKey.record(SyncCollection.CHATS, mode, "live-$index")] =
                record(updatedAt = fixedNow - 10_000 + index)
        }
        val devices = listOf(DevicePresence("device-b", registeredAt = 1, lastSeenAt = fixedNow))

        val report = engine(remote = remote, local = local, now = { fixedNow })
            .purgeTombstones(SyncCollection.CHATS, mode, devices, limit = 200)

        assertEquals(1, report.purged)
        assertEquals(listOf(CHAT_KEY), remote.purged)
    }

    @Test
    fun `a live row is never purged`() = runTest {
        val remote = FakeRemote()
        val local = FakeLocal()
        local.rows[CHAT_KEY] = record(updatedAt = 10, deleted = false)

        val report = engine(remote = remote, local = local).purgeTombstones(SyncCollection.CHATS, mode, emptyList())

        assertEquals(0, report.purged)
    }
}
