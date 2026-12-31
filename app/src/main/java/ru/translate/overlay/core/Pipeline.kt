package ru.translate.overlay.core

import android.content.Context
import android.media.projection.MediaProjection
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import ru.translate.overlay.asr.*
import ru.translate.overlay.asr.tiny.TinyRecognizer
import ru.translate.overlay.asr.tiny.TinyUpdate
import ru.translate.overlay.audio.Denoiser
import ru.translate.overlay.capture.AudioCapture
import ru.translate.overlay.capture.AudioFrame
import ru.translate.overlay.models.*
import ru.translate.overlay.mt.*
import ru.translate.overlay.speaker.SpeakerTagger
import ru.translate.overlay.tts.*
import ru.translate.overlay.vad.VadGate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Единый тракт от захвата до истории для TinyASR, потокового распознавания и Whisper. */
class Pipeline(
    private val context: Context,
    private val settings: Settings,
    private val thermal: ThermalGovernor,
) {
    private data class Segment(val samples: FloatArray, val span: SpeechSpan, val overlapMs: Long,
                               val epoch: Long, val order: Long, val forced: Boolean,
                               val ready: Long = SystemClock.elapsedRealtime())

    private data class Utterance(
        val text: String, val span: SpeechSpan, val asrMs: Long, val epoch: Long,
        val forced: Boolean, val order: Long,
        val id: Long = SessionState.nextPhraseId(), val denoiseMs: Long = 0,
        val warning: String? = null, val queued: Long = SystemClock.elapsedRealtime(),
        val asrQueueMs: Long = 0,
    )

    private data class Prepared(
        val part: Utterance, val text: String, val queueMs: Long, val punctuationMs: Long,
        val label: String? = null, val speakerMs: Long = 0, val heldAt: Long = 0,
    )
    private data class VoiceLabel(val name: String?, val ms: Long)
    private val monitor = AudioMonitor()
    private val plan = ModelPlan(
        settings.sourceLang, settings.profile.forLanguage(settings.sourceLang), settings.chunkSize, settings.mtBackend,
        settings.speakerLabels, settings.tts, settings.voice, settings.denoise, settings.punctuation,
    )
    private val voiceRequested = plan.tts
    private val beams = settings.beams
    private val gameGlossary = settings.gameGlossary
    private val speechSpeed = settings.speechSpeed
    private val queueDepth = settings.speechQueueDepth
    private val sync = settings.syncCaptions
    private val adaptive = AdaptiveWorkload(beams)
    private val waiting = AtomicInteger()
    private val segmentCount = AtomicInteger()
    private val lastCost = AtomicLong()
    private val lastLag = AtomicLong()
    private val busySince = AtomicLong()
    // Только подтверждённый текст без звука. Размер ограничен очередью и текущей репликой.
    private val unfinished = ConcurrentHashMap<Long, Utterance>()
    private val pending = Channel<Utterance>(
        capacity = if (sync) 6 else 24,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
        onUndeliveredElement = {
            waiting.decrementAndGet()
            if (!finishing && unfinished.remove(it.id) != null) SessionState.noteDropped()
        },
    )
    private var streaming: StreamingAsr? = null
    private var tinyRecognizer: TinyRecognizer? = null
    private var offlineAsr: WhisperAsr? = null
    private var vad: VadGate? = null
    private var translator: Translator? = null
    private var denoiser: Denoiser? = null
    private var punctuator: Punctuator? = null
    private var speaker: Speaker? = null
    private var speech: SpeechQueue? = null
    private var tagger: SpeakerTagger? = null
    private var held: Prepared? = null
    private var serial = 0L
    private var epoch = 0L
    private var previousSequence = -1L
    private var missed = false
    @Volatile private var finishing = false
    @Volatile private var active = false
    private val labels = Dispatchers.Default.limitedParallelism(1)

    /** Вызывается до отзыва MediaProjection. Дочитываем только уже полученные кадры. */
    fun requestFinish(): Boolean {
        if (!active) return false
        finishing = true
        speech?.stop()
        return true
    }

    private fun now() = SystemClock.elapsedRealtime()
    private fun elapsed(start: Long) = (System.nanoTime() - start) / 1_000_000L

    suspend fun run(projection: MediaProjection, scope: CoroutineScope) {
        SessionState.setStage(Stage.Loading)
        LoadProgress.clear()
        prepare(plan.lang, plan.profile)
        currentCoroutineContext().ensureActive()
        SessionState.setStage(Stage.Listening)
        speaker?.let { voice ->
            speech = SpeechQueue(voice, speechSpeed, queueDepth).also { it.start(scope) }
        }
        val voiceControl = scope.launch {
            SessionState.speechVersion.collect {
                val enabled = settings.tts && !finishing
                speech?.setEnabled(enabled)
                SessionState.setVoiceEngine(when {
                    !enabled -> "выключена"
                    speaker != null -> speaker!!.name
                    !voiceRequested -> "со следующей сессии"
                    else -> "недоступна"
                })
            }
        }
        val narration = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            SessionState.shown.collect { if (!finishing && settings.tts) speech?.enqueue(it) }
        }
        val governor = scope.launch {
            var lost = SessionState.audioLostMs.value
            while (isActive) {
                val current = SessionState.audioLostMs.value
                val work = busySince.get().let { if (it > 0) now() - it else 0 }
                val before = adaptive.mode
                val backlog = waiting.get() + segmentCount.get()
                adaptive.sample(settings.thermalThrottle, thermal.level.value, backlog,
                    maxOf(lastLag.getAndSet(0), if (backlog > 0) work else 0L), lastCost.getAndSet(0), current > lost)
                if (before != adaptive.mode) updateEngineLabel()
                lost = current
                delay(1000)
            }
        }
        val consumer = scope.launch(Dispatchers.Default) { consumeUtterances(this) }
        active = true
        try {
            when {
                plan.tiny -> collectTiny(projection)
                plan.profile.asrMode == AsrMode.STREAMING -> collectStreaming(projection)
                else -> collectOffline(projection)
            }
            pending.close()
            consumer.join()
        } finally {
            active = false
            withContext(NonCancellable) {
                governor.cancelAndJoin()
                narration.cancelAndJoin()
                voiceControl.cancelAndJoin()
                consumer.cancelAndJoin()
                speech?.stopAndJoin()
                pending.cancel()
                unfinished.values.sortedBy { it.order }.forEach { item ->
                    if (finishing) preserve(item, item.warning ?: "Остановка до конца перевода")
                    else SessionState.noteDropped()
                }
                unfinished.clear()
            }
        }
    }

    private fun updateEngineLabel() {
        val name = when (translator) {
            is OpusMtTranslator -> if (translator?.accelerated == true) "Opus-MT ускоренный" else "Opus-MT"
            is MlKitTranslator -> if (plan.backend == MtBackend.OPUS_MT) "ML Kit (запасной)" else "ML Kit"
            else -> "Русские субтитры"
        }
        val extra = when (adaptive.mode) {
            AdaptiveWorkload.Mode.NORMAL -> ""
            AdaptiveWorkload.Mode.LIGHT -> " · меньше нагрузки"
            AdaptiveWorkload.Mode.FAST -> if (translator is OpusMtTranslator)
                " · быстрый поиск ×${adaptive.beams}" else " · меньше нагрузки"
        }
        SessionState.setTranslatorName(name + extra)
    }

    // Переполнение, а также намеренное отключение на время озвучки прерывают фразу.
    private suspend fun collectFrames(
        projection: MediaProjection, gap: suspend () -> Unit, accept: suspend (AudioFrame) -> Unit,
    ) {
        val capacity = if (sync) 94 else 1000
        val idle = !plan.tiny && plan.profile.asrMode == AsrMode.STREAMING
        AudioCapture(context, projection).frames(capacity, idle, monitor::captured) { finishing }
            .catch { failure ->
                currentCoroutineContext().ensureActive()
                if (!finishing) throw failure
            }.collect { frame ->
                monitor.received(frame.sequence)
                if (settings.muteWhileSpeaking && speaker?.isSpeaking == true) {
                    missed = true
                    return@collect
                }
                if (previousSequence >= 0 && (missed || frame.sequence != previousSequence + 1)) {
                    gap()
                    epoch++
                    SessionState.setPartial("")
                }
                missed = false
                previousSequence = frame.sequence
                lastLag.set((now() - frame.capturedAtMs).coerceAtLeast(0))
                accept(frame)
            }
    }

    private fun partial(text: String) {
        if (finishing) return
        SessionState.setPartial(text)
        if (text.isNotBlank()) SessionState.setStage(Stage.Recognizing)
    }

    private fun submit(
        raw: String, span: SpeechSpan, spent: Long, force: Boolean, section: Long = epoch,
        denoise: Long = 0, queue: Long = 0, id: Long = SessionState.nextPhraseId(),
    ) {
        val order = ++serial
        val text = raw.trim()
        val verdict = HallucinationFilter.check(text, span.end - span.start, span.speechMs)
        if (verdict is HallucinationFilter.Verdict.Reject || text.isBlank()) {
            SessionState.noteSkipped()
            SessionState.setStage(Stage.Skipped((verdict as? HallucinationFilter.Verdict.Reject)?.reason ?: "пусто"))
            return
        }
        val caution = (verdict as? HallucinationFilter.Verdict.Suspect)?.reason
        val item = Utterance(text, span, spent, section, force, order, id, denoise, caution, asrQueueMs = queue)
        unfinished[id] = item.copy(span = span.copy(audio = null))
        waiting.incrementAndGet()
        if (!pending.trySend(item).isSuccess) {
            waiting.decrementAndGet()
            if (unfinished.remove(id) != null) SessionState.noteDropped()
        }
    }

    private suspend fun collectTiny(projection: MediaProjection) {
        var asr = checkNotNull(tinyRecognizer)
        var clock = SpeechClock(tagger != null)
        var nanos = 0L
        fun process(updates: List<TinyUpdate>) {
            for (event in updates) {
                if (!event.final) {
                    partial(event.text)
                    continue
                }
                partial("")
                submit(event.text, clock.span(event.startMs, event.endMs), nanos / 1_000_000L, true)
                nanos = 0
            }
        }
        collectFrames(projection, gap = {
            process(asr.finish())
            asr = asr.reopen().also { tinyRecognizer = it }
            clock = SpeechClock(tagger != null)
            nanos = 0
        }) { frame ->
            clock.push(frame)
            val start = System.nanoTime()
            val changes = asr.push(frame.samples)
            nanos += System.nanoTime() - start
            process(changes)
        }
        process(asr.finish())
    }

    private suspend fun collectStreaming(projection: MediaProjection) {
        val asr = checkNotNull(streaming)
        var clock = SpeechClock(tagger != null)
        var nanos = 0L
        var draft = -1L
        var id = 0L
        fun idFor(part: Long): Long {
            if (draft != part || id == 0L) {
                draft = part
                id = SessionState.nextPhraseId()
            }
            return id
        }
        fun complete(item: StreamingAsr.Update.Final) {
            partial("")
            submit(item.text, clock.span(item.startMs, item.endMs), nanos / 1_000_000L, item.forced,
                id = idFor(item.id))
            nanos = 0
        }
        collectFrames(projection, gap = {
            asr.finish()?.let(::complete)
            asr.reset()
            clock = SpeechClock(tagger != null)
            nanos = 0
        }) { frame ->
            clock.push(frame)
            asr.setLoadReduced(!adaptive.optional)
            val start = System.nanoTime()
            val update = asr.push(frame.samples)
            nanos += System.nanoTime() - start
            when (update) {
                is StreamingAsr.Update.Partial -> { idFor(update.id); partial(update.text) }
                is StreamingAsr.Update.Final -> complete(update)
                StreamingAsr.Update.Nothing -> Unit
            }
        }
        asr.finish()?.let(::complete)
    }

    private suspend fun collectOffline(projection: MediaProjection) = coroutineScope {
        val gate = checkNotNull(vad)
        val asr = checkNotNull(offlineAsr)
        val segments = Channel<Segment>(if (sync) 4 else 10, BufferOverflow.DROP_OLDEST) {
            segmentCount.decrementAndGet()
            if (SessionState.stage.value !is Stage.Stopping) SessionState.noteSegmentDropped()
        }
        launch {
            var clock = SpeechClock(false)
            var counter = 0L
            fun sendSlices(parts: List<VadGate.Slice>) {
                for (part in parts) {
                    val span = clock.span(part.startMs, part.endMs)
                    segmentCount.incrementAndGet()
                    segments.trySend(Segment(part.samples, span, part.overlapMs, epoch, ++counter, part.forced))
                }
            }
            try {
                collectFrames(projection, gap = {
                    sendSlices(gate.flushTimed())
                    gate.reset()
                    clock = SpeechClock(false)
                }) { frame ->
                    clock.push(frame)
                    gate.setLoadReduced(!adaptive.optional)
                    sendSlices(gate.pushTimed(frame.samples))
                }
                sendSlices(gate.flushTimed())
            } finally { segments.close() }
        }
        var previous = ""
        var last: Segment? = null
        var generation = 0L
        for (segment in segments) {
            ensureActive()
            segmentCount.decrementAndGet()
            val wait = now() - segment.ready
            val joined = last?.let { it.order + 1 == segment.order && it.epoch == segment.epoch } == true
            if (!joined) generation++
            SessionState.setStage(Stage.Recognizing)
            val start = System.nanoTime()
            val audio = if (adaptive.optional) denoiser?.process(segment.samples) ?: segment.samples else segment.samples
            val denoise = elapsed(start)
            val result = asr.transcribe(audio)
            ensureActive()
            val text = if (joined) WhisperOverlap.clean(previous, result.text, segment.overlapMs) else result.text
            last = segment
            previous = result.text
            submit(text, segment.span.copy(audio = if (tagger != null) segment.samples else null),
                result.elapsedMs, segment.forced, generation, denoise, wait)
        }
    }


    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun consumeUtterances(scope: CoroutineScope) {
        while (currentCoroutineContext().isActive) {
            val left = held
            val remaining = left?.let { it.heldAt + HOLD_MAX_MS - now() }
            val received = when {
                remaining == null -> pending.receiveCatching()
                remaining <= 0L -> null
                else -> select {
                    pending.onReceiveCatching { it }
                    onTimeout(remaining) { null }
                }
            }
            val part = received?.getOrNull()
            if (part != null) waiting.decrementAndGet()
            val started = now()
            busySince.set(started)
            try {
                if (part == null) {
                    flushHeld()
                    if (received?.isClosed == true) return
                } else process(part, scope)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SessionState.noteTranslationError()
                SessionState.setStage(Stage.Skipped("ошибка перевода"))
                Log.w(TAG, "Не удалось обработать реплику", e)
                unfinished.entries.filter { it.value.order <= (part?.order ?: left?.part?.order ?: -1L) }
                    .sortedBy { it.value.order }.forEach { (key, value) ->
                        if (unfinished.remove(key) != null) preserve(value, "Не удалось перевести")
                    }
                held = null
            } finally {
                lastCost.set(now() - started)
                busySince.set(0)
            }
        }
    }

    private fun preserve(part: Utterance, reason: String) {
        SessionState.publish(Phrase(
            id = part.id, startedAtMs = part.span.start, endedAtMs = part.span.end,
            sourceText = part.text, translatedText = part.text, readyAtMs = now(),
            timings = Timings(segmentDurationMs = part.span.end - part.span.start, asrMs = part.asrMs,
                endpointMs = part.span.endpointMs, denoiseMs = part.denoiseMs),
            warning = reason, uncertain = true, speakable = false,
        ), historyOnly = true)
    }

    private suspend fun process(part: Utterance, scope: CoroutineScope) {
        if (part.warning != null) {
            flushHeld()
            preserve(part, part.warning)
            unfinished.remove(part.id)
            return
        }
        val queue = now() - part.queued + part.asrQueueMs
        val actor = tagger
        val label = if (actor != null && part.span.audio != null && !finishing && adaptive.optional &&
            part.span.speechMs >= 700L) scope.async(labels) {
            val start = System.nanoTime()
            val value = try {
                actor.identify(part.span.audio, part.span.speechMs / 1000f)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "Не удалось определить голос", e)
                null
            }
            SessionState.setSpeakerCount(actor.count())
            VoiceLabel(value, elapsed(start))
        } else null

        val p = punctuator?.takeIf { adaptive.optional && !finishing }
        val start = System.nanoTime()
        val text = p?.process(part.text)?.takeIf { it.isNotBlank() } ?: part.text
        var item = Prepared(part, text, queue, elapsed(start))
        val standalone = TextSplitter.isStandalone(text)
        val incomplete = TextSplitter.isIncomplete(text)
        val mayHold = settings.mergeFragments && !plan.tiny && !finishing && !standalone &&
            !part.forced && incomplete && text.length < FRAGMENT_MAX_LEN
        val before = held
        // У законченной фразы метка идёт параллельно переводу. Если склейка возможна,
        // смену говорящего нужно знать до объединения.
        val needsLabel = before != null || mayHold
        if (needsLabel) label?.await()?.let { item = item.copy(label = it.name, speakerMs = it.ms) }
        if (before != null) {
            val split = FragmentBoundary.breakBefore(
                before.part.order, part.order, part.span.start - before.part.span.end,
                before.label, item.label, standalone, before.part.epoch != part.epoch,
            )
            if (split || !settings.mergeFragments || now() - before.heldAt >= HOLD_MAX_MS) {
                flushHeld()
            } else {
                held = null
                val left = before.text.trimEnd()
                val right = text.trim()
                val join = if (left.lastOrNull()?.let(TextSplitter::isCjk) == true &&
                    right.firstOrNull()?.let(TextSplitter::isCjk) == true) "" else " "
                val span = part.span.copy(start = before.part.span.start, audio = null)
                item = item.copy(
                    text = left + join + right,
                    part = part.copy(id = before.part.id, span = span, text = left + join + right,
                        asrMs = before.part.asrMs + part.asrMs,
                        denoiseMs = before.part.denoiseMs + part.denoiseMs),
                    punctuationMs = before.punctuationMs + item.punctuationMs,
                    label = before.label ?: item.label, speakerMs = before.speakerMs + item.speakerMs,
                    queueMs = before.queueMs + item.queueMs, heldAt = before.heldAt,
                )
                unfinished[before.part.id] = item.part
                unfinished.remove(part.id)
            }
        }
        if (mayHold && item.text.length < FRAGMENT_MAX_LEN && !finishing && waiting.get() < 2) {
            held = item.copy(heldAt = item.heldAt.takeIf { it > 0 } ?: now())
            SessionState.setStage(Stage.Listening)
            return
        }
        emit(item)
        if (!needsLabel && label != null) scope.launch {
            val result = label.await()
            SessionState.updateSpeaker(item.part.id, result.name, result.ms)
        }
    }

    private suspend fun flushHeld() {
        val item = held ?: return
        held = null
        emit(item)
    }

    private suspend fun emit(item: Prepared) {
        val part = item.part
        val wait = if (item.heldAt > 0L) (now() - item.heldAt).coerceAtLeast(0) else 0
        if (plan.lang.needsTranslation) SessionState.setStage(Stage.Translating)
        val sentences = TextSplitter.split(item.text).ifEmpty { listOf(item.text) }
        for ((i, sentence) in sentences.withIndex()) {
            currentCoroutineContext().ensureActive()
            val engine = checkNotNull(translator)
            engine.setBeamLimit(adaptive.beams)
            val mt = try {
                engine.translate(sentence)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Не удалось перевести часть реплики", e)
                MtResult("", 0, "Перевод недоступен")
            }
            currentCoroutineContext().ensureActive()
            val missing = mt.text.isBlank()
            if (missing) SessionState.noteTranslationError()
            val warning = mt.warning ?: if (missing) "Без перевода" else null
            val phrase = Phrase(
                id = if (i == 0) part.id else SessionState.nextPhraseId(), utteranceId = part.id,
                startedAtMs = part.span.start, endedAtMs = part.span.end, readyAtMs = now(),
                sourceText = sentence, translatedText = if (missing) sentence else mt.text,
                timings = Timings(
                    segmentDurationMs = part.span.end - part.span.start, mtMs = mt.elapsedMs,
                    denoiseMs = if (i == 0) part.denoiseMs else 0,
                    asrMs = if (i == 0) part.asrMs else 0,
                    punctuationMs = if (i == 0) item.punctuationMs else 0,
                    speakerMs = if (i == 0) item.speakerMs else 0,
                    endpointMs = part.span.endpointMs, holdMs = wait, queueMs = item.queueMs,
                ),
                speaker = item.label, warning = warning, uncertain = warning != null,
                speakable = warning == null && !finishing,
            )
            SessionState.publish(phrase, historyOnly = finishing)
            if (i == sentences.lastIndex) unfinished.remove(part.id)
            else unfinished[part.id] = part.copy(
                id = SessionState.nextPhraseId(), span = part.span.copy(audio = null),
                text = sentences.drop(i + 1).joinToString(" "), asrMs = 0, denoiseMs = 0,
            )
        }
        SessionState.setStage(Stage.Listening)
    }


    private suspend fun prepare(lang: SourceLang, profile: Profile) {
        val store = ModelStore(context).forSession()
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

        if (plan.tiny) {
            progress("Подготовка TinyASR", 0)
            tinyRecognizer = TinyRecognizer.open(context, lang.whisperCode)
            currentCoroutineContext().ensureActive()
            progress("TinyASR готов", 100)
        } else if (profile.asrMode == AsrMode.STREAMING) {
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
                endpointSilenceSec = profile.endpointSilenceSec,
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
                minSilenceSec = profile.endpointSilenceSec,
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
        val punctuationNeeded = !plan.tiny && plan.punctuation &&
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
        }

        translator = createTranslator(lang, store, progress)
        translator?.prepare(progress)
        updateEngineLabel()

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
                OpusMtTranslator.create(lang, store, beams, onProgress = progress, gameGlossary = gameGlossary)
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
        return MlKitTranslator(lang, gameGlossary = gameGlossary)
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
        runCatching { tinyRecognizer?.close() }
        tinyRecognizer = null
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
        pending.cancel()
        held = null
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
