package ru.translate.overlay.core

import org.junit.Assert.*
import org.junit.Test
import ru.translate.overlay.speaker.TimedSpeech

class TimedSpeechTest {
    @Test fun delayedCommitKeepsNextSpeaker() {
        val buffer = TimedSpeech(1_000, 3)
        buffer.append(FloatArray(900) { 0.1f })
        buffer.append(FloatArray(1100) { 0.7f })
        assertArrayEquals(FloatArray(900) { 0.1f }, buffer.segment(0, 900), 0f)
        assertArrayEquals(FloatArray(1100) { 0.7f }, buffer.segment(900, 2000), 0f)
    }

    @Test fun overwrittenAndFutureAudioAreExcluded() {
        val buffer = TimedSpeech(1_000, 1)
        buffer.append(FloatArray(1300) { it.toFloat() })
        assertNull(buffer.segment(0, 300))
        assertNull(buffer.segment(1350, 2000))
        assertNull(buffer.segment(301, 301))
        assertArrayEquals(FloatArray(1000) { (300+it).toFloat() }, buffer.segment(100, 1450), 0f)
    }
}
