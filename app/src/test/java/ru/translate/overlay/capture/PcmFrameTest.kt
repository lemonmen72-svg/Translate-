package ru.translate.overlay.capture

import org.junit.Assert.assertEquals
import org.junit.Test

class PcmFrameTest {
    @Test fun longSilenceIsBoundedButSpeechAndEndpointAreKept() {
        val idle = QuietFrames()
        val silence = ShortArray(512) { if (it % 2 == 0) 1 else -1 }
        assertEquals(6, (1..2000).count { idle.keep(silence) })
        for (amplitude in listOf(2, -2, 32767, -32768)) {
            val signal = ShortArray(512)
            signal[511] = amplitude.toShort()
            assertEquals(true, idle.keep(signal))
            assertEquals(112, (1..2000).count { idle.keep(silence) })
        }
    }
    @Test fun shortPausesAreNeverCompressed() {
        val idle = QuietFrames()
        repeat(5) {
            assertEquals(true, idle.keep(shortArrayOf(3)))
            repeat(95) { assertEquals(true, idle.keep(ShortArray(512))) }
        }
    }
    @Test
    fun frameKeepsItsOwnSamplesAndClock() {
        val pcm = shortArrayOf(-16384, 16384)
        val frame = pcmFrame(pcm, 17L, 555L)
        pcm.fill(0)
        assertEquals(17L, frame.sequence)
        assertEquals(555L, frame.capturedAtMs)
        assertEquals(-0.5f, frame.samples.first(), 0f)
        assertEquals(0.5f, frame.rms, 0f)
    }

    @Test
    fun silenceAndFullScaleAreDistinguishable() {
        assertEquals(0f, pcmFrame(ShortArray(512), 0L, 0L).rms, 0f)
        assertEquals(1f, pcmFrame(shortArrayOf(Short.MIN_VALUE), 1L, 32L).rms, 0f)
    }
}
