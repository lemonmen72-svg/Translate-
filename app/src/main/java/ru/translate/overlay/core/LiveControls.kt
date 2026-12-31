package ru.translate.overlay.core

import ru.translate.overlay.capture.AudioFrame
import ru.translate.overlay.speaker.TimedSpeech

/** Гистерезис нужен, чтобы один долгий перевод не снижал качество всей сессии. */
internal class AdaptiveWorkload(private val preferred: Int) {
    enum class Mode { NORMAL, LIGHT, FAST }
    @Volatile var mode = Mode.NORMAL
        private set
    val optional: Boolean get() = mode == Mode.NORMAL
    val beams: Int get() = if (mode == Mode.FAST) minOf(2, preferred) else preferred
    private var pressure = 0
    private var calm = 0

    // Обновление раз в секунду, включая паузы между фразами.
    @Synchronized
    fun sample(enabled: Boolean, heat: ThermalGovernor.Level, waiting: Int, ageMs: Long,
               processingMs: Long, audioLost: Boolean) {
        if (!enabled) {
            mode = Mode.NORMAL
            calm = 0
            pressure = 0
            return
        }
        val overload = audioLost || waiting >= 2 || ageMs >= 1200 ||
            (waiting > 0 && processingMs >= 850) || heat == ThermalGovernor.Level.SEVERE
        if (overload || heat == ThermalGovernor.Level.MILD) {
            calm = 0
            pressure = if (overload) (pressure + 1).coerceAtMost(12) else 0
            if (pressure >= 6) mode = Mode.FAST
            else if (mode == Mode.NORMAL && (pressure >= 2 || heat != ThermalGovernor.Level.NORMAL))
                mode = Mode.LIGHT
        } else {
            pressure = 0
            if (++calm >= 8) {
                mode = if (mode == Mode.FAST) Mode.LIGHT else Mode.NORMAL
                calm = 0
            }
        }
    }
}

/** Сегмент на шкале времени захвата, включая границы слышимого сигнала. */
internal data class SpeechSpan(
    val start: Long, val end: Long, val speechMs: Long, val endpointMs: Long,
    val audio: FloatArray?,
)

/** Кадры ровно по 32 мс. Часы распознавателя начинаются заново после обрыва. */
internal class SpeechClock(withVoice: Boolean) {
    // Вмещает весь 45-секундный контекст даже у речи без устойчивой границы.
    private val raw = if (withVoice) TimedSpeech(seconds = 48) else null
    private val times = LongArray(48_000 / 32)
    private val active = BooleanArray(times.size)
    private var total = 0L
    val duration get() = total * 32L

    fun push(frame: AudioFrame) {
        val slot = (total % times.size).toInt()
        active[slot] = frame.rms > 0.0007f
        times[slot] = frame.capturedAtMs
        raw?.append(frame.samples)
        total++
    }

    fun span(fromMs: Long, untilMs: Long): SpeechSpan {
        if (total == 0L) return SpeechSpan(0, 0, 0, 0, null)
        val until = (if (untilMs > fromMs) untilMs else duration).coerceIn(1, duration)
        val from = fromMs.coerceIn(0, until - 1)
        val last = (until - 1) / 32
        val first = maxOf(0L, total - times.size, from / 32)
        val newest = times[((total - 1) % times.size).toInt()]
        var left = -1L
        var right = last
        var speech = 0L
        for (frame in first..last) {
            val i = (frame % times.size).toInt()
            if (active[i]) {
                if (left < 0) left = frame
                right = frame
                speech += minOf(until, (frame + 1) * 32) - maxOf(from, frame * 32)
            }
        }
        val a = if (left < 0) minOf(first, last) else left
        val lo = maxOf(from, a * 32)
        val hi = minOf(until, (right + 1) * 32)
        fun stamp(index: Long, offset: Long): Long {
            val end = if (index >= total - times.size) times[(index % times.size).toInt()]
                else newest - (total - index - 1) * 32
            return (end - (index + 1) * 32 + offset).coerceIn(0L, newest)
        }
        val end = stamp(right, hi)
        return SpeechSpan(stamp(a, lo).coerceAtMost(end), end, speech,
            (newest - end).coerceAtLeast(0), raw?.segment(lo, hi))
    }
}

/** Объединение допускается только между соседними репликами непрерывного потока. */
internal object FragmentBoundary {
    fun breakBefore(previous: Long, current: Long, gapMs: Long, previousSpeaker: String?,
                    currentSpeaker: String?, standalone: Boolean, lost: Boolean): Boolean =
        lost || standalone || current != previous + 1 || gapMs > 1200 ||
            (previousSpeaker != null && currentSpeaker != null && previousSpeaker != currentSpeaker)
}

