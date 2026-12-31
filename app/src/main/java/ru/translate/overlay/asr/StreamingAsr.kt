package ru.translate.overlay.asr

import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import ru.translate.overlay.capture.AudioCapture

/**
 * Потоковое распознавание: текст появляется по ходу речи, а не после её конца.
 *
 * Это ответ на главную претензию к первой версии — «пока видео не остановить,
 * перевод не начнётся». Прежняя схема ждала паузы в речи (VAD), потом целиком
 * прогоняла Whisper по всему сегменту. На непрерывном закадровом тексте, где
 * пауз почти нет, сегмент разрастался до предела, и первый перевод появлялся
 * через десяток секунд.
 *
 * Здесь модель обрабатывает поток по частям и после каждого отдаёт
 * текущую гипотезу. Как только гипотеза дорастает до законченного предложения
 * или срабатывает детектор конца фразы, предложение уходит в перевод. Ждать
 * тишины больше не нужно.
 */
class StreamingAsr(
    encoderPath: String,
    decoderPath: String,
    joinerPath: String,
    tokensPath: String,
    numThreads: Int,
    /**
     * Сколько тишины считать концом фразы. Меньше — быстрее реакция, но чаще
     * рвутся фразы на середине.
     */
    endpointSilenceSec: Float = 0.8f,
) {

    /** Что делать с текущей гипотезой. */
    sealed interface Update {
        /** Гипотеза ещё уточняется: можно показать как предварительный текст. */
        data class Partial(val text: String, val id: Long) : Update

        /**
         * Текст можно переводить.
         *
         * [forced] — кусок отрезан не по знаку препинания, а по длине или времени,
         * то есть это заведомо середина фразы. Такой кусок нельзя придерживать в
         * ожидании продолжения: он отрезан именно ради того, чтобы показать перевод
         * прямо сейчас.
         */
        data class Final(
            val text: String,
            val forced: Boolean,
            val id: Long,
            val startMs: Long,
            val endMs: Long,
        ) : Update

        data object Nothing : Update
    }

    private val recognizer = OnlineRecognizer(
        assetManager = null,
        config = OnlineRecognizerConfig(
            featConfig = FeatureConfig(
                sampleRate = AudioCapture.SAMPLE_RATE,
                featureDim = 80,
            ),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = encoderPath,
                    decoder = decoderPath,
                    joiner = joinerPath,
                ),
                tokens = tokensPath,
                numThreads = numThreads,
                provider = "cpu",
                modelType = "zipformer2",
            ),
            endpointConfig = EndpointConfig(
                // rule1: тишина без речи вообще — длинная пауза между репликами.
                rule1 = EndpointRule(false, endpointSilenceSec * 2f, 0f),
                // rule2: тишина после речи — основной признак конца фразы.
                rule2 = EndpointRule(true, endpointSilenceSec, 0f),
                // Границы и лимит времени уже отслеживает StreamingText. Этот
                // резервный сброс ограничивает только рост контекста Sherpa.
                rule3 = EndpointRule(false, 0f, StreamingText.CONTEXT_MS / 1000f),
            ),
            enableEndpoint = true,
            decodingMethod = "greedy_search",
        ),
    )

    private var stream = recognizer.createStream()
    private val phrases = StreamingText()
    private var received = 0L
    private var finished = false
    private var lastSoundMs = 0L

    fun setLoadReduced(value: Boolean) { phrases.reduced = value }

    /** Время привязано к поданному PCM, поэтому загрузка моделей не запускает таймер. */
    fun push(frame: FloatArray): Update {
        check(!finished)
        received += frame.size
        val now = received * 1000L / AudioCapture.SAMPLE_RATE
        if (frame.any { it > 0.001f || it < -0.001f }) lastSoundMs = now
        stream.acceptWaveform(frame, AudioCapture.SAMPLE_RATE)
        return decode(now, false)
    }

    private fun decode(now: Long, finish: Boolean): Update {
        var changed = false
        while (recognizer.isReady(stream)) {
            recognizer.decode(stream)
            changed = true
        }
        // Конец у трансдьюсера определяется по уже декодированным кадрам.
        // В паузе между шагами проверяем только срок выдачи сохранённого текста.
        if (!changed && !finish) return phrases.tick(now)
        val r = recognizer.getResult(stream)
        val suggested = !finish && recognizer.isEndpoint(stream)
        val checkpoint = suggested && phrases.atContextLimit(now)
        val endpoint = finish || !checkpoint && phrases.confirmEndpoint(suggested, r.text, now, lastSoundMs)
        val event = phrases.accept(r.text, r.tokens, r.timestamps, now, endpoint, lastSoundMs)
        if (checkpoint) {
            phrases.checkpoint(now)
            recognizer.reset(stream)
        } else if (endpoint && !finish) {
            recognizer.reset(stream)
            lastSoundMs = 0L
        }
        return event
    }

    /** Последний неполный блок дополняем тишиной, не прибавляя её ко времени речи. */
    fun finish(): Update.Final? {
        if (finished || received == 0L) return null
        finished = true
        stream.acceptWaveform(FloatArray(AudioCapture.SAMPLE_RATE * 12 / 10), AudioCapture.SAMPLE_RATE)
        stream.inputFinished()
        return decode(received * 1000L / AudioCapture.SAMPLE_RATE, true) as? Update.Final
    }

    /** Сбрасываем и внутреннюю очередь недекодированных отсчётов при разрыве захвата. */
    fun reset() {
        val replacement = recognizer.createStream()
        stream.release()
        stream = replacement
        received = 0L
        lastSoundMs = 0L
        finished = false
        phrases.reset()
    }

    fun release() {
        runCatching { stream.release() }
        runCatching { recognizer.release() }
    }
}
