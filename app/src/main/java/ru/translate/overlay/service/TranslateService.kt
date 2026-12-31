package ru.translate.overlay.service

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import ru.translate.overlay.App
import ru.translate.overlay.BuildConfig
import ru.translate.overlay.R
import ru.translate.overlay.core.Pipeline
import ru.translate.overlay.core.SessionState
import ru.translate.overlay.core.Settings
import ru.translate.overlay.core.Stage
import ru.translate.overlay.core.ThermalGovernor
import ru.translate.overlay.models.userMessage
import ru.translate.overlay.overlay.SubtitleOverlay
import ru.translate.overlay.ui.MainActivity

/**
 * Foreground service, который держит сессию.
 *
 * Порядок работы с MediaProjection на Android 14/15 строгий, и нарушение даёт
 * SecurityException:
 *  1. Activity вызывает `createScreenCaptureIntent()` и показывает системный
 *     диалог согласия;
 *  2. только после согласия запускается этот сервис с типом `mediaProjection`;
 *  3. и уже внутри сервиса вызывается `getMediaProjection(resultCode, data)`.
 *
 * Intent из шага 1 нельзя кэшировать и переиспользовать: каждая сессия требует
 * своего согласия. Поэтому «включил один раз и забыл» невозможно в принципе, и
 * интерфейс построен вокруг быстрого старта сессии, а не вокруг фонового режима.
 */
class TranslateService : LifecycleService() {

