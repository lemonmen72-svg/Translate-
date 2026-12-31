package ru.translate.overlay.models

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Загрузка по кнопке. Не требует MediaProjection и продолжает работу при повороте. */
internal object ModelDownloads {
    data class Status(
        val plan: ModelPlan? = null,
        val busy: Boolean = false,
        val label: String = "",
        val failed: Boolean = false,
        val percent: Int = 0,
    )

    private val current = MutableStateFlow(Status())
    val status = current.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var worker: Job? = null

    @Synchronized
    fun start(plan: ModelPlan, store: ModelStore) {
        if (worker != null) return
        current.value = Status(plan, true, "Проверяю модели…")
        val job = scope.async(start = CoroutineStart.LAZY) {
            plan.download(store) { text, percent ->
                current.value = Status(plan, true, "$text · $percent%", percent=percent)
            }
        }
        worker = job
        job.invokeOnCompletion { error ->
            synchronized(this) {
                worker = null
                val message = when (error) {
                    null -> "Модели подготовлены"
                    is CancellationException -> "Загрузка отменена"
                    else -> error.userMessage("Не удалось подготовить модели. Повторите попытку.")
                }
                current.value = Status(
                    plan, false, message,
                    failed = error != null && error !is CancellationException,
                )
            }
        }
        job.start()
    }

    @Synchronized
    fun cancel() { worker?.cancel() }

    @Synchronized
    fun clearStatus() { if (worker == null) current.value = Status() }
}
