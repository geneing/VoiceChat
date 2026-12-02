package com.voicechat.assistant.cloud

import com.voicechat.assistant.data.db.SyncOutboxEntity
import com.voicechat.assistant.sync.OutboxEntry
import com.voicechat.assistant.sync.OutboxOp
import com.voicechat.assistant.sync.SyncCollection
import com.voicechat.assistant.sync.SyncKey
import com.voicechat.assistant.tutor.ConversationMode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The outbox table: a row must survive a round trip, a tombstone must not carry a
 * body, and a row written by a build this one cannot understand must be dropped
 * instead of uploaded wrongly.
 */
class OutboxMappingTest {

    private fun entry(
        op: OutboxOp = OutboxOp.UPSERT,
        payload: JsonObject? = buildJsonObject { put("title", "Groceries") },
    ) = OutboxEntry(
        key = SyncKey.record(SyncCollection.CHATS, ConversationMode.ASSISTANT, "chat-1"),
        op = op,
        updatedAt = 1_700_000_000_000,
        updatedBy = "device-a",
        payload = payload,
        enqueuedAt = 1_700_000_000_500,
        attempts = 2,
        lastError = "offline",
    )

    @Test
    fun `an upsert round trips through the table`() {
        val restored = OutboxMapping.toEntry(OutboxMapping.toEntity(entry()))
        assertNotNull(restored)
        restored!!
        assertEquals("chat-1", restored.key.recordId)
        assertEquals(ConversationMode.ASSISTANT, restored.key.mode)
        assertEquals(OutboxOp.UPSERT, restored.op)
        assertEquals(1_700_000_000_000, restored.updatedAt)
        assertEquals("device-a", restored.updatedBy)
        assertEquals(2, restored.attempts)
        assertEquals("offline", restored.lastError)
        assertEquals("Groceries", restored.payload?.get("title")?.toString()?.trim('"'))
    }

    @Test
    fun `a delete keeps its key and loses its body`() {
        val row = OutboxMapping.toEntity(entry(op = OutboxOp.DELETE, payload = null))
        assertNull(row.payloadJson)
        val restored = OutboxMapping.toEntry(row)!!
        assertEquals(OutboxOp.DELETE, restored.op)
        assertNull(restored.payload)
    }

    @Test
    fun `a settings field survives the round trip`() {
        val key = SyncKey.settings("voice")
        val row = OutboxMapping.toEntity(
            OutboxEntry(key = key, op = OutboxOp.UPSERT, updatedAt = 10, updatedBy = "d"),
        )
        assertEquals("state", row.recordId)
        assertEquals("voice", row.field)
        assertEquals(key, OutboxMapping.toEntry(row)?.key)
    }

    @Test
    fun `the tutor mode is preserved`() {
        val key = SyncKey.progress(ConversationMode.SPANISH_TUTOR)
        val row = OutboxMapping.toEntity(
            OutboxEntry(key = key, op = OutboxOp.UPSERT, updatedAt = 10, updatedBy = "d"),
        )
        assertEquals("spanish_tutor", row.mode)
        assertEquals(key, OutboxMapping.toEntry(row)?.key)
    }

    @Test
    fun `a row pointing at the old tutor path is dropped`() {
        // Before the document got its `state` id the path had five segments and was
        // not a document reference; replaying that row would upload under an id
        // that never existed.
        val row = SyncOutboxEntity(
            collection = "tutor_progress",
            mode = "spanish_tutor",
            recordId = "progress",
            field = "",
            op = "UPSERT",
            updatedAt = 1,
            updatedBy = "d",
            enqueuedAt = 1,
        )
        assertNull(OutboxMapping.toEntry(row))
        val current = row.copy(recordId = SyncKey.PROGRESS_RECORD_ID)
        assertNotNull(OutboxMapping.toEntry(current))
    }

    @Test
    fun `an unknown collection is dropped, not guessed`() {
        val row = SyncOutboxEntity(
            collection = "friends",
            mode = "",
            recordId = "x",
            field = "",
            op = "UPSERT",
            updatedAt = 1,
            updatedBy = "d",
            enqueuedAt = 1,
        )
        assertNull(OutboxMapping.toEntry(row))
    }

    @Test
    fun `an unknown operation is dropped`() {
        val row = OutboxMapping.toEntity(entry()).copy(op = "MERGE")
        assertNull(OutboxMapping.toEntry(row))
    }

    @Test
    fun `a corrupt payload does not take the record with it`() {
        val row = OutboxMapping.toEntity(entry()).copy(payloadJson = "{not json")
        val restored = OutboxMapping.toEntry(row)
        assertNotNull(restored)
        assertNull(restored?.payload)
        assertFalse(restored!!.updatedAt <= 0)
    }

    @Test
    fun `a settings row without a field cannot be reconstructed as a record`() {
        val row = OutboxMapping.toEntity(entry()).copy(field = "voice")
        // A chats row carrying a settings field is inconsistent.
        assertNull(OutboxMapping.toEntry(row))
    }
}
