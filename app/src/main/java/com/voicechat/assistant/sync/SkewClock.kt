package com.voicechat.assistant.sync

/**
 * The clock every local edit is stamped with.
 *
 * Two phones rarely agree on the time. A device whose clock runs five minutes
 * behind loses every conflict it should win: its edit is stamped earlier than a
 * change another device made before it, so last-write-wins throws the newer
 * intent away. The estimator watches the timestamps of the records it pulls and,
 * when the server holds something newer than this device's clock, remembers the
 * difference and applies it to later edits.
 *
 * Rules:
 *
 * - The offset only ever moves forward. A device that runs ahead needs no
 *   correction: it wins ties it possibly should not, but the server's write time
 *   is the tie-break for server-side versions and the device id is the final one,
 *   so both devices still converge.
 * - A suggestion larger than [maxOffsetMs] is treated as a poisoned document,
 *   not as real skew, because adopting it would push every future edit years into
 *   the future.
 * - The device clock is still the base, so a phone that is fixed by NTP drifts
 *   back over time instead of keeping a permanent correction. Nothing here is
 *   persisted: it is learned again from the first pull.
 */
class SkewClock(
    private val deviceClock: () -> Long = System::currentTimeMillis,
    private val maxOffsetMs: Long = DEFAULT_MAX_OFFSET_MS,
) {

    companion object {
        /** A day of skew is nonsense as a correction; anything larger is discarded. */
        const val DEFAULT_MAX_OFFSET_MS = 24L * 60 * 60 * 1000
    }

    var offsetMs: Long = 0L
        private set

    /** The stamp to write on a local change. */
    fun now(): Long = deviceClock() + offsetMs

    /**
     * Folds a timestamp seen on the server into the offset.
     * Returns the offset in force afterwards; callers use it only for logging.
     */
    fun observe(remoteUpdatedAt: Long): Long {
        val suggested = remoteUpdatedAt - deviceClock()
        if (suggested <= offsetMs) return offsetMs
        if (suggested > maxOffsetMs) return offsetMs
        offsetMs = suggested
        return offsetMs
    }

    fun reset() {
        offsetMs = 0L
    }
}
