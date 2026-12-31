package ru.translate.overlay.models

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/** Проверенные модели в каталоге приложения. Источники — выбранная папка или ZIP, APK и релиз GitHub. */
class ModelStore internal constructor(
    private val root: File,
    private val openAsset: (String) -> InputStream? = { null },
    private val remote: (suspend (String, File, (Long) -> Unit) -> Unit)? = null,
    private val external: suspend () -> ExternalSource? = { null },
) {
    constructor(context: Context) : this(
        File(context.filesDir, "models"),
        openAsset = { path ->
            try {
                context.assets.open(path)
            } catch (_: FileNotFoundException) {
                null
            }
        },
        external = { ExternalModels.open(context) },
    )

    init {
        root.mkdirs()
    }

    internal val fastDir = File(root, "fastmt")
    internal fun asset(path: String): InputStream? = openAsset(path)

    // Короткоживущая опись только одного запуска, без переноса доверия
    // между кнопкой подготовки и сеансом. Приватный каталог, один установщик.
    private val checked = mutableMapOf<Entry, Long>()
    private var reuse = false
    internal fun forSession() = apply { checked.clear(); reuse = true }
    internal suspend fun verified(entry: Entry): Boolean {
        val file = File(root, entry.file)
        if (!isDownloaded(entry)) return false
        if (reuse && checked[entry] == file.lastModified()) return true
        if (!sha256(file).equals(entry.sha256, true)) return false
        if (reuse) checked[entry] = file.lastModified()
        return true
    }

    private val manifestFile = File(root, "manifest.json")

    private val offlineManifest: Map<String, Entry> by lazy {
        openAsset("offline/manifest.json")?.bufferedReader()?.use { reader ->
            parseManifest(reader.readText())
        }.orEmpty()
    }

    /** Проверяем только запрошенные файлы. В небольшом APK манифест может быть полным. */
    private fun bundled(keys: Collection<String>): Map<String, Entry> =
        offlineManifest.filter { (key, entry) ->
            key in keys && openAsset("offline/${entry.file}")?.use { true } == true
        }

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
        replaceChecked(manifestFile) { part ->
            (remote ?: ::fetchRemote)(manifestFile.name, part) {}
            entries = parseManifest(part.readText())
        }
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
        val keys = candidates.flatten().toSet()
        // Набор из внешней папки всегда сверяем с манифестом, поставленным в APK.
        // Внешний файл manifest.json не может изменить ожидаемое содержимое.
        if (externalCall { external() } != null) {
            return@withContext choose(candidates, offlineManifest)
                ?: throw ExternalModelException("Для этого набора нет описания моделей в APK. Обновите приложение.")
        }
        val included = bundled(keys)
        val cached = cachedManifest()
        // После отключения папки импортированные модели остаются доступны. На
        // устройстве мог сохраниться манифест другой версии из сетевой загрузки.
        val installed = offlineManifest.filter { (key, entry) ->
            key in keys && key in cached && cached[key] != entry && verified(entry)
        }
        val local = offlineManifest + cached + included + installed
        choose(candidates, local, included.keys)?.let { return@withContext it }
        val updated = refreshManifest() + included
        choose(candidates, updated, included.keys)
            ?: throw MissingModelException(candidates.last().first { it !in updated })
    }

    internal fun choose(
        candidates: List<List<String>>,
        map: Map<String, Entry>,
        included: Set<String> = emptySet(),
    ): Pair<Int, List<Entry>>? {
        var first: Pair<Int, List<Entry>>? = null
        for ((index, keys) in candidates.withIndex()) {
            if (keys.any { it !in map }) continue
            val entries = keys.map { map.getValue(it) }
            if (entries.all { it.key in included || isDownloaded(it) }) return index to entries
            if (first == null) first = index to entries
        }
        return first
    }

    /** Проверяем и скачанные ранее файлы. Совпадения размера недостаточно. */
    suspend fun ensure(
        entries: List<Entry>,
        onProgress: (String, Int) -> Unit = { _, _ -> },
    ) = withContext(Dispatchers.IO) {
        val source = externalCall { external() }
        if (source != null) {
            val trusted = entries.map { requested ->
                val expected = offlineManifest[requested.key]
                if (expected == null || expected.file != requested.file) {
                    throw ExternalModelException("Модель ${requested.file} не описана в этом APK.")
                }
                expected
            }
            externalCall { ensureEntries(trusted, onProgress, source) }
            return@withContext
        }
        try {
            ensureEntries(entries, onProgress)
        } catch (error: InvalidModel) {
            // Под теми же именами могли выпустить новые модели. Обновляем весь
            // комплект, чтобы новые веса не работали со старым словарём.
            val latest = refreshManifest() + bundled(entries.map { it.key })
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
        source: ExternalSource? = null,
    ) {
        val missing = entries.distinctBy { it.key }.filterNot { entry ->
            verified(entry)
        }
        if (missing.isEmpty()) return
        val totalBytes = missing.sumOf { it.size }.coerceAtLeast(1)
        val available = root.usableSpace
        if (available in 1L until totalBytes) {
            val mb = (totalBytes + 999_999) / 1_000_000
            error("Недостаточно места для моделей. Нужно $mb МБ, свободно ${available / 1_000_000} МБ.")
        }
        val included = if (source == null) bundled(missing.map { it.key }) else emptyMap()
        var done = 0L

        suspend fun install(entry: Entry, input: InputStream?) {
            currentCoroutineContext().ensureActive()
            val fromApk = included[entry.key] == entry
            val action = when {
                input != null -> "Импорт"
                fromApk -> "Из APK"
                else -> "Загрузка"
            }
            val label = "$action · ${entry.file} (${entry.size / 1_000_000} МБ)"
            var lastPercent = (done * 100 / totalBytes).toInt()
            onProgress(label, lastPercent)
            val progress: (Long) -> Unit = { bytes ->
                val percent = ((done + bytes) * 100 / totalBytes).toInt().coerceIn(0, 99)
                if (lastPercent != percent) onProgress(label, percent)
                lastPercent = percent
            }
            val target = File(root, entry.file)
            checked.keys.removeAll { it.file == entry.file }
            replaceChecked(target) { part ->
                val digest = when {
                    // Поток принадлежит источнику. Для ZIP он общий на несколько файлов.
                    input != null -> try {
                        copyToFile(input, part, entry, progress)
                    } catch (_: InvalidModel) {
                        throw ExternalModelException("Размер файла ${entry.file} больше ожидаемого.")
                    }
                    fromApk -> {
                        val asset = openAsset("offline/${entry.file}")
                            ?: error("Файл ${entry.file} отсутствует в APK")
                        asset.use { copyToFile(it, part, entry, progress) }
                    }
                    remote != null -> {
                        remote.invoke(entry.file, part, progress)
                        sha256(part)
                    }
                    else -> fetchChecked(entry, part, progress)
                }
                currentCoroutineContext().ensureActive()
                if (part.length() != entry.size || !digest.equals(entry.sha256, true)) {
                    if (input != null) throw ExternalModelException(
                        "Файл ${entry.file} повреждён или относится к другой версии моделей."
                    )
                    if (fromApk) error("Файл ${entry.file} в APK повреждён. Переустановите приложение.")
                    throw InvalidModel(entry.file)
                }
            }
            if (reuse) checked[entry] = target.lastModified()
            done += entry.size
        }

        if (source == null) {
            for (entry in missing) install(entry, null)
        } else {
            // Читаем архив одним проходом. Порядок файлов задаёт сам источник.
            val pending = missing.associateBy { it.key }.toMutableMap()
            source.readFiles(missing) { entry, input ->
                if (pending[entry.key] != entry) {
                    throw ExternalModelException("Неожиданный или повторный файл ${entry.file}.")
                }
                install(entry, input)
                pending.remove(entry.key)
            }
            if (pending.isNotEmpty()) {
                val name = pending.values.first().file
                throw ExternalModelException("В выбранном наборе нет файла $name. Выберите полную папку или ZIP.")
            }
        }
        onProgress("Готово", 100)
    }

    private suspend fun <T> externalCall(block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: ExternalModelException) {
        throw e
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        val hint = e.message?.takeIf {
            it.startsWith("Недостаточно места") || it.startsWith("Не хватает места")
        } ?: if (e is IOException || e is SecurityException) {
            "Нет доступа к файлам моделей. Выберите папку или ZIP заново."
        } else "Не удалось импортировать модели. Проверьте источник и свободное место."
        throw ExternalModelException(hint, e)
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
        val archiveHash = if (reuse && checked[entry] == archive.lastModified() && isDownloaded(entry)) entry.sha256.lowercase() else sha256(archive)
        if (marker.isFile && marker.readText() == archiveHash) return@withContext unpackedPath(target)

        onProgress("Распаковка $dirName", 0)
        target.deleteRecursively()
        target.mkdirs()

        withStorageHint {
            extractZip(archive, target)
            currentCoroutineContext().ensureActive()
            marker.writeText(archiveHash)
        }
        onProgress("Распаковка $dirName", 100)
        unpackedPath(target)
    }

    private suspend fun extractZip(archive: File, target: File) {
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
                    copyToFile(zip, out) {}
                }
                zip.closeEntry()
            }
        }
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
        checked.clear()
        root.listFiles()?.forEach { it.deleteRecursively() }
        root.mkdirs()
    }

    fun usedBytes(): Long =
        root.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    private suspend fun withStorageHint(action: suspend () -> Unit) {
        try {
            action()
        } catch (e: IOException) {
            val reason = e.message.orEmpty()
            if (reason.contains("ENOSPC") || reason.contains("No space left", ignoreCase = true)) {
                throw IOException("Не хватает места для моделей. Освободите память и повторите.", e)
            }
            throw e
        }
    }

    /** Только после проверки исходного файла заменяем рабочую копию. */
    private suspend fun replaceChecked(
        target: File,
        writeAndValidate: suspend (File) -> Unit,
    ) = withStorageHint {
        currentCoroutineContext().ensureActive()
        val part = File.createTempFile("download-", ".part", root)
        try {
            writeAndValidate(part)
            currentCoroutineContext().ensureActive()
            Files.move(
                part.toPath(), target.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            part.delete()
        }
    }

    private suspend fun copyToFile(
        input: InputStream,
        target: File,
        expected: Entry? = null,
        onBytes: (Long) -> Unit,
    ): String {
        val hash = if (expected != null) MessageDigest.getInstance("SHA-256") else null
        target.outputStream().use { output ->
            val buffer = ByteArray(64 * 1024)
            var written = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val remaining = expected?.let { it.size - written }
                // Читаем не больше одного лишнего байта. На диск он не попадёт.
                val limit = if (remaining != null && remaining < buffer.size) {
                    remaining.toInt() + 1
                } else buffer.size
                val read = input.read(buffer, 0, limit)
                if (read < 0) break
                if (expected != null && written + read > expected.size) {
                    throw InvalidModel(expected.file)
                }
                hash?.update(buffer, 0, read)
                output.write(buffer, 0, read)
                written += read
                onBytes(written)
            }
        }
        return hash?.digest()?.joinToString("") { "%02x".format(it) }.orEmpty()
    }

    private val sources by lazy {
        val ids = openAsset("offline/manifest.json")?.bufferedReader()?.use {
            JSONObject(it.readText()).optJSONObject("asset_ids")
        }
        ModelSources { name -> ids?.optLong(name, 0L) ?: 0L }
    }

    private suspend fun fetchRemote(name: String, part: File, onBytes: (Long) -> Unit) {
        sources.fetch(name) { url ->
            onBytes(0L)
            fetchUrl(url, part, onBytes)
        }
    }

    private suspend fun fetchChecked(entry: Entry, part: File, onBytes: (Long) -> Unit): String {
        var digest = ""
        sources.fetch(entry.file) { url ->
            onBytes(0L)
            digest = fetchUrl(url, part, onBytes, entry)
        }
        return digest
    }

    private suspend fun fetchUrl(url: String, part: File, onBytes: (Long) -> Unit, entry: Entry? = null): String {
        var current = URL(url)
        var redirects = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            require(current.protocol == "https") { "Ожидается HTTPS" }
            val conn = (current.openConnection() as HttpURLConnection).apply {
                connectTimeout = 12_000
                readTimeout = 15_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "OverlayTranslator-Android")
                if (current.host == "api.github.com") {
                    setRequestProperty("Accept", "application/octet-stream")
                }
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location")
                    check(location != null && ++redirects <= 5) { "Ошибка перенаправления для $url" }
                    current = URL(current, location)
                    continue
                }
                if (code != HttpURLConnection.HTTP_OK) throw IOException("HTTP $code при загрузке модели")
                return conn.inputStream.use { input -> copyToFile(input, part, entry, onBytes) }
            } finally {
                conn.disconnect()
            }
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
        internal const val REPO = "lemonmen72-svg/Translate-"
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
