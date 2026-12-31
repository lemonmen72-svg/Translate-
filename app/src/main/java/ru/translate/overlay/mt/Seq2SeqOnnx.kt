package ru.translate.overlay.mt

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.json.JSONObject
import java.io.Closeable
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * Инференс модели перевода «энкодер-декодер» через onnxruntime.
 *
 * Подходит и для Marian (Opus-MT), и для T5 — у обоих после экспорта через
 * optimum одинаковая форма графа: энкодер берёт `input_ids` и `attention_mask`,
 * декодер берёт `input_ids`, `encoder_attention_mask` и `encoder_hidden_states`.
 * Различия вынесены в метаданные: стартовый токен декодера и префикс задачи
 * (у T5 это «translate to ru: »).
 *
 * **Beam search, а не жадное декодирование.** Это существенно: обе модели
 * обучались с `num_beams = 4`, и жадный поиск заметно теряет качество — как раз
 * на согласованиях и на выборе правильного значения многозначного слова. В
 * первой версии стоял жадный поиск, и это была одна из причин плохого перевода.
 *
 * KV-кеша нет: на каждом шаге декодеру подаётся вся последовательность заново.
 * Зато все луки считаются одним батчем, поэтому beam search обходится не в
 * четыре раза дороже, а примерно в полтора.
 */
