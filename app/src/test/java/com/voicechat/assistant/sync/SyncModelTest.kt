package com.voicechat.assistant.sync

import com.voicechat.assistant.tutor.ConversationMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class SyncModelTest {

    @Test
    fun `mode collections require a mode and account collections forbid one`() {
        assertThrows(IllegalArgumentException::class.java) {
            SyncKey(SyncCollection.CHATS, null, "chat-1")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SyncKey(SyncCollection.SETTINGS, ConversationMode.ASSISTANT, "state", "voice")
        }
    }

    @Test
    fun `only settings keys carry a field`() {
        assertThrows(IllegalArgumentException::class.java) {
            SyncKey(SyncCollection.CHATS, ConversationMode.ASSISTANT, "chat-1", "voice")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SyncKey(SyncCollection.SETTINGS, null, "state")
        }
    }

    @Test
    fun `a blank record id is rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            SyncKey(SyncCollection.MEMORY, ConversationMode.ASSISTANT, "  ")
        }
    }

    @Test
    fun `mode keys round trip`() {
        assertEquals("assistant", SyncPaths.modeKey(ConversationMode.ASSISTANT))
        assertEquals("spanish_tutor", SyncPaths.modeKey(ConversationMode.SPANISH_TUTOR))
        assertEquals(ConversationMode.ASSISTANT, SyncPaths.modeFromKey("assistant"))
        assertEquals(ConversationMode.SPANISH_TUTOR, SyncPaths.modeFromKey("SPANISH_TUTOR"))
        assertNull(SyncPaths.modeFromKey("tutor"))
        assertEquals("", SyncPaths.modeKey(null))
    }

    @Test
    fun `collection paths separate the two modes and the account level`() {
        assertEquals(
            "users/u/modes/spanish_tutor/memory",
            SyncPaths.collectionPath("u", SyncCollection.MEMORY, ConversationMode.SPANISH_TUTOR),
        )
        assertEquals(
            "users/u/modes/assistant/messages",
            SyncPaths.collectionPath("u", SyncCollection.MESSAGES, ConversationMode.ASSISTANT),
        )
        assertEquals(
            "users/u/settings",
            SyncPaths.collectionPath("u", SyncCollection.SETTINGS, null),
        )
    }

    @Test
    fun `every document path has an even number of segments`() {
        // Firestore rejects a document reference with an odd segment count, and the
        // tutor record used to be `users/{uid}/modes/{mode}/tutor_progress` (five),
        // which threw at runtime instead of syncing.
        val keys = listOf(
            SyncKey.record(SyncCollection.CHATS, ConversationMode.ASSISTANT, "chat-1"),
            SyncKey.record(SyncCollection.MESSAGES, ConversationMode.SPANISH_TUTOR, "msg-1"),
            SyncKey.record(SyncCollection.MEMORY, ConversationMode.ASSISTANT, "fact-1"),
            SyncKey.progress(ConversationMode.SPANISH_TUTOR),
            SyncKey.settings("voice"),
        )
        keys.forEach { key ->
            val segments = SyncPaths.path("uid-1", key).split('/')
            assertEquals(
                "odd path for ${key.collection.wire}: ${SyncPaths.path("uid-1", key)}",
                0,
                segments.size % 2,
            )
        }
    }

    @Test
    fun `flush order puts parents before children`() {
        assertEquals(0, SyncCollection.CHATS.flushOrder)
        assertEquals(1, SyncCollection.MESSAGES.flushOrder)
        assertEquals(2, SyncCollection.MEMORY.flushOrder)
        assertEquals(3, SyncCollection.TUTOR_PROGRESS.flushOrder)
        assertEquals(4, SyncCollection.SETTINGS.flushOrder)
    }

    @Test
    fun `wire names are stable and parseable`() {
        SyncCollection.entries.forEach { collection ->
            assertEquals(collection, SyncCollection.fromWire(collection.wire))
        }
        assertNull(SyncCollection.fromWire("friends"))
    }
}
