package com.voicechat.assistant.sync

import com.voicechat.assistant.data.db.ChatEntity
import com.voicechat.assistant.data.db.MemoryFactEntity
import com.voicechat.assistant.data.db.MessageEntity
import com.voicechat.assistant.tutor.ConversationMode
import com.voicechat.assistant.tutor.TutorProgress
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Row <-> document mapping: a round trip must return the same row, a tombstone
 * must not need a body, and the fields that stay on the device must stay there.
 */
class SyncMapperTest {

    private val mode = ConversationMode.ASSISTANT

    private fun chat() = ChatEntity(
        id = "chat-1",
        title = "Groceries",
        createdAt = 10,
        updatedAt = 20,
        preview = "milk",
        deleted = false,
        updatedBy = DEVICE_A,
    )

    @Test
    fun `a chat survives a record and back`() {
        val original = chat()
        val entity = SyncMapper.chatEntity(SyncMapper.chat(mode, original))
        assertEquals(original, entity)
    }

    @Test
    fun `a chat record lands on the right path`() {
        val record = SyncMapper.chat(mode, chat())
        assertEquals(
            "users/uid-1/modes/assistant/chats/chat-1",
            SyncPaths.path("uid-1", record.key),
        )
    }

    @Test
    fun `the tutor mode is a different path`() {
        val key = SyncKey.record(SyncCollection.CHATS, ConversationMode.SPANISH_TUTOR, "chat-1")
        assertEquals(
            "users/uid-1/modes/spanish_tutor/chats/chat-1",
            SyncPaths.path("uid-1", key),
        )
    }

    @Test
    fun `account-level documents have no mode segment`() {
        assertEquals("users/uid-1/settings/state", SyncPaths.path("uid-1", SyncKey.settings("voice")))
        assertEquals(
            "users/uid-1/modes/spanish_tutor/tutor_progress/state",
            SyncPaths.path("uid-1", SyncKey.progress()),
        )
    }

    @Test
    fun `a message round trips`() {
        val original = MessageEntity(
            id = "msg-1",
            chatId = "chat-1",
            role = "ASSISTANT",
            kind = "VOICE",
            text = "hello",
            createdAt = 10,
            updatedAt = 30,
            inputTokens = 12,
            outputTokens = 34,
            ttftMs = 210,
            costUsd = 0.002,
            deleted = false,
            updatedBy = DEVICE_A,
        )
        val record = SyncMapper.message(mode, original)
        val entity = SyncMapper.messageEntity(record, local = original)
        assertEquals(original, entity)
    }

    @Test
    fun `attachments never travel and are kept on the device that has them`() {
        val local = MessageEntity(
            id = "msg-1",
            chatId = "chat-1",
            role = "USER",
            kind = "TEXT",
            text = "look at this",
            attachmentsJson = """[{"path":"/data/photo.jpg"}]""",
            createdAt = 10,
            updatedAt = 10,
        )
        val record = SyncMapper.message(mode, local)
        assertFalse("no attachment path may reach the cloud", record.payload.toString().contains("photo.jpg"))

        val imported = SyncMapper.messageEntity(record, local)
        assertEquals(local.attachmentsJson, imported.attachmentsJson)

        val fresh = SyncMapper.messageEntity(record, local = null)
        assertEquals("[]", fresh.attachmentsJson)
        assertFalse("a pulled message is never streaming", fresh.streaming)
    }

    @Test
    fun `a memory fact round trips and keeps local usage counters`() {
        val original = MemoryFactEntity(
            id = "fact-1",
            kind = "LOCATION",
            subject = "home",
            text = "lives in Berlin",
            keywords = "berlin",
            confidence = 0.9f,
            pinned = true,
            createdAt = 10,
            updatedAt = 40,
            lastUsedAt = 55,
            useCount = 7,
            sourceChatId = "chat-1",
            deleted = false,
            updatedBy = DEVICE_A,
        )
        val record = SyncMapper.memoryFact(mode, original)
        assertFalse("usage counters are local ranking state", record.payload.toString().contains("useCount"))
        assertEquals(original, SyncMapper.memoryFactEntity(record, local = original))

        val fresh = SyncMapper.memoryFactEntity(record, local = null)
        assertEquals(0, fresh.useCount)
        assertEquals(0L, fresh.lastUsedAt)
        assertEquals(original.text, fresh.text)
    }

