package ru.translate.overlay.service

import android.app.Activity
import android.app.PendingIntent
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import ru.translate.overlay.R
import ru.translate.overlay.core.SessionState
import ru.translate.overlay.models.ModelDownloads

private const val MANUAL_ADD =
    "Раскройте шторку, нажмите карандаш и перетащите «Переводчик» на панель быстрых настроек."

/** Вызывается по кнопке в видимом окне приложения. Добавление подтверждает пользователь. */
fun requestTranslatorTile(activity: Activity, onMessage: (String) -> Unit) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        onMessage(MANUAL_ADD)
        return
    }
    val manager = activity.getSystemService(StatusBarManager::class.java)
    if (manager == null) {
        onMessage(MANUAL_ADD)
        return
    }
    try {
        manager.requestAddTileService(
            ComponentName(activity, TranslatorTileService::class.java),
            activity.getString(R.string.translator_tile),
            Icon.createWithResource(activity, R.drawable.ic_qs_translate),
            activity.mainExecutor,
        ) { result ->
            if (!activity.isDestroyed && !activity.isFinishing) {
                onMessage(
                    when (result) {
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ->
                            "«Переводчик» добавлен в шторку."
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                            "«Переводчик» уже есть в шторке."
                        StatusBarManager.TILE_ADD_REQUEST_ERROR_REQUEST_IN_PROGRESS ->
                            "Сначала закройте открытое окно добавления кнопки."
                        else -> MANUAL_ADD
                    }
                )
            }
        }
    } catch (_: RuntimeException) {
        onMessage(MANUAL_ADD)
    }
}

internal fun currentTileMode(): TileMode = tileMode(
    SessionState.stage.value,
    ModelDownloads.status.value.busy,
    mainRequestInProgress.value,
    tileRequestInProgress.value,
)

/** Обычный режим TileService. Подписка существует, только пока шторка видна. */
class TranslatorTileService : TileService() {
    private val scope = CoroutineScope(Dispatchers.Main.immediate)
    private var updates: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        updates?.cancel()
        updates = scope.launch {
            combine(
                SessionState.stage,
                ModelDownloads.status,
                mainRequestInProgress,
                tileRequestInProgress,
            ) { stage, download, mainBusy, requesting ->
                tileMode(stage, download.busy, mainBusy, requesting)
            }.distinctUntilChanged().collect { mode ->
                val tile = qsTile ?: return@collect
                tile.state = when (mode.action) {
                    TileAction.START -> Tile.STATE_INACTIVE
                    TileAction.STOP -> Tile.STATE_ACTIVE
                    TileAction.WAIT -> Tile.STATE_UNAVAILABLE
                }
                tile.label = getString(R.string.translator_tile)
                tile.subtitle = mode.description
                tile.contentDescription = "${tile.label}, ${mode.description}"
                tile.updateTile()
            }
        }
    }

    override fun onStopListening() {
        updates?.cancel()
        updates = null
        super.onStopListening()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        when (currentTileMode().action) {
            TileAction.STOP -> {
                if (!TranslateService.stop(this)) {
                    Toast.makeText(this, "Остановите перевод из приложения.", Toast.LENGTH_SHORT).show()
                }
            }
            TileAction.START -> if (isLocked) unlockAndRun { openConsent() } else openConsent()
            TileAction.WAIT -> Unit
        }
    }

    private fun openConsent() {
        // Пока телефон разблокировали, перевод мог начаться из приложения.
        if (currentTileMode().action != TileAction.START) return
        val intent = Intent(this, TileStartActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startActivityAndCollapse(
                    PendingIntent.getActivity(
                        this, 2, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                )
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        } catch (_: RuntimeException) {
            Toast.makeText(this, "Запустите перевод из приложения.", Toast.LENGTH_LONG).show()
        }
    }
}
