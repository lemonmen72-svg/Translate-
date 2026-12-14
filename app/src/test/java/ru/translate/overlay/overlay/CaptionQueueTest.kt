package ru.translate.overlay.overlay

import org.junit.Assert.*
import org.junit.Test

class CaptionQueueTest {
    private fun burst(sync: Boolean): Pair<List<String>, Long> {
        val queue = CaptionQueue()
        val seen = mutableListOf<String>()
        var missed = 0
        var now = 0L
        fun next(): Long? {
            val step = queue.poll(now, sync)
            missed += step.missed
            step.caption?.let { seen.add(it.translated) }
            return step.delayMs
        }
        repeat(10) {
            queue.enqueue(Caption((it + 1).toString(), "", null, 0L))
            next()
        }
        repeat(30) {
            val delay = next()
            if (delay != null) now += delay
        }
        assertEquals(10, seen.size + missed)
        return seen to now
    }

    @Test fun liveModeCatchesUpWithinThreeSeconds() {
        val (shown, time) = burst(true)
        assertEquals("1", shown.first())
        assertEquals("10", shown.last())
        assertTrue(time <= 3000L)
    }

    @Test fun sequentialModeKeepsAllPhrases() {
        val (shown, time) = burst(false)
        assertEquals((1..10).map { it.toString() }, shown)
        assertTrue(time > 3000L)
    }

    @Test fun lateSentencesDoNotFlash() {
        val queue = CaptionQueue()
        queue.enqueue(Caption("Первая", "", null, 0L))
        assertEquals("Первая", queue.poll(5000L, true).caption?.translated)
        queue.enqueue(Caption("Вторая", "", null, 0L))
        assertEquals(749L, queue.poll(5001L, true).delayMs)
        assertEquals("Вторая", queue.poll(5750L, true).caption?.translated)
    }

    @Test fun neverDropOnlyLateCaption() {
        val queue = CaptionQueue()
        queue.enqueue(Caption("Привет", "Hi", null, 0L))
        assertEquals("Привет", queue.poll(5000L, true).caption?.translated)
    }
}
