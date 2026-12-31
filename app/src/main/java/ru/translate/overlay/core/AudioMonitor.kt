package ru.translate.overlay.core

import kotlin.math.log10
import kotlin.math.roundToInt

/** Считаем потери до распознавания по разрывам нумерации 32-мс кадров. */
internal class AudioMonitor {
    private var expected = 0L
    private var lastSound: Long? = null
    private var nextUpdate = 0L
    private var peak = 0f

    // Поток распознавания учитывает переполнение очереди.
    fun received(sequence: Long) {
        if (sequence > expected) SessionState.noteAudioLost((sequence - expected) * 32L)
        expected = sequence + 1
    }

    // Индикатор идёт по времени захвата, даже когда распознаватель занят.
    fun captured(atMs: Long, rms: Float) {
        if (rms > 0.0001f || lastSound == null) lastSound = atMs
        peak = maxOf(peak, rms)
        if (atMs < nextUpdate) return
        val level = (100 + 100 * log10(peak.coerceAtLeast(0.001f)) / 3).roundToInt()
        SessionState.audioMeter(level, atMs - checkNotNull(lastSound) >= 5000L)
        peak = 0f
        nextUpdate = atMs + 200
    }
}
