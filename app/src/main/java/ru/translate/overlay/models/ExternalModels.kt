package ru.translate.overlay.models

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Единственный источник, который пользователь явно выбрал в системном диалоге. */
internal object ExternalModels {
    private const val READ = Intent.FLAG_GRANT_READ_URI_PERMISSION
    private fun prefs(context: Context) =
        context.getSharedPreferences("model_source", Context.MODE_PRIVATE)

    fun source(context: Context): Uri? = prefs(context).getString("uri", null)?.let(Uri::parse)

    fun isZip(context: Context): Boolean = prefs(context).getBoolean("zip", false)

    fun select(context: Context, uri: Uri?, zip: Boolean) {
        val old = source(context)
        val resolver = context.contentResolver
        if (uri != null) {
            if (uri.scheme != ContentResolver.SCHEME_CONTENT ||
                (!zip && !DocumentsContract.isTreeUri(uri))
            ) throw ExternalModelException("Выберите локальный ZIP или папку с моделями.")
            try {
                resolver.takePersistableUriPermission(uri, READ)
            } catch (e: SecurityException) {
                throw ExternalModelException(
                    "Не удалось сохранить доступ. Скопируйте набор на телефон и выберите его через «Файлы».", e,
                )
            }
        }
        prefs(context).edit().putString("uri", uri?.toString())
            .putBoolean("zip", uri != null && zip).apply()
        ModelDownloads.clearStatus()
        if (old != null && old != uri) {
            runCatching { resolver.releasePersistableUriPermission(old, READ) }
        }
    }

    /** Проверяем право доступа только когда действительно нужен файл вне кеша. */
    fun open(context: Context): ExternalSource? {
        val selected = source(context) ?: return null
        val resolver = context.applicationContext.contentResolver
        val zip = isZip(context)
        return ExternalSource { entries, consume ->
            try {
                if (zip) {
                    // Потоковые провайдеры не дают перемещаться по файлу.
                    // При невозможности открыть индекс возвращаемся к одному проходу.
                    val descriptor = try {
                        resolver.openFileDescriptor(selected, "r")
                    } catch (_: IOException) { null } catch (_: UnsupportedOperationException) { null }
                    val indexed = descriptor?.use { fd ->
                        val zipFile = try {
                            if (fd.statSize > 0) java.util.zip.ZipFile("/proc/self/fd/${fd.fd}") else null
                        } catch (_: IOException) { null } catch (_: SecurityException) { null }
                        if (zipFile != null) zipFile.use { ModelArchive.readIndexed(it, entries, consume) }
                        zipFile != null
                    }
                    if (indexed != true) resolver.stream(selected).use { ModelArchive.read(it, entries, consume) }
                } else {
                    readFolder(resolver, selected, entries, consume)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ExternalModelException) {
                throw e
            } catch (e: SecurityException) {
                throw ExternalModelException("Потерян доступ к моделям. Выберите папку или ZIP заново.", e)
            } catch (e: IOException) {
                if (e.message?.contains("ENOSPC") == true ||
                    e.message?.contains("No space left", true) == true
                ) throw e
                throw ExternalModelException(
                    "Не удалось прочитать набор. Проверьте, что он на телефоне, и выберите его заново.", e,
                )
            } catch (e: IllegalArgumentException) {
                throw ExternalModelException("Проверьте выбранный ZIP или папку с моделями.", e)
            }
        }
    }

    private fun ContentResolver.stream(uri: Uri): InputStream =
        openInputStream(uri) ?: throw ExternalModelException("Файл недоступен. Выберите набор заново.")

    private suspend fun readFolder(
        resolver: ContentResolver,
        tree: Uri,
        entries: List<ModelStore.Entry>,
        consume: suspend (ModelStore.Entry, InputStream) -> Unit,
    ) {
        val wanted = entries.mapTo(mutableSetOf()) { it.file }
        val files = mutableMapOf<String, Uri>()
        // Только выбранная папка и, если архив распаковали с каталогом, один его уровень.
        fun scan(directory: String): String? {
            var nested: String? = null
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, directory)
            val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
            val cursor = resolver.query(children, columns, null, null, null)
                ?: throw ExternalModelException("Не удалось открыть выбранную папку.")
            cursor.use {
                val idColumn = it.getColumnIndexOrThrow(columns[0])
                val nameColumn = it.getColumnIndexOrThrow(columns[1])
                val typeColumn = it.getColumnIndexOrThrow(columns[2])
                while (it.moveToNext()) {
                    val id = it.getString(idColumn) ?: continue
                    val name = it.getString(nameColumn) ?: continue
                    if (it.getString(typeColumn) == Document.MIME_TYPE_DIR) {
                        if (name == "TranslatorModels") nested = id
                    } else if (name in wanted && name !in files) {
                        files[name] = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                    }
                }
            }
            return nested
        }
        val nested = scan(DocumentsContract.getTreeDocumentId(tree))
        if (files.size < wanted.size && nested != null) scan(nested)
        entries.firstOrNull { it.file !in files }?.let { throw missingFromSet(it.file) }
        for (entry in entries) {
            currentCoroutineContext().ensureActive()
            resolver.stream(files.getValue(entry.file)).use { consume(entry, it) }
        }
    }
}
