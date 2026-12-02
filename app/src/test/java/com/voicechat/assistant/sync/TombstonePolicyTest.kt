package com.voicechat.assistant.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TombstonePolicyTest {

    private val day = 24L * 60 * 60 * 1000
    private val deletedAt = 100 * day
    private val shortlyAfter = deletedAt + day
    private val policy = TombstonePolicy()

    private fun tombstone(at: Long = deletedAt) =
        VersionStamp(updatedAt = at, updatedBy = DEVICE_A, deleted = true)

    @Test
    fun `a live record is never purged`() {
        assertFalse(
            policy.shouldPurge(VersionStamp(deletedAt, DEVICE_A, deleted = false), emptyList(), shortlyAfter),
        )
    }

    @Test
    fun `a tombstone with no other device is purged`() {
        assertTrue(policy.shouldPurge(tombstone(), emptyList(), shortlyAfter))
    }

    @Test
    fun `a device that has not synced since the delete keeps the tombstone alive`() {
        val devices = listOf(
            DevicePresence(DEVICE_A, registeredAt = 1 * day, lastSeenAt = 200 * day),
            DevicePresence(DEVICE_B, registeredAt = 1 * day, lastSeenAt = 50 * day),
        )
        assertFalse(
            "device-b would resurrect the record from its local copy",
            policy.shouldPurge(tombstone(), devices, shortlyAfter),
        )
    }

    @Test
    fun `a device that synced after the delete lets the tombstone go`() {
        val devices = listOf(
            DevicePresence(DEVICE_A, registeredAt = 1 * day, lastSeenAt = 200 * day),
            DevicePresence(DEVICE_B, registeredAt = 1 * day, lastSeenAt = 101 * day),
        )
        assertTrue(policy.shouldPurge(tombstone(), devices, shortlyAfter))
    }

    @Test
    fun `a device that synced in the same instant has seen the delete`() {
        val devices = listOf(DevicePresence(DEVICE_B, registeredAt = 1 * day, lastSeenAt = deletedAt))
        assertTrue(policy.shouldPurge(tombstone(), devices, shortlyAfter))
    }

    @Test
    fun `the device that made the delete does not witness its own tombstone`() {
        val devices = listOf(DevicePresence(DEVICE_A, registeredAt = 1 * day, lastSeenAt = 1 * day))
        assertTrue(policy.shouldPurge(tombstone(), devices, shortlyAfter))
    }

    @Test
    fun `a device registered after the delete does not need to see it`() {
        val devices = listOf(
            DevicePresence(DEVICE_A, registeredAt = 1 * day, lastSeenAt = 200 * day),
            DevicePresence("new-phone", registeredAt = 150 * day, lastSeenAt = 150 * day),
        )
        assertTrue(policy.shouldPurge(tombstone(), devices, shortlyAfter))
    }

    @Test
    fun `the ninety day backstop releases a tombstone nobody has claimed`() {
        val devices = listOf(DevicePresence(DEVICE_B, registeredAt = 1 * day, lastSeenAt = 2 * day))
        assertTrue(policy.shouldPurge(tombstone(), devices, deletedAt + 91 * day))
    }

    @Test
    fun `a fresh tombstone survives inside the window`() {
        val devices = listOf(DevicePresence(DEVICE_B, registeredAt = 1 * day, lastSeenAt = 2 * day))
        assertFalse(policy.shouldPurge(tombstone(), devices, deletedAt + 89 * day))
    }

    @Test
    fun `the witness rule compares server times, not a client clock`() {
        // A device's lastSeenAt is a server timestamp. A tombstone whose client
        // clock says 200 days but whose server write was a moment ago must be
        // compared on the server time, or the rule is meaningless.
        val deletedAt = 100 * day
        val serverDeletedAt = deletedAt + 5 * day
        val tombstone = VersionStamp(
            updatedAt = deletedAt,
            updatedBy = DEVICE_A,
            deleted = true,
            serverTime = serverDeletedAt,
        )
        val unseen = listOf(DevicePresence(DEVICE_B, registeredAt = 1, lastSeenAt = deletedAt))
        assertFalse(
            "device-b last synced before the server-side delete",
            policy.shouldPurge(tombstone, unseen, now = deletedAt + 6 * day),
        )
        val seen = listOf(DevicePresence(DEVICE_B, registeredAt = 1, lastSeenAt = serverDeletedAt))
        assertTrue(policy.shouldPurge(tombstone, seen, now = deletedAt + 6 * day))
    }

    @Test
    fun `the retention window is configurable and asserted`() {
        assertEquals(90L * day, TombstonePolicy.DEFAULT_RETAIN_MS)
        val short = TombstonePolicy(retainMs = day)
        val devices = listOf(DevicePresence(DEVICE_B, registeredAt = 1 * day, lastSeenAt = 2 * day))
        assertTrue(short.shouldPurge(tombstone(), devices, deletedAt + 2 * day))
        assertFalse(short.shouldPurge(tombstone(), devices, deletedAt + day / 2))
    }
}
