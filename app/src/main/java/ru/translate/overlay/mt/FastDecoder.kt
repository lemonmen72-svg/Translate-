package ru.translate.overlay.mt

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import ru.translate.overlay.models.ModelKeys
import ru.translate.overlay.models.ModelStore
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.Base64

/** Исходные веса неизменны. Поправки из APK работают только с известными SHA-256. */
internal object FastDecoder {
    private val pairs = listOf("en-ru", "ja-ru", "zh-en")

    /** Вызывается на Dispatchers.IO. Сбой необязательного ускорения не мешает переводу. */
    suspend fun prepare(store: ModelStore, entry: ModelStore.Entry): File? {
        val pair = pairs.firstOrNull { ModelKeys.mtDecoder(it) == entry.key } ?: return null
        return try {
            val json = store.asset("fastmt/$pair.json")?.bufferedReader()?.use { it.readText() }
                ?: return null
            val patch = JSONObject(json)
            if (patch.getString("source") != entry.sha256.lowercase() || !store.verified(entry)) return null
            val context = currentCoroutineContext()
            materialize(File(store.localPath(entry)), store.fastDir, pair, patch) { context.ensureActive() }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
    }

    /** Проверяем и ранее созданную копию. При первом запуске хешируем прямо при записи. */
    internal fun materialize(
        source: File, directory: File, pair: String, patch: JSONObject, checkActive: () -> Unit,
    ): File {
        require(pair in pairs && patch.getInt("version") == 1)
        val expected = patch.getString("result")
        val size = patch.getLong("size")
        val target = File(directory, "opus-mt-$pair-decoder.last.int8.onnx")
        val hash = MessageDigest.getInstance("SHA-256")
        fun digest() = hash.digest().joinToString("") { "%02x".format(it) }
        val buffer = ByteArray(128 * 1024)
        if (target.isFile && target.length() == size) {
            target.inputStream().use { input ->
                while (true) {
                    checkActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    hash.update(buffer, 0, count)
                }
            }
            if (digest() == expected) return target
        }
        directory.mkdirs()
        val temp = File.createTempFile("decoder-$pair-", ".part", directory)
        try {
            RandomAccessFile(source, "r").use { input ->
                DigestOutputStream(temp.outputStream(), hash).use { output ->
                    val steps = patch.getJSONArray("steps")
                    for (i in 0 until steps.length()) {
                        val step = steps.getJSONArray(i)
                        var keep = step.getLong(0)
                        val skip = step.getLong(1)
                        require(keep >= 0 && skip >= 0 && keep + skip <= input.length() - input.filePointer)
                        while (keep > 0) {
                            checkActive()
                            val count = minOf(keep, buffer.size.toLong()).toInt()
                            input.readFully(buffer, 0, count)
                            output.write(buffer, 0, count)
                            keep -= count
                        }
                        input.seek(input.filePointer + skip)
                        output.write(Base64.getDecoder().decode(step.getString(2)))
                    }
                    check(input.filePointer == input.length())
                }
            }
            check(temp.length() == size && digest() == expected)
            checkActive()
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return target
        } finally {
            temp.delete()
        }
    }
}
