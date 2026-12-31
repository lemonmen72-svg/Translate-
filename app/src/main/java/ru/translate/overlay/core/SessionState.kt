package ru.translate.overlay.core

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

/**
 * Состояние сессии.
 *
 * [Skipped] и [Throttled] — не декорация. ТЗ просит индикатор, «чтобы было
 * понятно, что происходит, а не зависло ли»; именно эти два состояния иначе
 * выглядят как зависание.
 */
sealed interface Stage {
    data object Stopping : Stage
    data object Idle : Stage
    data object Loading : Stage
    data object Listening : Stage
    data object Recognizing : Stage
    data object Translating : Stage
    data object Speaking : Stage

    /** Сегмент отброшен: галлюцинация ASR или сброс по back-pressure. */
    data class Skipped(val reason: String) : Stage

    /** Нагрев: нагрузка снижена автоматически. */
    data class Throttled(val detail: String) : Stage

    data class Error(val message: String) : Stage

    val label: String
        get() = when (this) {
            Stopping -> "Завершаю сессию"
            Idle -> "Остановлено"
            Loading -> "Загрузка моделей"
            Listening -> "Слушаю"
            Recognizing -> "Распознаю"
            Translating -> "Перевожу"
            Speaking -> "Озвучиваю"
            is Skipped -> "Пропущено: $reason"
            is Throttled -> "Троттлинг: $detail"
            is Error -> "Ошибка: $message"
        }
}

/** Одна переведённая фраза. */
data class Phrase(
    val id: Long,
    /** Время кадра захвата по SystemClock.elapsedRealtime(). */
    val endedAtMs: Long,
    val sourceText: String,
    val translatedText: String,
    val timings: Timings,
    /**
     * Метка говорящего вида «Голос 2», или null, если определить не удалось:
     * реплика короткая, модель не поднялась или различение выключено.
     */
    val speaker: String? = null,
    val startedAtMs: Long = endedAtMs,
    val uncertain: Boolean = false,
    val speakable: Boolean = true,
    val readyAtMs: Long = endedAtMs,
    val warning: String? = null,
    val utteranceId: Long = id,
    /** Ненулевая версия исправляет существующую строку, не создавая новый показ. */
    val revision: Int = 0,
)

/** Замеры по стадиям, миллисекунды. Без них бюджет задержки настраивать нечем. */
data class Timings(
    val segmentDurationMs: Long = 0,
    val denoiseMs: Long = 0,
    val asrMs: Long = 0,
    val punctuationMs: Long = 0,
    val mtMs: Long = 0,
    val endpointMs: Long = 0,
    val queueMs: Long = 0,
    val speakerMs: Long = 0,
    val holdMs: Long = 0,
) {
    /** Только вычисления. Задержка до показа измеряется отдельно. */
    val totalMs: Long get() = denoiseMs + asrMs + punctuationMs + mtMs

    fun summary(): String = buildString {
        append("обработка ${totalMs} мс")
        append(" (ASR $asrMs")
        if (mtMs > 0) append(", MT $mtMs")
        if (denoiseMs > 0) append(", денойз $denoiseMs")
        if (punctuationMs > 0) append(", пунктуация $punctuationMs")
        append(")")
        if (endpointMs > 0) append(" · конец речи $endpointMs")
        if (queueMs > 0) append(" · очередь $queueMs")
        if (holdMs > 0) append(" · склейка $holdMs")
        if (speakerMs > 0) append(" · голос $speakerMs")
    }
}

/** Одну реплику могут показать и при этом пропустить её озвучку. Складывать причины нельзя. */
data class Losses(
    val audioMs: Long = 0,
    val segments: Int = 0,
    val utterances: Int = 0,
    val filtered: Int = 0,
    val translationErrors: Int = 0,
    val overlayEvents: Int = 0,
    val late: Int = 0,
    val hidden: Int = 0,
    val speechLate: Int = 0,
    val speechOverflow: Int = 0,
    val speechErrors: Int = 0,
) {
    fun summary(): String = buildList {
        if (audioMs > 0) add("звук $audioMs мс")
        if (segments > 0) add("до распознавания $segments")
        if (utterances > 0) add("до перевода $utterances")
        if (filtered > 0) add("фильтр $filtered")
        if (translationErrors > 0) add("ошибки перевода $translationErrors")
        if (overlayEvents > 0) add("очередь показа $overlayEvents")
        if (late > 0) add("субтитры опоздали $late")
        if (hidden > 0) add("окно свёрнуто $hidden")
        if (speechLate > 0) add("озвучка опоздала $speechLate")
        if (speechOverflow > 0) add("очередь озвучки $speechOverflow")
        if (speechErrors > 0) add("ошибки озвучки $speechErrors")
    }.joinToString(" · ")
}

