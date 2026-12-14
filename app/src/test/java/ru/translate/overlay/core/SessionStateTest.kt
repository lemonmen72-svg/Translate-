package ru.translate.overlay.core

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class SessionStateTest {
    @Before fun init() = SessionState.reset()
    @After fun clean() = SessionState.reset()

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
        meter.accept(0, 0L, 0f)
        meter.accept(24, 768L, 0f)
        assertEquals(736L, SessionState.audioLostMs.value)
        meter.accept(25, 5100L, 0f)
        assertTrue(SessionState.noSignal.value)
        meter.accept(26, 5500L, 0.1f)
        assertFalse(SessionState.noSignal.value)
        assertTrue(SessionState.audioLevel.value > 0)
    }
}
