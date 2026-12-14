package ru.translate.overlay.capture

import org.junit.Assert.assertEquals
import org.junit.Test

class PcmFrameTest {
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
