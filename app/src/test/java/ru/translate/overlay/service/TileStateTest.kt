package ru.translate.overlay.service

import org.junit.Assert.assertEquals
import org.junit.Test
import ru.translate.overlay.core.Stage

class TileStateTest {
    @Test fun idleAndErrorAllowNewConsent() {
        assertEquals(TileMode.OFF, tileMode(Stage.Idle, false, false, false))
        assertEquals(TileMode.RETRY, tileMode(Stage.Error("нет сети"), false, false, false))
        assertEquals(TileAction.START, TileMode.OFF.action)
        assertEquals(TileAction.START, TileMode.RETRY.action)
    }

    @Test fun runningSessionCanBeStoppedEvenDuringLoading() {
        val active = listOf(
            Stage.Loading, Stage.Listening, Stage.Recognizing, Stage.Translating, Stage.Speaking,
            Stage.Throttled("нагрев"), Stage.Skipped("тишина"),
        )
        for (stage in active) {
            assertEquals(TileAction.STOP, tileMode(stage, false, false, false).action)
            assertEquals(TileAction.STOP, tileMode(stage, true, true, true).action)
        }
    }

    @Test fun stoppingConfigurationAndImportPreventNewCapture() {
        assertEquals(TileAction.WAIT, tileMode(Stage.Stopping, false, false, false).action)
        assertEquals(TileAction.WAIT, tileMode(Stage.Idle, false, true, false).action)
        assertEquals(TileAction.WAIT, tileMode(Stage.Idle, true, false, false).action)
        assertEquals(TileAction.WAIT, tileMode(Stage.Error("ошибка"), true, false, true).action)
    }

    @Test fun consentIsNotTreatedAsRecordingAndCannotOverrideAnotherStart() {
        assertEquals(TileMode.CONSENT, tileMode(Stage.Idle, false, false, true))
        assertEquals(TileAction.START, TileMode.CONSENT.action)
        assertEquals(TileMode.BUSY, tileMode(Stage.Idle, false, true, true))
        assertEquals(TileMode.LOADING, tileMode(Stage.Loading, false, false, true))
    }
}
