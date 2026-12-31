package ru.translate.overlay.asr.tiny

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TinyEventsTest {
    @Test fun noEventsWithoutSpeech() {
        assertTrue(TinyEvents.decode(null).isEmpty())
        assertTrue(TinyEvents.decode("[]".toByteArray()).isEmpty())
        assertTrue(TinyEvents.decode("""[{"type":"eou","at":1.02,"p":0.97}]""".toByteArray()).isEmpty())
    }

    @Test fun draftAndCommitHaveIndependentWordTimes() {
        val events = """[
            {"type":"partial","open":[{"text":"Мама","start":0.03,"end":0.5}],
               "tail":[{"text":"тут","start":0.56,"end":1.25}]},
            {"type":"eou","at":1.56,"p":0.99},
            {"type":"commit","words":[{"text":"Мама","start":0.03,"end":0.5},
               {"text":"тут.","start":0.56,"end":1.22}]},
            {"type":"partial","open":[],"tail":[]}
        ]"""
        assertEquals(
            listOf(
                TinyUpdate("Мама тут", false, 30, 1250),
                TinyUpdate("Мама тут.", true, 30, 1220),
                TinyUpdate("", false, 0, 0),
            ),
            TinyEvents.decode(events.toByteArray()),
        )
    }

    @Test fun noDuplicatedSpacesBetweenPiecesOrAcrossNewSentences() {
        val events = """[
            {"type":"commit","words":[{"text":"Здравствуйте","start":0,"end":0.8},
                {"text":"!","join":true,"start":0.8,"end":0.8}]},
            {"type":"commit","words":[]},
            {"type":"partial","open":[],"tail":[{"text":"Дальше","start":1.13,"end":1.8}]}
        ]"""
        assertEquals(
            listOf(TinyUpdate("Здравствуйте!", true, 0, 800), TinyUpdate("Дальше", false, 1130, 1800)),
            TinyEvents.decode(events.toByteArray()),
        )
    }
}
