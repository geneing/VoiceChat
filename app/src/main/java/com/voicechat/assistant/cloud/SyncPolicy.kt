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

/**
 * Whether a local write should be queued for upload right now.
 *
 * A signed-out or unconfigured install must behave exactly like the app before
 * cloud sync existed: every write is still stamped locally, but nothing is put in
 * the queue, because nothing would ever drain it and the queue would grow to its
 * cap. What was written meanwhile is picked up by the seed step on the next
 * sign-in ([SyncSeed]).
 */
object SyncGate {

    fun shouldQueue(configured: Boolean, signedIn: Boolean): Boolean = configured && signedIn
}

/**
 * The signed-in state used for scheduling. `cached` is the account the auth
 * listener last reported, `authUid` is what Firebase holds right now: the
 * listener runs a moment after sign-in and after a cold start, so a worker that
 * only looked at `cached` would report "signed out" and return success instead of
 * retrying a failed first sync.
 */
object AccountPresence {

    fun isSignedIn(cachedUid: String?, authUid: String?): Boolean =
        cachedUid != null || authUid != null
}

/**
 * Decides whether signing in needs an explicit confirmation before the local
 * library is uploaded.
 *
 * The seed is per account, so signing into a *different* account uploads this
 * device's chats and memory into it. That is the right behaviour for a backup, but
 * it must never happen silently: the user is told which account will receive the
 * data and confirms it. The first account this device ever uses needs no prompt —
 * there is nothing to leak from a previous account.
 */
object AccountSwitch {

    fun needsConfirmation(lastUid: String?, uid: String): Boolean =
        !lastUid.isNullOrBlank() && lastUid != uid
}

/**
 * The seed: the first cycle for an account uploads everything this device already
 * has, and a later sign-in re-uploads whatever was written while signed out.
 *
 * `cursor` is the newest local `updatedAt` already seeded for this account (0 for
 * a new account). The row walk itself lives in [SyncSeeder], which pages forward
 * from that cursor. Settings the account has never seen are queued as well,
 * because their local stamps may predate the cursor.
 */
object SyncSeed {

    fun settingsToQueue(
        localSnapshot: Map<String, String>,
        stamps: Map<String, com.voicechat.assistant.sync.PreferenceValue>,
        accountFields: Set<String>,
        cursor: Long,
    ): Map<String, String> = localSnapshot.filter { (wire, _) ->
        val stamp = stamps[wire]?.t ?: 0L
        stamp > cursor || wire !in accountFields
    }
}

/**
 * One log line per cycle instead of silence: the pull already counts what it
 * applied, what it kept and what it superseded, and phase 3 turns these numbers
 * into a screen.
 */
object SyncReport {

    fun summary(reports: List<com.voicechat.assistant.sync.PullReport>): String =
        reports.joinToString("; ") { report ->
            val name = "${report.collection.wire}/${com.voicechat.assistant.sync.SyncPaths.modeKey(report.mode)}"
            "$name applied=${report.applied} kept=${report.keptLocal} " +
                "superseded=${report.supersededLocal} tombstones=${report.tombstones}"
        }
}