    @Test
    fun `an empty tombstone body still deletes the local row`() {
        val empty = JsonObject(emptyMap())
        val tombstone = record(updatedAt = 500, deleted = true, body = empty)
        val entity = SyncMapper.chatEntity(tombstone, chat())
        assertTrue(entity.deleted)
        assertEquals(500L, entity.updatedAt)
        assertEquals("Groceries", entity.title)
    }

    @Test
    fun `unknown payload keys are ignored and missing ones default`() {
        val body = buildJsonObject {
            put("id", "chat-1")
            put("title", "From the future")
            put("fieldAddedLater", "ignored")
        }
        val entity = SyncMapper.chatEntity(record(updatedAt = 42, body = body))
        assertEquals("From the future", entity.title)
        assertEquals(42L, entity.createdAt)
        assertEquals("", entity.preview)
    }

    @Test
    fun `the stamp beats a stale body timestamp`() {
        val body = buildJsonObject {
            put("id", "chat-1")
            put("title", "old")
            put("createdAt", 1)
            put("updatedAt", 1)
        }
        val entity = SyncMapper.chatEntity(record(updatedAt = 999, body = body))
        assertEquals(999L, entity.updatedAt)
    }

    @Test
    fun `tutor progress round trips and a tombstone clears it`() {
        val progress = TutorProgress(
            level = "B1",
            summary = "Knows the preterite",
            activities = listOf("ordering food"),
        )
        val record = SyncMapper.tutorProgress(progress, VersionStamp(100, DEVICE_A))
        assertEquals(progress, SyncMapper.tutorProgress(record, TutorProgress()))

        val deleted = record.copy(stamp = record.stamp.copy(deleted = true))
        assertNull(SyncMapper.tutorProgress(deleted, TutorProgress()))
    }

    @Test
    fun `a long message is preserved, not truncated at the old 20k cap`() {
        // Truncating stores a shorter text under the same updatedAt/updatedBy, so
        // the other devices never see a conflict and the two versions never
        // reconverge. The cap is a guard far above any real answer.
        val long = MessageEntity(
            id = "msg-1",
            chatId = "chat-1",
            role = "USER",
            kind = "TEXT",
            text = "x".repeat(30_000),
            createdAt = 1,
            updatedAt = 1,
        )
        val record = SyncMapper.message(mode, long)
        assertEquals(30_000, record.payload["text"]?.toString()?.trim('"')?.length)
        assertEquals(long.text, SyncMapper.messageEntity(record, local = null).text)
    }

    @Test
    fun `a long tutor record stays valid JSON`() {
        // A truncated progressJson cannot be parsed by any device, so the record
        // would silently never arrive. The payload must round trip whole.
        val progress = TutorProgress(
            level = "B2",
            summary = "s".repeat(1_000),
            activities = (1..1_400).map { "actividad numero $it " + "x".repeat(200) },
        )
        val json = TutorProgress.json.encodeToString(TutorProgress.serializer(), progress)
        assertTrue("the fixture must be larger than the old 200k cap", json.length > 200_000)
        val record = SyncMapper.tutorProgress(progress, VersionStamp(1, "device-a"))
        assertEquals(progress, SyncMapper.tutorProgress(record, TutorProgress()))
    }

    @Test
    fun `the settings document round trips through its payload`() {
        val settings = com.voicechat.assistant.data.prefs.AppSettings()
            .copy(
                voice = "qwen-omni-vc-herm",
                model = "qwen3.8-omni-flash-realtime",
                vadThreshold = 0.42f,
                memoryEnabled = false,
                instructions = "Be brief.",
            )
        val stamps = SyncedPreference.entries.associate { preference ->
            preference.wire to SettingsSync.fieldStamp(preference, settings, 123, DEVICE_A)
        }
        val document = SyncMapper.settings(SettingsSync.record(stamps))
        val restored = SettingsSync.merge(
            local = com.voicechat.assistant.data.prefs.AppSettings(),
            localStamps = emptyMap(),
            remote = document!!,
        )
        assertEquals(settings, restored.settings)
        assertTrue(restored.keptLocal.isEmpty())
    }
}
