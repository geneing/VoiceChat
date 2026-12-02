package com.voicechat.assistant.sync

import org.junit.Assert.assertEquals
import org.junit.Test

class SkewClockTest {

    private var deviceNow = 1_000L

    private fun clock() = SkewClock(deviceClock = { deviceNow })

    @Test
    fun `a clock that agrees with the server stamps the raw time`() {
        val clock = clock()
        clock.observe(remoteUpdatedAt = 1_000)
        assertEquals(1_000L, clock.now())
        assertEquals(0L, clock.offsetMs)
    }

    @Test
    fun `a device that runs behind adopts the difference`() {
        val clock = clock()
        clock.observe(remoteUpdatedAt = 1_000 + 300_000)
        assertEquals(300_000L, clock.offsetMs)
        assertEquals(301_000L, clock.now())
    }

    @Test
    fun `the offset only grows so jitter cannot walk it backwards`() {
        val clock = clock()
        clock.observe(remoteUpdatedAt = 1_000 + 300_000)
        clock.observe(remoteUpdatedAt = 1_000 + 100_000)
        assertEquals(300_000L, clock.offsetMs)
    }

    @Test
    fun `a remote timestamp years in the future is treated as poisoned data`() {
        val clock = clock()
        clock.observe(remoteUpdatedAt = 1_000 + 365L * 24 * 60 * 60 * 1000)
        assertEquals("an absurd suggestion must not push every future edit forward", 0, clock.offsetMs)
    }

    @Test
    fun `a device that runs ahead is not corrected backwards`() {
        val clock = clock()
        clock.observe(remoteUpdatedAt = 1_000 - 60_000)
        assertEquals(0L, clock.offsetMs)
        assertEquals(1_000L, clock.now())
    }

    @Test
    fun `reset forgets the learned offset`() {
        val clock = clock()
        clock.observe(remoteUpdatedAt = 1_000 + 60_000)
        clock.reset()
        assertEquals(0L, clock.offsetMs)
        assertEquals(1_000L, clock.now())
    }

    @Test
    fun `observed skew makes the next local edit beat the older remote version`() {
        val clock = clock()
        val remote = record(updatedAt = 400_000, updatedBy = DEVICE_B)
        clock.observe(remote.updatedAt)
        val localEdit = record(updatedAt = clock.now(), updatedBy = DEVICE_A)
        val decision = MergeResolver.decide(localEdit, remote, localPending = true)
        assertEquals(MergeWinner.LOCAL, decision.winner)
    }
}
