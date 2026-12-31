package ru.translate.overlay.capture

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlin.math.sqrt

/** Метка конца кадра по монотонным часам. Нумерация начинается до очереди. */
data class AudioFrame(
    val samples: FloatArray,
    val sequence: Long,
    val capturedAtMs: Long,
    val rms: Float,
)

internal fun pcmFrame(data: ShortArray, sequence: Long, capturedAtMs: Long): AudioFrame {
    require(data.isNotEmpty())
    var energy = 0.0
    val samples = FloatArray(data.size) { i ->
        val sample = data[i] / 32768f
        energy += sample.toDouble() * sample
        sample
    }
    return AudioFrame(samples, sequence, capturedAtMs, sqrt(energy / samples.size).toFloat())
}

/** До очереди. Оставляем начало потока и 3,584 с тишины для подтверждения
 * конца речи в том числе у модели 960 мс. Порог в один отсчёт учитывает
 * округление при сведении PCM. Даже один более сильный отсчёт сохраняем. */
internal class QuietFrames {
    private var remaining = 6

    fun keep(pcm: ShortArray): Boolean {
        if (pcm.any { it > 1 || it < -1 }) {
            remaining = 112
            return true
        }
        if (remaining == 0) return false
        remaining--
        return true
    }
}

/** Захват звука приложений, которые разрешили запись воспроизведения. */
class AudioCapture(private val context: Context, private val projection: MediaProjection) {
    fun frames(
        bufferedFrames: Int = 16,
        skipIdle: Boolean = false,
        meter: (Long, Float) -> Unit = { _, _ -> },
        stopped: () -> Boolean = { false },
    ): Flow<AudioFrame> = flow {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("Нет разрешения на запись звука. Разрешите доступ в настройках.")
        }
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        check(minBuffer > 0) { "Не удалось настроить запись звука 16 кГц" }

        val record = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minBuffer, FRAME_SAMPLES * 2 * 8))
            .setAudioPlaybackCaptureConfig(config)
            .build()

        // Один владелец записи. Неблокирующее чтение позволяет завершить сессию
        // даже при остановившемся аудиосервере. Исключения уходят в collect.
        try {
            check(record.state == AudioRecord.STATE_INITIALIZED) { "Не удалось создать аудиозапись" }
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                "Система не разрешила начать запись звука"
            }
            val pcm = ShortArray(FRAME_SAMPLES)
            val quiet = if (skipIdle) QuietFrames() else null
            var offset = 0
            var sequence = 0L
            var lastDataAt = SystemClock.elapsedRealtime()
            while (!stopped()) {
                currentCoroutineContext().ensureActive()
                val count = record.read(pcm, offset, pcm.size - offset, AudioRecord.READ_NON_BLOCKING)
                if (stopped()) break
                val now = SystemClock.elapsedRealtime()
                when {
                    count == AudioRecord.ERROR_DEAD_OBJECT ->
                        error("Системная запись прервалась. Запустите сессию заново.")
                    count < 0 -> error("Ошибка чтения звука (код $count). Запустите сессию заново.")
                    count == 0 -> {
                        // Тишина в аудиопотоке тоже даёт сэмплы. Здесь данных совсем нет.
                        check(now - lastDataAt < STALL_MS) {
                            "Система перестала передавать звук. Запустите сессию заново."
                        }
                        delay(8)
                    }
                    else -> {
                        lastDataAt = now
                        offset += count
                        // Silero требует ровно 512 отсчётов, read может вернуть меньше.
                        if (offset == pcm.size) {
                            if (quiet?.keep(pcm) != false) {
                                val frame = pcmFrame(pcm, sequence++, now)
                                meter(now, frame.rms)
                                emit(frame)
                            } else meter(now, 0f)
                            offset = 0
                        }
                    }
                }
            }
        } finally {
            runCatching { record.stop() }
            record.release()
        }
    }.buffer(capacity = bufferedFrames, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        .flowOn(Dispatchers.IO)

    companion object {
        const val SAMPLE_RATE = 16_000
        const val FRAME_SAMPLES = 512
        private const val STALL_MS = 5_000L
    }
}