data class Percentiles(val median: Long, val p95: Long, val count: Int)

data class LatencyStats(
    val stages: Map<String, Percentiles> = emptyMap(),
) {
    fun summary(): String = if (stages.isEmpty()) "" else buildString {
        append("За 3 мин · медиана / p95, мс\n")
        append(stages.entries.joinToString(" · ") { (name, p) ->
            name + " " + p.median + "/" + p.p95
        })
    }
}

/** Время приходит вместе с событиями. Правка и позднее определение голоса не удваивают выборку. */
internal class LatencyWindow {
    private data class Sample(
        val ready: Long,
        val times: Timings,
        val firstPart: Boolean,
        val wait: Long? = null,
        val lag: Long? = null,
    )
    private val samples = linkedMapOf<Long, Sample>()
    private var now = 0L

    fun update(phrase: Phrase, shownAtMs: Long? = null): LatencyStats {
        now = maxOf(now, phrase.readyAtMs, shownAtMs ?: 0L)
        val old = samples[phrase.id] ?: Sample(phrase.readyAtMs, phrase.timings, phrase.id == phrase.utteranceId)
        samples[phrase.id] = old.copy(
            times = phrase.timings,
            wait = old.wait ?: shownAtMs?.let { (it - old.ready).coerceAtLeast(0) },
            lag = old.lag ?: shownAtMs?.let { (it - phrase.endedAtMs).coerceAtLeast(0) },
        )
        samples.values.removeAll { it.ready < now - 180_000L }
        val stats = linkedMapOf<String, Percentiles>()
        // Один примитивный буфер на все этапы, в том числе при показе в главном потоке.
        val v = LongArray(samples.size)
        fun measure(name: String, once: Boolean = false, value: (Sample) -> Long?) {
            var n = 0
            for (s in samples.values) {
                if (once && !s.firstPart) continue
                val ms = value(s) ?: continue
                v[n++] = ms
            }
            if (n == 0) return
            v.sort(0, n)
            val low = v[(n - 1) / 2]
            stats[name] = Percentiles(low + (v[n / 2] - low) / 2, v[n - 1 - n / 20], n)
        }
        measure("до показа") { it.lag }
        // Одна реплика после распознавания может дать несколько переводов и показов.
        measure("конец речи", once = true) { it.times.endpointMs }
        measure("шумоподавление", once = true) { it.times.denoiseMs.takeIf { ms -> ms > 0 } }
        measure("ASR", once = true) { it.times.asrMs }
        measure("голос", once = true) { it.times.speakerMs.takeIf { ms -> ms > 0 } }
        measure("склейка", once = true) { it.times.holdMs }
        measure("пунктуация", once = true) { it.times.punctuationMs.takeIf { ms -> ms > 0 } }
        measure("очередь", once = true) { it.times.queueMs }
        measure("MT") { it.times.mtMs.takeIf { ms -> ms > 0 } }
        measure("ожидание показа") { it.wait }
        return LatencyStats(stats)
    }
}

/**
 * Общий на всё приложение держатель состояния: сервис пишет, UI и оверлей
 * читают. Синглтон, потому что оверлей живёт вне Activity и своего
 * ViewModel-скоупа у него нет.
 */
object SessionState {

    private val ids = AtomicLong()
    fun nextPhraseId(): Long = ids.incrementAndGet()

    private val _losses = MutableStateFlow(Losses())
    val losses = _losses.asStateFlow()
    private val _latency = MutableStateFlow(LatencyStats())
    val latency = _latency.asStateFlow()
    private var window = LatencyWindow()

    private val _shown = MutableSharedFlow<Phrase>(extraBufferCapacity = 8)
    val shown: Flow<Phrase> = _shown.asSharedFlow()

    private data class Entry(var phrase: Phrase, val active: Boolean, var shown: Boolean = false)
    private data class Voice(val name: String?, val ms: Long)
    private val entries = linkedMapOf<Long, Entry>()
    private val voices = linkedMapOf<Long, Voice>()

    private val _stage = MutableStateFlow<Stage>(Stage.Idle)
    val stage: StateFlow<Stage> = _stage.asStateFlow()

    private val _current = MutableStateFlow<Phrase?>(null)
    val current: StateFlow<Phrase?> = _current.asStateFlow()

    /**
     * Поток фраз для оверлея — именно канал, а не StateFlow.
     *
     * StateFlow конфлейтит: когда перевод отдаёт несколько предложений подряд
     * быстрее, чем оверлей успевает их забрать, промежуточные значения теряются
     * молча. Для индикатора это нормально, для субтитров — потеря текста. Канал с
     * запасом хранит все фразы, а при переполнении вытесняет самые старые, потому
     * что показывать пятиминутной давности перевод бессмысленно.
     */
    private val phraseEvents = Channel<Phrase>(
        capacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
        onUndeliveredElement = { if (it.revision == 0 && _stage.value !is Stage.Stopping) noteOverlayDropped() },
    )

