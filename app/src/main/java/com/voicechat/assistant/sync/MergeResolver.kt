package com.voicechat.assistant.sync

/** Which side of a conflict supplies the stored value. */
enum class MergeWinner { NONE, LOCAL, REMOTE }

/** Why [MergeResolver.decide] picked [MergeDecision.winner]; logged and tested. */
enum class MergeReason {
    NOTHING_TO_DO,
    ONLY_REMOTE,
    ONLY_LOCAL_PENDING,
    ONLY_LOCAL_CONFIRMED,
    REMOTE_TOMBSTONE,
    LOCAL_TOMBSTONE,
    EDIT_NEWER_THAN_TOMBSTONE,
    TOMBSTONE_NEWER_THAN_EDIT,
    REMOTE_NEWER_THAN_LOCAL_TOMBSTONE,
    LOCAL_NEWER,
    REMOTE_NEWER,
    TIE_LOCAL_PENDING,
    TIE_SERVER_TIME,
    TIE_DEVICE,
    IDENTICAL,
}

/**
 * The outcome of comparing one local record with the server's version of it.
 *
 * [dropPendingLocal] is set when a pending local change loses to a newer remote
 * version. The engine removes that outbox entry and counts it, so a pending
 * change is never dropped *silently*: losing is a decision with a reason, not a
 * side effect of a flush that raced the pull.
 */
data class MergeDecision(
    val winner: MergeWinner,
    val reason: MergeReason,
    val dropPendingLocal: Boolean = false,
) {
    val applyRemote: Boolean get() = winner == MergeWinner.REMOTE
}

/**
 * Last-write-wins with tombstones, pure and independent of Firestore.
 *
 * Order of the comparison (see `docs/cloud-sync.md`):
 *
 * 1. A record that exists on one side only is kept; a missing remote record is
 *    never a delete, only a tombstone is.
 * 2. A tombstone beats an edit with the same or an older timestamp. This is the
 *    "zombie" rule: deleting is deliberate, and losing to a one-millisecond tie
 *    would resurrect the record on one device and leave it deleted on the other.
 * 3. Otherwise the newer `updatedAt` wins.
 * 4. On an equal `updatedAt`: the server's write time when both versions came
 *    from the server, then a local change that has not been uploaded yet (it
 *    cannot have lost a race it has not entered), then the device id, so two
 *    devices in the same millisecond still converge.
 */
object MergeResolver {

