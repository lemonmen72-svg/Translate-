package ru.translate.overlay.overlay

import org.junit.Assert.*
import org.junit.Test
import ru.translate.overlay.core.Phrase
import ru.translate.overlay.core.Timings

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

    @Test fun noDriftInTwentyMinutesAtNormalPace() {
        for (sync in listOf(true, false)) {
            val queue = CaptionQueue()
            repeat(1_000) { i ->
                val ended = i * 1_200L
                val ready = ended + 750L
                queue.enqueue(Caption(Phrase(i.toLong(), ended, "", "я".repeat(20), Timings(), readyAtMs = ready)))
                val step = queue.poll(ready, sync)
                assertEquals(i.toLong(), step.caption?.phrase?.id)
                assertEquals(0, step.missed)
            }
        }
    }

    private fun phrase(id: Long, time: Long) =
        Phrase(id, time, "Hi", "Привет", Timings(), speaker = "Голос $id")

    @Test fun pairNeedsRoomAndConcurrentSpeechAndPreservesBothLabels() {
        val queue = CaptionQueue()
        queue.enqueue(Caption(phrase(1, 0)))
        assertEquals("Голос 1: Привет", queue.poll(0, true).caption?.label)
        queue.enqueue(Caption(phrase(2, 100)))
        assertNull(queue.poll(100, true) { _, _ -> false }.caption)
        val pair = queue.poll(100, true) { _, _ -> true }
        assertTrue(pair.append)
        assertEquals("Голос 2: Привет", pair.caption?.label)
        queue.enqueue(Caption(phrase(3, 200)))
        assertNull(queue.poll(200, true) { _, _ -> true }.caption)
        assertFalse(queue.poll(3_000, true) { _, _ -> true }.append)
        queue.enqueue(Caption(phrase(4, 3_100)))
        assertFalse(queue.poll(3_100, true) { _, _ -> true }.append)
    }

    @Test fun revisionStaysInPlaceAndShowsOriginalOnDoubt() {
        val queue = CaptionQueue()
        val first = phrase(1, 0)
        queue.enqueue(Caption(first))
        val changed = Caption(first.copy(translatedText = "Постой", warning = "Проверьте смысл", revision = 1))
        queue.revise(changed)
        assertEquals(changed, queue.poll(100, true).caption)
        assertEquals("Hi", changed.original(false))
        assertEquals("", Caption(first).original(false))
        assertEquals("Hi", Caption(first.copy(uncertain = true)).original(false))
        queue.revise(changed)
        assertNull(queue.poll(5_000, true).caption)
    }

    @Test fun collapseDiscardsPendingAndHasNoPlaybackOnExpansion() {
        val queue = CaptionQueue()
        queue.enqueue(Caption(phrase(1, 0)))
        queue.poll(0, true)
        queue.enqueue(Caption(phrase(2, 100)))
        assertEquals(1, queue.collapse(true))
        assertFalse(queue.enqueue(Caption(phrase(3, 200))))
        queue.collapse(false)
        assertNull(queue.poll(300, true).caption)
        assertTrue(queue.enqueue(Caption(phrase(4, 300))))
        assertEquals(4L, queue.poll(300, true).caption?.phrase?.id)
    }

    @Test fun capacityIsNotCountedAsLateAndLiveWindowIsLimited() {
        val queue = CaptionQueue()
        repeat(401) { queue.enqueue(Caption(phrase(it.toLong(), it.toLong()))) }
        val result = queue.poll(400L, false)
        assertEquals(1, result.overflow)
        assertEquals(0, result.missed - result.overflow)
        assertEquals(1L, result.caption?.phrase?.id)
    }

    @Test fun fastDialogueKeepsOrderForTwentyMinutesInPairs() {
        val queue = CaptionQueue()
        val ids = mutableListOf<Long>()
        var due = Long.MAX_VALUE
        var next = 0L
        while (next < 2_000 || due < Long.MAX_VALUE) {
            val arrival = if (next < 2_000) next * 600L + 750L else Long.MAX_VALUE
            val now = minOf(arrival, due)
            if (arrival == now) {
                queue.enqueue(Caption(phrase(next++, arrival - 750L).copy(readyAtMs = arrival)))
            }
            while (true) {
                val step = queue.poll(now, true) { _, _ -> true }
                assertEquals(0, step.missed)
                val shown = step.caption
                if (shown == null) {
                    due = step.delayMs?.let { now + it } ?: Long.MAX_VALUE
                    break
                }
                assertTrue(now - shown.endedAtMs <= 900L)
                ids += checkNotNull(shown.phrase).id
            }
        }
        assertEquals((0L until 2_000L).toList(), ids)
    }
}
