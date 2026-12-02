package com.voicechat.assistant.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The merge rule from `docs/cloud-sync.md`: newest `updatedAt` wins, the server
 * timestamp only breaks a tie between two server versions, a tombstone beats an
 * edit with the same or an older timestamp, and a pending local change is never
 * thrown away on a tie.
 */
class MergeResolverTest {

    @Test
    fun `nothing on either side is a no-op`() {
        val decision = MergeResolver.decide(null, null, localPending = false)
        assertEquals(MergeWinner.NONE, decision.winner)
        assertEquals(MergeReason.NOTHING_TO_DO, decision.reason)
    }

    @Test
    fun `a record only the server has is applied`() {
        val decision = MergeResolver.decide(null, record(updatedAt = 10), localPending = false)
        assertEquals(MergeWinner.REMOTE, decision.winner)
        assertEquals(MergeReason.ONLY_REMOTE, decision.reason)
    }

    @Test
    fun `a missing remote record never deletes a local row`() {
        val decision = MergeResolver.decide(record(updatedAt = 10), null, localPending = false)
        assertEquals(MergeWinner.NONE, decision.winner)
        assertEquals(MergeReason.ONLY_LOCAL_CONFIRMED, decision.reason)
        assertFalse(decision.applyRemote)
    }

    @Test
    fun `a missing remote record keeps a pending local change`() {
        val decision = MergeResolver.decide(record(updatedAt = 10), null, localPending = true)
        assertEquals(MergeWinner.LOCAL, decision.winner)
        assertEquals(MergeReason.ONLY_LOCAL_PENDING, decision.reason)
    }

    @Test
    fun `newer remote wins and supersedes the pending local edit`() {
        val decision = MergeResolver.decide(
            local = record(updatedAt = 100, updatedBy = DEVICE_A),
            remote = record(updatedAt = 500, updatedBy = DEVICE_B),
            localPending = true,
        )
        assertEquals(MergeWinner.REMOTE, decision.winner)
        assertEquals(MergeReason.REMOTE_NEWER, decision.reason)
        assertTrue("a losing pending change must be reported, never dropped silently", decision.dropPendingLocal)
    }

    @Test
    fun `newer local edit wins over an older remote version`() {
        val decision = MergeResolver.decide(
            local = record(updatedAt = 900, updatedBy = DEVICE_A),
            remote = record(updatedAt = 100, updatedBy = DEVICE_B),
            localPending = true,
        )
        assertEquals(MergeWinner.LOCAL, decision.winner)
        assertEquals(MergeReason.LOCAL_NEWER, decision.reason)
        assertFalse(decision.dropPendingLocal)
    }

    @Test
    fun `a device whose clock runs behind loses to the newer remote edit`() {
        // This is the clock-skew case: this phone stamped its edit at 100 while the
        // other phone's clock already read 900. SkewClock.observe corrects the next
        // edit; this edit is correctly the loser.
        val decision = MergeResolver.decide(
            local = record(updatedAt = 100, updatedBy = DEVICE_A),
            remote = record(updatedAt = 900, updatedBy = DEVICE_B),
            localPending = true,
        )
        assertEquals(MergeWinner.REMOTE, decision.winner)
        assertEquals(MergeReason.REMOTE_NEWER, decision.reason)
    }

    @Test
    fun `equal timestamps keep a pending local change`() {
        val decision = MergeResolver.decide(
            local = record(updatedAt = 500, updatedBy = DEVICE_A),
            remote = record(updatedAt = 500, updatedBy = DEVICE_B),
            localPending = true,
        )
        assertEquals(MergeWinner.LOCAL, decision.winner)
        assertEquals(MergeReason.TIE_LOCAL_PENDING, decision.reason)
        assertFalse(decision.dropPendingLocal)
    }

    @Test
    fun `equal timestamps of two confirmed versions are broken by device id`() {
        val a = record(updatedAt = 500, updatedBy = DEVICE_A)
        val b = record(updatedAt = 500, updatedBy = DEVICE_B)
        val first = MergeResolver.decide(a, b, localPending = false)
        val second = MergeResolver.decide(b, a, localPending = false)
        assertEquals(MergeWinner.REMOTE, first.winner)
        assertEquals(MergeWinner.LOCAL, second.winner)
        assertEquals(MergeReason.TIE_DEVICE, first.reason)
    }

