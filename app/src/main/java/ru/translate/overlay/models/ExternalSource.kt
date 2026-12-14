package ru.translate.overlay.models

import java.io.InputStream

/** Источник открывает файл только на время consume и сам закрывает его. */
internal fun interface ExternalSource {
    suspend fun readFiles(
        entries: List<ModelStore.Entry>,
        consume: suspend (ModelStore.Entry, InputStream) -> Unit,
    )
}

internal class ExternalModelException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)
