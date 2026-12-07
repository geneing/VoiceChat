package com.voicechat.assistant.realtime.audio

import kotlin.math.sqrt

/**
 * Smoothed microphone level shared by the transports that own capture.
 *
 * The WebSocket transport reads PCM itself and the WebRTC audio device module
 * hands captured samples to a callback, so both drive the same waveform meter
 * from 16-bit little-endian mono samples. Pure Kotlin on purpose: the mapping is
 * unit tested without an emulator.
 */
class MicLevelMeter(private val fullScaleRms: Double = FULL_SCALE_RMS) {

    private var smoothed = 0f

    fun reset() {
        smoothed = 0f
    }

    /** RMS of [buffer] normalised to 0..1, low-pass filtered like the recorder. */
    fun levelOf(buffer: ByteArray): Float {
        var sum = 0.0
        var count = 0
        var index = 0
        while (index + 1 < buffer.size) {
            val sample = (buffer[index].toInt() and 0xFF) or (buffer[index + 1].toInt() shl 8)
            val signed = sample.toShort().toInt()
            sum += signed.toDouble() * signed
            count++
            index += 2
        }
        if (count == 0) return smoothed
        val rms = sqrt(sum / count)
        val normalized = (rms / fullScaleRms).coerceIn(0.0, 1.0).toFloat()
        smoothed = smoothed * SMOOTHING_KEEP + normalized * (1f - SMOOTHING_KEEP)
        return smoothed
    }

    companion object {
        /** Ordinary speech peaks well below full scale, so 8000 RMS is "loud". */
        const val FULL_SCALE_RMS = 8_000.0
        private const val SMOOTHING_KEEP = 0.7f
    }
}
