package ru.translate.overlay.core

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class SessionStateTest {
    @Before fun init() = clean()
    @After fun clean() {
        SessionState.reset()
        SessionState.clearHistory()
    }

    private fun phrase(at: Long = 1_000L) = Phrase(
        SessionState.nextPhraseId(), at, "Yes", "Да", Timings(asrMs = 20), readyAtMs = at + 100L,
    )

    @Test fun labelCanArriveBeforeOrAfterTranslationAndSurvivesEdits() {
        val first = phrase()
        val second = phrase().copy(utteranceId = first.id)
        SessionState.updateSpeaker(first.id, "Голос 1", 27)
        SessionState.publish(first)
        SessionState.publish(second)
        assertTrue(SessionState.history.value.all { it.speaker == "Голос 1" })
        SessionState.updateSpeaker(first.id, "Голос 2", 28)
        SessionState.publish(first.copy(translatedText = "Верно"))
        val rows = SessionState.history.value
        assertEquals(listOf(first.id, second.id), rows.map { it.id })
        assertTrue(rows.all { it.speaker == "Голос 2" })
        assertEquals(28L, rows.first().timings.speakerMs)
        assertEquals("Верно", rows.first().translatedText)
        assertEquals(second.id, SessionState.current.value?.id)
        assertEquals(1, SessionState.latency.value.stages["голос"]?.count)
        assertEquals(1, SessionState.latency.value.stages["ASR"]?.count)
    }

    @Test fun shownIsUniqueAndNeverIncludesSilentOrUncertainPhrases() = runBlocking {
        val events = mutableListOf<Phrase>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) { SessionState.shown.collect { events.add(it) } }
        try {
            val first = phrase()
            val silent = phrase().copy(speakable = false)
            val uncertain = phrase().copy(uncertain = true, warning = "Проверьте")
            val hidden = phrase()
            SessionState.publish(first)
            SessionState.captionShown(first, 1_234L)
            SessionState.publish(first.copy(translatedText = "Исправлено"))
            SessionState.updateSpeaker(first.id, "Голос 1")
            SessionState.captionShown(first, 5_000L)
            assertEquals(234L, SessionState.captionLagMs.value)
            assertEquals(134L, SessionState.latency.value.stages["ожидание показа"]?.median)
            for (p in listOf(silent, uncertain, hidden)) {
                SessionState.publish(p, historyOnly = p == hidden)
                SessionState.captionShown(p, 1_245L)
            }
            SessionState.setStage(Stage.Stopping)
            val last = phrase()
            SessionState.publish(last)
            SessionState.captionShown(last, 1_250L)
            yield()
            assertEquals(listOf(first.id), events.map { it.id })
            assertEquals(5, SessionState.history.value.size)
            assertEquals(3, SessionState.latency.value.stages["до показа"]?.count)
            assertEquals(uncertain.id, SessionState.current.value?.id)
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test fun separateLossesAndNormalShutdown() {
        SessionState.noteAudioLost(32)
        SessionState.noteDropped()
        SessionState.noteSegmentDropped()
        SessionState.noteSkipped()
        SessionState.noteTranslationError()
        SessionState.noteLate(3)
        SessionState.noteHidden(2)
        SessionState.noteSpeechLate()
        repeat(33) { SessionState.publish(phrase()) }
        val expected = Losses(audioMs = 32, segments = 1, utterances = 1, filtered = 1,
            translationErrors = 1, overlayEvents = 1, late = 3, hidden = 2, speechLate = 1)
        assertEquals(expected, SessionState.losses.value)
        SessionState.finish(null)
        assertEquals(expected, SessionState.losses.value)
        SessionState.reset()
        assertEquals(Losses(), SessionState.losses.value)
        assertEquals(33, SessionState.history.value.size)
    }

    @Test fun windowUsesNearestRankAndExpiresOldMeasurements() {
        repeat(20) { i ->
            SessionState.publish(phrase().copy(timings = Timings(asrMs = (i + 1L) * 2)))
        }
        assertEquals(Percentiles(21, 38, 20), SessionState.latency.value.stages["ASR"])
        SessionState.publish(phrase(at = 181_001L))
        assertEquals(Percentiles(20, 20, 1), SessionState.latency.value.stages["ASR"])
    }

    @Test fun stopCannotBeOverriddenByOldWorker() {
        SessionState.setStage(Stage.Stopping)
        SessionState.setStage(Stage.Recognizing)
        assertEquals(Stage.Stopping, SessionState.stage.value)
        SessionState.finish("Нет доступа к аудио")
        assertEquals(Stage.Error("Нет доступа к аудио"), SessionState.stage.value)
        SessionState.reset()
        assertEquals(Stage.Idle, SessionState.stage.value)
    }

    @Test fun countMissingFramesAndRecoverFromSilence() {
        val meter = AudioMonitor()
        meter.captured(0L, 0f)
        meter.received(0)
        meter.captured(768L, 0f)
        meter.received(24)
        assertEquals(736L, SessionState.audioLostMs.value)
        meter.captured(5100L, 0f)
        assertTrue(SessionState.noSignal.value)
        meter.captured(5500L, 0.1f)
        assertFalse(SessionState.noSignal.value)
        assertTrue(SessionState.audioLevel.value > 0)
        meter.received(25)
        assertEquals(736L, SessionState.audioLostMs.value)
    }
}
