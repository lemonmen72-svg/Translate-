package ru.translate.overlay.core

import org.junit.Assert.*
import org.junit.Test
import ru.translate.overlay.capture.AudioFrame

class LiveControlsTest {
    @Test fun noDowngradeOnOneRequestThenRecoveryInSteps() {
        val x = AdaptiveWorkload(4)
        fun tick(q: Int) = x.sample(true, ThermalGovernor.Level.NORMAL, q, 0, 0, false)
        tick(2)
        assertTrue(x.optional)
        tick(2)
        assertFalse(x.optional)
        assertEquals(4,x.beams)
        repeat(4) { tick(2) }
        assertEquals(2,x.beams)
        repeat(7) { tick(0) }
        assertEquals(2,x.beams)
        tick(0)
        assertEquals(4,x.beams)
        assertFalse(x.optional)
        repeat(8) { tick(0) }
        assertTrue(x.optional)
    }
    @Test fun respectsPreferencesAndNeverIncreasesWidth() {
        val x = AdaptiveWorkload(1)
        repeat(8) { x.sample(true, ThermalGovernor.Level.SEVERE, 0, 0, 0, false) }
        assertEquals(1,x.beams)
        assertFalse(x.optional)
        x.sample(false, ThermalGovernor.Level.SEVERE, 8, 4000, 900, true)
        assertTrue(x.optional)
    }
    @Test fun aLongPauseOrDroppedUtterancePreventsMerging() {
        fun split(current: Long=8, gap: Long=320, who: String?="А", single: Boolean=false, loss: Boolean=false) =
            FragmentBoundary.breakBefore(7,current,gap,"А",who,single,loss)
        assertFalse(split())
        assertTrue(split(9))
        assertTrue(split(gap=1300))
        assertTrue(split(single=true))
        assertTrue(split(who="Б"))
        assertTrue(split(loss=true))
    }
    @Test fun measuredSpeechExcludesLeadingAndTrailingSilence() {
        val clock = SpeechClock(true)
        repeat(12) {
            val value = if (it in 2..6) 0.1f else 0f
            clock.push(AudioFrame(FloatArray(512){value},it.toLong(),1032L+it*32,value))
        }
        val segment = clock.span(0,384)
        assertEquals(1064L,segment.start)
        assertEquals(1224L,segment.end)
        assertEquals(160L,segment.speechMs)
        assertEquals(160L,segment.endpointMs)
        assertEquals(2560,segment.audio!!.size)
        assertEquals(0L,clock.span(256,384).speechMs)
    }
    @Test fun wordIntervalsSeparateAdjacentSpeakers() {
        val clock = SpeechClock(true)
        repeat(10) { n ->
            clock.push(AudioFrame(FloatArray(512){ if (n<5) 1f else -1f },n.toLong(),2032+n*32L,1f))
        }
        assertTrue(clock.span(0,160).audio!!.all {it==1f})
        assertTrue(clock.span(160,320).audio!!.all {it== -1f})
    }
    @Test fun fullLongContextAfterRingWrap() {
        val clock = SpeechClock(true)
        repeat(1600) { n -> clock.push(AudioFrame(FloatArray(512) { n.toFloat() }, n.toLong(),
            1032+n*32L, 0.1f)) }
        val part = clock.span(200 * 32L, 1600 * 32L)
        assertEquals(7400L, part.start)
        assertEquals(52200L, part.end)
        assertEquals(44800L, part.speechMs)
        val raw = part.audio!!
        assertEquals(1400 * 512, raw.size)
        assertEquals(200f, raw.first())
        assertEquals(1599f, raw.last())
        assertEquals(1500f, raw[1300 * 512])
    }
}
