package ru.translate.overlay.asr

import org.junit.Assert.*
import org.junit.Test
import ru.translate.overlay.asr.StreamingAsr.Update
import ru.translate.overlay.mt.TextSplitter
import ru.translate.overlay.vad.SpeechWindow

/** Сценарии из аудита. Вычисления по входному звуку, без часов устройства и JNI. */
class BoundariesTest {
    private fun StreamingText.step(t: Long, text: String, end: Boolean = false): Update =
        accept(text, emptyArray(), floatArrayOf(), t, end, t)

    @Test fun correctionsKeepDraftIdAndCommitOnce() {
        val asr = StreamingText()
        val a = asr.step(1200, "They say they cannot go.") as Update.Partial
        val b = asr.step(1700, "They say they can go.") as Update.Partial
        val c = asr.step(2200, "They say they can go.", true) as Update.Final
        assertEquals(a.id, b.id)
        assertEquals(b.id, c.id)
        assertEquals(b.text, c.text)
        assertEquals(Update.Nothing, asr.step(2400, ".", true))
        assertTrue((asr.step(3100, "Yes", true) as Update.Final).id > c.id)
    }

    @Test fun priceCanGrowAfterDecimalPoint() {
        val asr = StreamingText()
        assertTrue(asr.step(1000, "The price is 3.") is Update.Partial)
        assertEquals(0, TextSplitter.lastSentenceBoundary("The price is 3."))
        val price = "The price is 3.14 dollars."
        assertEquals(price, (asr.step(1900, price, true) as Update.Final).text)
        assertEquals(listOf("Dr. J. R. Lee paid 3.14.", "OK?"), TextSplitter.split("Dr. J. R. Lee paid 3.14. OK?"))
        assertEquals(listOf("No. 5 is here.", "No."), TextSplitter.split("No. 5 is here. No."))
    }

    @Test fun answersAndNegationStaySeparate() {
        assertEquals(listOf("Yes.", "No.", "Maybe."), TextSplitter.split("Yes. No. Maybe."))
        assertEquals(listOf("My name is Ming.", "He's my friend."), TextSplitter.split("My name is Ming. He's my friend."))
        assertEquals(3, TextSplitter.lastSentenceBoundary("Go!"))
        assertEquals("Да.", TextSplitter.shortAnswerRu(" yes "))
        assertEquals("Нет!", TextSplitter.shortAnswerRu("NO!"))
        assertNull(TextSplitter.shortAnswerRu("No problem!"))
        for (text in listOf("Да", "No", "YES!", "Never.", "Stop!", "нет", "いいえ", "好")) {
            assertTrue(text, TextSplitter.isStandalone(text))
            assertFalse(text, TextSplitter.isIncomplete(text))
        }
        for (text in listOf("I will never", "I want to", "Look at the", "She was", "Мы не")) {
            assertTrue(text, TextSplitter.isIncomplete(text))
        }
    }

    @Test fun noTimeoutDuringStartupAndNoCutAcrossDenial() {
        val asr = StreamingText()
        assertEquals(Update.Nothing, asr.tick(100_000))
        val thought = "I thought you said you would never come back"
        assertTrue(asr.step(101_000, thought) is Update.Partial)
        assertEquals(Update.Nothing, asr.tick(102_528))
        val reply = asr.step(103_360, thought, true) as Update.Final
        assertEquals(thought, reply.text)
        assertFalse(reply.forced)
        assertEquals(0, TextSplitter.forcedBoundary(thought, 2528L))
    }

    @Test fun waitForContinuationOnlyWhileSignalIsActiveAndOnlyOnce() {
        val asr = StreamingText()
        val fragment = "She had never seen a man before"
        assertFalse(asr.confirmEndpoint(true, fragment, 20640L, 20640L))
        assertFalse(asr.confirmEndpoint(false, "$fragment and", 20800L, 20800L))
        assertFalse(asr.confirmEndpoint(true, "$fragment and", 20960L, 20960L))
        assertTrue(asr.confirmEndpoint(true, "$fragment and", 21120L, 21120L))
        assertTrue(asr.confirmEndpoint(true, fragment, 24000L, 22400L))
        assertTrue(asr.confirmEndpoint(true, "No", 24160L, 24160L))
    }

    @Test fun contextResetInsideTokenPreservesWordAndTiming() {
        val asr = StreamingText()
        val a = asr.step(45280, "The engine") as Update.Partial
        assertTrue(asr.atContextLimit(45280))
        asr.checkpoint(45280)
        assertFalse(asr.atContextLimit(46240))
        val b = asr.accept("er came.", arrayOf("er", " came", "."), floatArrayOf(.04f, .32f, .6f),
            46240, true, 46080) as Update.Final
        assertEquals("The engineer came.", b.text)
        assertEquals(a.id, b.id)
        assertEquals(44280L, b.startMs)
        assertEquals(46080L, b.endMs)
        asr.step(92000, "The engine")
        asr.checkpoint(92000)
        val c = asr.accept("started.", arrayOf(" started"), floatArrayOf(.04f),
            93000, true, 93000) as Update.Final
        assertEquals("The engine started.", c.text)
    }