    val phrases: Flow<Phrase> = phraseEvents.receiveAsFlow()

    private val _history = MutableStateFlow<List<Phrase>>(emptyList())
    val history: StateFlow<List<Phrase>> = _history.asStateFlow()

    private val _skipped = MutableStateFlow(0)

    /** Сколько сегментов отброшено за сессию: галлюцинации плюс back-pressure. */
    val skipped: StateFlow<Int> = _skipped.asStateFlow()

    /**
     * Что реально поднялось для озвучки: «Ирина (Piper)», «системный TTS» или
     * «не поднялась». Без этого «звука нет» неотличимо от «звук есть, но тихий», и
     * причину искать негде.
     */
    private val _voiceEngine = MutableStateFlow("")

    /** Сколько разных голосов уже различил распознаватель говорящих. */
    private val _speakerCount = MutableStateFlow(0)

    private val _speechLag = MutableStateFlow(0)

    /**
     * Сколько фраз ждёт озвучки. Показывается пользователю: озвучка неизбежно
     * отстаёт от видео, и лучше видеть насколько, чем догадываться.
     */
    val speechLag: StateFlow<Int> = _speechLag.asStateFlow()
    val voiceEngine: StateFlow<String> = _voiceEngine.asStateFlow()
    val speakerCount: StateFlow<Int> = _speakerCount.asStateFlow()

    private val _partial = MutableStateFlow("")

    /**
     * Предварительная гипотеза потокового распознавания: показывается сразу, до
     * перевода, чтобы было видно, что приложение слышит речь.
     */
    val partial: StateFlow<String> = _partial.asStateFlow()

    private val _overlaySettingsVersion = MutableStateFlow(0)

    /**
     * Счётчик правок настроек оверлея. UI его увеличивает, сервис слушает и
     * применяет изменения к живому окну — иначе ползунки шрифта и прозрачности
     * действовали бы только со следующей сессии.
     */
    val overlaySettingsVersion: StateFlow<Int> = _overlaySettingsVersion.asStateFlow()

    private val _dropped = MutableStateFlow(0)

    /** Сколько сегментов сброшено именно из-за отставания пайплайна. */
    val dropped: StateFlow<Int> = _dropped.asStateFlow()

    private val _audioLevel = MutableStateFlow(0)
    private val _audioLostMs = MutableStateFlow(0L)
    private val _noSignal = MutableStateFlow(false)
    private val _captionLagMs = MutableStateFlow(0L)
    private val _lateCaptions = MutableStateFlow(0)
    private val _translatorName = MutableStateFlow("")
    private val _speechVersion = MutableStateFlow(0)
    val audioLevel = _audioLevel.asStateFlow()
    val audioLostMs = _audioLostMs.asStateFlow()
    val noSignal = _noSignal.asStateFlow()
    val captionLagMs = _captionLagMs.asStateFlow()
    val lateCaptions = _lateCaptions.asStateFlow()
    val translatorName = _translatorName.asStateFlow()
    val speechVersion = _speechVersion.asStateFlow()

    fun notifySpeechSettingsChanged() { _speechVersion.update { it + 1 } }
    fun setTranslatorName(name: String) { _translatorName.value = name }
    fun audioMeter(level: Int, silent: Boolean) {
        _audioLevel.value = level.coerceIn(0, 100)
        _noSignal.value = silent
    }
    fun noteAudioLost(ms: Long) {
        _audioLostMs.update { it + ms.coerceAtLeast(0L) }
        _losses.update { it.copy(audioMs = it.audioMs + ms.coerceAtLeast(0L)) }
    }
    fun noteLate(count: Int) {
        _lateCaptions.update { it + count }
        _losses.update { it.copy(late = it.late + count) }
    }
    fun noteHidden(count: Int) { _losses.update { it.copy(hidden = it.hidden + count) } }
    fun noteOverlayDropped(count: Int = 1) { _losses.update { it.copy(overlayEvents = it.overlayEvents + count) } }
    fun noteSpeechLate() { _losses.update { it.copy(speechLate = it.speechLate + 1) } }
    fun noteSpeechOverflow() { _losses.update { it.copy(speechOverflow = it.speechOverflow + 1) } }
    fun noteSpeechError() { _losses.update { it.copy(speechErrors = it.speechErrors + 1) } }
    fun noteTranslationError() { _losses.update { it.copy(translationErrors = it.translationErrors + 1) } }