    @Test
    fun `identical versions need no write`() {
        val same = record(updatedAt = 500, updatedBy = DEVICE_A)
        val decision = MergeResolver.decide(same, same, localPending = false)
        assertEquals(MergeWinner.NONE, decision.winner)
        assertEquals(MergeReason.IDENTICAL, decision.reason)
    }

    @Test
    fun `server timestamp breaks a tie between two server versions`() {
        val decision = MergeResolver.decide(
            local = record(updatedAt = 500, updatedBy = DEVICE_A, serverTime = 1_000),
            remote = record(updatedAt = 500, updatedBy = DEVICE_A, serverTime = 2_000),
            localPending = false,
        )
        assertEquals(MergeWinner.REMOTE, decision.winner)
        assertEquals(MergeReason.TIE_SERVER_TIME, decision.reason)
    }

    @Test
    fun `a tombstone beats an edit with the same timestamp`() {
        val decision = MergeResolver.decide(
            local = record(updatedAt = 500, updatedBy = DEVICE_A),
            remote = record(updatedAt = 500, updatedBy = DEVICE_B, deleted = true),
            localPending = true,
        )
        assertEquals(MergeWinner.REMOTE, decision.winner)
        assertEquals(MergeReason.TOMBSTONE_NEWER_THAN_EDIT, decision.reason)
        assertTrue(decision.dropPendingLocal)
    }

    @Test
    fun `a newer tombstone deletes a local edit`() {
        val decision = MergeResolver.decide(
            local = record(updatedAt = 100),
            remote = record(updatedAt = 700, deleted = true),
            localPending = false,
        )
        assertEquals(MergeWinner.REMOTE, decision.winner)
        assertEquals(MergeReason.REMOTE_TOMBSTONE, decision.reason)
    }

    @Test
    fun `an edit strictly newer than the tombstone survives`() {
        val decision = MergeResolver.decide(
            local = record(updatedAt = 900),
            remote = record(updatedAt = 700, deleted = true),
            localPending = true,
        )
        assertEquals(MergeWinner.LOCAL, decision.winner)
        assertEquals(MergeReason.EDIT_NEWER_THAN_TOMBSTONE, decision.reason)
    }

    @Test
    fun `a local pending tombstone is kept while it is newer than the remote edit`() {
        val decision = MergeResolver.decide(
            local = record(updatedAt = 900, deleted = true),
            remote = record(updatedAt = 500),
            localPending = true,
        )
        assertEquals(MergeWinner.LOCAL, decision.winner)
        assertEquals(MergeReason.LOCAL_TOMBSTONE, decision.reason)
    }

    @Test
    fun `a remote edit newer than the local tombstone wins`() {
        val decision = MergeResolver.decide(
            local = record(updatedAt = 100, deleted = true),
            remote = record(updatedAt = 500),
            localPending = true,
        )
        assertEquals(MergeWinner.REMOTE, decision.winner)
        assertEquals(MergeReason.REMOTE_NEWER_THAN_LOCAL_TOMBSTONE, decision.reason)
        assertTrue(decision.dropPendingLocal)
    }

    @Test
    fun `two tombstones keep the newest one for the retention window`() {
        val decision = MergeResolver.decide(
            local = record(updatedAt = 100, deleted = true),
            remote = record(updatedAt = 800, deleted = true),
            localPending = false,
        )
        assertEquals(MergeWinner.REMOTE, decision.winner)
        assertEquals(MergeReason.REMOTE_TOMBSTONE, decision.reason)
    }

    @Test
    fun `a newer local tombstone stays queued so the delete travels`() {
        // Both sides are tombstones but this device deleted later: the newer
        // delete must still be uploaded (the retention window moves with it), so
        // the local side wins instead of "nothing to do".
        val decision = MergeResolver.decide(
            local = record(updatedAt = 900, deleted = true),
            remote = record(updatedAt = 100, deleted = true),
            localPending = true,
        )
        assertEquals(MergeWinner.LOCAL, decision.winner)
        assertFalse(decision.applyRemote)
    }
}
