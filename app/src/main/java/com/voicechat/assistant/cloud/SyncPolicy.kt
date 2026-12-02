package com.voicechat.assistant.cloud

import com.voicechat.assistant.sync.SyncCollection
import com.voicechat.assistant.tutor.ConversationMode

/** One collection to pull for one mode (null for the account-level collections). */
data class PullTarget(val collection: SyncCollection, val mode: ConversationMode? = null)

/**
 * What a sync cycle touches, in order.
 *
 * Settings and the tutor record are single documents with their own merge, so
 * they are separate steps; the three record collections exist once per mode and
 * the two modes never read each other's documents. The order matters: chats
 * before messages, so a message's parent row exists locally when the message is
 * written.
 */
data class SyncCyclePlan(
    val pullSettings: Boolean,
    val pullProgress: Boolean,
    val targets: List<PullTarget>,
)

object SyncPlan {

    val recordCollections: List<SyncCollection> = listOf(
        SyncCollection.CHATS,
        SyncCollection.MESSAGES,
        SyncCollection.MEMORY,
    )

    fun cycle(): SyncCyclePlan = SyncCyclePlan(
        pullSettings = true,
        pullProgress = true,
        targets = ConversationMode.entries.flatMap { mode ->
            recordCollections.map { PullTarget(it, mode) }
        },
    )

    /** A signed-out or unconfigured build does nothing at all: no Firestore traffic. */
    fun cycle(configured: Boolean, signedIn: Boolean): SyncCyclePlan =
        if (configured && signedIn) cycle() else SyncCyclePlan(false, false, emptyList())

    /** The collections of one mode, used when a listener delivers a change. */
    fun modeTargets(mode: ConversationMode): List<PullTarget> =
        recordCollections.map { PullTarget(it, mode) }
}

/**
 * When the sync layer is allowed to run. Pure so the decision can be tested
 * without WorkManager, Firebase or a clock.
 *
 * Rules:
 *
 * - Nothing runs until a build is configured *and* an account is signed in.
 * - Opening the app syncs immediately, because a cold start is when stale data is
 *   most visible.
 * - Coming back to the foreground at most every [FOREGROUND_MIN_INTERVAL_MS]: a
 *   phone that is switched on and off all day must not sync twenty times.
 * - A network becoming available always syncs, unless a cycle is already in
 *   flight: that is the case the user notices (a dead zone followed by signal).
 * - A one-shot worker is only enqueued for a signed-in build.
 */
object SyncScheduling {

    const val FOREGROUND_MIN_INTERVAL_MS = 5 * 60 * 1000L
    const val PERIODIC_HOURS = 6L
    const val PERIODIC_FLEX_HOURS = 1L
    const val RETRY_BACKOFF_SECONDS = 30L
    const val MAX_BACKOFF_SECONDS = 60L * 60
    const val DEBOUNCE_SECONDS = 20L

    fun shouldSyncOnStart(configured: Boolean, signedIn: Boolean): Boolean = configured && signedIn

    fun shouldSyncOnForeground(
        configured: Boolean,
        signedIn: Boolean,
        lastSyncAt: Long,
        now: Long,
        inFlight: Boolean,
    ): Boolean {
        if (!configured || !signedIn || inFlight) return false
        return now - lastSyncAt >= FOREGROUND_MIN_INTERVAL_MS
    }

    fun shouldSyncOnNetwork(configured: Boolean, signedIn: Boolean, inFlight: Boolean): Boolean =
        configured && signedIn && !inFlight

    fun shouldEnqueueNow(configured: Boolean, signedIn: Boolean): Boolean = configured && signedIn
}

/** What a worker run means; [SyncWorker] maps this to WorkManager's result. */
enum class WorkerOutcome {
    /** Nothing to do, or the cycle finished. Never retried. */
    SUCCESS,

    /** A retryable failure (network, a busy server): retry with backoff. */
    RETRY,

    /** A failure a retry cannot fix (signed out, rules rejected, misconfigured). */
    GIVE_UP,
}

object SyncWorkerPolicy {

    fun decide(
        configured: Boolean,
        signedIn: Boolean,
        error: String? = null,
        retryable: Boolean = false,
    ): WorkerOutcome = when {
        !configured -> WorkerOutcome.SUCCESS
        !signedIn -> WorkerOutcome.SUCCESS
        error == null -> WorkerOutcome.SUCCESS
        retryable -> WorkerOutcome.RETRY
        else -> WorkerOutcome.GIVE_UP
    }
}
