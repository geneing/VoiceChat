package com.voicechat.assistant.cloud

import com.voicechat.assistant.data.db.MemoryFactEntity
import com.voicechat.assistant.memory.MemoryEviction
import com.voicechat.assistant.sync.PreferenceValue
import com.voicechat.assistant.sync.SyncCollection
import com.voicechat.assistant.tutor.ConversationMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pieces of the coordinator that can be decided without Firebase: the account
 * switch, the recorder gate, the eviction choice and the per-cycle report.
 */
class SyncCoordinatorPolicyTest {

    @Test
    fun `the first account on a device needs no confirmation`() {
        assertFalse(AccountSwitch.needsConfirmation(lastUid = "", uid = "uid-1"))
        assertFalse("a device that never signed in asks nothing", AccountSwitch.needsConfirmation(null, "uid-1"))
    }

    @Test
    fun `a different account must be confirmed before the library is uploaded`() {
        assertTrue(AccountSwitch.needsConfirmation(lastUid = "uid-1", uid = "uid-2"))
        assertFalse(AccountSwitch.needsConfirmation(lastUid = "uid-1", uid = "uid-1"))
    }

    @Test
    fun `the confirmation names the account that would receive the data`() {
        val message = CloudSyncMessages.confirmSeedMessage("alice@example.com", "Alice")
        assertTrue(message.contains("alice@example.com"))
        assertTrue(message.contains("chats and memory"))
    }

    @Test
    fun `settings the account has never seen are seeded even with an old stamp`() {
        val snapshot = mapOf("voice" to "herm", "instructions" to "be brief", "model" to "qwen")
        val stamps = mapOf(
            "voice" to PreferenceValue("herm", 1, "device-a"),
            "instructions" to PreferenceValue("be brief", 100, "device-a"),
            "model" to PreferenceValue("qwen", 1, "device-a"),
        )
        val queued = SyncSeed.settingsToQueue(
            localSnapshot = snapshot,
            stamps = stamps,
            accountFields = setOf("model"),
            cursor = 50,
        )
        // voice is unknown to the account, instructions is newer than the cursor,
        // model is neither.
        assertEquals(setOf("voice", "instructions"), queued.keys)
    }

    @Test
    fun `a signed-out or unconfigured install does not queue`() {
        assertFalse(SyncGate.shouldQueue(configured = false, signedIn = false))
        assertFalse(SyncGate.shouldQueue(configured = true, signedIn = false))
        assertFalse(SyncGate.shouldQueue(configured = false, signedIn = true))
        assertTrue(SyncGate.shouldQueue(configured = true, signedIn = true))
    }

    @Test
    fun `the worker trusts the auth state when the cached account is stale`() {
        // A cold start or a just-finished sign-in: the listener has not run yet.
        assertTrue(AccountPresence.isSignedIn(cachedUid = null, authUid = "uid-1"))
        assertTrue(AccountPresence.isSignedIn(cachedUid = "uid-1", authUid = null))
        assertTrue(AccountPresence.isSignedIn(cachedUid = "uid-1", authUid = "uid-1"))
        assertFalse(AccountPresence.isSignedIn(cachedUid = null, authUid = null))
    }

    @Test
    fun `the cycle report names what a pull kept and superseded`() {
        val summary = SyncReport.summary(
            listOf(
                com.voicechat.assistant.sync.PullReport(
                    collection = SyncCollection.CHATS,
                    mode = ConversationMode.ASSISTANT,
                    applied = 2,
                    keptLocal = 1,
                    supersededLocal = 3,
                    tombstones = 1,
                ),
                com.voicechat.assistant.sync.PullReport(
                    collection = SyncCollection.MEMORY,
                    mode = ConversationMode.SPANISH_TUTOR,
                    applied = 4,
                ),
            ),
        )
        assertTrue(summary.contains("chats/assistant applied=2 kept=1 superseded=3 tombstones=1"))
        assertTrue(summary.contains("memory/spanish_tutor applied=4"))
    }

    private fun fact(
        id: String,
        updatedAt: Long,
        pinned: Boolean = false,
        deleted: Boolean = false,
        lastUsedAt: Long = 0,
        useCount: Int = 0,
    ) = MemoryFactEntity(
        id = id,
        kind = "NOTE",
        subject = id,
        text = "t",
        pinned = pinned,
        createdAt = updatedAt,
        updatedAt = updatedAt,
        lastUsedAt = lastUsedAt,
        useCount = useCount,
        deleted = deleted,
    )

    @Test
    fun `eviction never chooses a tombstone or a pinned fact`() {
        val rows = listOf(
            fact("gone", updatedAt = 1, deleted = true),
            fact("pinned", updatedAt = 2, pinned = true),
            fact("live-old", updatedAt = 3),
            fact("live-new", updatedAt = 4),
        )
        val chosen = MemoryEviction.choose(rows, excess = 1)
        assertEquals(listOf("live-old"), chosen.map { it.id })
    }

    @Test
    fun `eviction picks the least used live facts first`() {
        val rows = listOf(
            fact("used-recently", updatedAt = 1, lastUsedAt = 900, useCount = 9),
            fact("never-used", updatedAt = 5, lastUsedAt = 0, useCount = 0),
            fact("used-once", updatedAt = 2, lastUsedAt = 100, useCount = 1),
        )
        assertEquals(
            listOf("never-used", "used-once"),
            MemoryEviction.choose(rows, excess = 2).map { it.id },
        )
    }

    @Test
    fun `nothing is evicted below the cap`() {
        assertTrue(MemoryEviction.choose(listOf(fact("a", 1), fact("b", 2)), excess = 0).isEmpty())
    }
}
