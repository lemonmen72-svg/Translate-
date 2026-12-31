package ru.translate.overlay.asr.tiny

import android.content.Context
import org.json.JSONArray
import java.io.Closeable
import java.io.File
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import kotlin.math.roundToLong

/**
 * Отсчёт времени идёт по действительно переданным отсчётам, с начала текущего сеанса.
 * Черновик заменяет предыдущее незавершённое высказывание. Пустой черновик очищает его.
 * Только final можно добавлять в историю и передавать на окончательный перевод.
 */
data class TinyUpdate(val text: String, val final: Boolean, val startMs: Long, val endMs: Long)

internal object TinyEvents {
    fun decode(raw: ByteArray?): List<TinyUpdate> {
        if (raw == null) return emptyList()
        val events = JSONArray(raw.toString(Charsets.UTF_8))
        val updates = ArrayList<TinyUpdate>(events.length())
        for (i in 0 until events.length()) {
            val event = events.getJSONObject(i)
            val commit = when (event.getString("type")) {
                "commit" -> true
                "partial" -> false
                // eou сообщает о возможной границе, но решение о фиксации ещё может измениться.
                else -> continue
            }
            var startMs = -1L
            var endMs = 0L
            val text = StringBuilder()
            fun append(words: JSONArray) {
                for (j in 0 until words.length()) {
                    val word = words.getJSONObject(j)
                    val s = word.getString("text")
                    if (s.isEmpty()) continue
                    if (text.isNotEmpty() && !word.optBoolean("join", false)) text.append(' ')
                    text.append(s)
                    if (startMs < 0) startMs = (word.getDouble("start") * 1000).roundToLong().coerceAtLeast(0)
                    endMs = maxOf(endMs, startMs, (word.getDouble("end") * 1000).roundToLong())
                }
            }
            if (commit) {
                append(event.getJSONArray("words"))
            } else {
                append(event.getJSONArray("open"))
                append(event.getJSONArray("tail"))
            }
            if (!commit || text.isNotBlank()) {
                updates.add(TinyUpdate(text.toString().trim(), commit, startMs.coerceAtLeast(0), endMs))
            }
        }
        return updates
    }
}

/** Один владелец JNI-сеанса. Синхронизация защищает указатель при остановке во время распознавания. */
class TinyRecognizer private constructor(private var handle: Long, private val asr: File, private val vad: File, private val language: String) : Closeable {
    private var finished = false

    @Synchronized
    fun push(samples: FloatArray): List<TinyUpdate> {
        check(handle != 0L && !finished) { "Сеанс TinyASR уже завершён" }
        require(samples.size in 1..512) { "Для TinyASR нужен кадр до 512 отсчётов" }
        return TinyEvents.decode(TinyNative.process(handle, samples))
    }

    /** Забрать остаток один раз, до освобождения сессии. */
    @Synchronized
    fun finish(): List<TinyUpdate> {
        if (handle == 0L || finished) return emptyList()
        finished = true
        return TinyEvents.decode(TinyNative.process(handle, null))
    }

    @Synchronized
    override fun close() {
        val ptr = handle
        handle = 0
        if (ptr != 0L) TinyNative.close(ptr)
    }

    /** После пропуска звука новая сессия не склеит слова по разные стороны разрыва. */
    @Synchronized
    internal fun reopen(): TinyRecognizer {
        close()
        return start(asr, vad, language)
    }

    companion object {
        /** Открывает только встроенные модели без сети. Вызывается на фоновом потоке. */
        fun open(context: Context, language: String): TinyRecognizer {
            require(language == "en" || language == "ru") { "TinyASR доступен для английского и русского" }
            val (asr, vad) = TinyModels.prepare(context)
            return start(asr, vad, language)
        }

        private fun start(asr: File, vad: File, language: String): TinyRecognizer {
            val ptr = try {
                TinyNative.open(asr.absolutePath, vad.absolutePath, language)
            } catch (e: LinkageError) {
                throw IllegalStateException("Нет библиотеки TinyASR для этого устройства. Выберите другой режим.", e)
            }
            check(ptr != 0L) { "Не удалось запустить TinyASR" }
            return TinyRecognizer(ptr, asr, vad, language)
        }
    }
}

private object TinyNative {
    init { System.loadLibrary("tinyasr_jni") }
    external fun open(asrPath: String, vadPath: String, language: String): Long
    external fun process(handle: Long, samples: FloatArray?): ByteArray?
    external fun close(handle: Long)
}

private object TinyModels {
    private class Pack(val asset: String, val name: String, val size: Long, val sha: String)

    private val speech = Pack(
        "speech.bin", "en-ru-uk.tzf", 38_257_705L,
        "78ab8bfdf294829dcc804ec9403283bb9ce4e69483ea59812c49ea5934b7ee69",
    )
    private val vad = Pack(
        "voice-activity.bin", "tiny-silero-vad.onnx", 2_204_103L,
        "f6f4407b41e05e277e7f5cfd9b9ae957b1dfe763c6076a934734c0b448e09b31",
    )

    @Synchronized
    fun prepare(context: Context): Pair<File, File> {
        val dir = File(context.noBackupFilesDir, "tinyasr-v10")
        check(dir.isDirectory || dir.mkdirs()) { "Не удалось создать каталог встроенного распознавания" }
        return extract(context, dir, speech) to extract(context, dir, vad)
    }

    /** Проверяем и при повторном открытии. Подмена через внешний ZIP исключена отдельным каталогом. */
    private fun extract(context: Context, dir: File, pack: Pack): File {
        val file = File(dir, pack.name)
        val digest = MessageDigest.getInstance("SHA-256")
        fun matches(): Boolean = digest.digest().joinToString("") { "%02x".format(it) } == pack.sha
        if (file.isFile && file.length() == pack.size) {
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            if (matches()) return file
        }
        val tmp = File.createTempFile("tiny-", ".part", dir)
        try {
            context.assets.open("tinyasr/" + pack.asset).use { raw ->
                DigestInputStream(GZIPInputStream(raw, 64 * 1024), digest).use { input ->
                    tmp.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
                }
            }
            check(tmp.length() == pack.size && matches()) { "Повреждена встроенная модель TinyASR" }
            check(tmp.renameTo(file)) { "Не удалось сохранить модель TinyASR. Проверьте свободное место." }
            return file
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }
}
