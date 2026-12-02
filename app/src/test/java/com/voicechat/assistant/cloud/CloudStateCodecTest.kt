package com.voicechat.assistant.cloud

import com.voicechat.assistant.sync.PreferenceValue
import com.voicechat.assistant.sync.SyncCollection
import com.voicechat.assistant.tutor.ConversationMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The state maps persist between process deaths. A corrupt or truncated value
 * must degrade to "no cursor" (a full pull), never to a crash or to skipping
 * everything forever.
 */
class CloudStateCodecTest {

    @Test
    fun `watermarks round trip`() {
        val values = mapOf(
            CloudStateCodec.watermarkKey(SyncCollection.CHATS, ConversationMode.ASSISTANT) to 100L,
            CloudStateCodec.watermarkKey(SyncCollection.MEMORY, ConversationMode.SPANISH_TUTOR) to 200L,
        )
        assertEquals(values, CloudStateCodec.decodeWatermarks(CloudStateCodec.encodeWatermarks(values)))
    }

    @Test
    fun `watermark keys separate the two modes and the account level`() {
        assertEquals(
            "chats/assistant",
            CloudStateCodec.watermarkKey(SyncCollection.CHATS, ConversationMode.ASSISTANT),
        )
        assertEquals(
            "chats/spanish_tutor",
            CloudStateCodec.watermarkKey(SyncCollection.CHATS, ConversationMode.SPANISH_TUTOR),
        )
        assertEquals(
            "settings/",
            CloudStateCodec.watermarkKey(SyncCollection.SETTINGS, null),
        )
    }

    @Test
    fun `a missing or corrupt watermark map means pull everything`() {
        assertTrue(CloudStateCodec.decodeWatermarks(null).isEmpty())
        assertTrue(CloudStateCodec.decodeWatermarks("").isEmpty())
        assertTrue(CloudStateCodec.decodeWatermarks("{oops").isEmpty())
        assertTrue(CloudStateCodec.decodeWatermarks("{\"chats/assistant\":\"not a number\"}").isEmpty())
    }

    @Test
    fun `non-positive watermarks are discarded`() {
        assertTrue(CloudStateCodec.decodeWatermarks("{\"chats/assistant\":0}").isEmpty())
        assertTrue(CloudStateCodec.decodeWatermarks("{\"chats/assistant\":-5}").isEmpty())
    }

    @Test
    fun `settings stamps round trip`() {
        val stamps = mapOf(
            "voice" to PreferenceValue("herm", 1_700_000_000_000, "device-a"),
            "vad_threshold" to PreferenceValue("0.35", 1_700_000_000_500, "device-b"),
        )
        assertEquals(stamps, CloudStateCodec.decodeStamps(CloudStateCodec.encodeStamps(stamps)))
    }

    @Test
    fun `a corrupt stamp map is ignored instead of failing every merge`() {
        assertTrue(CloudStateCodec.decodeStamps("{").isEmpty())
        assertTrue(CloudStateCodec.decodeStamps("[]").isEmpty())
    }

    @Test
    fun `a stamp without a time is dropped`() {
        val decoded = CloudStateCodec.decodeStamps("{\"voice\":{\"v\":\"x\",\"t\":0,\"d\":\"a\"}}")
        assertTrue(decoded.isEmpty())
    }

    @Test
    fun `seed cursors are kept per account and per collection`() {
        val first = SeedCursors.EMPTY
            .with(ConversationMode.ASSISTANT, SyncCollection.CHATS, SeedCursor(1_700_000_000_000, "chat-9"))
            .with(ConversationMode.ASSISTANT, SyncCollection.MESSAGES, SeedCursor(1_600_000_000_000, "msg-3"))
            .with(ConversationMode.SPANISH_TUTOR, SyncCollection.MEMORY, SeedCursor(5, "fact-1"))
        val cursors = mapOf(
            "uid-1" to first,
            "uid-2" to SeedCursors.EMPTY.with(ConversationMode.ASSISTANT, SyncCollection.CHATS, SeedCursor(5, "chat-1")),
        )
        val restored = CloudStateCodec.decodeSeedCursors(CloudStateCodec.encodeSeedCursors(cursors))
        assertEquals(cursors, restored)
        assertEquals(
            "a collection keeps its own position",
            SeedCursor(1_600_000_000_000, "msg-3"),
            restored.getValue("uid-1").get(ConversationMode.ASSISTANT, SyncCollection.MESSAGES),
        )
        assertTrue(CloudStateCodec.decodeSeedCursors("{").isEmpty())
        assertTrue(CloudStateCodec.decodeSeedCursors(null).isEmpty())
    }

    @Test
    fun `a stamp keeps its value and device`() {
        val decoded = CloudStateCodec.decodeStamps(
            CloudStateCodec.encodeStamps(
                mapOf("voice" to PreferenceValue("herm", 5, "device-a")),
            ),
        )
        assertEquals("herm", decoded["voice"]?.v)
        assertEquals("device-a", decoded["voice"]?.d)
        assertFalse(decoded.containsKey("model"))
    }
}
