package ru.translate.overlay.models

import ru.translate.overlay.core.AsrMode
import ru.translate.overlay.core.ChunkSize
import ru.translate.overlay.core.DenoiseMode
import ru.translate.overlay.core.MtBackend
import ru.translate.overlay.core.Profile
import ru.translate.overlay.core.SourceLang
import ru.translate.overlay.core.Voice
import ru.translate.overlay.mt.MlKitTranslator
import ru.translate.overlay.mt.OpusMtTranslator

/** Снимок настроек для подготовки моделей без запуска захвата звука. */
internal data class ModelPlan(
    val lang: SourceLang,
    val profile: Profile,
    val chunk: ChunkSize,
    val backend: MtBackend,
    val speakerLabels: Boolean,
    val tts: Boolean,
    val voice: Voice,
    val denoise: DenoiseMode,
    val punctuation: Boolean,
) {
    val tiny = profile == Profile.TINY_ASR && profile.supports(lang)
    private val streaming = profile.asrMode == AsrMode.STREAMING
    private val streamModel = lang.streamingModel(chunk)
    private val needsDenoise = !streaming && denoise == DenoiseMode.GTCRN
    private val needsPunctuation = !tiny && punctuation && lang.supportsPunctuationModel &&
        !(streaming && streamModel.hasPunctuation)
    private val piper = voice.modelId.takeIf { tts }

    val needsMlKit = lang.needsTranslation && backend == MtBackend.ML_KIT

    internal val baseKeys = buildList {
        if (tiny) {
            // Распознаватель и VAD встроены в APK. Никаких запросов к ZIP для них.
        } else if (streaming) {
            val model = streamModel.id
            add(ModelKeys.streamEncoder(model))
            add(ModelKeys.streamDecoder(model))
            add(ModelKeys.streamJoiner(model))
            add(ModelKeys.streamTokens(model))
        } else {
            val model = profile.asrModel.id
            add(ModelKeys.SILERO_VAD)
            add(ModelKeys.whisperEncoder(model))
            add(ModelKeys.whisperDecoder(model))
            add(ModelKeys.whisperTokens(model))
        }
        if (needsDenoise) add(ModelKeys.GTCRN)
        if (needsPunctuation) add(ModelKeys.PUNCT_MODEL)
        if (speakerLabels) add(ModelKeys.SPEAKER_MODEL)
        if (piper != null) {
            add(ModelKeys.voiceModel(piper))
            add(ModelKeys.voiceTokens(piper))
            add(ModelKeys.ESPEAK_DATA)
        }
    }

    internal val opusCandidates = if (lang.needsTranslation && backend == MtBackend.OPUS_MT) {
        lang.opusMtChains.map { pairs -> pairs.flatMap { OpusMtTranslator.keysFor(it) } }
    } else {
        emptyList()
    }

    /** Полный объём загрузки из models-v1 без учёта кеша и пакетов Google. */
    val approxMb: Int
        get() {
            var mb = if (tiny) 0 else if (streaming) streamModel.approxMb else profile.asrModel.approxMb + 1
            if (needsDenoise) mb += 1
            if (needsPunctuation) mb += 76
            if (speakerLabels) mb += 28
            if (piper != null) mb += 28 // Голос и ZIP с данными eSpeak.
            if (opusCandidates.isNotEmpty()) {
                mb += when (lang) {
                    SourceLang.EN -> 144
                    SourceLang.JA -> 148
                    SourceLang.ZH -> 148 + 144 // В models-v1 есть только zh→en→ru.
                    SourceLang.RU -> 0
                }
            }
            return mb
        }

    suspend fun requiredFiles(store: ModelStore): List<ModelStore.Entry> {
        val base = if (baseKeys.isEmpty()) emptyList() else store.resolve(baseKeys)
        val translation = if (opusCandidates.isEmpty()) {
            emptyList()
        } else {
            store.resolveFirstAvailable(opusCandidates).second
        }
        return base + translation
    }

    suspend fun download(store: ModelStore, onProgress: (String, Int) -> Unit) {
        onProgress("Проверка моделей", 0)
        val inputs = requiredFiles(store.forSession())
        if (inputs.isNotEmpty()) store.ensure(inputs) { label, percent ->
            if (percent < 100) onProgress(label, percent)
        }
        if (opusCandidates.isNotEmpty()) {
            onProgress("Подготовка быстрого Opus-MT", 99)
            OpusMtTranslator.prepareFast(store, inputs)
        }
        if (needsMlKit) {
            // ML Kit не сообщает объём загрузки. Выводим отдельный этап.
            val translator = MlKitTranslator(lang)
            try {
                translator.prepare { label, _ -> onProgress("ML Kit · $label", 99) }
            } finally {
                translator.release()
            }
        }
        onProgress("Модели готовы", 100)
    }
}
