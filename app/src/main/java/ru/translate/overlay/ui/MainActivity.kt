package ru.translate.overlay.ui

import android.Manifest
import androidx.activity.compose.BackHandler
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.graphics.Color
import ru.translate.overlay.service.mainRequestInProgress
import ru.translate.overlay.service.tileRequestInProgress
import ru.translate.overlay.service.requestTranslatorTile
import kotlin.math.roundToInt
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
        enableEdgeToEdge(
            statusBarStyle=SystemBarStyle.light(android.graphics.Color.TRANSPARENT,android.graphics.Color.TRANSPARENT),
            navigationBarStyle=SystemBarStyle.light(android.graphics.Color.TRANSPARENT,android.graphics.Color.TRANSPARENT),
        )
        setContent {
            MaterialTheme(colorScheme = SoftTheme) {
                Scaffold(modifier=Modifier.background(PageFill),containerColor=Color.Transparent) { padding ->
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
    var profile by remember { mutableStateOf(settings.profile.forLanguage(settings.sourceLang)) }
    var chunkSize by remember { mutableStateOf(settings.chunkSize) }
    var mtBackend by remember { mutableStateOf(settings.mtBackend) }
    var denoise by remember { mutableStateOf(settings.denoise) }
    var punctuation by remember { mutableStateOf(settings.punctuation) }
    var tts by remember { mutableStateOf(settings.tts) }
    var mergeFragments by remember { mutableStateOf(settings.mergeFragments) }
    var speakerLabels by remember { mutableStateOf(settings.speakerLabels) }
    var showSource by remember { mutableStateOf(settings.showSourceText) }
    var saveLast by remember { mutableStateOf(settings.saveLast) }
    var glossary by remember { mutableStateOf(settings.gameGlossary) }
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
    val losses by SessionState.losses.collectAsState()
    val latency by SessionState.latency.collectAsState()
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

    val tilePending by tileRequestInProgress.collectAsState()
    val locked = running || requesting || deleting || download.busy || tilePending
    DisposableEffect(requesting, deleting, picking) {
        mainRequestInProgress.value=requesting || deleting || picking
        onDispose { mainRequestInProgress.value=false }
    }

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

    LaunchedEffect(running, stage is Stage.Loading, deleting, download.busy, store) {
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

    val screens=listOf("Главная","Модели","История","Настройки")
    val activity=context as Activity
    var page by rememberSaveable { mutableStateOf(
        if (activity.intent?.action=="android.service.quicksettings.action.QS_TILE_PREFERENCES") 3 else 0
    ) }
    var query by rememberSaveable { mutableStateOf("") }
    var tileText by rememberSaveable { mutableStateOf("") }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    val sessionLevel by SessionState.audioLevel.collectAsState()
    val pages=rememberSaveableStateHolder()
    BackHandler(enabled=page!=0) { page=0 }
    fun begin() {
        if (running) { TranslateService.stop(context, immediately = stage is Stage.Stopping); return }
        if (locked || picking || tileRequestInProgress.value || SessionState.stage.value.let { it !is Stage.Idle && it !is Stage.Error }) return
        sourceError=null
        ModelDownloads.clearStatus()
        requesting=true
        audioDenied=false
        if(hasAudioPermission(context)) requestOverlay()
        else requestStep { audioLauncher.launch(Manifest.permission.RECORD_AUDIO) }
    }
    fun addTile() {
        requestTranslatorTile(activity) { message ->
            tileText=message
            android.widget.Toast.makeText(context,message,android.widget.Toast.LENGTH_LONG).show()
        }
    }

    if(confirmDelete || confirmClear) {
        val models=confirmDelete
        fun close() { confirmDelete=false; confirmClear=false }
        AlertDialog(onDismissRequest={ close() },title={Text(if(models)"Удалить модели?" else "Очистить историю?")},
            text={Text(if(models)"Исходный архив и папка останутся на месте. Для следующего запуска придётся снова подготовить модели."
                else "Все переведённые фразы исчезнут из истории.")},
            dismissButton={TextButton(onClick={close()}){Text("Отмена")}},
            confirmButton={TextButton(enabled=!models || (!locked && !picking),onClick={
                close()
                if(!models) SessionState.clearHistory()
                else if(!locked && !picking) {
                    ModelDownloads.clearStatus()
                    deleting=true
                    screenScope.launch {
                        try { withContext(Dispatchers.IO){store.deleteAll()} }
                        catch(e:CancellationException){throw e}
                        catch(e:Exception){sourceError="Не удалось удалить модели"}
                        finally{deleting=false}
                    }
                }
            }){Text(if(models)"Удалить" else "Очистить")}})
    }
    val cardError=(stage as? Stage.Error)?.message
    val inProgress=stage is Stage.Loading || download.busy
    val percent=when {
        stage is Stage.Loading -> loadPercent
        download.busy -> download.percent
        running -> sessionLevel
        else -> 0
    }.coerceIn(0,100)
    val status=when {
        stage is Stage.Stopping -> "Завершение"
        inProgress -> "Подготовка"
        tilePending || requesting -> "Доступ"
        cardError!=null -> "Ошибка"
        running -> "В эфире"
        else -> "Ожидание"
    }

    Column(modifier.fillMaxSize(),horizontalAlignment=Alignment.CenterHorizontally) {
        Column(Modifier.widthIn(max=620.dp).fillMaxWidth().padding(horizontal=21.dp).padding(top=18.dp,bottom=8.dp),
            verticalArrangement=Arrangement.spacedBy(20.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(42.dp).relief(14.dp),contentAlignment=Alignment.Center) {
                    IconLine(Glyph.Wave,Ink,24.dp)
                    Box(Modifier.align(Alignment.TopEnd).padding(5.dp).size(7.dp).background(Orange,CircleShape))
                }
                Column(Modifier.weight(1f)) {
                    Text("ПЕРЕВОДЧИК",color=Ink,fontSize=18.sp,lineHeight=22.sp,letterSpacing=.15.sp,fontWeight=FontWeight.Black)
                    Text("Поверх видео · ${BuildConfig.VERSION_NAME.substringBefore('-')}",color=Muted,fontSize=12.sp,lineHeight=16.sp)
                }
                Row(Modifier.relief(22.dp,depth=.68f).padding(horizontal=10.dp,vertical=8.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(7.dp).background(if(running || inProgress || cardError!=null)Orange else Muted,CircleShape))
                    Text(status,fontSize=11.sp,fontWeight=FontWeight.Bold,color=Ink,lineHeight=14.sp)
                }
            }
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp),verticalAlignment=Alignment.CenterVertically) {
                SectionMenu(screens[page],screens,Modifier.weight(1f)){page=it}
                listOf(Glyph.Models,Glyph.Clock,Glyph.Tune).forEachIndexed { index,icon ->
                    SoftAction(screens[index+1],Modifier.size(48.dp),active=page==index+1,icon=icon,iconOnly=true) {
                        page=if(page==index+1)0 else index+1
                    }
                }
            }
        }
        pages.SaveableStateProvider(page) {
            LazyColumn(Modifier.widthIn(max=620.dp).fillMaxSize(),contentPadding=PaddingValues(start=21.dp,end=21.dp,top=16.dp,bottom=36.dp),
                verticalArrangement=Arrangement.spacedBy(20.dp)) {
                if(page==0) {
                    item {
                        BoxWithConstraints(Modifier.fillMaxWidth()) {
                            val stacked=maxWidth<310.dp || androidx.compose.ui.platform.LocalDensity.current.fontScale>1.17f
                            val dial: @Composable (Modifier)->Unit = { mod ->
                                Gauge(percent,if(inProgress)"Загрузка" else "Сигнал",if(inProgress)Glyph.Save else Glyph.Wave,mod)
                            }
                            val session: @Composable ()->Unit = {
                                Column(Modifier.fillMaxWidth().relief(20.dp).padding(14.dp),verticalArrangement=Arrangement.spacedBy(11.dp)) {
                                    Kicker("Язык речи")
                                    SectionMenu(sourceLang.title,SourceLang.entries.map { it.title }) {
                                        sourceLang=SourceLang.entries[it]
                                        profile=profile.forLanguage(sourceLang)
                                        settings.profile=profile
                                        settings.sourceLang=sourceLang
                                    }
                                    Text(if(sourceLang==SourceLang.RU)"Только расшифровка" else "→  Русский",
                                        color=Muted,fontSize=13.sp,lineHeight=17.sp,fontWeight=FontWeight.SemiBold)
                                    SoftAction(if(stage is Stage.Stopping)"Отменить" else if(running)"Остановить" else if(requesting)"Доступ…" else if(cardError!=null)"Повторить" else "Запустить",
                                        Modifier.fillMaxWidth(),active=true,enabled=running || (!locked && !picking),
                                        icon=if(running)Glyph.Stop else Glyph.Play,onClick={begin()})
                                }
                            }
                            if(stacked) Column(verticalArrangement=Arrangement.spacedBy(16.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                                dial(Modifier.width(155.dp));session()
                            } else Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(18.dp)) {
                                dial(Modifier.width((this@BoxWithConstraints.maxWidth*.425f).coerceAtMost(196.dp)))
                                Box(Modifier.weight(1f)){session()}
                            }
                        }
                    }
                    if(running || inProgress || cardError!=null || audioDenied || download.failed) item {
                        Panel {
                            if(running || cardError!=null) Text(stage.label,color=if(cardError!=null) Accent else Ink,fontWeight=FontWeight.Bold)
                            if(inProgress) Hint(if(download.busy) download.label else loadText)
                            if(download.failed) Hint(download.label,true)
                            if(partial.isNotBlank()) Hint(partial)
                            Diagnostics(running)
                            if(running && saveLast && stage !is Stage.Stopping) {
                                SoftAction("Остановить сразу", Modifier.fillMaxWidth(), compact=true) {
                                    TranslateService.stop(context, immediately=true)
                                }
                            }
                            if(audioDenied) SoftAction("Настройки разрешений",Modifier.fillMaxWidth()) {
                                requestStep { context.startActivity(Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.parse("package:${context.packageName}"))) }
                            }
                            if(cardError!=null || download.busy || download.failed) SoftAction("Перейти к моделям",Modifier.fillMaxWidth()){page=1}
                        }
                    }
                    item {
                        Panel {
                            Kicker("Режим просмотра")
                            CheckRow("Озвучка",tts,icon=Glyph.Voice) {
                                tts=it;settings.tts=it;SessionState.notifySpeechSettingsChanged()
                            }
                            CheckRow("В такт видео",syncCaptions,
                                hint=if(!syncCaptions) "После перезапуска при отставании в памяти останется до 32 с звука." else null,
                                icon=Glyph.Clock) {
                                syncCaptions=it;settings.syncCaptions=it;SessionState.notifyOverlaySettingsChanged()
                            }
                            CheckRow("Показать оригинал",showSource,icon=Glyph.Captions) {
                                showSource=it;settings.showSourceText=it;SessionState.notifyOverlaySettingsChanged()
                            }
                            if(running && tts && voiceEngine.isNotEmpty()) Hint("Озвучка · $voiceEngine")
                        }
                    }
                    item {
                        SoftAction("Добавить в шторку",Modifier.fillMaxWidth(),icon=Glyph.Quick){addTile()}
                        if(tileText.isNotBlank()) { Spacer(Modifier.height(10.dp));Hint(tileText) }
                    }
                    item {
                        Column(Modifier.padding(horizontal=4.dp)) {
                            SoftSlider("Размер субтитров","${fontSp.roundToInt()} sp",fontSp,12f..30f) {
                                fontSp=it;settings.overlayFontSp=it;SessionState.notifyOverlaySettingsChanged()
                            }
                            SoftSlider("Плотность фона","${(opacity*100).roundToInt()}%",opacity,0f..1f) {
                                opacity=it;settings.overlayOpacity=it;SessionState.notifyOverlaySettingsChanged()
                            }
                        }
                    }
                    item {
                        Panel {
                            Kicker("Модели на устройстве")
                            if(plan.tiny) Hint("TinyASR уже в приложении. Ниже указан объём дополнительных моделей.")
                            Hint("${profile.title} · "+(if(sourceLang.needsTranslation)mtBackend.title else "Без перевода")+
                                " · около ${plan.approxMb} МБ")
                            Row(horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                                SoftAction("Выбрать ZIP",Modifier.weight(1f),enabled=!locked && !picking,compact=true){
                                    page=1;pickSource(true)
                                }
                                SoftAction("Все модели",Modifier.weight(1f),compact=true){page=1}
                            }
                            if(!hasAudioPermission(context)) Hint("Android запросит доступ к микрофону для захвата звука приложений. Звук с микрофона не записывается.")
                            if(!canDrawOverlays(context)) Hint("Для субтитров разрешите показ поверх приложений.")
                            if(running) Hint("Новый язык и профиль применятся со следующего запуска.")
                        }
                    }
                }
                if(page==1) {
                    item {
                        Panel {
                            Kicker("Источник моделей")
                            ModelSourcePicker(source,zip,!locked && !picking,sourceError,plan.approxMb,plan.tiny,
                                {pickSource(false)},{pickSource(true)},{selectSource(null,false)})
                        }
                    }
                    item {
                        Panel {
                            Kicker("Подготовка")
                            if(plan.tiny) Hint("TinyASR · встроенное распознавание. При первом запуске потребуется ещё 41 МБ для распаковки.")
                            Text("${sourceLang.title} · ${profile.title}",fontWeight=FontWeight.SemiBold)
                            if(plan.opusCandidates.isNotEmpty()) Hint("Быстрый Opus-MT использует ещё до 93 МБ на языковую пару. Если места мало, останется обычный режим.")
                            if(plan.needsMlKit) Hint("ML Kit загружает отдельный пакет Google. Для автономного перевода выберите Opus-MT.")
                            if(download.busy || download.plan==plan) Hint(download.label,download.failed)
                            if(download.busy) SoftAction("Отменить подготовку",Modifier.fillMaxWidth()){ModelDownloads.cancel()}
                            else SoftAction("Подготовить модели заранее",Modifier.fillMaxWidth(),active=true,enabled=!locked && !picking) {
                                sourceError=null
                                if(SessionState.stage.value is Stage.Error) SessionState.setStage(Stage.Idle)
                                ModelDownloads.start(plan,store)
                            }
                            Hint("При запуске переводчик использует только файлы выбранного профиля.")
                        }
                    }
                    item {
                        Panel {
                            Kicker("Хранилище")
                            Hint(diskUsage?.let { "Дополнительные модели · ${it/1_000_000} МБ" } ?: "Подсчёт размера…")
                            SoftAction(if(deleting)"Удаление…" else "Удалить дополнительные модели",Modifier.fillMaxWidth(),
                                enabled=!locked && !picking && (diskUsage ?: 0)>0) { confirmDelete=true }
                        }
                    }
                }
                if(page==2) {
                    item {
                        Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
                            Kicker("История · ${history.size}")
                            if(history.isEmpty()) Panel { Hint("Здесь появятся переведённые фразы. История хранится в памяти приложения.") }
                            else {
                                OutlinedTextField(value=query,onValueChange={query=it},modifier=Modifier.fillMaxWidth().relief(23.dp,inset=true),
                                    placeholder={Hint("Поиск по фразам")},leadingIcon={IconLine(Glyph.Search)},singleLine=true,
                                    shape=RoundedCornerShape(23.dp),colors=OutlinedTextFieldDefaults.colors(
                                        unfocusedBorderColor=Color.Transparent,focusedBorderColor=Orange))
                                Row(horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                                    SoftAction("Очистить",Modifier.weight(1f),compact=true){confirmClear=true}
                                    SoftAction("На главную",Modifier.weight(1f),compact=true,icon=Glyph.Home){page=0}
                                }
                            }
                        }
                    }
                    val found=history.asReversed().filter { query.isBlank() || it.translatedText.contains(query,true) || it.sourceText.contains(query,true) }
                    if(found.isEmpty() && history.isNotEmpty()) item { Hint("Совпадений нет") }
                    items(found) { phrase ->
                        Panel {
                            if(phrase.speaker!=null) Kicker(phrase.speaker)
                            SelectionContainer { Text(phrase.translatedText,fontWeight=FontWeight.SemiBold) }
                            if(phrase.sourceText!=phrase.translatedText) SelectionContainer { Hint(phrase.sourceText) }
                            phrase.warning?.let { Hint(it,true) }
                            Hint(phrase.timings.summary())
                        }
                    }
                }
                if(page==3) {
                    item { Panel {
                        Kicker("Распознавание")
                        if(running) Hint("Изменения профиля, голоса и моделей применятся со следующего запуска.")
                        Chips(Profile.entries.filter { it.supports(sourceLang) },profile,{it.title}){profile=it;settings.profile=it}
                        Hint(profile.subtitle)
                        if(plan.tiny) {
                            Hint(if(sourceLang==SourceLang.EN)
                                "Русский перевод выполнит выбранная ниже модель. Для неё нужны отдельные файлы."
                                else "Для расшифровки без дополнительных файлов отключите различение голосов и озвучку.")
                        }
                        if(!plan.tiny && profile.asrMode==AsrMode.STREAMING && sourceLang in listOf(SourceLang.EN,SourceLang.ZH)) {
                            Kicker("Окно распознавания")
                            Chips(ChunkSize.entries,chunkSize,{if(it==ChunkSize.ACCURATE)"960 мс" else "160 мс"}){chunkSize=it;settings.chunkSize=it}
                            Hint(chunkSize.subtitle)
                        }
                        if(profile.asrMode==AsrMode.OFFLINE) {
                            CheckRow("Шумоподавление GTCRN",denoise==DenoiseMode.GTCRN,"Для постоянного фонового шума") {
                                denoise=if(it)DenoiseMode.GTCRN else DenoiseMode.OFF;settings.denoise=denoise
                            }
                            if(sourceLang.supportsPunctuationModel) CheckRow("Пунктуация",punctuation,"Дополнительная модель для Whisper") {
                                punctuation=it;settings.punctuation=it
                            }
                        }
                    } }
                    if(sourceLang.needsTranslation) item { Panel {
                        Kicker("Модель перевода")
                        Chips(MtBackend.entries,mtBackend,{if(it==MtBackend.OPUS_MT)"Opus-MT" else "ML Kit"}){mtBackend=it;settings.mtBackend=it}
                        Hint(mtBackend.subtitle)
                        if(sourceLang==SourceLang.EN) CheckRow("Игровой словарь",glossary,
                            "Подсказки для игровых терминов со следующего запуска.") {
                            glossary=it;settings.gameGlossary=it
                        }
                        if(mtBackend==MtBackend.OPUS_MT) {
                            SoftSlider("Число вариантов перевода",beams.toString(),beams.toFloat(),1f..6f,4) {
                                beams=it.roundToInt();settings.beams=beams
                            }
                            if(sourceLang==SourceLang.ZH) Hint("Перевод с китайского идёт через английский.")
                        }
                    } }
                    item { Panel {
                        Kicker("Обработка речи")
                        CheckRow("Различать голоса",speakerLabels,"Добавляет номера говорящих в субтитры.") {speakerLabels=it;settings.speakerLabels=it}
                        if(!plan.tiny) CheckRow("Склеивать обрывки фраз",mergeFragments,"Ждать продолжение до 1,2 с.") {mergeFragments=it;settings.mergeFragments=it}
                        CheckRow("Завершать последнюю фразу",saveLast,
                            "Сразу прекратить захват и дать до 3,5 с на запись остатка в историю.") {
                            saveLast=it;settings.saveLast=it
                        }
                        CheckRow("Снижать нагрузку",thermalThrottle,
                            "При нагреве и отставании приостановить дополнительные этапы. При длительной перегрузке временно сократить поиск Opus-MT до двух вариантов.") {thermalThrottle=it;settings.thermalThrottle=it}
                    } }
                    item { Panel {
                        Kicker("Чтение перевода")
                        CheckRow("Озвучка",tts){tts=it;settings.tts=it;SessionState.notifySpeechSettingsChanged()}
                        if(tts) {
                            Chips(Voice.entries,voice,{it.title}) { voice=it;settings.voice=it }
                            Hint(voice.subtitle)
                            SoftSlider("Скорость","%.2f×".format(speechSpeed),speechSpeed,.7f..1.6f) {speechSpeed=it;settings.speechSpeed=it}
                            SoftSlider("Очередь фраз",speechQueueDepth.toString(),speechQueueDepth.toFloat(),1f..12f,10) {
                                speechQueueDepth=it.roundToInt();settings.speechQueueDepth=speechQueueDepth
                            }
                            CheckRow("Не слушать во время озвучки",muteWhileSpeaking,"Только если переводчик слышит сам себя. Часть речи может пропасть.") {
                                muteWhileSpeaking=it;settings.muteWhileSpeaking=it
                            }
                        }
                    } }
                    item { Panel {
                        Kicker("Панель быстрого доступа")
                        Hint("Плитка «Переводчик» запускает и останавливает сеанс. Android попросит подтвердить захват при каждом запуске.")
                        SoftAction("Добавить в шторку",Modifier.fillMaxWidth(),active=true,icon=Glyph.Quick){addTile()}
                        Hint(tileText.ifBlank { "Если кнопка недоступна, раскройте шторку, нажмите карандаш и добавьте «Переводчик» вручную." })
                    } }
                    item { Panel {
                        Kicker("Диагностика")
                        Diagnostics(running)
                        Hint("Обнаружено голосов · $speakerCount")
                        val report=losses.summary()
                        Hint(if(report.isEmpty()) "Пропусков нет" else "Пропуски · $report",report.isNotEmpty())
                        val stats=latency.summary()
                        if(stats.isNotEmpty()) Hint(stats)
                        if(speechLag>0) Hint("В очереди озвучки $speechLag")
                        Hint("Версия ${BuildConfig.VERSION_NAME} · Сборка ${BuildConfig.VERSION_CODE} · ${BuildConfig.GIT_SHA}")
                    } }
                }
                if(page!=0 && page!=2) item { SoftAction("На главную",Modifier.fillMaxWidth(),icon=Glyph.Home){page=0} }
            }
        }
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

private fun hasAudioPermission(context: Context): Boolean =
    context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

private fun canDrawOverlays(context: Context): Boolean =
    AndroidSettings.canDrawOverlays(context)

private fun overlayPermissionIntent(context: Context): Intent =
    Intent(
        AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION,
        Uri.parse("package:${context.packageName}"),
    )
