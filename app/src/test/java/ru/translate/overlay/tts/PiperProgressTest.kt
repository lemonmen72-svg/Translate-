package ru.translate.overlay.tts

import org.junit.Assert.assertEquals
import org.junit.Test

class PiperProgressTest {
    @Test
    fun countsOnlyThisPhrase() {
        assertEquals(0L, playedSince(45_000, 45_000))
        assertEquals(500L, playedSince(45_000, 45_500))
    }

    @Test
    fun handlesBothCounterBoundaries() {
        assertEquals(1L, playedSince(Int.MAX_VALUE, Int.MIN_VALUE))
        assertEquals(10L, playedSince(-8, 2))
    }
}
