package ru.translate.overlay.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.translate.overlay.BuildConfig
import ru.translate.overlay.core.AsrMode
import ru.translate.overlay.core.ChunkSize
import ru.translate.overlay.core.DenoiseMode
import ru.translate.overlay.core.LoadProgress
import ru.translate.overlay.core.MtBackend
import ru.translate.overlay.core.Profile
import ru.translate.overlay.core.SessionState
import ru.translate.overlay.core.Settings
import ru.translate.overlay.core.SourceLang
import ru.translate.overlay.core.Stage
import ru.translate.overlay.core.Voice
import ru.translate.overlay.models.ExternalModels
import ru.translate.overlay.models.ModelStore
import ru.translate.overlay.models.ModelPlan
import ru.translate.overlay.models.ModelDownloads
import ru.translate.overlay.models.userMessage
import ru.translate.overlay.service.TranslateService

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Scaffold { padding ->
                    MainScreen(Modifier.padding(padding))
                }
            }
        }
    }
}

@Composable
private fun MainScreen(modifier: Modifier = Modifier) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val settings = remember { Settings(context) }
    var source by remember { mutableStateOf(ExternalModels.source(context)) }
    var zip by remember { mutableStateOf(ExternalModels.isZip(context)) }
    var picking by rememberSaveable { mutableStateOf(false) }
    var sourceError by rememberSaveable { mutableStateOf<String?>(null) }
    // При повторном выборе того же URI файлы набора могли измениться.
    var store by remember { mutableStateOf(ModelStore(context.applicationContext)) }
    val screenScope = rememberCoroutineScope()
    var deleting by remember { mutableStateOf(false) }
    var diskUsage by remember { mutableStateOf<Long?>(null) }
    var syncCaptions by remember { mutableStateOf(settings.syncCaptions) }

    // Настройки читаются синхронно, поэтому держим их копию в состоянии Compose.
    var sourceLang by remember { mutableStateOf(settings.sourceLang) }
    var profile by remember { mutableStateOf(settings.profile) }
    var chunkSize by remember { mutableStateOf(settings.chunkSize) }
    var mtBackend by remember { mutableStateOf(settings.mtBackend) }
    var denoise by remember { mutableStateOf(settings.denoise) }
    var punctuation by remember { mutableStateOf(settings.punctuation) }
    var tts by remember { mutableStateOf(settings.tts) }
    var mergeFragments by remember { mutableStateOf(settings.mergeFragments) }
    var speakerLabels by remember { mutableStateOf(settings.speakerLabels) }
    var showSource by remember { mutableStateOf(settings.showSourceText) }
    var thermalThrottle by remember { mutableStateOf(settings.thermalThrottle) }
    var fontSp by remember { mutableStateOf(settings.overlayFontSp) }
    var opacity by remember { mutableStateOf(settings.overlayOpacity) }
    var voice by remember { mutableStateOf(settings.voice) }
    var beams by remember { mutableStateOf(settings.beams) }
    var muteWhileSpeaking by remember { mutableStateOf(settings.muteWhileSpeaking) }
    var speechSpeed by remember { mutableStateOf(settings.speechSpeed) }
    var speechQueueDepth by remember { mutableStateOf(settings.speechQueueDepth) }

    val plan = ModelPlan(sourceLang, profile, chunkSize, mtBackend, speakerLabels, tts, voice, denoise, punctuation)
    val download by ModelDownloads.status.collectAsState()
    val stage by SessionState.stage.collectAsState()
    val history by SessionState.history.collectAsState()
    val skipped by SessionState.skipped.collectAsState()
    val dropped by SessionState.dropped.collectAsState()
    val loadText by LoadProgress.text.collectAsState()
    val loadPercent by LoadProgress.percent.collectAsState()
    val partial by SessionState.partial.collectAsState()
    val speechLag by SessionState.speechLag.collectAsState()
    val voiceEngine by SessionState.voiceEngine.collectAsState()
    val speakerCount by SessionState.speakerCount.collectAsState()

    val running = stage !is Stage.Idle && stage !is Stage.Error
    var requesting by rememberSaveable { mutableStateOf(false) }
    var audioDenied by rememberSaveable { mutableStateOf(false) }
    var askedNotifications by rememberSaveable { mutableStateOf(false) }

    val locked = running || requesting || deleting || download.busy

    fun selectSource(uri: Uri?, isZip: Boolean) {
        picking = false
        if (locked) return
        try {
            ExternalModels.select(context, uri, isZip)
            source = ExternalModels.source(context)
            zip = ExternalModels.isZip(context)
            store = ModelStore(context.applicationContext)
            sourceError = null
            if (SessionState.stage.value is Stage.Error) SessionState.setStage(Stage.Idle)
        } catch (e: Exception) {
            sourceError = e.userMessage("Не удалось сохранить доступ. Выберите папку или ZIP ещё раз.")
        }
    }

    // Регистрируем обработчики вне прокручиваемого списка, чтобы поворот экрана
    // и прокрутка не теряли результат системного окна выбора.
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) picking = false else selectSource(uri, false)
    }
    val zipPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) picking = false else selectSource(uri, true)
    }

    fun pickSource(asZip: Boolean) {
        if (locked || picking) return
        picking = true
        sourceError = null
        try {
            if (asZip) {
                zipPicker.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
            } else {
                folderPicker.launch(null)
            }
        } catch (e: Exception) {
            picking = false
            sourceError = "Не удалось открыть системное окно выбора файлов."
        }
    }

    LaunchedEffect(running, stage is Stage.Loading, deleting, download.busy) {
        if (!deleting) diskUsage = withContext(Dispatchers.IO) { store.usedBytes() }
    }

    fun failStart(message: String) {
        requesting = false
        SessionState.setStage(Stage.Error(message))
    }

    fun requestStep(action: () -> Unit) {
        try {
            action()
        } catch (e: Exception) {
            failStart(e.userMessage("Не удалось открыть системный диалог. Повторите запуск."))
        }
    }

    // Каждый следующий диалог запускается из результата предыдущего.
    val captureLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        requesting = false
        val data = result.data
        when {
            result.resultCode != Activity.RESULT_OK || data == null ->
                failStart("Захват отменён. Чтобы начать перевод, подтвердите захват звука.")
            !hasAudioPermission(context) -> {
                audioDenied = true
                failStart("Нет разрешения на захват звука")
            }
            !canDrawOverlays(context) -> failStart("Разрешите показ поверх других приложений")
            else -> requestStep {
                SessionState.setStage(Stage.Loading)
                TranslateService.start(context, result.resultCode, data)
            }
        }
    }

    fun requestProjection() = requestStep {
        val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE)
            as MediaProjectionManager
        captureLauncher.launch(manager.createScreenCaptureIntent())
    }

    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        // Отказ в уведомлениях не препятствует работе с субтитрами.
        requestProjection()
    }

    fun requestNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !askedNotifications &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            askedNotifications = true
            requestStep { notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
        } else requestProjection()
    }

    val overlayLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (canDrawOverlays(context)) requestNotifications()
        else failStart("Для субтитров включите «Поверх других приложений» и повторите запуск.")
    }

    fun requestOverlay() {
        if (canDrawOverlays(context)) requestNotifications()
        else requestStep { overlayLauncher.launch(overlayPermissionIntent(context)) }
    }

    val audioLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        audioDenied = !granted
        if (granted) requestOverlay()
        else failStart("Android требует разрешение на микрофон для захвата звука приложений.")
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Spacer(Modifier.height(8.dp))
            Text(
                "Переводчик поверх",
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
            )
            // Версия и коммит: по ним видно, что именно установлено, без
            // копания в настройках Android.
            Text(
                "версия ${BuildConfig.VERSION_NAME} " +
                    "(сборка ${BuildConfig.VERSION_CODE}, ${BuildConfig.GIT_SHA})",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                stage.label,
                color = if (stage is Stage.Error) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.primary,
            )
            if (loadText.isNotEmpty() && stage is Stage.Loading) {
                Text("$loadText — $loadPercent%", fontSize = 12.sp)
            }
            if (stage !is Stage.Loading && stage !is Stage.Stopping) {
                Diagnostics(running)
            }
            if (partial.isNotBlank()) {
                Text("Слышу: $partial", fontSize = 12.sp)
            }
            if (voiceEngine.isNotEmpty()) {
                Text("Озвучка: $voiceEngine", fontSize = 12.sp)
            }
            if (speakerCount > 0) {
                Text("Различено голосов: $speakerCount", fontSize = 12.sp)
            }
            if (speechLag > 0) {
                Text("Озвучка отстаёт на $speechLag фраз", fontSize = 12.sp)
            }
            if (skipped > 0) {
                Text(
                    "Пропущено фраз: $skipped, из них по отставанию: $dropped",
                    fontSize = 12.sp,
                )
            }
        }

        item {
            if (running) {
                OutlinedButton(
                    enabled = stage !is Stage.Stopping,
                    onClick = { TranslateService.stop(context) },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Остановить") }
            } else {
                Button(
                    enabled = !locked && !picking,
                    onClick = {
                        sourceError = null
                        ModelDownloads.clearStatus()
                        requesting = true
                        audioDenied = false
                        if (hasAudioPermission(context)) requestOverlay()
                        else requestStep { audioLauncher.launch(Manifest.permission.RECORD_AUDIO) }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        when {
                            requesting -> "Ожидаю разрешения…"
                            stage is Stage.Error -> "Повторить запуск"
                            else -> "Запустить сессию"
                        }
                    )
                }

                ModelSourcePicker(
                    source = source,
                    zip = zip,
                    enabled = !locked && !picking,
                    error = sourceError,
                    approxMb = plan.approxMb,
                    onFolder = { pickSource(false) },
                    onZip = { pickSource(true) },
                    onDisconnect = { selectSource(null, false) },
                )
                if (download.busy) {
                    Text(download.label, fontSize = 12.sp)
                    OutlinedButton(onClick = { ModelDownloads.cancel() }) { Text("Отменить подготовку") }
                } else {
                    val failed = download.plan == plan && download.failed
                    if (plan.needsMlKit) {
                        Text(
                            "ML Kit отдельно скачивает языковой пакет Google. Для работы без " +
                                "сети выберите «Точный» в разделе «Модель перевода».",
                            fontSize = 12.sp,
                        )
                    }
                    if (download.plan == plan) {
                        Text(
                            download.label,
                            color = if (failed) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.primary,
                            fontSize = 12.sp,
                        )
                    }
                    if (failed) {
                        Text(
                            if (source != null) {
                                "Если набор неполный или недоступен, выберите другой либо " +
                                    "нажмите «Отключить» для загрузки с GitHub."
                            } else {
                                "Без сети выберите папку или ZIP с моделями для текущих настроек."
                            },
                            fontSize = 12.sp,
                        )
                    }
                    OutlinedButton(
                        enabled = !locked && !picking,
                        onClick = {
                            sourceError = null
                            if (SessionState.stage.value is Stage.Error) SessionState.setStage(Stage.Idle)
                            ModelDownloads.start(plan, store)
                        },
                    ) { Text(if (failed) "Повторить подготовку" else "Подготовить модели заранее") }
                }
                if (!hasAudioPermission(context)) {
                    Text(
                        "Android запросит доступ к микрофону. Переводчик слушает только " +
                            "звук приложений, без записи с микрофона.",
                        fontSize = 12.sp,
                    )
                    if (audioDenied) {
                        OutlinedButton(onClick = {
                            requestStep {
                                context.startActivity(
                                    Intent(
                                        AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.parse("package:${context.packageName}"),
                                    )
                                )
                            }
                        }) { Text("Открыть настройки разрешений") }
                    }
                }
                if (!canDrawOverlays(context)) {
                    Text(
                        "Для субтитров разрешите показ поверх других приложений.",
                        fontSize = 12.sp,
                    )
                }
            }
        }

        item {
            SectionTitle("Режим перевода")
            ChipRow(
                options = listOf(false, true),
                selected = tts,
                label = { if (it) "С озвучкой" else "Только субтитры" },
                onSelect = {
                    tts = it
                    settings.tts = it
                    SessionState.notifySpeechSettingsChanged()
                },
            )
            if (running) {
                Text(
                    "Звук можно выключить сразу. Для загрузки голоса запустите новую сессию.",
                    fontSize = 12.sp,
                )
            }
            CheckRow(
                "В такт видео",
                syncCaptions,
                "Запоздавшие субтитры остаются в истории. Отключите, чтобы видеть все " +
                    "готовые фразы по очереди, даже если они отстают от видео.",
            ) {
                syncCaptions = it
                settings.syncCaptions = it
                SessionState.notifyOverlaySettingsChanged()
            }
        }

        item { HorizontalDivider() }

        item {
            SectionTitle("Исходный язык")
            Text(
                if (running) "Изменения языка, профиля и моделей вступят в силу со следующей сессии."
                else "Выберите язык речи в видео. Перевод всегда на русский.",
                fontSize = 12.sp,
            )
            ChipRow(
                options = SourceLang.entries,
                selected = sourceLang,
                label = { it.title },
                onSelect = { sourceLang = it; settings.sourceLang = it },
            )
            if (sourceLang == SourceLang.RU) {
                Text(
                    "Для русского перевод не нужен: будет просто транскрипция. " +
                        "Модель перевода не загружается.",
                    fontSize = 12.sp,
                )
            }
        }

        item {
            SectionTitle("Скорость или качество")
            ChipRow(
                options = Profile.entries,
                selected = profile,
                label = { it.title },
                onSelect = { profile = it; settings.profile = it },
            )
            Text(profile.subtitle, fontSize = 12.sp)
            Text(
                when (profile.asrMode) {
                    AsrMode.STREAMING ->
                        "Потоковая модель, около " +
                            "${sourceLang.streamingModel(chunkSize).approxMb} МБ" +
                            if (sourceLang.streamingModel(chunkSize).hasPunctuation) {
                                ", со знаками препинания"
                            } else {
                                ", без знаков препинания"
                            }

                    AsrMode.OFFLINE ->
                        "${profile.asrModel.title}, около " +
                            "${profile.asrModel.approxMb} МБ"
                },
                fontSize = 12.sp,
            )
        }

        if (profile.asrMode == AsrMode.STREAMING &&
            (sourceLang == SourceLang.EN || sourceLang == SourceLang.ZH)
        ) {
            item {
                SectionTitle("Задержка против точности распознавания")
                ChipRow(
                    options = ChunkSize.entries,
                    selected = chunkSize,
                    label = { it.title },
                    onSelect = { chunkSize = it; settings.chunkSize = it },
                )
                Text(chunkSize.subtitle, fontSize = 12.sp)
            }
        }

        if (sourceLang != SourceLang.RU) {
            item {
                SectionTitle("Модель перевода")
                ChipRow(
                    options = MtBackend.entries,
                    selected = mtBackend,
                    label = { it.title },
                    onSelect = { mtBackend = it; settings.mtBackend = it },
                )
                Text(mtBackend.subtitle, fontSize = 12.sp)
                if (mtBackend == MtBackend.OPUS_MT) {
                    Text(
                        "Число вариантов перевода: $beams. Чем меньше, тем быстрее перевод.",
                        fontSize = 12.sp,
                    )
                    Slider(
                        value = beams.toFloat(),
                        valueRange = 1f..6f,
                        steps = 4,
                        onValueChange = {
                            beams = it.toInt()
                            settings.beams = beams
                        },
                    )
                }
                if (mtBackend == MtBackend.OPUS_MT && sourceLang == SourceLang.ZH) {
                    Text(
                        "Для китайского прямой модели нет, перевод идёт zh→en→ru. " +
                            "Смысл может теряться на посреднике.",
                        fontSize = 12.sp,
                    )
                }
            }
        }

        item {
            SectionTitle("Оверлей")
            Text("Размер шрифта: ${fontSp.toInt()} sp", fontSize = 12.sp)
            Slider(
                value = fontSp,
                valueRange = 12f..30f,
                onValueChange = {
                    fontSp = it
                    settings.overlayFontSp = it
                    SessionState.notifyOverlaySettingsChanged()
                },
            )
            Text("Плотность фона: ${(opacity * 100).toInt()}%", fontSize = 12.sp)
            Slider(
                value = opacity,
                valueRange = 0f..1f,
                onValueChange = {
                    opacity = it
                    settings.overlayOpacity = it
                    SessionState.notifyOverlaySettingsChanged()
                },
            )
            CheckRow("Показывать исходный текст", showSource) {
                showSource = it
                settings.showSourceText = it
                SessionState.notifyOverlaySettingsChanged()
            }
        }

        item {
            SectionTitle("Дополнительно")
            if (running) Text("Настройки моделей и голоса — со следующей сессии.", fontSize = 12.sp)
            CheckRow(
                "Различать голоса",
                speakerLabels,
                "Помечает реплики «Голос 1», «Голос 2» и красит их по говорящему. " +
                    "Модель 28 МБ. Короткие реплики остаются без метки: на них " +
                    "определение ненадёжно.",
            ) { speakerLabels = it; settings.speakerLabels = it }

            CheckRow(
                "Склеивать обрывки фраз",
                mergeFragments,
                "Ждать продолжение до 1,2 с, чтобы сохранить смысл фразы.",
            ) { mergeFragments = it; settings.mergeFragments = it }

            if (profile.asrMode == AsrMode.OFFLINE) {
                CheckRow(
                    "Шумоподавление GTCRN",
                    denoise == DenoiseMode.GTCRN,
                    "Может помочь на фоне равномерного шума.",
                ) {
                    denoise = if (it) DenoiseMode.GTCRN else DenoiseMode.OFF
                    settings.denoise = denoise
                }

                if (sourceLang.supportsPunctuationModel) {
                    CheckRow(
                        "Восстановление пунктуации",
                        punctuation,
                        "Дополнительная модель для Whisper, около 65 МБ.",
                    ) { punctuation = it; settings.punctuation = it }
                }
            }

            if (tts) {
                Text("Голос", fontSize = 13.sp)
                ChipRow(
                    options = Voice.entries,
                    selected = voice,
                    label = { it.title },
                    onSelect = { voice = it; settings.voice = it },
                )
                Text(voice.subtitle, fontSize = 11.sp)
                if (voice.modelId != null) {
                    Text("Размер голоса около ${voice.approxMb} МБ", fontSize = 11.sp)
                }
                Text(
                    "Скорость чтения: ${"%.2f".format(speechSpeed)}×",
                    fontSize = 12.sp,
                )
                Slider(
                    value = speechSpeed,
                    valueRange = 0.7f..1.6f,
                    onValueChange = { speechSpeed = it; settings.speechSpeed = it },
                )

                Text("Глубина очереди озвучки: $speechQueueDepth фраз", fontSize = 12.sp)
                Text(
                    "Чем больше очередь, тем меньше пропусков и сильнее отставание.",
                    fontSize = 11.sp,
                )
                Slider(
                    value = speechQueueDepth.toFloat(),
                    valueRange = 1f..12f,
                    steps = 10,
                    onValueChange = {
                        speechQueueDepth = it.toInt()
                        settings.speechQueueDepth = speechQueueDepth
                    },
                )

                CheckRow(
                    "Не слушать во время озвучки",
                    muteWhileSpeaking,
                    "Нужно только если на вашей прошивке приложение всё равно " +
                        "слышит собственный голос.",
                ) { muteWhileSpeaking = it; settings.muteWhileSpeaking = it }
            }

            CheckRow(
                "Снижать нагрузку при нагреве",
                thermalThrottle,
            ) { thermalThrottle = it; settings.thermalThrottle = it }
        }

        item {
            SectionTitle("Модели")
            Text(
                diskUsage?.let { "Занято на диске: ${it / 1_000_000} МБ" } ?: "Подсчёт размера…",
                fontSize = 12.sp,
            )
            OutlinedButton(
                enabled = !locked && !picking,
                onClick = {
                    ModelDownloads.clearStatus()
                    deleting = true
                    screenScope.launch {
                        try {
                            withContext(Dispatchers.IO) { store.deleteAll() }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            failStart("Не удалось удалить модели")
                        } finally {
                            deleting = false
                        }
                    }
                },
            ) { Text("Удалить модели из каталога приложения") }
        }

        item {
            SectionTitle("История")
            if (history.isEmpty()) {
                Text("Пока пусто.", fontSize = 12.sp)
            } else {
                OutlinedButton(onClick = { SessionState.clearHistory() }) {
                    Text("Очистить")
                }
            }
        }

        items(history.asReversed()) { phrase ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text(phrase.translatedText)
                    if (phrase.sourceText != phrase.translatedText) {
                        Text(
                            phrase.sourceText,
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(phrase.timings.summary(), fontSize = 10.sp)
                }
            }
        }

        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun Diagnostics(running: Boolean) {
    val level by SessionState.audioLevel.collectAsState()
    val lostMs by SessionState.audioLostMs.collectAsState()
    val lagMs by SessionState.captionLagMs.collectAsState()
    val late by SessionState.lateCaptions.collectAsState()
    val translator by SessionState.translatorName.collectAsState()
    val silent by SessionState.noSignal.collectAsState()

    if (running || lagMs > 0) {
        Text(
            listOfNotNull(
                if (running) "Уровень звука $level%" else "Последняя сессия",
                translator.takeIf { it.isNotBlank() },
                if (lagMs > 0) "Задержка субтитров $lagMs мс" else null,
            ).joinToString(" · "),
            fontSize = 12.sp,
        )
    }
    if (running && silent) {
        Text(
            "Звук не поступает. Проверьте воспроизведение. Некоторые приложения " +
                "запрещают захват звука.",
            color = MaterialTheme.colorScheme.error,
            fontSize = 12.sp,
        )
    }
    if (lostMs > 0) Text("Потери звука за сессию: $lostMs мс", fontSize = 12.sp)
    if (late > 0) Text("Запоздавших фраз в истории: $late", fontSize = 12.sp)
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
}

@Composable
private fun <T> ChipRow(
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
) {
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        options.forEach { option ->
            FilterChip(
                selected = option == selected,
                onClick = { onSelect(option) },
                label = { Text(label(option), fontSize = 12.sp) },
            )
        }
    }
}

@Composable
private fun CheckRow(
    title: String,
    checked: Boolean,
    hint: String? = null,
    onChange: (Boolean) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = onChange)
        Column {
            Text(title, fontSize = 14.sp)
            if (hint != null) Text(hint, fontSize = 11.sp)
        }
    }
}

private fun hasAudioPermission(context: Context): Boolean =
    context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

private fun canDrawOverlays(context: Context): Boolean =
    AndroidSettings.canDrawOverlays(context)

private fun overlayPermissionIntent(context: Context): Intent =
    Intent(
        AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION,
        Uri.parse("package:${context.packageName}"),
    )
