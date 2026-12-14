package ru.translate.overlay.tts

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Озвучка голосом Piper через sherpa-onnx.
 *
 * Системный TTS Android звучит механически, а голоса Piper (модели VITS) заметно
 * живее и работают полностью локально: около 19 МБ на голос плюс общий каталог
 * espeak-ng-data.
 *
 * Про espeak-ng-data: это несколько сотен мелких файлов, и sherpa-onnx требует
 * путь к каталогу на файловой системе. Поэтому в релизе моделей каталог лежит
 * одним ZIP — zip Android распаковывает штатным java.util.zip, а tar.bz2 не умеет.
 *
 * Проигрывание идёт через свой AudioTrack с usage ASSISTANT, а не MEDIA. Это
 * важно: захват аудио ловит USAGE_MEDIA, USAGE_GAME и USAGE_UNKNOWN, и озвучка
 * с usage MEDIA попадала бы в собственный захват — приложение распознавало бы
 * само себя.
 */
class PiperTts(
    modelPath: String,
    tokensPath: String,
    dataDir: String,
    private val speakerId: Int = 0,
    numThreads: Int = 2,
) {

    val speaking = AtomicBoolean(false)

    private val tts = OfflineTts(
        assetManager = null,
        config = OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                vits = OfflineTtsVitsModelConfig(
                    model = modelPath,
                    tokens = tokensPath,
                    dataDir = dataDir,
                ),
                numThreads = numThreads,
                provider = "cpu",
            ),
            // По одному предложению за раз: пайплайн и так режет текст на
            // предложения, а мелкая нарезка даёт более ранний старт звука.
            maxNumSentences = 1,
        ),
    )

    private val sampleRate = tts.sampleRate()

    private var track: AudioTrack? = null

    /** Вызовы сериализует SpeechQueue. Прерванный синтез нельзя выводить после включения. */
    suspend fun speakAndWait(text: String, speed: Float) = withContext(Dispatchers.IO) {
        if (text.isBlank()) return@withContext
        ensureActive()
        val audio = tts.generate(
            text = text,
            sid = speakerId,
            speed = speed.coerceIn(0.5f, 2.0f),
        )
        ensureActive()
        if (audio.samples.isEmpty()) return@withContext
        try {
            play(audio.samples)
        } catch (e: Exception) {
            // Отменённая фраза не должна оставаться в системном буфере.
            synchronized(this@PiperTts) {
                stop()
                // При сбое аудиосервера следующая фраза создаст новую дорожку.
                runCatching { track?.release() }
                track = null
            }
            throw e
        } finally {
            speaking.set(false)
        }
    }

    private suspend fun play(samples: FloatArray) {
        val ctx = currentCoroutineContext()
        val player = synchronized(this) {
            ctx.ensureActive()
            ensureTrack()
        }
        // Короткое слово может не заполнить порог запуска. Дополняем тишиной
        // до одного буфера, чтобы первый же короткий ответ прозвучал и на Android 10.
        val frames = if (samples.size < player.bufferSizeInFrames) {
            samples.copyOf(player.bufferSizeInFrames)
        } else samples
        val initialHead = player.playbackHeadPosition
        val deadline = System.nanoTime() + frames.size * 1_000_000_000L / sampleRate + TIMEOUT_NS
        var offset = 0
        while (offset < frames.size) {
            check(System.nanoTime() < deadline) { "Не удалось записать звук в AudioTrack" }
            val written = synchronized(this) {
                ctx.ensureActive()
                val count = player.write(frames, offset, frames.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                if (offset == 0 && count > 0) {
                    player.play()
                    speaking.set(true)
                }
                count
            }
            check(written >= 0) { "Ошибка AudioTrack (код $written)" }
            if (written == 0) delay(8)
            offset += written
        }
        // Позиция AudioTrack общая для всех фраз и переполняется через 2^32 кадра.
        while (playedSince(initialHead, player.playbackHeadPosition) < offset.toLong()) {
            check(System.nanoTime() < deadline) { "Озвучка не завершилась вовремя" }
            delay(10)
        }
    }

    private fun ensureTrack(): AudioTrack {
        track?.let { return it }
        val minBuffer = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_FLOAT,
        )
        val created = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    // Не MEDIA: иначе свой же голос попадёт в собственный захват.
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            // 200 мс моно PCM float, но не меньше системного минимума.
            .setBufferSizeInBytes(maxOf(minBuffer, (sampleRate / 5) * 4))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track = created
        return created
    }

    @Synchronized
    fun stop() {
        speaking.set(false)
        runCatching { track?.pause() }
        runCatching { track?.flush() }
    }

    /** Вызывается после полного завершения работника озвучки. */
    fun release() {
        stop()
        runCatching { track?.release() }
        track = null
        runCatching { tts.release() }
    }

    private companion object {
        const val TIMEOUT_NS = 5_000_000_000L
    }
}

internal fun playedSince(start: Int, now: Int): Long =
    (now.toLong() - start.toLong()) and 0xFFFF_FFFFL
