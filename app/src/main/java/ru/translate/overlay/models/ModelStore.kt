package ru.translate.overlay.models

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * Хранилище моделей.
 *
 * Модели не кладутся в APK: только один Whisper small — почти 500 МБ, а нужны
 * ещё VAD, MT и, возможно, денойз. Скачиваются при первом использовании в
 * приватный каталог приложения.
 *
 * Источник — релиз моделей этого же репозитория. Файлы там уже распакованные:
 * sherpa-onnx раздаёт модели архивами tar.bz2, а в Android нет ни tar, ни
 * bzip2 из коробки — распаковка вынесена в CI, чтобы не тащить на устройство
 * ещё одну библиотеку.
 */
class ModelStore internal constructor(private val root: File) {

    constructor(context: Context) : this(File(context.filesDir, "models"))

    init {
        root.mkdirs()
    }

    private val manifestFile = File(root, "manifest.json")

    /** Описание одного файла модели из манифеста. */
    data class Entry(val key: String, val file: String, val size: Long, val sha256: String)

    class MissingModelException(key: String) :
        IllegalStateException("В манифесте моделей нет ключа «$key»")

    fun localPath(entry: Entry): String = File(root, entry.file).absolutePath

    fun isDownloaded(entry: Entry): Boolean {
        val f = File(root, entry.file)
        return f.isFile && f.length() == entry.size
    }

    private fun cachedManifest(): Map<String, Entry> {
        if (!manifestFile.isFile) return emptyMap()
        return runCatching { parseManifest(manifestFile.readText()) }.getOrDefault(emptyMap())
    }

    private suspend fun refreshManifest(): Map<String, Entry> {
        var entries = emptyMap<String, Entry>()
        download(MANIFEST_URL, manifestFile, validate = { part ->
            entries = parseManifest(part.readText())
        })
        return entries
    }

    private fun parseManifest(text: String): Map<String, Entry> {
        val files = JSONObject(text).getJSONObject("files")
        val result = LinkedHashMap<String, Entry>()
        for (key in files.keys()) {
            val obj = files.getJSONObject(key)
            val entry = Entry(
                key = key,
                file = obj.getString("file"),
                size = obj.getLong("size"),
                sha256 = obj.getString("sha256"),
            )
            require(FILE_NAME.matches(entry.file) && entry.file != manifestFile.name &&
                entry.size > 0 && SHA.matches(entry.sha256)
            ) { "Некорректная запись в манифесте моделей: $key" }
            result[key] = entry
        }
        require(result.isNotEmpty()) { "Пустой манифест моделей" }
        return result
    }

    suspend fun resolve(keys: List<String>): List<Entry> =
        resolveFirstAvailable(listOf(keys)).second

    /** Сначала пробуем все цепочки локально. Отсутствие прямого zh→ru штатно. */
    internal suspend fun resolveFirstAvailable(
        candidates: List<List<String>>,
    ): Pair<Int, List<Entry>> = withContext(Dispatchers.IO) {
        require(candidates.isNotEmpty())
        choose(candidates, cachedManifest())?.let { return@withContext it }
        val updated = refreshManifest()
        choose(candidates, updated) ?: throw MissingModelException(candidates.last().first { it !in updated })
    }

    internal fun choose(
        candidates: List<List<String>>,
        map: Map<String, Entry>,
    ): Pair<Int, List<Entry>>? {
        var first: Pair<Int, List<Entry>>? = null
        for ((index, keys) in candidates.withIndex()) {
            if (keys.any { it !in map }) continue
            val entries = keys.map { map.getValue(it) }
            if (entries.all(::isDownloaded)) return index to entries
            if (first == null) first = index to entries
        }
        return first
    }

    /** Проверяем и скачанные ранее файлы. Совпадения размера недостаточно. */
    suspend fun ensure(
        entries: List<Entry>,
        onProgress: (String, Int) -> Unit = { _, _ -> },
    ) = withContext(Dispatchers.IO) {
        try {
            ensureEntries(entries, onProgress)
        } catch (error: InvalidModel) {
            // Под теми же именами могли выпустить новые модели. Обновляем весь
            // комплект, чтобы новые веса не работали со старым словарём.
            val latest = refreshManifest()
            val updated = entries.map { old ->
                val entry = latest[old.key] ?: throw MissingModelException(old.key)
                check(entry.file == old.file) { "Каталог моделей изменился. Повторите запуск" }
                entry
            }
            if (updated == entries) throw error
            ensureEntries(updated, onProgress)
        }
    }

    private suspend fun ensureEntries(
        entries: List<Entry>,
        onProgress: (String, Int) -> Unit,
    ) {
        val missing = entries.filterNot { entry ->
            isDownloaded(entry) && sha256(File(root, entry.file)).equals(entry.sha256, true)
        }
        if (missing.isEmpty()) return
        val totalBytes = missing.sumOf { it.size }.coerceAtLeast(1)
        var done = 0L
        for (entry in missing) {
            val target = File(root, entry.file)
            val label = "${entry.file} (${entry.size / 1_000_000} МБ)"
            var lastPercent = (done * 100 / totalBytes).toInt()
            onProgress(label, lastPercent)
            download(DOWNLOAD_BASE + entry.file, target, validate = { part ->
                if (part.length() != entry.size || !sha256(part).equals(entry.sha256, true)) {
                    throw InvalidModel(entry.file)
                }
            }) { bytes ->
                val percent = ((done + bytes) * 100 / totalBytes).toInt().coerceIn(0, 99)
                if (lastPercent != percent) onProgress(label, percent)
                lastPercent = percent
            }
            done += entry.size
        }
        onProgress("Готово", 100)
    }

