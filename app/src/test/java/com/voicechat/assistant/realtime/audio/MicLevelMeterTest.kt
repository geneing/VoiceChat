package com.voicechat.assistant.realtime.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MicLevelMeterTest {

    private fun samples(vararg values: Int): ByteArray {
        val bytes = ByteArray(values.size * 2)
        values.forEachIndexed { index, value ->
            bytes[index * 2] = (value and 0xFF).toByte()
            bytes[index * 2 + 1] = ((value shr 8) and 0xFF).toByte()
        }
        return bytes
    }

    @Test
    fun `silence reads zero`() {
        val meter = MicLevelMeter()
        assertEquals(0f, meter.levelOf(samples(0, 0, 0, 0)))
    }

    @Test
    fun `a loud frame drives the meter towards full scale`() {
        val meter = MicLevelMeter()
        var level = 0f
        repeat(10) { level = meter.levelOf(samples(8_000, -8_000, 8_000, -8_000)) }
        assertTrue("level=$level", level > 0.9f)
    }

    @Test
    fun `a quiet frame stays near zero`() {
        val meter = MicLevelMeter()
        var level = 1f
        repeat(10) { level = meter.levelOf(samples(100, -100, 100, -100)) }
        assertTrue("level=$level", level < 0.05f)
    }

    @Test
    fun `the level is smoothed instead of jumping`() {
        val meter = MicLevelMeter()
        assertEquals(0f, meter.levelOf(samples(0, 0)))
        val first = meter.levelOf(samples(8_000, -8_000))
        val second = meter.levelOf(samples(8_000, -8_000))
        assertTrue("first=$first second=$second", first < second)
        assertTrue(second <= 1f)
    }

    @Test
    fun `an empty buffer keeps the previous level`() {
        val meter = MicLevelMeter()
        repeat(5) { meter.levelOf(samples(8_000, -8_000)) }
        val held = meter.levelOf(ByteArray(0))
        assertTrue(held > 0f)
    }

    @Test
    fun `reset clears the meter`() {
        val meter = MicLevelMeter()
        repeat(5) { meter.levelOf(samples(8_000, -8_000)) }
        meter.reset()
        assertEquals(0f, meter.levelOf(ByteArray(0)))
    }
}
