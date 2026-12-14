package ru.translate.overlay.mt

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import ru.translate.overlay.core.SourceLang
import ru.translate.overlay.models.ModelKeys
import ru.translate.overlay.models.ModelStore
import java.io.File

/**
 * Перевод компактными билингвальными моделями Opus-MT в ONNX.
 *
 * Это основной бэкенд. Проверка на живых фразах показала, что почти все ошибки,
 * замеченные в первой версии, были ошибками ML Kit, а не пайплайна: терялся род
 * («монахином, которому», «Карла никогда не видел») и куски смысла («и было
 * ужасно» вместо «была в ужасе от этого вида»). Opus-MT на тех же фразах даёт
 * правильный род и сохраняет смысл.
 *
 * Две вещи, без которых качество проседает:
 *  * **beam search вместо жадного декодирования.** Модели обучались с
 *    `num_beams = 4`; замер показал, что жадный поиск меняет результат в
 *    четырёх фразах из шести, и всегда к худшему — теряются уточнения вроде
 *    «все равно».
 *  * **перевод по предложениям.** Модель обучена на отдельных предложениях, а
 *    в первой версии ей подавали весь распознанный кусок целиком — на реальном
 *    примере это было четыре предложения одной строкой.
 *
 * Для китайского прямой модели zh→ru не существует, поэтому он идёт zh→en→ru.
 */
class OpusMtTranslator private constructor(
    private val stages: List<Seq2SeqOnnx>,
) : Translator {

    override suspend fun prepare(onProgress: (String, Int) -> Unit) = Unit

    override suspend fun translate(text: String): MtResult = withContext(Dispatchers.Default) {
        val started = System.nanoTime()
        val jobContext = coroutineContext
        val sentences = TextSplitter.split(text)
        val out = StringBuilder(text.length + 16)
        for (sentence in sentences) {
            var current = sentence
            for (stage in stages) {
                current = stage.translate(current) { jobContext.ensureActive() }
                if (current.isBlank()) break
            }
            if (current.isBlank()) continue
            if (out.isNotEmpty()) out.append(' ')
            out.append(current.trim())
        }
        MtResult(out.toString().trim(), (System.nanoTime() - started) / 1_000_000)
    }

    override fun release() {
        stages.forEach { runCatching { it.close() } }
    }

    companion object {

        /** Ключи файлов одной пары. */
        fun keysFor(pair: String): List<String> = listOf(
            ModelKeys.mtEncoder(pair),
            ModelKeys.mtDecoder(pair),
            ModelKeys.mtSource(pair),
            ModelKeys.mtTarget(pair),
            ModelKeys.mtMeta(pair),
        )

        /**
         * Выбирает лучшую доступную цепочку, докачивает модели и поднимает их.
         *
         * Бросает исключение, если моделей нет: вызывающая сторона откатывается
         * на быстрый бэкенд, а не падает.
         */
        suspend fun create(
            lang: SourceLang,
            store: ModelStore,
            beams: Int,
            onProgress: (String, Int) -> Unit = { _, _ -> },
        ): OpusMtTranslator {
            val chains = lang.opusMtChains
            require(chains.isNotEmpty()) { "Для ${lang.title} перевод не нужен" }

            val (choice, entries) = store.resolveFirstAvailable(
                chains.map { chain -> chain.flatMap { keysFor(it) } }
            )
            store.ensure(entries, onProgress)
            val byKey = entries.associateBy { it.key }
            fun path(key: String) = store.localPath(byKey.getValue(key))
            val stages = mutableListOf<Seq2SeqOnnx>()
            try {
                withContext(Dispatchers.IO) {
                    for (pair in chains[choice]) {
                        ensureActive()
                        stages.add(
                            Seq2SeqOnnx.load(
                                encoderPath = path(ModelKeys.mtEncoder(pair)),
                                decoderPath = path(ModelKeys.mtDecoder(pair)),
                                sourceSpmJson = File(path(ModelKeys.mtSource(pair))).readText(),
                                vocabJson = File(path(ModelKeys.mtTarget(pair))).readText(),
                                metaJson = File(path(ModelKeys.mtMeta(pair))).readText(),
                                beams = beams,
                            )
                        )
                    }
                }
                return OpusMtTranslator(stages)
            } catch (error: Throwable) {
                stages.forEach { runCatching { it.close() } }
                throw error
            }
        }
    }
}