    private class InvalidModel(name: String) :
        IllegalStateException("Размер или контрольная сумма $name не совпали")

    /**
     * Распаковывает ZIP в подкаталог и возвращает путь к нему.
     *
     * Нужно для каталога espeak-ng-data, без которого не работают голоса Piper:
     * это несколько сотен мелких файлов, а sherpa-onnx требует путь к каталогу
     * на файловой системе. ZIP выбран потому, что его Android распаковывает
     * штатным java.util.zip, а tar.bz2, в котором модели раздаёт sherpa-onnx, —
     * не умеет.
     */
    suspend fun unpackZip(
        entry: Entry,
        dirName: String,
        onProgress: (String, Int) -> Unit = { _, _ -> },
    ): String = withContext(Dispatchers.IO) {
        val target = File(root, dirName)
        val marker = File(target, ".unpacked")
        val archive = File(root, entry.file)
        require(archive.isFile) { "Архив ${entry.file} не скачан" }
        val archiveHash = sha256(archive)
        if (marker.isFile && marker.readText() == archiveHash) return@withContext unpackedPath(target)

        onProgress("Распаковка $dirName", 0)
        target.deleteRecursively()
        target.mkdirs()

        ZipInputStream(archive.inputStream().buffered()).use { zip ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val item = zip.nextEntry ?: break
                // Защита от выхода за пределы каталога через «..» в имени.
                val out = File(target, item.name).canonicalFile
                if (!out.path.startsWith(target.canonicalFile.path + File.separator)) {
                    zip.closeEntry()
                    continue
                }
                if (item.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    out.outputStream().use { output -> zip.copyTo(output) }
                }
                zip.closeEntry()
            }
        }
        marker.writeText(archiveHash)
        onProgress("Распаковка $dirName", 100)

        unpackedPath(target)
    }

    private fun unpackedPath(target: File): String {
        // Часть архивов кладёт всё в один корневой каталог — тогда нужный путь
        // на уровень глубже.
        val children = target.listFiles()?.filter { it.name != ".unpacked" } ?: emptyList()
        val single = children.singleOrNull()
        return if (single != null && single.isDirectory) {
            single.absolutePath
        } else {
            target.absolutePath
        }
    }

    /** Освобождает место: удаляет все скачанные модели. */
    fun deleteAll() {
        root.listFiles()?.forEach { it.deleteRecursively() }
        root.mkdirs()
    }

    fun usedBytes(): Long =
        root.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    /** Проверенный временный файл заменяет старый за одну операцию. */
    private suspend fun download(
        url: String,
        target: File,
        validate: suspend (File) -> Unit,
        onBytes: (Long) -> Unit = {},
    ) {
        val part = File.createTempFile("download-", ".part", root)
        try {
            var current = URL(url)
            var redirects = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                require(current.protocol == "https") { "Ожидается HTTPS" }
                val conn = (current.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 12_000
                    readTimeout = 15_000
                    instanceFollowRedirects = false
                }
                try {
                    val code = conn.responseCode
                    if (code in 300..399) {
                        val location = conn.getHeaderField("Location")
                        check(location != null && ++redirects <= 5) { "Ошибка перенаправления для $url" }
                        current = URL(current, location)
                        continue
                    }
                    check(code == HttpURLConnection.HTTP_OK) { "HTTP $code при загрузке $url" }
                    conn.inputStream.use { input ->
                        part.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var written = 0L
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                written += read
                                onBytes(written)
                            }
                        }
                    }
                    break
                } finally {
                    conn.disconnect()
                }
            }
            validate(part)
            currentCoroutineContext().ensureActive()
            Files.move(
                part.toPath(), target.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            part.delete()
        }
    }

    private suspend fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        private val FILE_NAME = Regex("[a-zA-Z0-9_-][a-zA-Z0-9._-]*")
        private val SHA = Regex("[a-fA-F0-9]{64}")

        /** Релиз моделей в этом же репозитории. */
        const val RELEASE_TAG = "models-v1"
        private const val REPO = "lemonmen72-svg/Translate-"
        const val DOWNLOAD_BASE =
            "https://github.com/$REPO/releases/download/$RELEASE_TAG/"
        const val MANIFEST_URL = DOWNLOAD_BASE + "manifest.json"
    }
}

/** Логические ключи файлов в манифесте моделей. */
object ModelKeys {
    const val SILERO_VAD = "silero_vad"
    const val GTCRN = "gtcrn"
    const val PUNCT_MODEL = "punct_model"

    /** Модель эмбеддингов голоса: обучена сразу на китайском и английском. */
    const val SPEAKER_MODEL = "speaker_campplus_zh_en"

    fun whisperEncoder(model: String) = "$model.encoder"
    fun whisperDecoder(model: String) = "$model.decoder"
    fun whisperTokens(model: String) = "$model.tokens"

    fun streamEncoder(model: String) = "$model.encoder"
    fun streamDecoder(model: String) = "$model.decoder"
    fun streamJoiner(model: String) = "$model.joiner"
    fun streamTokens(model: String) = "$model.tokens"

    fun voiceModel(voice: String) = "$voice.model"
    fun voiceTokens(voice: String) = "$voice.tokens"

    const val ESPEAK_DATA = "espeak-ng-data"

    fun mtEncoder(pair: String) = "opus-mt-$pair.encoder"
    fun mtDecoder(pair: String) = "opus-mt-$pair.decoder"
    fun mtSource(pair: String) = "opus-mt-$pair.source_spm"
    fun mtTarget(pair: String) = "opus-mt-$pair.target_vocab"
    fun mtMeta(pair: String) = "opus-mt-$pair.meta"
}
