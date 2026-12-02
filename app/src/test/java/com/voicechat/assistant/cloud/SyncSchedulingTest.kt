package com.voicechat.assistant.cloud

import com.voicechat.assistant.sync.SyncCollection
import com.voicechat.assistant.tutor.ConversationMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * When sync is allowed to run, and what a worker run means. Pure decisions, so
 * the schedule is testable without WorkManager, a network or a clock.
 */
class SyncSchedulingTest {

    private val now = 1_700_000_000_000

    @Test
    fun `a configured, signed-in build syncs on start`() {
        assertTrue(SyncScheduling.shouldSyncOnStart(configured = true, signedIn = true))
    }

    @Test
    fun `signed out or unconfigured does nothing at all`() {
        assertFalse(SyncScheduling.shouldSyncOnStart(configured = false, signedIn = true))
        assertFalse(SyncScheduling.shouldSyncOnStart(configured = true, signedIn = false))
        assertFalse(SyncScheduling.shouldSyncOnStart(configured = false, signedIn = false))
    }

    @Test
    fun `foreground sync respects the interval`() {
        assertTrue(
            SyncScheduling.shouldSyncOnForeground(
                configured = true,
                signedIn = true,
                lastSyncAt = now - SyncScheduling.FOREGROUND_MIN_INTERVAL_MS - 1,
                now = now,
                inFlight = false,
            ),
        )
        assertFalse(
            SyncScheduling.shouldSyncOnForeground(
                configured = true,
                signedIn = true,
                lastSyncAt = now - 1_000,
                now = now,
                inFlight = false,
            ),
        )
        assertTrue(
            "a device that never synced syncs at once",
            SyncScheduling.shouldSyncOnForeground(
                configured = true,
                signedIn = true,
                lastSyncAt = 0,
                now = now,
                inFlight = false,
            ),
        )
    }

    @Test
    fun `foreground never stacks a second cycle`() {
        assertFalse(
            SyncScheduling.shouldSyncOnForeground(
                configured = true,
                signedIn = true,
                lastSyncAt = 0,
                now = now,
                inFlight = true,
            ),
        )
    }

    @Test
    fun `a network becoming available always syncs, unless one is running`() {
        assertTrue(SyncScheduling.shouldSyncOnNetwork(configured = true, signedIn = true, inFlight = false))
        assertFalse(SyncScheduling.shouldSyncOnNetwork(configured = true, signedIn = true, inFlight = true))
        assertFalse(SyncScheduling.shouldSyncOnNetwork(configured = false, signedIn = true, inFlight = false))
        assertFalse(SyncScheduling.shouldSyncOnNetwork(configured = true, signedIn = false, inFlight = false))
    }

    @Test
    fun `a one-shot upload is only enqueued for a live account`() {
        assertTrue(SyncScheduling.shouldEnqueueNow(configured = true, signedIn = true))
        assertFalse(SyncScheduling.shouldEnqueueNow(configured = true, signedIn = false))
        assertFalse(SyncScheduling.shouldEnqueueNow(configured = false, signedIn = true))
    }

    @Test
    fun `the cycle plan is empty when signed out`() {
        listOf(
            SyncPlan.cycle(configured = false, signedIn = false),
            SyncPlan.cycle(configured = true, signedIn = false),
            SyncPlan.cycle(configured = false, signedIn = true),
        ).forEach { plan ->
            assertFalse(plan.pullSettings)
            assertFalse(plan.pullProgress)
            assertTrue(plan.targets.isEmpty())
        }
    }

    @Test
    fun `the cycle plan covers both modes, chats before messages`() {
        val plan = SyncPlan.cycle(configured = true, signedIn = true)
        assertTrue(plan.pullSettings)
        assertTrue(plan.pullProgress)
        assertEquals(6, plan.targets.size)
        assertEquals(
            listOf(
                ConversationMode.ASSISTANT to SyncCollection.CHATS,
                ConversationMode.ASSISTANT to SyncCollection.MESSAGES,
                ConversationMode.ASSISTANT to SyncCollection.MEMORY,
                ConversationMode.SPANISH_TUTOR to SyncCollection.CHATS,
                ConversationMode.SPANISH_TUTOR to SyncCollection.MESSAGES,
                ConversationMode.SPANISH_TUTOR to SyncCollection.MEMORY,
            ),
            plan.targets.map { it.mode to it.collection },
        )
    }

    @Test
    fun `the worker maps outcomes without retrying what cannot succeed`() {
        assertEquals(
            WorkerOutcome.SUCCESS,
            SyncWorkerPolicy.decide(configured = false, signedIn = true, error = "boom", retryable = true),
        )
        assertEquals(
            WorkerOutcome.SUCCESS,
            SyncWorkerPolicy.decide(configured = true, signedIn = false, error = "boom", retryable = true),
        )
        assertEquals(
            WorkerOutcome.SUCCESS,
            SyncWorkerPolicy.decide(configured = true, signedIn = true, error = null),
        )
        assertEquals(
            WorkerOutcome.RETRY,
            SyncWorkerPolicy.decide(
                configured = true,
                signedIn = true,
                error = "offline",
                retryable = true,
            ),
        )
        assertEquals(
            WorkerOutcome.GIVE_UP,
            SyncWorkerPolicy.decide(
                configured = true,
                signedIn = true,
                error = "permission denied",
                retryable = false,
            ),
        )
    }
}
