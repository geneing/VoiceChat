package com.voicechat.assistant.sync

import com.voicechat.assistant.tutor.ConversationMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SyncOutboxTest {

    @Test
    fun `changing the same record twice leaves one entry with the newest version`() {
        val outbox = SyncOutbox()
        assertEquals(EnqueueResult.ADDED, outbox.enqueue(outboxEntry(updatedAt = 100)))
        assertEquals(EnqueueResult.REPLACED, outbox.enqueue(outboxEntry(updatedAt = 200)))
        assertEquals(1, outbox.size)
        assertEquals(200L, outbox.get(CHAT_KEY)?.updatedAt)
    }

    @Test
    fun `an older change never replaces a newer queued one`() {
        val outbox = SyncOutbox()
        outbox.enqueue(outboxEntry(updatedAt = 500))
        assertEquals(EnqueueResult.IGNORED_STALE, outbox.enqueue(outboxEntry(updatedAt = 400)))
        assertEquals(500L, outbox.get(CHAT_KEY)?.updatedAt)
    }

    @Test
    fun `a second edit by the same device in the same millisecond is kept`() {
        val outbox = SyncOutbox()
        outbox.enqueue(outboxEntry(updatedAt = 100, updatedBy = DEVICE_A, body = payload("first")))
        assertEquals(
            EnqueueResult.REPLACED,
            outbox.enqueue(outboxEntry(updatedAt = 100, updatedBy = DEVICE_A, body = payload("second"))),
        )
        assertEquals("second", outbox.get(CHAT_KEY)?.payload?.get("text")?.toString()?.trim('"'))
    }

    @Test
    fun `an edit from an older device loses a same-millisecond tie`() {
        val outbox = SyncOutbox()
        outbox.enqueue(outboxEntry(updatedAt = 100, updatedBy = "device-z"))
        assertEquals(
            EnqueueResult.IGNORED_STALE,
            outbox.enqueue(outboxEntry(updatedAt = 100, updatedBy = "device-a")),
        )
        assertEquals("device-z", outbox.get(CHAT_KEY)?.updatedBy)
    }

    @Test
    fun `a delete replaces a pending upsert`() {
        val outbox = SyncOutbox()
        outbox.enqueue(outboxEntry(updatedAt = 100))
        assertEquals(
            EnqueueResult.REPLACED,
            outbox.enqueue(outboxEntry(updatedAt = 200, op = OutboxOp.DELETE)),
        )
        assertEquals(OutboxOp.DELETE, outbox.get(CHAT_KEY)?.op)
        assertNull("a tombstone carries no body", outbox.get(CHAT_KEY)?.payload)
    }

    @Test
    fun `an upsert after a delete keeps the tombstone`() {
        val outbox = SyncOutbox()
        outbox.enqueue(outboxEntry(updatedAt = 100, op = OutboxOp.DELETE))
        assertEquals(
            EnqueueResult.KEPT_TOMBSTONE,
            outbox.enqueue(outboxEntry(updatedAt = 900)),
        )
        assertEquals(OutboxOp.DELETE, outbox.get(CHAT_KEY)?.op)
    }

    @Test
    fun `pending orders chats before messages and oldest first`() {
        val outbox = SyncOutbox()
        val newerChat = outboxEntry(key = CHAT_KEY, updatedAt = 300)
        val olderChat = outboxEntry(
            key = SyncKey.record(SyncCollection.CHATS, ConversationMode.ASSISTANT, "chat-0"),
            updatedAt = 100,
        )
        val message = outboxEntry(key = MESSAGE_KEY, updatedAt = 50)
        outbox.enqueue(message)
        outbox.enqueue(newerChat)
        outbox.enqueue(olderChat)

        val order = outbox.pending().map { it.key.recordId }
        assertEquals(listOf("chat-0", "chat-1", "msg-1"), order)
    }

    @Test
    fun `acknowledging removes only the version that was sent`() {
        val outbox = SyncOutbox()
        val sent = outboxEntry(updatedAt = 100)
        outbox.enqueue(sent)
        outbox.enqueue(outboxEntry(updatedAt = 200))
        assertEquals(AckResult.KEPT_NEWER, outbox.acknowledge(sent))
        assertEquals(200L, outbox.get(CHAT_KEY)?.updatedAt)
    }

    @Test
    fun `acknowledging the current version clears the entry`() {
        val outbox = SyncOutbox()
        val sent = outboxEntry(updatedAt = 100)
        outbox.enqueue(sent)
        assertEquals(AckResult.FLUSHED, outbox.acknowledge(sent))
        assertEquals(0, outbox.size)
    }

    @Test
    fun `acknowledging something that was never queued reports it`() {
        val outbox = SyncOutbox()
        assertEquals(AckResult.MISSING, outbox.acknowledge(outboxEntry(updatedAt = 1)))
    }

    @Test
    fun `a failure counts an attempt without clobbering a newer version`() {
        val outbox = SyncOutbox()
        val sent = outboxEntry(updatedAt = 100)
        outbox.enqueue(sent)
        outbox.markFailed(sent, "offline")
        assertEquals(1, outbox.get(CHAT_KEY)?.attempts)
        assertEquals("offline", outbox.get(CHAT_KEY)?.lastError)

        outbox.enqueue(outboxEntry(updatedAt = 200))
        outbox.markFailed(sent, "late failure")
        assertEquals(0, outbox.get(CHAT_KEY)?.attempts)
    }

    @Test
    fun `a superseded pending change is reported with its body`() {
        val outbox = SyncOutbox()
        outbox.enqueue(outboxEntry(updatedAt = 100))
        val dropped = outbox.dropSuperseded(CHAT_KEY, remoteUpdatedAt = 500)
        assertEquals(100L, dropped?.updatedAt)
        assertEquals(0, outbox.size)
    }

    @Test
    fun `a pending change newer than the remote version is kept`() {
        val outbox = SyncOutbox()
        outbox.enqueue(outboxEntry(updatedAt = 900))
        assertNull(outbox.dropSuperseded(CHAT_KEY, remoteUpdatedAt = 500))
        assertEquals(1, outbox.size)
    }

    @Test
    fun `the queue cap refuses instead of dropping an unsent change`() {
        val outbox = SyncOutbox(maxEntries = 1)
        outbox.enqueue(outboxEntry(updatedAt = 100))
        val second = outboxEntry(
            key = SyncKey.record(SyncCollection.CHATS, ConversationMode.ASSISTANT, "chat-2"),
            updatedAt = 100,
        )
        assertEquals(EnqueueResult.REJECTED_FULL, outbox.enqueue(second))
        assertEquals(1, outbox.size)
    }

    @Test
    fun `settings fields are coalesced per field, not per document`() {
        val outbox = SyncOutbox()
        outbox.enqueue(
            outboxEntry(key = SyncKey.settings("voice"), updatedAt = 100),
        )
        outbox.enqueue(
            outboxEntry(key = SyncKey.settings("model"), updatedAt = 200),
        )
        assertEquals(2, outbox.size)
        assertEquals(
            EnqueueResult.REPLACED,
            outbox.enqueue(outboxEntry(key = SyncKey.settings("voice"), updatedAt = 300)),
        )
        assertEquals(2, outbox.size)
        assertEquals(300L, outbox.get(SyncKey.settings("voice"))?.updatedAt)
    }

    @Test
    fun `acknowledging is keyed by the version, including the device`() {
        // Two versions can share a millisecond and an op; the device id is what
        // tells them apart, and acking the old one must not remove the new one.
        val outbox = SyncOutbox()
        val sent = outboxEntry(updatedAt = 100, updatedBy = "device-a")
        outbox.enqueue(sent)
        outbox.enqueue(outboxEntry(updatedAt = 100, updatedBy = "device-b"))
        assertEquals(AckResult.KEPT_NEWER, outbox.acknowledge(sent))
        assertEquals("device-b", outbox.get(CHAT_KEY)?.updatedBy)
    }

    @Test
    fun `a failure is not counted against a newer version from another device`() {
        val outbox = SyncOutbox()
        val sent = outboxEntry(updatedAt = 100, updatedBy = "device-a")
        outbox.enqueue(sent)
        outbox.enqueue(outboxEntry(updatedAt = 100, updatedBy = "device-b"))
        outbox.markFailed(sent, "offline")
        assertEquals(0, outbox.get(CHAT_KEY)?.attempts)
    }

    @Test
    fun `a restored snapshot is the same queue`() {
        val outbox = SyncOutbox()
        outbox.enqueue(outboxEntry(updatedAt = 100))
        outbox.enqueue(outboxEntry(key = MESSAGE_KEY, updatedAt = 200))
        val restored = SyncOutbox(outbox.snapshot())
        assertEquals(2, restored.size)
        assertEquals(
            outbox.pending().map { it.key.fieldName() },
            restored.pending().map { it.key.fieldName() },
        )
    }
}
