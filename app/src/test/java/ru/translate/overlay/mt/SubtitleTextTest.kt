package ru.translate.overlay.mt

import org.junit.Assert.*
import org.junit.Test
import ru.translate.overlay.asr.HallucinationFilter

class SubtitleTextTest {
    @Test fun noSpaceAfterPunctuation() {
        val text = "「今日は晴れ。」明日は雨。"
        assertEquals(listOf("「今日は晴れ。」", "明日は雨。"), TextSplitter.split(text))
        assertEquals(2, TextSplitter.lastSentenceBoundary("好。现在出发"))
        assertEquals(0, TextSplitter.lastSentenceBoundary("The price is 3.14 dollars"))
    }

    @Test fun keepUnfinishedTail() {
        val text = "今天的天气很好我们出去走走"
        val end = TextSplitter.forcedBoundary(text, 6800L)
        assertTrue(end in 1 until text.length)
        assertEquals(0, TextSplitter.forcedBoundary(text, 1000L))
        val english = "Yesterday my friend went shopping"
        assertEquals(0, TextSplitter.forcedBoundary(english, 2600L))
    }

    @Test fun longUnspacedTextIsPreserved() {
        val text = "日".repeat(179) + "🙂" + "本".repeat(215)
        val parts = TextSplitter.split(text)
        assertTrue(parts.all { it.length <= 180 && !it.last().isHighSurrogate() })
        assertEquals(text, parts.joinToString(""))
    }

    @Test fun doNotDiscardRealSpeech() {
        for (line in listOf("Thanks for watching my bag while I was out.", "好", "好。")) {
            assertEquals(HallucinationFilter.Verdict.Accept, HallucinationFilter.check(line, 0))
        }
        assertTrue(HallucinationFilter.check("Thanks for watching!", 0) is HallucinationFilter.Verdict.Suspect)
        assertTrue(HallucinationFilter.check("Thanks for watching!", 1000, 0) is HallucinationFilter.Verdict.Reject)
        assertEquals(HallucinationFilter.Verdict.Accept, HallucinationFilter.check("Thanks for watching!", 1000, 900))
    }
}
