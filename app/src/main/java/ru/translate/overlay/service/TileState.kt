package ru.translate.overlay.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import ru.translate.overlay.core.Stage

// Оба окна и сервисы работают в одном процессе. Не сохраняем разрешение
// на захват или статус запущенной сессии между запусками приложения.
val mainRequestInProgress = MutableStateFlow(false)
internal val tilePending = MutableStateFlow(false)
val tileRequestInProgress: StateFlow<Boolean> = tilePending.asStateFlow()

internal enum class TileAction { START, STOP, WAIT }

internal enum class TileMode(val description: String, val action: TileAction) {
    OFF("Выключен", TileAction.START),
    RETRY("Повторить запуск", TileAction.START),
    BUSY("Настройка", TileAction.WAIT),
    MODELS("Подготовка моделей", TileAction.WAIT),
    CONSENT("Подтверждение", TileAction.START),
    LOADING("Загрузка моделей", TileAction.STOP),
    ON("Включён", TileAction.STOP),
    STOPPING("Остановка", TileAction.WAIT),
}

internal fun tileMode(
    stage: Stage,
    preparing: Boolean,
    mainBusy: Boolean,
    requesting: Boolean,
): TileMode = when {
    stage is Stage.Stopping -> TileMode.STOPPING
    stage is Stage.Loading -> TileMode.LOADING
    stage !is Stage.Idle && stage !is Stage.Error -> TileMode.ON
    preparing -> TileMode.MODELS
    mainBusy -> TileMode.BUSY
    // Вернуться в ту же задачу можно, если пользователь свернул настройки Android.
    requesting -> TileMode.CONSENT
    stage is Stage.Error -> TileMode.RETRY
    else -> TileMode.OFF
}
