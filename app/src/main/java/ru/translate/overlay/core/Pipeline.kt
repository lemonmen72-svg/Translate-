package ru.translate.overlay.core

import android.content.Context
import android.media.projection.MediaProjection
import android.util.Log
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.collect
import ru.translate.overlay.capture.AudioFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.translate.overlay.asr.AsrResult
import ru.translate.overlay.asr.HallucinationFilter
import ru.translate.overlay.asr.Punctuator
import ru.translate.overlay.asr.StreamingAsr
import ru.translate.overlay.asr.WhisperAsr
import ru.translate.overlay.audio.Denoiser
import ru.translate.overlay.capture.AudioCapture
import ru.translate.overlay.models.ModelKeys
import ru.translate.overlay.models.ModelPlan
import ru.translate.overlay.models.ExternalModels
import ru.translate.overlay.models.ExternalModelException
import ru.translate.overlay.models.ModelStore
import ru.translate.overlay.mt.MlKitTranslator
import ru.translate.overlay.mt.NoOpTranslator
import ru.translate.overlay.mt.OpusMtTranslator
import ru.translate.overlay.mt.TextSplitter
import ru.translate.overlay.mt.Translator
import ru.translate.overlay.speaker.RecentAudio
import ru.translate.overlay.speaker.SpeakerTagger
import ru.translate.overlay.tts.PiperSpeaker
import ru.translate.overlay.tts.PiperTts
import ru.translate.overlay.tts.RussianTts
import ru.translate.overlay.tts.Speaker
import ru.translate.overlay.tts.SystemSpeaker
import ru.translate.overlay.vad.VadGate
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Сборка пайплайна.
 *
 * Два режима распознавания.
 *
 * **Потоковый** (по умолчанию): модель обрабатывает поток чанками выбранного размера и
 * после каждого отдаёт текущую гипотезу. Готовые предложения уходят в перевод
 * сразу, ждать паузы в речи не нужно. Это ответ на главную претензию к первой
 * версии — там пайплайн ждал тишины, а на непрерывном закадровом тексте пауз
 * почти нет, и первый перевод появлялся через десяток секунд.
 *
 * **Офлайн**: прежняя схема с VAD и Whisper. Оставлена как режим «Точный»:
 * Whisper устойчивее на шуме и музыке, но по определению не может выдать текст
 * раньше конца фразы.
 *
 * Перевод в обоих режимах идёт по предложениям, а не целым куском: модели
 * перевода обучены на отдельных предложениях, и на блобе из четырёх качество
 * заметно проседает.
 */