class Seq2SeqOnnx private constructor(
    private val env: OrtEnvironment,
    private val options: OrtSession.SessionOptions,
    private val encoder: OrtSession,
    private var decoder: OrtSession,
    private val tokenizer: SentencePieceUnigram,
    private val pieceToId: Map<String, Int>,
    private val idToPiece: Array<String>,
    private val meta: Meta,
    private val beams: Int,
    private var fallbackPath: String?,
) : Closeable {

    val accelerated: Boolean get() = fallbackPath != null
    @Volatile private var beamLimit = beams
    fun setBeamLimit(limit: Int) { beamLimit = limit.coerceIn(1, beams) }

    data class Meta(
        val padId: Int,
        val eosId: Int,
        val unkId: Int,
        val decoderStartId: Int,
        val maxSourceTokens: Int,
        val maxTargetTokens: Int,
        /** Префикс задачи для T5. Для Marian пустой. */
        val sourcePrefix: String,
        /** Добавлять ли eos в конец входа. Marian — да, T5 — да. */
        val appendEosToSource: Boolean,
    )

    fun translate(text: String): String = translate(text) {}

    internal fun translate(text: String, checkActive: () -> Unit): String =
        decode(text, checkActive).text

    internal fun decode(text: String, checkActive: () -> Unit): Decoded {
        val pieces = tokenizer.encode(meta.sourcePrefix + text)
        if (pieces.isEmpty()) return Decoded("")
        var truncated = false
        val width = beamLimit
        val limit = meta.maxSourceTokens - if (meta.appendEosToSource) 1 else 0
        // Редкий случай длинного входа без пробелов. Не отбрасываем конец текста.
        val translation = pieces.chunked(limit).joinToString(" ") { chunk ->
            checkActive()
            val sourceIds = LongArray(chunk.size + if (meta.appendEosToSource) 1 else 0)
            for ((i, piece) in chunk.withIndex()) {
                sourceIds[i] = (pieceToId[piece] ?: meta.unkId).toLong()
            }
            if (meta.appendEosToSource) sourceIds[chunk.size] = meta.eosId.toLong()
            val result = translateChunk(sourceIds, width, checkActive)
            truncated = truncated || result.truncated
            result.text
        }
        return Decoded(translation, truncated)
    }

    private fun translateChunk(sourceIds: LongArray, width: Int, checkActive: () -> Unit): Decoded {
        val sourceLen = sourceIds.size
        val (hiddenFlat, model) = tensor(sourceIds, 1, sourceLen.toLong()).use { ids ->
            tensor(LongArray(sourceLen) { 1L }, 1, sourceLen.toLong()).use { mask ->
                encoder.run(mapOf("input_ids" to ids, "attention_mask" to mask)).use { result ->
                    val hidden = result.get(0) as OnnxTensor
                    val width = hidden.info.shape[2].toInt()
                    val data = FloatArray(sourceLen * width)
                    hidden.floatBuffer.get(data)
                    data to width
                }
            }
        }

        val search = BeamSearch(meta.decoderStartId, meta.padId, meta.eosId, width)
        var hiddenBatch: OnnxTensor? = null
        var maskBatch: OnnxTensor? = null
        var previousBatch = 0
        try {
            for (step in 0 until meta.maxTargetTokens) {
                val live = search.live
                if (live.isEmpty()) break
                checkActive()
                val batch = live.size
                val stepLen = live[0].tokens.size
                val decoderIds = LongArray(batch * stepLen) { i ->
                    live[i / stepLen].tokens[i % stepLen].toLong()
                }

                // Состояния энкодера и маска одинаковы на всех шагах одной ширины.
                if (batch != previousBatch) {
                    hiddenBatch?.close()
                    maskBatch?.close()
                    hiddenBatch = tileHidden(hiddenFlat, sourceLen, model, batch)
                    maskBatch = tensor(
                        LongArray(batch * sourceLen) { 1L },
                        batch.toLong(), sourceLen.toLong(),
                    )
                    previousBatch = batch
                }
                tensor(decoderIds, batch.toLong(), stepLen.toLong()).use { ids ->
                    val inputs = mapOf(
                        "input_ids" to ids,
                        "encoder_attention_mask" to checkNotNull(maskBatch),
                        "encoder_hidden_states" to checkNotNull(hiddenBatch),
                    )
                    // При несовместимом ядре ORT повторяем тот же шаг с исходным
                    // графом. До проверки формы состояние поиска не меняется.
                    fun runStep() {
                        decoder.run(inputs).use { out ->
                            val logits = out.get(0) as OnnxTensor
                            val shape = logits.info.shape
                            val stride = outputStride(shape, batch, stepLen)
                            search.advance(logits.floatBuffer, shape[2].toInt(), stride)
                        }
                    }
                    try {
                        runStep()
                    } catch (error: Exception) {
                        val path = fallbackPath ?: throw error
                        checkActive()
                        val original = env.createSession(path, options)
                        runCatching { decoder.close() }
                        decoder = original
                        fallbackPath = null
                        runStep()
                    }
                }
            }
        } finally {
            runCatching { maskBatch?.close() }
            runCatching { hiddenBatch?.close() }
        }
        val text = tokenizer.decodePieces(search.bestTokens().map { idToPiece.getOrElse(it) { "" } })
        return Decoded(text, search.truncated)
    }

    /** Повторяет скрытые состояния энкодера на все луки одним батчем. */
    private fun tileHidden(
        hiddenFlat: FloatArray,
        sourceLen: Int,
        model: Int,
        batch: Int,
    ): OnnxTensor {
        val perItem = sourceLen * model
        val data = FloatArray(batch * perItem)
        for (b in 0 until batch) {
            System.arraycopy(hiddenFlat, 0, data, b * perItem, perItem)
        }
        return OnnxTensor.createTensor(
            env,
            FloatBuffer.wrap(data),
            longArrayOf(batch.toLong(), sourceLen.toLong(), model.toLong()),
        )
    }

    private fun tensor(data: LongArray, vararg shape: Long): OnnxTensor =
        OnnxTensor.createTensor(env, LongBuffer.wrap(data), shape)

    override fun close() {
        runCatching { decoder.close() }
        runCatching { encoder.close() }
        runCatching { options.close() }
    }

    companion object {

        /** ONNX отдаёт [пакет, позиции, словарь]. В новом графе позиция одна. */
        internal fun outputStride(shape: LongArray, batch: Int, stepLen: Int): Int {
            require(shape.size == 3 && shape[0] == batch.toLong())
            require(shape[1] == 1L || shape[1] == stepLen.toLong())
            require(shape[2] in 1..Int.MAX_VALUE.toLong() / shape[1] / batch)
            return (shape[1] * shape[2]).toInt()
        }

        fun load(
            encoderPath: String,
            decoderPath: String,
            sourceSpmJson: String,
            vocabJson: String,
            metaJson: String,
            numThreads: Int = 2,
            beams: Int = 4,
            fastDecoderPath: String? = null,
        ): Seq2SeqOnnx {
            val env = OrtEnvironment.getEnvironment()
            val vocab = JSONObject(vocabJson)
            val pieceToId = HashMap<String, Int>(vocab.length() * 2)
            var maxId = 0
            for (key in vocab.keys()) {
                val id = vocab.getInt(key)
                pieceToId[key] = id
                if (id > maxId) maxId = id
            }
            val idToPiece = Array(maxId + 1) { "" }
            for ((piece, id) in pieceToId) idToPiece[id] = piece

            val metaObj = JSONObject(metaJson)
            val padId = metaObj.optInt("pad_token_id", pieceToId["<pad>"] ?: 0)
            val meta = Meta(
                padId = padId,
                eosId = metaObj.optInt("eos_token_id", pieceToId["</s>"] ?: 0),
                unkId = metaObj.optInt("unk_token_id", pieceToId["<unk>"] ?: 1),
                decoderStartId = metaObj.optInt("decoder_start_token_id", padId),
                maxSourceTokens = metaObj.optInt("max_source_tokens", 256),
                maxTargetTokens = metaObj.optInt("max_target_tokens", 200),
                sourcePrefix = metaObj.optString("source_prefix", ""),
                appendEosToSource = metaObj.optBoolean("append_eos_to_source", true),
            )

            val tokenizer = SentencePieceUnigram.fromJson(sourceSpmJson)
            val options = OrtSession.SessionOptions()
            var encoder: OrtSession? = null
            var decoder: OrtSession? = null
            try {
                options.setIntraOpNumThreads(numThreads)
                options.setInterOpNumThreads(1)
                options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                encoder = env.createSession(encoderPath, options)
                val fast = fastDecoderPath?.let {
                    try { env.createSession(it, options) } catch (_: Exception) { null }
                }
                decoder = fast ?: env.createSession(decoderPath, options)
                return Seq2SeqOnnx(
                    env, options, encoder, decoder, tokenizer, pieceToId, idToPiece, meta,
                    beams.coerceIn(1, 8), if (fast == null) null else decoderPath,
                )
            } catch (error: Throwable) {
                runCatching { decoder?.close() }
                runCatching { encoder?.close() }
                runCatching { options.close() }
                throw error
            }
        }
    }
}