    @Synchronized
    fun captionShown(phrase: Phrase, nowMs: Long) {
        val entry = entries[phrase.id] ?: return
        if (!entry.active || entry.shown || _stage.value is Stage.Stopping) return
        entry.shown = true
        val latest = entry.phrase
        _captionLagMs.value = (nowMs - latest.endedAtMs).coerceAtLeast(0L)
        _latency.value = window.update(latest, nowMs)
        if (latest.speakable && !latest.uncertain && latest.warning.isNullOrBlank() && latest.translatedText.isNotBlank() &&
            !_shown.tryEmit(latest)) noteSpeechOverflow()
    }

    fun setStage(stage: Stage) {
        _stage.update { if (it is Stage.Stopping) it else stage }
    }

    @Synchronized
    fun latest(id: Long): Phrase? = entries[id]?.takeIf { it.active }?.phrase

    @Synchronized
    fun publish(phrase: Phrase, historyOnly: Boolean = false) {
        val entry = entries[phrase.id]
        val old = entry?.phrase
        val voice = voices[phrase.id] ?: voices[phrase.utteranceId]
        val item = phrase.copy(
            revision = old?.revision?.plus(1) ?: 0,
            speaker = voice?.name ?: phrase.speaker ?: old?.speaker,
            timings = if (voice != null && phrase.id == phrase.utteranceId) {
                phrase.timings.copy(speakerMs = voice.ms)
            } else phrase.timings,
        )
        val active = !historyOnly && _stage.value !is Stage.Stopping
        if (entry == null) {
            entries[item.id] = Entry(item, active)
            if (entries.size > MAX_HISTORY) entries.remove(entries.keys.first())
            _history.value = (_history.value + item).takeLast(MAX_HISTORY)
        } else {
            entry.phrase = item
            _history.value = _history.value.map { if (it.id == item.id) item else it }
        }
        _latency.value = window.update(item)
        if (active && entry?.active != false) {
            if (entry == null || _current.value?.id == item.id) _current.value = item
            phraseEvents.trySend(item)
        }
    }

    /** Голос может прийти до перевода или после показа сразу нескольких частей реплики. */
    @Synchronized
    fun updateSpeaker(id: Long, speaker: String?, speakerMs: Long = 0) {
        voices[id] = Voice(speaker, speakerMs)
        if (voices.size > MAX_HISTORY) voices.remove(voices.keys.first())
        entries.values.filter { it.phrase.id == id || it.phrase.utteranceId == id }
            .forEach { publish(it.phrase, historyOnly = !it.active) }
    }

    fun setVoiceEngine(what: String) {
        _voiceEngine.value = what
    }

    fun setSpeakerCount(count: Int) {
        _speakerCount.value = count.coerceAtLeast(0)
    }

    fun setSpeechLag(count: Int) {
        _speechLag.value = count.coerceAtLeast(0)
    }

    fun setPartial(text: String) {
        _partial.value = text
    }

    fun notifyOverlaySettingsChanged() {
        _overlaySettingsVersion.update { it + 1 }
    }

    fun noteSkipped() {
        _losses.update { it.copy(filtered = it.filtered + 1) }
        _skipped.update { it + 1 }
    }

    fun noteSegmentDropped() {
        _losses.update { it.copy(segments = it.segments + 1) }
        _dropped.update { it + 1 }
        _skipped.update { it + 1 }
    }

    fun noteDropped() {
        _losses.update { it.copy(utterances = it.utterances + 1) }
        _dropped.update { it + 1 }
        _skipped.update { it + 1 }
    }

    private fun discardPending() {
        entries.clear()
        voices.clear()
        while (phraseEvents.tryReceive().isSuccess) { /* закончилась сессия */ }
    }

    @Synchronized
    fun finish(error: String?) {
        discardPending()
        _partial.value = ""
        _current.value = null
        _voiceEngine.value = ""
        _speechLag.value = 0
        audioMeter(0, false)
        _stage.value = if (error == null) Stage.Idle else Stage.Error(error)
    }

    @Synchronized
    fun reset() {
        discardPending()
        _losses.value = Losses()
        _latency.value = LatencyStats()
        window = LatencyWindow()
        _stage.value = Stage.Idle
        _audioLevel.value = 0
        _audioLostMs.value = 0L
        _noSignal.value = false
        _captionLagMs.value = 0L
        _lateCaptions.value = 0
        _translatorName.value = ""
        _current.value = null
        _partial.value = ""
        _speechLag.value = 0
        _voiceEngine.value = ""
        _speakerCount.value = 0
        _skipped.value = 0
        _dropped.value = 0
    }

    @Synchronized
    fun clearHistory() {
        _history.value = emptyList()
    }

    private const val MAX_HISTORY = 400
}
