package ru.translate.overlay.models

import java.io.InputStream
import java.util.zip.ZipInputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal fun missingFromSet(name: String) = ExternalModelException(
    "В наборе нет файла $name. Проверьте выбранный профиль или укажите полный набор моделей.",
)

/** Используем только доверенный список имён и контрольных сумм из APK. */
internal object ModelArchive {
    /** Открытый произвольно читаемый ZIP. Не декодируем ненужные записи. */
    suspend fun readIndexed(
        zip: java.util.zip.ZipFile,
        entries: List<ModelStore.Entry>,
        consume: suspend (ModelStore.Entry, InputStream) -> Unit,
    ) {
        if (zip.size() > 512) throw ExternalModelException("В архиве слишком много файлов.")
        for (entry in entries.distinctBy { it.file }) {
            currentCoroutineContext().ensureActive()
            val item = zip.getEntry("TranslatorModels/${entry.file}") ?: zip.getEntry(entry.file)
                ?: throw missingFromSet(entry.file)
            if (item.isDirectory || item.size != entry.size) {
                throw ExternalModelException("Размер файла ${entry.file} не совпадает. Проверьте архив моделей.")
            }
            zip.getInputStream(item).use { consume(entry, it) }
        }
    }

    suspend fun read(
        input: InputStream,
        entries: List<ModelStore.Entry>,
        consume: suspend (ModelStore.Entry, InputStream) -> Unit,
    ) {
        val pending = entries.associateBy { it.file }.toMutableMap()
        if (pending.isEmpty()) return
        val scratch = ByteArray(64 * 1024)
        var skipped = 0L
        var records = 0
        ZipInputStream(input.buffered(scratch.size)).use { zip ->
            while (pending.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                val record = zip.nextEntry ?: break
                if (++records > 512) throw ExternalModelException("В архиве слишком много файлов.")
                val name = record.name.removePrefix("TranslatorModels/")
                val model = pending.remove(name)
                if (model != null) {
                    if (record.size >= 0L && record.size != model.size) {
                        throw ExternalModelException("Размер файла $name не совпадает. Проверьте архив моделей.")
                    }
                    // Файл проверяется и перемещается в кеш только внутри ModelStore.
                    consume(model, zip)
                } else {
                    // Пропуск без распаковки на диск, с ограничением и отменой.
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val size = zip.read(scratch)
                        if (size < 0) break
                        skipped += size
                        if (skipped > 2_000_000_000L) throw ExternalModelException(
                            "Архив слишком большой. Выберите ZIP с моделями переводчика.",
                        )
                    }
                }
                zip.closeEntry()
            }
        }
        if (records == 0) throw ExternalModelException("Не удалось открыть ZIP. Выберите архив моделей.")
        pending.keys.firstOrNull()?.let { throw missingFromSet(it) }
    }
}
