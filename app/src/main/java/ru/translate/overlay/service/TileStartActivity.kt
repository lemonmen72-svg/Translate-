package ru.translate.overlay.service

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import ru.translate.overlay.core.SessionState
import ru.translate.overlay.core.Stage

// Согласие не хранится. Ждём только подтверждение запуска от локальной службы.
internal val tileStarting = MutableStateFlow(false)

/**
 * Прозрачное окно только для системных запросов. Android сам возвращает
 * пользователя в предыдущее приложение, когда эта отдельная задача закрывается.
 */
class TileStartActivity : ComponentActivity() {
    private val projection = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        step {
            val data = result.data
            when {
                result.resultCode != RESULT_OK || data == null -> closeRequest()
                !granted(Manifest.permission.RECORD_AUDIO) ->
                    closeRequest("Нет разрешения на захват звука.")
                !Settings.canDrawOverlays(this) ->
                    closeRequest("Разрешите показ поверх других приложений.")
                else -> {
                    // Согласие одноразовое. Не сохраняем его даже при повороте экрана.
                    tileStarting.value = true
                    try {
                        TranslateService.start(this, result.resultCode, data, fromTile = true)
                    } catch (e: RuntimeException) {
                        tileStarting.value = false
                        throw e
                    }
                    SessionState.setStage(Stage.Loading)
                    waitForService()
                }
            }
        }
    }

    private val notifications = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        // Отказ в уведомлениях не препятствует показу субтитров.
        step { requestProjection() }
    }

    private val overlay = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        step {
            if (Settings.canDrawOverlays(this)) requestNotifications()
            else closeRequest("Для субтитров включите «Поверх других приложений».")
        }
    }

    private val audio = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        step {
            if (allowed) requestOverlay()
            else closeRequest("Разрешите доступ к микрофону для захвата звука приложений.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tilePending.value = true
        // При повороте AndroidX восстановит текущий запрос и передаст его результат.
        if (savedInstanceState != null) {
            if (savedInstanceState.getBoolean("starting")) waitForService()
            return
        }
        step {
            if (granted(Manifest.permission.RECORD_AUDIO)) requestOverlay()
            else audio.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private var waiting = false

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("starting", waiting)
        super.onSaveInstanceState(outState)
    }

    private fun waitForService() {
        // Возвращаемся к ролику после startForeground, до подготовки моделей.
        waiting = true
        lifecycleScope.launch {
            withTimeoutOrNull(4500L) { tileStarting.first { !it } }
            if (!isFinishing && !isDestroyed) closeRequest()
        }
    }

    private fun granted(permission: String) =
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun requestOverlay() {
        if (Settings.canDrawOverlays(this)) requestNotifications()
        else overlay.launch(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
        )
    }

    private fun requestNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !granted(Manifest.permission.POST_NOTIFICATIONS) &&
            !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else requestProjection()
    }

    private fun requestProjection() {
        val manager = checkNotNull(getSystemService(MediaProjectionManager::class.java))
        projection.launch(manager.createScreenCaptureIntent())
    }

    private fun step(block: () -> Unit) {
        if (isFinishing || isDestroyed) return
        if (currentTileMode().action != TileAction.START) {
            closeRequest()
            return
        }
        try {
            block()
        } catch (_: RuntimeException) {
            closeRequest("Не удалось запустить перевод из шторки. Откройте приложение.")
        }
    }

    private fun closeRequest(message: String? = null) {
        if (message != null) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finishAndRemoveTask()
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) tilePending.value = false
        super.onDestroy()
    }
}