class Pipeline(
    private val context: Context,
    private val settings: Settings,
    private val thermal: ThermalGovernor,
) {

    private class Segment(val samples: FloatArray, val endedAtMs: Long) {
        val durationMs: Long get() = samples.size * 1000L / AudioCapture.SAMPLE_RATE
    }

    /**
     * Готовый к переводу текст.
     *
     * Звук реплики передаётся сырым, а метка говорящего считается уже в
     * потребителе. Так сделано намеренно: эмбеддинг голоса — это инференс на
     * несколько сотен миллисекунд, и раньше он считался прямо внутри collect по
     * кадрам захвата. На это время сбор кадров останавливался, а звук начала
     * следующей реплики молча терялся в буфере AudioRecord.
     */
    private class Utterance(
        val text: String,
        val endedAtMs: Long,
        val asrMs: Long,
        val segmentDurationMs: Long,
        val denoiseMs: Long = 0,
        /** Звук реплики для определения голоса, или null, если он не нужен. */
        val audio: FloatArray? = null,
        /** Сколько в [audio] секунд именно речи. */
        val speechSeconds: Float = 0f,
        /** Готовая метка: заполняется только когда голос уже определён. */
        val speaker: String? = null,
        /**
         * Кусок отрезан по длине или времени, а не по знаку препинания.
         *
         * Такой кусок нельзя придерживать в ожидании продолжения: он отрезан ровно
         * ради того, чтобы перевод появился прямо сейчас, посреди речи.
         */
        val forced: Boolean = false,
    )

    // Короткий запас для диалога, когда перевод одной реплики на время задержался.
    private val pending = Channel<Utterance>(
        capacity = 3,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
        onUndeliveredElement = { if (SessionState.stage.value !is Stage.Stopping) SessionState.noteDropped() },
    )
    private val monitor = AudioMonitor()
    private var needsTranslation = false
    // Снимок на старте исключает смешение языков и вариантов модели, пока идут загрузки.
    private val plan = ModelPlan(
        settings.sourceLang, settings.profile, settings.chunkSize, settings.mtBackend,
        settings.speakerLabels, settings.tts, settings.voice, settings.denoise, settings.punctuation,
    )
    private val voiceRequested = plan.tts
    private val beams = settings.beams
    private val speechSpeed = settings.speechSpeed
    private val queueDepth = settings.speechQueueDepth

    private val phraseId = AtomicLong(0)

    private var streaming: StreamingAsr? = null
    private var offlineAsr: WhisperAsr? = null
    private var vad: VadGate? = null
    private var translator: Translator? = null
    private var denoiser: Denoiser? = null
    private var punctuator: Punctuator? = null
    private var speaker: Speaker? = null
    private var speech: SpeechQueue? = null
    private var tagger: SpeakerTagger? = null

    /**
     * Буфер звука текущей реплики. Нужен только для различения голосов: сам
     * распознаватель звук не сохраняет, а эмбеддинг считается уже после конца
     * реплики.
     */
    private var recentAudio: RecentAudio? = null

    /** Обрывок фразы, ждущий продолжения, и момент, когда он пришёл. */
    private class Held(val text: String, val atMs: Long, val speaker: String?, val last: Utterance)

    private val heldFragment = AtomicReference<Held?>(null)

    suspend fun run(projection: MediaProjection, scope: CoroutineScope) {
        val lang = plan.lang
        val profile = plan.profile

        needsTranslation = lang.needsTranslation
        SessionState.setStage(Stage.Loading)
        LoadProgress.clear()
        prepare(lang, profile)
        currentCoroutineContext().ensureActive()

        SessionState.setStage(Stage.Listening)

        // Озвучка живёт в своей корутине и читает фразы подряд, не обрывая
        // начатое. Раньше она вызывалась прямо из потребителя переводов, и каждая
        // новая реплика убивала предыдущую — при интервале реплик 1–3 секунды и
        // чтении предложения 3–5 секунд не успевала прозвучать ни одна.
        speaker?.let { voice ->
            speech = SpeechQueue(
                speaker = voice,
                baseSpeed = speechSpeed,
                maxPending = queueDepth,
            ).also { it.start(scope) }
        }

        val voiceControl = scope.launch {
            SessionState.speechVersion.collect {
                val active = settings.tts
                speech?.setEnabled(active)
                SessionState.setVoiceEngine(
                    when {
                        !active -> "выключена"
                        speaker != null -> speaker!!.name
                        speech == null && !voiceRequested -> "со следующей сессии"
                        else -> "недоступна"
                    }
                )
            }
        }
        val consumer = scope.launch(Dispatchers.Default) { consumeUtterances() }

        try {
            if (profile.asrMode == AsrMode.STREAMING) {
                collectStreaming(projection)
            } else {
                collectOffline(projection)
            }
        } finally {
            // Прекращаем передачу фраз перед освобождением нативных моделей.
            // Новый перевод на пути отмены запускать нельзя.
            withContext(NonCancellable) {
                voiceControl.cancelAndJoin()
                consumer.cancelAndJoin()
                speech?.stopAndJoin()
                pending.cancel()
            }
        }
    }

    private fun skipFrame(frame: AudioFrame): Boolean {
        monitor.accept(frame.sequence, frame.capturedAtMs, frame.rms)
        return settings.muteWhileSpeaking && speaker?.isSpeaking == true
    }

    /** Потоковый режим: текст появляется по ходу речи. */
    private suspend fun collectStreaming(projection: MediaProjection) {
        val asr = streaming ?: return
        var asrNanos = 0L
        AudioCapture(context, projection).frames().collect { captured ->
            if (skipFrame(captured)) return@collect
            val frame = captured.samples
            recentAudio?.append(frame)

            val started = System.nanoTime()
            val update = asr.push(frame)
            asrNanos += System.nanoTime() - started

            when (update) {
                is StreamingAsr.Update.Partial -> {
                    // Показываем предварительный текст сразу: пользователь видит,
                    // что приложение слышит речь, ещё до перевода.
                    SessionState.setPartial(update.text)
                    SessionState.setStage(Stage.Recognizing)
                }

                is StreamingAsr.Update.Final -> {
                    val elapsed = asrNanos / 1_000_000
                    asrNanos = 0L
                    SessionState.setPartial("")
                    // Буфер вычитывается до проверки на мусор, а не после: иначе
                    // звук отброшенной реплики остался бы в буфере и попал в
                    // эмбеддинг следующей.
                    val utteranceAudio = recentAudio?.drain()
                    val utteranceSpeech = utteranceAudio?.size
                        ?.toFloat()?.div(AudioCapture.SAMPLE_RATE) ?: 0f
                    // Фильтр нужен и здесь. Потоковый трансдьюсер не зацикливается
                    // на тишине, как Whisper, но мусорные короткие результаты и
                    // повторы всё равно бывают. Длительность не передаём: в
                    // потоковом режиме её нет, и проверка скорости речи
                    // пропускается сама.
                    val verdict = HallucinationFilter.check(update.text, 0)
                    if (verdict is HallucinationFilter.Verdict.Reject) {
                        SessionState.noteSkipped()
                        SessionState.setStage(Stage.Skipped(verdict.reason))
                    } else {
                        offer(
                            Utterance(
                                text = update.text,
                                endedAtMs = captured.capturedAtMs,
                                asrMs = elapsed,
                                segmentDurationMs = 0,
                                audio = utteranceAudio,
                                speechSeconds = utteranceSpeech,
                                forced = update.forced,
                            )
                        )
                    }
                }

                StreamingAsr.Update.Nothing -> Unit
            }
        }
    }

    /** Офлайн-режим: VAD режет на фразы, Whisper распознаёт целиком. */
    private suspend fun collectOffline(projection: MediaProjection) = coroutineScope {
        val vadGate = checkNotNull(vad)
        val recognizer = checkNotNull(offlineAsr)
        // VAD не ждёт завершения Whisper. При перегрузке учитываем пропуск целой
        // реплики вместо незаметной потери начала следующей на уровне PCM.
        val segments = Channel<Segment>(
            capacity = 3,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
            onUndeliveredElement = { if (isActive) SessionState.noteDropped() },
        )
        launch {
            try {
                AudioCapture(context, projection).frames().collect { captured ->
                    if (skipFrame(captured)) return@collect
                    for (samples in vadGate.push(captured.samples)) {
                        segments.trySend(Segment(samples, captured.capturedAtMs))
                    }
                }
            } finally {
                segments.close()
            }
        }
        for (segment in segments) {
            ensureActive()
            SessionState.setStage(Stage.Recognizing)
            val started = System.nanoTime()
            val prepared = maybeDenoise(segment.samples)
            val denoiseMs = (System.nanoTime() - started) / 1_000_000
            val result: AsrResult = recognizer.transcribe(prepared)
            ensureActive()
            val verdict = HallucinationFilter.check(result.text, segment.durationMs)
            if (verdict is HallucinationFilter.Verdict.Reject) {
                SessionState.noteSkipped()
                SessionState.setStage(Stage.Skipped(verdict.reason))
                continue
            }
            offer(
                Utterance(
                    text = result.text,
                    endedAtMs = segment.endedAtMs,
                    asrMs = result.elapsedMs,
                    segmentDurationMs = segment.durationMs,
                    denoiseMs = denoiseMs,
                    audio = if (tagger != null) segment.samples else null,
                    speechSeconds = segment.durationMs / 1000f,
                )
            )
        }
    }

    /**
     * Метка говорящего по звуку реплики.
     *
     * Зовётся из потребителя реплик, а не из сборщика кадров: инференс занимает
     * сотни миллисекунд, и в сборщике он останавливал захват звука.
     */
    private suspend fun identifySpeaker(utterance: Utterance): String? {
        if (settings.thermalThrottle && !thermal.optionalStagesAllowed()) return null
        val t = tagger ?: return null
        val samples = utterance.audio ?: return null
        if (samples.isEmpty()) return null
        val label = withContext(Dispatchers.Default) {
            runCatching { t.identify(samples, utterance.speechSeconds) }.getOrNull()
        }
        SessionState.setSpeakerCount(t.count())
        return label
    }

    private suspend fun maybeDenoise(samples: FloatArray): FloatArray {
        val d = denoiser ?: return samples
        val allowed = !settings.thermalThrottle || thermal.optionalStagesAllowed()
        if (!allowed) return samples
        return withContext(Dispatchers.Default) { d.process(samples) }
    }

    private fun offer(utterance: Utterance) {
        if (utterance.text.isNotBlank()) pending.trySend(utterance)
    }

    private suspend fun consumeUtterances() {
        while (currentCoroutineContext().isActive) {
            val held = heldFragment.get()
            val remaining = held?.let { HOLD_MAX_MS - (SystemClock.elapsedRealtime() - it.atMs) }
            val utterance = when {
                remaining == null -> pending.receive()
                remaining <= 0L -> null
                else -> kotlinx.coroutines.withTimeoutOrNull(remaining) { pending.receive() }
            }
            try {
                if (utterance == null) flushHeld(force = false)
                else translateAndShow(utterance)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SessionState.noteSkipped()
                SessionState.setStage(Stage.Skipped("ошибка перевода"))
                Log.w(TAG, "Реплика не обработалась", e)
            }
        }
    }

    private suspend fun translateAndShow(utterance: Utterance) {
        val optionalAllowed = !settings.thermalThrottle || thermal.optionalStagesAllowed()

        // Голос определяется здесь, а не в сборщике кадров: инференс на сотни
        // миллисекунд внутри collect останавливал захват звука.
        val speakerLabel = utterance.speaker ?: identifySpeaker(utterance)

        var sourceText = utterance.text
        var punctuationMs = 0L
        punctuator?.takeIf { optionalAllowed }?.let { p ->
            val started = System.nanoTime()
            sourceText = withContext(Dispatchers.Default) { p.process(sourceText) }
            punctuationMs = (System.nanoTime() - started) / 1_000_000
        }

        var outLabel = speakerLabel
        if (settings.mergeFragments || heldFragment.get() != null) {
            // Обрывок и продолжение от разных людей склеивать нельзя: получится
            // фраза, которой никто не говорил. Поэтому при смене голоса обрывок
            // сначала выводится сам — иначе он вышел бы после новой реплики и
            // субтитры пошли бы в обратном порядке.
            //
            // Оговорка, которую нельзя замалчивать: правило срабатывает только
            // когда обе метки известны. Реплика без метки (короткая или тихая)
            // склеивается с чем угодно. Запретить склейку через неизвестный голос
            // было бы хуже: коротких реплик много, а склейка обрывков — главный
            // рычаг качества перевода.
            val waiting = heldFragment.get()
            if (waiting?.speaker != null && speakerLabel != null &&
                waiting.speaker != speakerLabel
            ) {
                flushHeld(force = true)
            }

            val merged = mergeWithHeld(sourceText, speakerLabel, utterance)
            if (merged == null) {
                SessionState.setStage(Stage.Listening)
                return
            }
            sourceText = merged.text
            // Метку берём от начала склеенной фразы: её произнёс тот, кто начал
            // говорить, а у продолжения метки может не быть вовсе.
            outLabel = merged.speaker
        }

        emit(sourceText, utterance, punctuationMs, outLabel)
    }

    /** Перевод по предложениям и вывод: общий хвост для обычной реплики и обрывка. */
    private suspend fun emit(
        sourceText: String,
        utterance: Utterance,
        punctuationMs: Long,
        speakerLabel: String?,
    ) {
        val needsMt = needsTranslation
        if (needsMt) SessionState.setStage(Stage.Translating)

        // Переводим по предложениям и показываем каждое сразу, как готово: на
        // длинной реплике субтитры идут потоком, а не появляются целым абзацем.
        val sentences = TextSplitter.split(sourceText)
        var index = 0
        for (sentence in sentences) {
            val mt = translator?.translate(sentence)
            val result = mt?.text?.takeIf { it.isNotBlank() }
            val translated = result ?: if (needsMt) "Без перевода · $sentence" else sentence

            val phrase = Phrase(
                id = phraseId.incrementAndGet(),
                endedAtMs = utterance.endedAtMs,
                sourceText = sentence,
                translatedText = translated,
                timings = Timings(
                    segmentDurationMs = utterance.segmentDurationMs,
                    denoiseMs = if (index == 0) utterance.denoiseMs else 0,
                    asrMs = if (index == 0) utterance.asrMs else 0,
                    punctuationMs = if (index == 0) punctuationMs else 0,
                    mtMs = mt?.elapsedMs ?: 0,
                ),
                speaker = speakerLabel,
            )
            SessionState.publish(phrase)

            // Только ставим в очередь: ждать здесь нельзя, иначе перевод встанет
            // на время чтения, а вместе с ним перестанут обновляться субтитры.
            if (result != null || !needsMt) speech?.enqueue(translated)
            index++
        }

        SessionState.setStage(Stage.Listening)
    }

    /**
     * Склейка обрывков фразы перед переводом.
     *
     * Распознаватель иногда заканчивает реплику на середине предложения — без
     * точки и без сказуемого. Модель перевода обучена на целых предложениях, и на
     * обрывке она теряет и род, и связь слов: ровно те ошибки, что были видны на
     * ролике. Поэтому обрывок ждёт продолжения и переводится вместе с ним.
     *
     * Ожидание ограничено HOLD_MAX_MS. Держать обрывок дольше нельзя: на паузе в
     * диалоге продолжения не будет, и текст пропал бы совсем. Возвращает готовый к
     * переводу текст либо null, если решено ждать.
     */
    /** Результат склейки: текст и метка того, кто начал фразу. */
    private class Merged(val text: String, val speaker: String?)

    private fun mergeWithHeld(
        text: String,
        speakerLabel: String?,
        utterance: Utterance,
    ): Merged? {
        val held = heldFragment.getAndSet(null)
        val combined = if (held == null) text.trim() else {
            val left = held.text.trimEnd()
            val right = text.trim()
            val join = if (left.lastOrNull()?.let(TextSplitter::isCjk) == true &&
                right.firstOrNull()?.let(TextSplitter::isCjk) == true) "" else " "
            left + join + right
        }
        val startedAtMs = held?.atMs ?: SystemClock.elapsedRealtime()
        val waitedMs = SystemClock.elapsedRealtime() - startedAtMs

        // Метка принадлежит началу фразы: продолжение могло прийти без метки.
        val label = held?.speaker ?: speakerLabel

        val last = combined.lastOrNull()
        val finished = last != null && last in SENTENCE_END
        if (!settings.mergeFragments || utterance.forced ||
            finished ||
            combined.length >= FRAGMENT_MAX_LEN ||
            waitedMs >= HOLD_MAX_MS
        ) {
            return Merged(combined, label)
        }
        heldFragment.set(Held(combined, startedAtMs, label, utterance))
        return null
    }

    /** Переводит зависший обрывок, когда продолжение так и не пришло. */
    private suspend fun flushHeld(force: Boolean) {
        val held = heldFragment.get() ?: return
        if (!force && SystemClock.elapsedRealtime() - held.atMs < HOLD_MAX_MS) return
        if (!heldFragment.compareAndSet(held, null)) return
        emit(held.text, held.last, 0, held.speaker)
    }

    private suspend fun prepare(lang: SourceLang, profile: Profile) {
        val store = ModelStore(context)
        val progress: (String, Int) -> Unit = { what, percent ->
            LoadProgress.update(what, percent)
        }

        // Один проход по внешнему ZIP на все компоненты вместо повторного
        // чтения с начала архива для распознавания, перевода и каждого голоса.
        if (ExternalModels.source(context) != null) {
            val files = plan.requiredFiles(store)
            if (files.any { !store.isDownloaded(it) }) {
                progress("Подготовка выбранного набора", 0)
                store.ensure(files, progress)
            }
        }

        if (profile.asrMode == AsrMode.STREAMING) {
            val streamModel = lang.streamingModel(plan.chunk)
            val model = streamModel.id
            val entries = store.resolve(
                listOf(
                    ModelKeys.streamEncoder(model),
                    ModelKeys.streamDecoder(model),
                    ModelKeys.streamJoiner(model),
                    ModelKeys.streamTokens(model),
                )
            )
            store.ensure(entries, progress)
            val byKey = entries.associateBy { it.key }
            fun path(key: String) = store.localPath(byKey.getValue(key))
            streaming = StreamingAsr(
                encoderPath = path(ModelKeys.streamEncoder(model)),
                decoderPath = path(ModelKeys.streamDecoder(model)),
                joinerPath = path(ModelKeys.streamJoiner(model)),
                tokensPath = path(ModelKeys.streamTokens(model)),
                numThreads = profile.asrThreads,
                endpointSilenceSec = profile.endpointSilenceSec *
                    if (settings.thermalThrottle) thermal.silenceMultiplier() else 1f,
            )
        } else {
            val keys = mutableListOf(ModelKeys.SILERO_VAD)
            val model = profile.asrModel.id
            keys += ModelKeys.whisperEncoder(model)
            keys += ModelKeys.whisperDecoder(model)
            keys += ModelKeys.whisperTokens(model)
            val entries = store.resolve(keys)
            store.ensure(entries, progress)
            val byKey = entries.associateBy { it.key }
            fun path(key: String) = store.localPath(byKey.getValue(key))
            vad = VadGate(
                modelPath = path(ModelKeys.SILERO_VAD),
                minSilenceSec = profile.endpointSilenceSec *
                    if (settings.thermalThrottle) thermal.silenceMultiplier() else 1f,
                maxSpeechSec = profile.maxSpeechSec,
            )
            offlineAsr = WhisperAsr(
                encoderPath = path(ModelKeys.whisperEncoder(model)),
                decoderPath = path(ModelKeys.whisperDecoder(model)),
                tokensPath = path(ModelKeys.whisperTokens(model)),
                lang = lang,
                numThreads = profile.asrThreads,
            )
        }

        if (profile.asrMode == AsrMode.OFFLINE && plan.denoise == DenoiseMode.GTCRN) {
            denoiser = runCatching {
                val entry = store.resolve(listOf(ModelKeys.GTCRN))
                store.ensure(entry, progress)
                Denoiser(store.localPath(entry.first()))
            }.onFailure {
                if (it is CancellationException) throw it
                Log.w(TAG, "Денойз не поднялся", it)
            }.getOrNull()
        }

        // Пунктуация нужна только там, где её не даёт сам распознаватель: в
        // потоковом режиме для en и zh знаки уже расставлены моделью.
        val punctuationNeeded = plan.punctuation &&
            lang.supportsPunctuationModel &&
            !(profile.asrMode == AsrMode.STREAMING &&
                lang.streamingModel(plan.chunk).hasPunctuation)
        if (punctuationNeeded) {
            punctuator = runCatching {
                val entry = store.resolve(listOf(ModelKeys.PUNCT_MODEL))
                store.ensure(entry, progress)
                Punctuator(store.localPath(entry.first()))
            }.onFailure {
                if (it is CancellationException) throw it
                Log.w(TAG, "Пунктуация не поднялась", it)
            }.getOrNull()
        }

        // Различение голосов. Модель отдельная и необязательная: не поднялась —
        // субтитры просто идут без меток.
        if (plan.speakerLabels) {
            // Буфер нужен только потоковому режиму: в офлайне отрезок речи даёт
            // сам VAD, и накапливать звук отдельно незачем.
            recentAudio = if (profile.asrMode == AsrMode.STREAMING) RecentAudio() else null
            tagger = runCatching {
                val entry = store.resolve(listOf(ModelKeys.SPEAKER_MODEL))
                store.ensure(entry, progress)
                SpeakerTagger(
                    modelPath = store.localPath(entry.first()),
                    numThreads = 1,
                )
            }.onFailure {
                if (it is CancellationException) throw it
                Log.w(TAG, "Различение голосов не поднялось", it)
            }.getOrNull()
            if (tagger == null) recentAudio = null
        }

        translator = createTranslator(lang, store, progress)
        translator?.prepare(progress)
        SessionState.setTranslatorName(
            when (translator) {
                is OpusMtTranslator -> "Opus-MT"
                is MlKitTranslator -> if (plan.backend == MtBackend.OPUS_MT) {
                    "ML Kit (запасной, Opus-MT недоступен)"
                } else "ML Kit"
                else -> "Русские субтитры"
            }
        )

        if (voiceRequested) {
            speaker = createSpeaker(store, progress)
            if (speaker == null) Log.w(TAG, "Озвучка недоступна")
            SessionState.setVoiceEngine(speaker?.name ?: "не поднялась")
        } else {
            SessionState.setVoiceEngine("выключена в настройках")
        }
    }

    private suspend fun createTranslator(
        lang: SourceLang,
        store: ModelStore,
        progress: (String, Int) -> Unit,
    ): Translator {
        if (!lang.needsTranslation) return NoOpTranslator
        if (plan.backend == MtBackend.OPUS_MT) {
            val opus = runCatching {
                OpusMtTranslator.create(lang, store, beams, progress)
            }.onFailure {
                if (it is CancellationException) throw it
                // При сбое сети замена движка скрывала источник ошибки и запускала
                // ещё одну загрузку, требующую интернета.
                if (it is java.io.IOException || it is ExternalModelException ||
                    ExternalModels.source(context) != null
                ) throw it
                Log.w(TAG, "Opus-MT не поднялся, откатываюсь на ML Kit", it)
            }.getOrNull()
            if (opus != null) return opus
        }
        return MlKitTranslator(lang)
    }

    private suspend fun createSpeaker(
        store: ModelStore,
        progress: (String, Int) -> Unit,
    ): Speaker? {
        val voice = plan.voice
        val modelId = voice.modelId
        if (modelId != null) {
            val piper = runCatching {
                val entries = store.resolve(
                    listOf(
                        ModelKeys.voiceModel(modelId),
                        ModelKeys.voiceTokens(modelId),
                        ModelKeys.ESPEAK_DATA,
                    )
                )
                store.ensure(entries, progress)
                val byKey = entries.associateBy { it.key }
                val dataDir = store.unpackZip(
                    byKey.getValue(ModelKeys.ESPEAK_DATA),
                    "espeak-ng-data",
                    progress,
                )
                PiperTts(
                    modelPath = store.localPath(byKey.getValue(ModelKeys.voiceModel(modelId))),
                    tokensPath = store.localPath(byKey.getValue(ModelKeys.voiceTokens(modelId))),
                    dataDir = dataDir,
                )
            }.onFailure {
                if (it is CancellationException) throw it
                Log.w(TAG, "Голос $modelId не поднялся, беру системный", it)
            }.getOrNull()
            if (piper != null) return PiperSpeaker(piper)
        }
        val system = RussianTts(context)
        try {
            if (system.init()) return SystemSpeaker(system)
        } catch (e: Throwable) {
            system.release()
            throw e
        }
        system.release()
        return null
    }

    fun release() {
        runCatching { speech?.stop() }
        runCatching { streaming?.release() }
        runCatching { vad?.release() }
        runCatching { offlineAsr?.release() }
        runCatching { denoiser?.release() }
        runCatching { punctuator?.release() }
        runCatching { translator?.release() }
        runCatching { speaker?.release() }
        runCatching { tagger?.release() }
        streaming = null
        vad = null
        offlineAsr = null
        denoiser = null
        punctuator = null
        translator = null
        speaker = null
        speech = null
        tagger = null
        recentAudio = null
        pending.cancel()
        heldFragment.set(null)
    }

    private companion object {
        const val TAG = "Pipeline"

        /**
         * Порог, после которого текст уже не считается обрывком и переводится как
         * есть. Ждать продолжения для длинного куска бессмысленно: там наверняка
         * есть законченная мысль, а задержка растёт.
         */
        const val FRAGMENT_MAX_LEN = 60

        /** Сколько обрывок ждёт продолжения, прежде чем его переведут как есть. */
        const val HOLD_MAX_MS = 1200L

        const val SENTENCE_END = ".!?…。！？»\")]"
    }
}

/** Прогресс загрузки моделей. */
object LoadProgress {
    private val _text = kotlinx.coroutines.flow.MutableStateFlow("")
    val text: kotlinx.coroutines.flow.StateFlow<String> = _text

    private val _percent = kotlinx.coroutines.flow.MutableStateFlow(0)
    val percent: kotlinx.coroutines.flow.StateFlow<Int> = _percent

    fun update(what: String, percent: Int) {
        _text.value = what
        _percent.value = percent
    }

    fun clear() {
        _text.value = ""
        _percent.value = 0
    }
}
