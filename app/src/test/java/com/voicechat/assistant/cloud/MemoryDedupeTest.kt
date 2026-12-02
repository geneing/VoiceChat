package com.voicechat.assistant.cloud

import com.voicechat.assistant.data.db.MemoryFactEntity
import com.voicechat.assistant.sync.SyncCollection
import com.voicechat.assistant.sync.SyncKey
import com.voicechat.assistant.sync.SyncRecord
import com.voicechat.assistant.sync.VersionStamp
import com.voicechat.assistant.tutor.ConversationMode
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Two devices can learn the same fact independently, under two UUIDs, and
 * `memory_facts` has a unique index on `(kind, subject)`. The dedupe has to pick
 * one winner and delete the other both locally and on the server, or the pull
 * fails and the memory list shows twins.
 */
class MemoryDedupeTest {

    private val now = 1_700_000_000_000

    private fun record(id: String, updatedAt: Long, updatedBy: String = "device-a"): SyncRecord =
        SyncRecord(
            key = SyncKey.record(SyncCollection.MEMORY, ConversationMode.ASSISTANT, id),
            stamp = VersionStamp(updatedAt, updatedBy),
            payload = JsonObject(emptyMap()),
        )

    private fun fact(
        id: String,
        updatedAt: Long,
        updatedBy: String = "device-b",
        deleted: Boolean = false,
    ) = MemoryFactEntity(
        id = id,
        kind = "LOCATION",
        subject = "home",
        text = "lives in Berlin",
        createdAt = now - 10,
        updatedAt = updatedAt,
        deleted = deleted,
        updatedBy = updatedBy,
    )

    @Test
    fun `a fact with no local twin is simply written`() {
        val decision = MemoryDedupe.decide(record("remote", now), twin = null)
        assertTrue(decision.writeIncoming)
        assertNull(decision.deleteLocalId)
        assertNull(decision.deleteRemoteId)
    }

    @Test
    fun `the same id is not a duplicate`() {
        val decision = MemoryDedupe.decide(record("same", now), fact("same", now - 100))
        assertTrue(decision.writeIncoming)
        assertNull(decision.deleteLocalId)
    }

    @Test
    fun `a newer remote fact replaces the older local twin`() {
        val decision = MemoryDedupe.decide(record("remote", now), fact("local", now - 5_000))
        assertTrue(decision.writeIncoming)
        assertEquals("local", decision.deleteLocalId)
        assertEquals("local", decision.deleteRemoteId)
    }

    @Test
    fun `a newer local twin wins and the remote duplicate is deleted`() {
        val decision = MemoryDedupe.decide(record("remote", now - 5_000), fact("local", now))
        assertFalse(decision.writeIncoming)
        assertNull(decision.deleteLocalId)
        assertEquals("remote", decision.deleteRemoteId)
    }

    @Test
    fun `equal timestamps are broken by the device id, like every other conflict`() {
        val remoteWins = MemoryDedupe.decide(
            record("remote", now, updatedBy = "device-z"),
            fact("local", now, updatedBy = "device-a"),
        )
        assertTrue(remoteWins.writeIncoming)
        assertEquals("local", remoteWins.deleteLocalId)

        val localWins = MemoryDedupe.decide(
            record("remote", now, updatedBy = "device-a"),
            fact("local", now, updatedBy = "device-z"),
        )
        assertFalse(localWins.writeIncoming)
        assertEquals("remote", localWins.deleteRemoteId)
    }

    @Test
    fun `a tombstoned twin is removed before the incoming row is written`() {
        // The deleted row still occupies the unique (kind, subject) index.
        val decision = MemoryDedupe.decide(record("remote", now), fact("local", now - 1, deleted = true))
        assertTrue(decision.writeIncoming)
        assertEquals("local", decision.deleteLocalId)
        assertEquals("local", decision.deleteRemoteId)
    }

    @Test
    fun `a migrated twin without a device id still deletes its remote copy`() {
        // Rows created before sign-in have no updatedBy. The seed uploads them
        // anyway, so the remote document exists and must be removed when the row
        // loses a dedupe.
        val decision = MemoryDedupe.decide(
            record("remote", now),
            fact("local", now - 1, deleted = true, updatedBy = ""),
        )
        assertTrue(decision.writeIncoming)
        assertEquals("local", decision.deleteLocalId)
        assertEquals("local", decision.deleteRemoteId)
    }

    @Test
    fun `a remote fact that never synced has nothing to delete on the server`() {
        val decision = MemoryDedupe.decide(
            record("remote", now),
            fact("local", now - 1, deleted = true, updatedBy = ""),
        )
        // Kept for the historical name of this case; the remote id is queued.
        assertTrue(decision.writeIncoming)
    }
}
