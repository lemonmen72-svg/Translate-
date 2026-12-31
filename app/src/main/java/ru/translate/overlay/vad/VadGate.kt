package ru.translate.overlay.vad

import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import ru.translate.overlay.capture.AudioCapture

/**
 * Нарезка потока на завершённые фразы по паузам в речи.
 *
 * Главный рычаг субъективной задержки: чем меньше [minSilenceSec], тем быстрее
 * появляется перевод, но тем чаще фраза рвётся на середине. Второе назначение —
 * первая линия защиты от галлюцинаций: в ASR не должно попадать то, что не речь.
 */
class VadGate(
    modelPath: String,
    minSilenceSec: Float,
    maxSpeechSec: Float,
    threshold: Float = 0.5f,
) {

    private val vad = Vad(
        assetManager = null,
        config = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = modelPath,
                threshold = threshold,
                minSilenceDuration = minSilenceSec,
                // Слишком короткие всплески — это щелчки и удары бита, не речь.
                minSpeechDuration = 0.20f,
                windowSize = WINDOW,
                // Собственный лимит ниже срабатывает раньше смягчения
                // порогов Silero. У Silero это не жёсткая граница.
                maxSpeechDuration = maxSpeechSec + 1f,
            ),
            sampleRate = AudioCapture.SAMPLE_RATE,
            numThreads = 1,
            provider = "cpu",
        ),
    )

    data class Slice(
        val samples: FloatArray,
        val startMs: Long,
        val endMs: Long,
        val overlapMs: Long,
        val forced: Boolean,
    )

    private val limiter = SpeechWindow(maxSpeechSec)
    private var received = 0L
    private var activeFrom = -1L
    private var flushedAt = 0L
    private var reduced = false

    /** При перегреве больше заполняем окно, не меняя верхний предел. */
    fun setLoadReduced(value: Boolean) { reduced = value }
    fun isSpeaking(): Boolean = vad.isSpeechDetected()

    fun pushTimed(frame: FloatArray): List<Slice> {
        require(frame.size == WINDOW)
        received += frame.size
        vad.acceptWaveform(frame)
        if (!vad.empty()) {
            activeFrom = -1L
            return drain(false)
        }
        if (!vad.isSpeechDetected()) {
            val tail = limiter.afterSilence(received)
            return if (tail == null) emptyList() else listOf(tail)
        }
        if (activeFrom < 0L) {
            // Silero добавляет два окна и минимальные 200 мс перед обнаруженной речью.
            activeFrom = maxOf(flushedAt, received - 2 * WINDOW - AudioCapture.SAMPLE_RATE / 5)
        }
        if (!limiter.limitReached(received - activeFrom)) return emptyList()
        vad.flush()
        activeFrom = -1L
        flushedAt = received
        return drain(true)
    }

    private fun drain(forced: Boolean): List<Slice> {
        val pieces = ArrayList<Slice>(2)
        while (!vad.empty()) {
            val part = vad.front()
            vad.pop()
            pieces += limiter.take(part.start, part.samples, forced, reduced)
        }
        return pieces
    }

    fun flushTimed(): List<Slice> {
        vad.flush()
        activeFrom = -1L
        return drain(false) + listOfNotNull(limiter.finish())
    }

    fun push(frame: FloatArray): List<FloatArray> = pushTimed(frame).map { it.samples }
    fun flush(): List<FloatArray> = flushTimed().map { it.samples }

    fun reset() {
        vad.reset()
        vad.clear()
        received = 0L
        activeFrom = -1L
        flushedAt = 0L
        limiter.reset()
    }

    fun release() = vad.release()

    companion object { const val WINDOW = 512 }
}

/** Не пересчитываем Silero на перекрытии. Хвост добавляется только на входе Whisper. */
internal class SpeechWindow(maxSeconds: Float) {
    private val limit = (maxSeconds * AudioCapture.SAMPLE_RATE).toInt().coerceAtLeast(16 * VadGate.WINDOW)
    private var carry = FloatArray(0)
    private var next = 0L
    private var lastEnd = 0L

    fun limitReached(samples: Long): Boolean =
        samples + carry.size + VadGate.WINDOW >= limit

    fun take(start: Long, samples: FloatArray, forced: Boolean, reduced: Boolean): List<VadGate.Slice> {
        val out = ArrayList<VadGate.Slice>(2)
        if (carry.isNotEmpty() && start != next) finish()?.let { out += it }
        var from = start - carry.size
        val input = if (carry.isEmpty()) samples else carry + samples
        carry = FloatArray(0)
        next = start + samples.size
        var offset = 0
        while (input.size - offset > limit || forced && input.size - offset >= limit - 2 * VadGate.WINDOW) {
            val maximum = minOf(input.size, offset + limit)
            // Тихий участок за последние 768 мс. Когда телефон горячий,
            // сужаем окно поиска, чтобы реже вызывать распознаватель.
            val back = if (reduced) 7 else 24
            val minimum = maxOf(offset + 8 * VadGate.WINDOW, maximum - back * VadGate.WINDOW)
            var cut = maximum
            var best = Double.POSITIVE_INFINITY
            var pos = maximum
            while (pos >= minimum) {
                var score = 0.0
                for (i in pos - VadGate.WINDOW until pos) {
                    score += input[i].toDouble() * input[i]
                }
                if (score < best) {
                    best = score
                    cut = pos
                }
                pos -= VadGate.WINDOW
            }
            out += piece(input.copyOfRange(offset, cut), from, true)
            val previous = offset
            offset = cut - minOf(10 * VadGate.WINDOW, (cut - previous) / 3)
            from += offset - previous
        }
        if (forced) {
            carry = input.copyOfRange(offset, input.size)
        } else if (from + input.size - offset > lastEnd) {
            out += piece(if (offset == 0) input else input.copyOfRange(offset, input.size), from, false)
        }
        return out
    }

    private fun piece(x: FloatArray, start: Long, forced: Boolean): VadGate.Slice {
        val overlap = (lastEnd - start).coerceIn(0L, x.size.toLong())
        lastEnd = start + x.size
        return VadGate.Slice(x, ms(start), ms(lastEnd), ms(overlap), forced)
    }

    /**
     * После принудительного сброса Silero продолжение речи обнаруживается
     * с задержкой. Если его нет 600 мс, остаток выдаём без ожидания новой
     * реплики. Если осталось только перекрытие, finish его пропускает.
     */
    fun afterSilence(received: Long): VadGate.Slice? {
        if (carry.isEmpty() || received - next < AudioCapture.SAMPLE_RATE * 3 / 5) return null
        return finish()
    }

    fun finish(): VadGate.Slice? {
        val remainder = carry
        carry = FloatArray(0)
        return if (next <= lastEnd || remainder.isEmpty()) null
        else piece(remainder, next - remainder.size, false)
    }

    fun reset() {
        carry = FloatArray(0)
        next = 0L
        lastEnd = 0L
    }

    private fun ms(samples: Long): Long = samples * 1000L / AudioCapture.SAMPLE_RATE
}

