package ru.translate.overlay.mt

import java.nio.FloatBuffer
import kotlin.math.ln
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationBeamSearchTest {
    @Test
    fun earlyStopNeverPicksStalePrefix() {
        val search = BeamSearch(startId = 1, padId = 1, eosId = 0, beams = 4)
        val first = FloatArray(26) { -1000f }
        listOf(.55, .34, .06, .05).forEachIndexed { i, p -> first[i + 2] = ln(p).toFloat() }
        search.advance(FloatBuffer.wrap(first), 26, 26)
        val second = FloatArray(4 * 52) { -1000f }
        repeat(4) { b ->
            val end = if (b == 0) .1 else .99
            val offset = b * 52 + 26
            second[offset] = ln(end).toFloat()
            for (i in 6..25) second[offset + i] = ln((1 - end) / 20).toFloat()
        }
        search.advance(FloatBuffer.wrap(second), 26, 52)
        // Лучший готовый вариант — токен 3 с вероятностью 0,34 × 0,99.
        assertTrue(search.live.isEmpty())
        assertEquals(listOf(3), search.bestTokens())
    }

    @Test
    fun greedySearchSkipsPadBeforeSelectingBest() {
        val search = BeamSearch(startId = 1, padId = 1, eosId = 0, beams = 1)
        search.advance(FloatBuffer.wrap(floatArrayOf(-7f, 4f, 3f)), 3, 3)
        assertEquals(listOf(2), search.bestTokens())
        search.advance(FloatBuffer.wrap(floatArrayOf(9f, 1f, 0f)), 3, 3)
        assertTrue(search.live.isEmpty())
        assertEquals(listOf(2), search.bestTokens())
    }
}
