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
    private val pairs: List<String>,
    var gameGlossary: Boolean,
) : Translator {

    override val accelerated: Boolean get() = stages.all { it.accelerated }

    override fun setBeamLimit(limit: Int) = stages.forEach { it.setBeamLimit(limit) }

    override suspend fun prepare(onProgress: (String, Int) -> Unit) = Unit

    override suspend fun translate(text: String): MtResult = withContext(Dispatchers.Default) {
        val jobContext = coroutineContext
        TranslationQuality.translate(text, pairs, gameGlossary) { index, part ->
            stages[index].decode(part) { jobContext.ensureActive() }
        }
    }

    override fun release() {
        stages.forEach { runCatching { it.close() } }
    }

    companion object {

        /** Та же подготовка доступна с экрана загрузки, без запуска ONNX. */
        suspend fun prepareFast(store: ModelStore, entries: List<ModelStore.Entry>): Int =
            withContext(Dispatchers.IO) {
                entries.distinctBy { it.key }.count { FastDecoder.prepare(store, it) != null }
            }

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
            gameGlossary: Boolean = false,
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
                        val decoder = byKey.getValue(ModelKeys.mtDecoder(pair))
                        val fast = FastDecoder.prepare(store, decoder)
                        stages.add(
                            Seq2SeqOnnx.load(
                                encoderPath = path(ModelKeys.mtEncoder(pair)),
                                decoderPath = path(ModelKeys.mtDecoder(pair)),
                                sourceSpmJson = File(path(ModelKeys.mtSource(pair))).readText(),
                                vocabJson = File(path(ModelKeys.mtTarget(pair))).readText(),
                                metaJson = File(path(ModelKeys.mtMeta(pair))).readText(),
                                beams = beams,
                                fastDecoderPath = fast?.absolutePath,
                            )
                        )
                    }
                }
                return OpusMtTranslator(stages, chains[choice], gameGlossary)
            } catch (error: Throwable) {
                stages.forEach { runCatching { it.close() } }
                throw error
            }
        }
    }
}