    @Test fun monologueUsesStableWordsAndKeepsRemainingTail() {
        val text = "This is our story about the people who live in the mountains and never stop trying to help us"
        val asr = StreamingText()
        asr.step(640, text)
        asr.step(4500, text)
        val a = asr.tick(7200) as Update.Final
        assertTrue(a.forced)
        assertFalse(TextSplitter.isIncomplete(a.text))
        val b = asr.step(8500, text, true) as Update.Final
        assertEquals(text, a.text + " " + b.text)
        assertTrue(b.id > a.id)
        assertTrue(b.startMs >= a.endMs)
    }

    @Test fun punctuationAndSpacesDoNotDuplicateAlreadyCommittedText() {
        val asr = StreamingText()
        asr.step(1600, "Hello world. We")
        val first = asr.step(2000, "Hello world. We are") as Update.Final
        val last = asr.step(3300, "Hello   world . We are here.", true) as Update.Final
        assertEquals("Hello world.", first.text)
        assertEquals("We are here.", last.text)
    }

    @Test fun tokenTimesKeepTheFollowingVoiceInItsOwnInterval() {
        val asr = StreamingText()
        val tokens = arrayOf(" Hello", ".", " Next", " word")
        fun decode(ms: Long, end: Boolean) = asr.accept(
            "Hello. Next word", tokens, floatArrayOf(.2f, .9f, 1.8f, 2.1f), ms, end, 2230,
        )
        decode(2600, false)
        val a = decode(3000, false) as Update.Final
        val b = decode(3200, true) as Update.Final
        assertEquals(1600L, a.endMs)
        assertEquals(a.endMs, b.startMs)
        assertEquals(2230L, b.endMs)
        assertEquals("Next word", b.text)
        asr.reset()
        val c = asr.step(1100, "Hello.", true) as Update.Final
        assertTrue(c.id > b.id)
        assertEquals(100L, c.startMs)
        assertTrue(c.endMs <= 1100L)
    }

    @Test fun flagRepetitionsWithoutDeletingSpeech() {
        for (text in listOf("Yes. Yes", "Yesterday my friend went shopping. Yesterday my friend went shopping", "好。好。")) {
            assertTrue(text, HallucinationFilter.check(text, 1880, 1600) is HallucinationFilter.Verdict.Suspect)
        }
        assertTrue(HallucinationFilter.check("Спасибо за просмотр!", 1000, 10) is HallucinationFilter.Verdict.Suspect)
        assertEquals(HallucinationFilter.Verdict.Accept, HallucinationFilter.check("Спасибо за просмотр!", 1600, 1120))
    }

    @Test fun overlapOnlyAffectsAdjacentSpeech() {
        val before = "We will turn left at the station."
        val after = "the station and then we go home."
        assertEquals("and then we go home.", WhisperOverlap.clean(before, after, 320L))
        assertEquals(after, WhisperOverlap.clean(before, after, 0L))
        assertEquals("No! Stop!", WhisperOverlap.clean("No.", "No! Stop!", 320L))
        assertEquals("继续", WhisperOverlap.clean("开始工作", "工作继续", 320L))
    }

    @Test fun hardLimitPrefersValleyAndPreservesAudioAtStop() {
        val input = FloatArray(79_872) { if (it in 74_752 until 75_264) 0f else 0.1f }
        val gate = SpeechWindow(5f)
        assertTrue(gate.limitReached(input.size.toLong()))
        val first = gate.take(0L, input, true, false).single()
        assertEquals(75_264, first.samples.size)
        assertTrue(first.forced)
        val last = checkNotNull(gate.finish())
        assertEquals(320L, last.overlapMs)
        assertEquals(input.size, first.samples.size + last.samples.size - 5120)
        assertNull(gate.finish())
        gate.reset()
        assertEquals(0L, gate.take(0L, input, false, false).single().overlapMs)
    }

    @Test fun noUnboundedVadSegmentEvenIfDetectorReturnsLongSpeech() {
        val gate = SpeechWindow(6f)
        val all = FloatArray(16_000 * 31 + 640) { (it % 77).toFloat() }
        val slices = gate.take(0L, all, false, false)
        assertTrue(slices.size >= 6)
        var emitted = 0
        for (s in slices) {
            assertTrue(s.samples.size <= 96_000)
            val overlap = s.overlapMs.toInt() * 16
            assertArrayEquals(all.copyOfRange(emitted - overlap, emitted - overlap + s.samples.size), s.samples, 0f)
            emitted += s.samples.size - overlap
        }
        assertEquals(all.size, emitted)
    }

    @Test fun silenceAfterForcedCutDrainsTailOnlyOnce() {
        val gate = SpeechWindow(5f)
        val input = FloatArray(79_872) { if (it in 74_752 until 75_264) 0f else 0.1f }
        val first = gate.take(0L, input, true, false).single()
        assertNull(gate.afterSilence(input.size + 9_599L))
        val tail = checkNotNull(gate.afterSilence(input.size + 9_600L))
        assertEquals(320L, tail.overlapMs)
        assertEquals(input.size, first.samples.size + tail.samples.size - 5120)
        assertNull(gate.afterSilence(input.size + 18_000L))
        assertNull(gate.finish())
        val loud = FloatArray(input.size) { .1f }
        val second = gate.take(120_000L, loud, true, false).single()
        assertEquals(0L, second.overlapMs)
        assertEquals(loud.size, second.samples.size)
        assertNull(gate.afterSilence(120_000L + loud.size + 9_600L))
    }
}
