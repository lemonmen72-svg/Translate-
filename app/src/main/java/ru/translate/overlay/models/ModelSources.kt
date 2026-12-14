package ru.translate.overlay.models

import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Два официальных адреса одного и того же файла. После первой удачной попытки
 * через API не тратим время на неработающий домен при загрузке остальных файлов.
 * В обоих случаях содержимое проверяется в ModelStore до замены локального файла.
 */
internal class ModelSources(private val id: (String) -> Long) {
    private var preferApi = false

    suspend fun fetch(name: String, receive: suspend (String) -> Unit) {
        val direct = ModelStore.DOWNLOAD_BASE + name
        val asset = id(name)
        if (asset <= 0L) return receive(direct)
        val api = "https://api.github.com/repos/${ModelStore.REPO}/releases/assets/$asset"
        val first = if (preferApi) api else direct
        val second = if (preferApi) direct else api
        try {
            receive(first)
        } catch (failure: IOException) {
            currentCoroutineContext().ensureActive()
            if (failure.message?.contains("ENOSPC") == true ||
                failure.message?.contains("No space left", true) == true
            ) throw failure
            try {
                receive(second)
                preferApi = second == api
            } catch (other: IOException) {
                if (other !== failure) other.addSuppressed(failure)
                throw other
            }
        }
    }
}