    fun decide(local: SyncRecord?, remote: SyncRecord?, localPending: Boolean): MergeDecision {
        if (local == null && remote == null) {
            return MergeDecision(MergeWinner.NONE, MergeReason.NOTHING_TO_DO)
        }
        if (local == null) {
            return MergeDecision(MergeWinner.REMOTE, MergeReason.ONLY_REMOTE)
        }
        if (remote == null) {
            return if (localPending) {
                MergeDecision(MergeWinner.LOCAL, MergeReason.ONLY_LOCAL_PENDING)
            } else {
                MergeDecision(MergeWinner.NONE, MergeReason.ONLY_LOCAL_CONFIRMED)
            }
        }

        val l = local.stamp
        val r = remote.stamp

        if (r.deleted) {
            if (l.deleted) {
                // Two tombstones: keep the newer one so the retention window is
                // measured from the latest delete, not the first one. A newer
                // local tombstone is returned as LOCAL, not "nothing to do", so
                // the delete is still uploaded and the window moves.
                return when {
                    r.updatedAt > l.updatedAt || (r.updatedAt == l.updatedAt && isNewerByDevice(r, l)) ->
                        MergeDecision(MergeWinner.REMOTE, MergeReason.REMOTE_TOMBSTONE, localPending)
                    localPending && l.updatedAt > r.updatedAt ->
                        MergeDecision(MergeWinner.LOCAL, MergeReason.LOCAL_TOMBSTONE)
                    else -> MergeDecision(MergeWinner.NONE, MergeReason.IDENTICAL)
                }
            }
            return when {
                r.updatedAt > l.updatedAt ->
                    MergeDecision(MergeWinner.REMOTE, MergeReason.REMOTE_TOMBSTONE, localPending)
                r.updatedAt == l.updatedAt ->
                    MergeDecision(MergeWinner.REMOTE, MergeReason.TOMBSTONE_NEWER_THAN_EDIT, localPending)
                else ->
                    // A strictly newer edit survives a delete. Only a clock that
                    // runs ahead produces this; the edit is kept and uploaded.
                    MergeDecision(MergeWinner.LOCAL, MergeReason.EDIT_NEWER_THAN_TOMBSTONE)
            }
        }

        if (l.deleted) {
            // The local delete has not reached the server yet.
            return when {
                l.updatedAt >= r.updatedAt ->
                    MergeDecision(MergeWinner.LOCAL, MergeReason.LOCAL_TOMBSTONE)
                else ->
                    MergeDecision(
                        MergeWinner.REMOTE,
                        MergeReason.REMOTE_NEWER_THAN_LOCAL_TOMBSTONE,
                        dropPendingLocal = localPending,
                    )
            }
        }

        if (l.updatedAt != r.updatedAt) {
            return if (l.updatedAt > r.updatedAt) {
                MergeDecision(MergeWinner.LOCAL, MergeReason.LOCAL_NEWER)
            } else {
                MergeDecision(MergeWinner.REMOTE, MergeReason.REMOTE_NEWER, localPending)
            }
        }

        // Equal client timestamps from here on.
        val localServer = l.serverTime
        val remoteServer = r.serverTime
        if (localServer != null && remoteServer != null && localServer != remoteServer) {
            return if (localServer > remoteServer) {
                MergeDecision(MergeWinner.LOCAL, MergeReason.TIE_SERVER_TIME)
            } else {
                MergeDecision(MergeWinner.REMOTE, MergeReason.TIE_SERVER_TIME, localPending)
            }
        }
        if (localPending) {
            return MergeDecision(MergeWinner.LOCAL, MergeReason.TIE_LOCAL_PENDING)
        }
        if (l.updatedBy != r.updatedBy) {
            return if (isNewerByDevice(r, l)) {
                MergeDecision(MergeWinner.REMOTE, MergeReason.TIE_DEVICE)
            } else {
                MergeDecision(MergeWinner.LOCAL, MergeReason.TIE_DEVICE)
            }
        }
        return MergeDecision(MergeWinner.NONE, MergeReason.IDENTICAL)
    }

    /** Deterministic tie-break: the lexicographically greater device id wins on both devices. */
    private fun isNewerByDevice(remote: VersionStamp, local: VersionStamp): Boolean =
        remote.updatedBy > local.updatedBy
}

/**
 * A device as seen by the account: when it first signed in and when it last
 * pushed or pulled.
 */
data class DevicePresence(
    val deviceId: String,
    val registeredAt: Long,
    val lastSeenAt: Long,
)

/**
 * When a tombstone may be deleted from the server and the local database.
 *
 * A tombstone exists only so the other devices can learn about the delete.
 * Deleting it too early resurrects the record: a device that was offline during
 * the delete still holds the row and uploads it again into a document that is
 * gone. So a tombstone is purged only when every device that was already
 * registered when the delete happened has synced since, or when the backstop
 * [retainMs] has passed (a device that never comes back must not pin tombstones
 * forever). Devices registered after the delete do not need to see it.
 *
 * The witness comparison *can* use a tombstone's server write time, and a device's
 * `lastSeenAt` is a server timestamp, but a local tombstone has no server time of
 * its own (there is deliberately no column for one), so in practice this compares
 * the deleting device's clock with the other devices' server-stamped last-seen
 * times. That can be skewed by a clock that runs ahead; the [retainMs] backstop is
 * what actually bounds retention.
 */
class TombstonePolicy(
    val retainMs: Long = DEFAULT_RETAIN_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    companion object {
        /** 90 days: long enough for a phone that sat in a drawer over a holiday. */
        const val DEFAULT_RETAIN_MS = 90L * 24 * 60 * 60 * 1000
    }

    fun shouldPurge(
        tombstone: VersionStamp,
        devices: List<DevicePresence>,
        now: Long = clock(),
    ): Boolean {
        if (!tombstone.deleted) return false
        if (now - tombstone.updatedAt >= retainMs) return true
        // Server time when known: a device's lastSeenAt comes from the server.
        val deletedAt = tombstone.serverTime ?: tombstone.updatedAt
        val witnesses = devices.filter {
            it.deviceId != tombstone.updatedBy && it.registeredAt <= deletedAt
        }
        return witnesses.all { it.lastSeenAt >= deletedAt }
    }
}
