package ru.translate.overlay.mt

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class TranslationQualityTest {
    private fun translate(text: String, result: String, pair: String = "en-ru") = runBlocking {
        TranslationQuality.translate(text, listOf(pair), false) { _, _ -> Decoded(result) }
    }

    @Test fun standaloneRepliesDoNotDropNo() = runBlocking {
        val result = TranslationQuality.translate("Yes. No! Maybe.", listOf("en-ru"), false) { _, _ ->
            error("Однозначному ответу декодер не нужен")
        }
        assertEquals("Да. Нет! Может быть.", result.text)
        assertNull(result.warning)
        assertEquals("Нет проблем.", translate("No problem.", "Нет проблем.").text)
    }

    @Test fun pivotPreservesTwoSentencesAndSpeakerContext() = runBlocking {
        val visited = mutableListOf<String>()
        val result = TranslationQuality.translate("我叫小明，他是我的朋友。", listOf("zh-en", "en-ru"), false) { i, part ->
            visited += "$i $part"
            Decoded(when (part) {
                "我叫小明，他是我的朋友。" -> "My name is Ming. He's my friend."
                "My name is Ming." -> "Меня зовут Минг."
                "He's my friend." -> "Он мой друг."
                else -> error(part)
            })
        }
        assertEquals(3, visited.size)
        assertEquals("Меня зовут Минг. Он мой друг.", result.text)
        assertNull(result.warning)
    }

    @Test fun englishGlossaryIsOptionalAndUsesContext() = runBlocking {
        suspend fun input(s: String, enabled: Boolean) = TranslationQuality.translate(
            s, listOf("en-ru"), enabled,
        ) { _, part -> Decoded(part) }.text
        val s = "The party is waiting at the dungeon entrance."
        assertEquals(s, input(s, false))
        assertEquals(s.replace("party", "team"), input(s, true))
        val real = "A birthday party in the dungeon."
        assertEquals(real, input(real, true))
        val bank = "На правильном берегу."
        assertEquals("На правом берегу.", translate("On the right bank of the river.", bank).text)
        assertEquals(bank, translate("On the right bank.", bank).text)
    }

    @Test fun japaneseProhibitionSurvivesOneRetry() = runBlocking {
        val visits = mutableListOf<String>()
        val result = TranslationQuality.translate("待って、撃たないで！", listOf("ja-ru"), false) { _, s ->
            visits += s
            Decoded(if (s == "撃たないで！") "Не стреляйте!" else "Стой, стой, стой, стой!")
        }
        assertEquals(listOf("待って、撃たないで！", "撃たないで！"), visits)
        assertEquals("Подождите! Не стреляйте!", result.text)
        assertNull(result.warning)
    }

    @Test fun failedRetryKeepsOriginalAndRaisesWarning() = runBlocking {
        val source = "待って、撃たないで！"
        var calls = 0
        val result = TranslationQuality.translate(source, listOf("ja-ru"), false) { _, _ ->
            calls++
            Decoded("Стреляй!")
        }
        assertEquals(2, calls)
        assertEquals(source, result.text)
        assertNotNull(result.warning)
        assertNotNull(translate("You would never come back.", "Ты вернёшься.").warning)
        assertNull(translate("You would never come back.", "Ты никогда не вернёшься.").warning)
    }

    @Test fun correctTimeOnlyWhenHourAndMinuteAgree() {
        val train = "電車は午後三時半に出発します。"
        val fixed = translate(train, "Поезд отправляется в 3:30.", "ja-ru")
        assertEquals("Поезд отправляется в 15:30.", fixed.text)
        assertNull(fixed.warning)
        assertNotNull(translate(train, "Поезд отправляется в 3:40.", "ja-ru").warning)
        assertEquals("В 0:15.", translate("午前十二時十五分。", "В 12:15.", "ja-ru").text)
        assertEquals("В 12:30.", translate("午後１２時半。", "В 12:30.", "ja-ru").text)
        assertNull(translate("The train departs at 6:45 p.m. from platform 13.",
            "Поезд отправляется в 18:45 с платформы 13.").warning)
        assertNotNull(translate("The train departs at 6:45 p.m. from platform 13.",
            "Поезд отправляется в 18:45 с платформы 15.").warning)
    }

    @Test fun preserveDigitsUnitsNamesAndRareSymbols() {
        assertNull(translate("It costs $3.50, not $35.", "Цена 3,50 долларов, а не 35 долларов.").warning)
        assertNotNull(translate("Code 4821.", "Код 4812.").warning)
        assertNotNull(translate("You have 15 seconds.", "У вас 15 минут.").warning)
        assertEquals("Меня зовут Mei, а не May.",
            translate("My name is Mei, not May.", "Меня зовут Мэй, а не Мэй.").text)
        val tokenizer = SentencePieceUnigram.fromJson("""[["▁",0],["A",0],["猫",0]]""")
        assertEquals(listOf("▁", "A", "🦊", "猫"), tokenizer.encode("Ａ🦊猫"))
    }

    @Test fun originalSentencePieceHandlesContiguousUnknownAndNmtWhitespace() {
        val tokenizer = SentencePieceUnigram.fromJson("""[["▁",0],["A",-1],["猫",-3],["<s>",0]]""")
        assertEquals(listOf("▁", "A", "🦊𠮷", "猫"), tokenizer.encode("Ａ🦊𠮷猫"))
        assertEquals(listOf("▁", "猫", "▁", "A"), tokenizer.encode("\uFEFF猫\u200B\u200FＡ "))
        assertEquals(listOf("▁", "猫", "▁", "A"), tokenizer.encode("猫\u2028A"))
        assertEquals(emptyList<String>(), tokenizer.encode("\u200B\u200F\uFEFF"))
    }

    @Test fun truncationAndBrokenPivotCannotReachVoice() = runBlocking {
        val result = TranslationQuality.translate("你好。", listOf("zh-en", "en-ru"), false) { i, _ ->
            check(i == 0)
            Decoded("Hello", truncated = true)
        }
        assertEquals("你好。", result.text)
        assertNotNull(result.warning)
    }
}