    private lateinit var settings: Settings
    private lateinit var thermal: ThermalGovernor
    private var overlay: SubtitleOverlay? = null
    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var sessionJob: Job? = null
    private var observers: Job? = null
    private var pipeline: Pipeline? = null
    private val finishDeadline = Runnable { if (stopping) sessionJob?.cancel() }
    private var latestStartId = 0
    private var stopping = false
    private var destroyed = false
    private var startedFromTile = false

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this)
        thermal = ThermalGovernor(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        latestStartId = startId
        if (intent?.action == ACTION_STOP || intent?.action == ACTION_CANCEL) {
            if (sessionJob == null) stopSelfResult(startId)
            else requestStop(saveLast = intent.action == ACTION_STOP && settings.saveLast)
            return START_NOT_STICKY
        }
        // В том числе не запускаем новую сессию, пока старая завершает JNI-вызовы.
        if (sessionJob != null) return START_NOT_STICKY

        stopping = false
        startedFromTile = intent?.getBooleanExtra(EXTRA_FROM_TILE, false) == true
        SessionState.reset()
        SessionState.setStage(Stage.Loading)
        try {
            val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
            val data = intent?.let {
                androidx.core.content.IntentCompat.getParcelableExtra(it, EXTRA_DATA, Intent::class.java)
            }
            check(resultCode == Activity.RESULT_OK && data != null) {
                "Согласие на захват звука не получено"
            }
            check(checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED) {
                "Разрешите доступ к микрофону для захвата системного звука"
            }
            // На Android 14+ тип сервиса должен быть указан до getMediaProjection.
            startForegroundWithType()
            startSession(resultCode, data)
        } catch (e: Exception) {
            Log.e(TAG, "Запуск сессии не удался", e)
            finishSession(e.userMessage("Не удалось запустить захват звука"))
        } finally {
            if (startedFromTile) tileStarting.value = false
        }
        return START_NOT_STICKY
    }

    private fun startForegroundWithType() {
        val notification = buildNotification(Stage.Loading.label)
        // Запись начнётся после загрузки моделей, когда на экране уже может быть
        // плеер. С Android 11 для RECORD_AUDIO нужен соответствующий тип службы.
        // В AudioCapture применяется исключительно системный микшер приложений.
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        startForeground(NOTIFICATION_ID, notification, type)
    }

    private fun startSession(resultCode: Int, data: Intent) {
        val manager = checkNotNull(getSystemService(MediaProjectionManager::class.java)) {
            "Устройство не поддерживает захват звука приложений"
        }
        val mediaProjection = checkNotNull(manager.getMediaProjection(resultCode, data)) {
            "Захват звука недоступен"
        }
        projection = mediaProjection
        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                if (projection === mediaProjection) requestStop()
            }
        }
        projectionCallback = callback
        mediaProjection.registerCallback(callback, mainHandler)

        val view = SubtitleOverlay(this, settings)
        try {
            view.show()
        } catch (e: Exception) {
            throw IllegalStateException(
                "Не удалось показать субтитры. Проверьте разрешение «Поверх других приложений».",
                e,
            )
        }
        overlay = view
        thermal.start()
        observers = observeState()

        val runner = Pipeline(applicationContext, settings, thermal)
        pipeline = runner
        var failure: String? = null
        val job = lifecycleScope.launch(Dispatchers.Default) {
            try {
                // Ждём и дочерние корутины, включая озвучку, до освобождения JNI.
                coroutineScope { runner.run(mediaProjection, this) }
                failure = (SessionState.stage.value as? Stage.Error)?.message
            } catch (e: CancellationException) {
                throw e
            } catch (e: LinkageError) {
                Log.e(TAG, "Не загрузилась нативная библиотека", e)
                failure = "Устройство не поддерживает библиотеку распознавания или перевода"
            } catch (e: Exception) {
                Log.e(TAG, "Сеанс прерван", e)
                val fallback = if (SessionState.stage.value is Stage.Loading) {
                    "Не удалось подготовить модели. Повторите попытку."
                } else "Сеанс прерван. Запустите его заново."
                failure = e.userMessage(fallback)
            } finally {
                runCatching { runner.release() }
                    .onFailure { Log.w(TAG, "Ошибка при освобождении моделей", it) }
            }
        }
        sessionJob = job
        // Срабатывает даже при отмене до фактического запуска рабочей корутины.
        job.invokeOnCompletion {
            mainHandler.post {
                if (sessionJob === job) finishSession(failure)
            }
        }
    }

    /** Переносит состояние пайплайна в оверлей и в уведомление. */
    private fun observeState(): Job = lifecycleScope.launch {
        launch {
            combine(SessionState.stage, SessionState.noSignal) { stage, silent ->
                if (silent && stage !is Stage.Loading && stage !is Stage.Stopping &&
                    stage !is Stage.Idle && stage !is Stage.Error
                ) "Нет звука" else stage.label
            }.collect { label ->
                overlay?.setStatus(label)
                notify(buildNotification(label))
            }
        }
        launch {
            // Канал, а не StateFlow: подряд идущие фразы одной реплики StateFlow
            // конфлейтит, и текст молча пропадал.
            SessionState.phrases.collect { phrase ->
                overlay?.setPhrase(phrase)
            }
        }
        launch {
            // Предварительная гипотеза распознавания: показывается до перевода,
            // чтобы задержка была видна как работа, а не как зависание.
            SessionState.partial.collect { text ->
                overlay?.setPartial(text)
            }
        }
        launch {
            SessionState.overlaySettingsVersion.collect {
                overlay?.applySettings()
            }
        }
        launch {
            thermal.level.collect { level ->
                if (level != ThermalGovernor.Level.NORMAL && settings.thermalThrottle &&
                    SessionState.stage.value !is Stage.Loading
                ) {
                    SessionState.setStage(
                        Stage.Throttled(
                            when (level) {
                                ThermalGovernor.Level.MILD -> "телефон нагревается"
                                else -> "телефон горячий, нагрузка ограничена"
                            }
                        )
                    )
                }
            }
        }
    }

    /** Управление сеансом и окном выполняется только на главном потоке. */
    private fun requestStop(saveLast: Boolean = false) {
        if (stopping) {
            if (!saveLast) sessionJob?.cancel()
            return
        }
        stopping = true
        SessionState.setStage(Stage.Stopping)
        val flush = saveLast && pipeline?.requestFinish() == true
        releaseProjection()
        observers?.cancel()
        overlay?.hide()
        overlay = null
        if (flush) {
            // Захват уже остановлен. Ждём ограниченное время только сохранения в историю.
            notify(buildNotification("Сохраняю последнюю фразу"))
            mainHandler.postDelayed(finishDeadline, 3500L)
        } else sessionJob?.cancel()
    }

    private fun releaseProjection() {
        val active = projection ?: return
        projection = null
        projectionCallback?.let { runCatching { active.unregisterCallback(it) } }
        projectionCallback = null
        runCatching { active.stop() }
    }

    private fun finishSession(error: String?) {
        mainHandler.removeCallbacks(finishDeadline)
        pipeline = null
        observers?.cancel()
        observers = null
        releaseProjection()
        thermal.stop()
        overlay?.hide()
        overlay = null
        sessionJob = null
        SessionState.finish(error)
        if (startedFromTile && error != null && !destroyed) {
            Toast.makeText(this, error, Toast.LENGTH_LONG).show()
        }
        if (!destroyed) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelfResult(latestStartId)
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        overlay?.applySettings()
    }

    override fun onDestroy() {
        destroyed = true
        mainHandler.removeCallbacks(finishDeadline)
        if (sessionJob != null) {
            requestStop()
            overlay?.hide()
            overlay = null
        }
        // Причину ошибки сохраняем до следующего запуска.
        super.onDestroy()
    }

    private fun notify(notification: Notification) {
        val manager = getSystemService(android.app.NotificationManager::class.java)
        runCatching { manager?.notify(NOTIFICATION_ID, notification) }
    }

    private fun buildNotification(label: String): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            if (stopping) 3 else 1,
            Intent(this, TranslateService::class.java).setAction(if (stopping) ACTION_CANCEL else ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, App.CHANNEL_ID)
            .setContentTitle(
                "${getString(R.string.app_name)} ${BuildConfig.VERSION_NAME}"
            )
            .setContentText(label)
            .setSmallIcon(R.drawable.ic_qs_translate)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(null, if (stopping) "Отменить" else "Остановить", stop).build()
            )
            .build()
    }

    companion object {
        private const val TAG = "TranslateService"
        private const val NOTIFICATION_ID = 42

        private const val ACTION_CANCEL = "ru.translate.overlay.CANCEL"
        private const val ACTION_STOP = "ru.translate.overlay.STOP"
        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_DATA = "data"
        private const val EXTRA_FROM_TILE = "from_tile"

        fun start(context: Context, resultCode: Int, data: Intent, fromTile: Boolean = false) {
            val intent = Intent(context, TranslateService::class.java)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_DATA, data)
                .putExtra(EXTRA_FROM_TILE, fromTile)
            context.startForegroundService(intent)
        }

        fun stop(context: Context, immediately: Boolean = false): Boolean {
            val intent = Intent(context, TranslateService::class.java)
                .setAction(if (immediately) ACTION_CANCEL else ACTION_STOP)
            return runCatching { context.startService(intent) != null }.getOrDefault(false)
        }
    }
}
