package ru.translate.overlay.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import ru.translate.overlay.core.Phrase
import ru.translate.overlay.core.Settings
import ru.translate.overlay.core.SessionState
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Окно субтитров поверх других приложений.
 *
 * На обычных View, а не на Compose: у оверлея нет Activity и своего
 * lifecycle-владельца, а ComposeView без него требует ручной обвязки — лишний
 * риск ради статичного текста.
 *
 * Ограничение, о котором стоит знать: оверлей не рисуется над системными
 * диалогами и над поверхностями с FLAG_SECURE (банковские приложения,
 * DRM-видео вроде Netflix). Для TikTok это не проблема.
 */
class SubtitleOverlay(
    private val context: Context,
    private val settings: Settings,
) {

    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var root: LinearLayout? = null
    private var statusView: TextView? = null
    private var previousView: TextView? = null
    private var translationView: TextView? = null
    private var sourceView: TextView? = null
    private var partialView: TextView? = null
    private val queue = CaptionQueue()
    private val collapsed: Boolean get() = queue.collapsed
    private val current = mutableListOf<Caption>()
    private val history = mutableListOf<Caption>()
    private val handler = Handler(Looper.getMainLooper())
    private val pumpRunnable = Runnable { pump() }

    /**
     * Ширина по содержимому, а не MATCH_PARENT: при MATCH_PARENT горизонтальное
     * перетаскивание уводит окно за край экрана. Максимальная ширина текста
     * ограничена отдельно, чтобы длинная фраза не растянула окно на всю ширину.
     */
    private val layoutParams = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        // NOT_FOCUSABLE обязательно: иначе оверлей забирает ввод у приложения
        // под ним и TikTok перестаёт скроллиться.
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        android.graphics.PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        x = settings.overlayX
        y = settings.overlayY
    }

    val isShown: Boolean get() = root != null

    @SuppressLint("ClickableViewAccessibility")
    fun show() {
        if (root != null) return

        val padding = dp(10)
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, dp(6), padding, dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(backgroundColor())
            }
        }

        val status = TextView(context).apply {
            setTextColor(Color.parseColor("#FF9669"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            minHeight = dp(26)
            minWidth = dp(84)
            gravity = Gravity.CENTER_VERTICAL
            text = "Слушаю"
        }

        val maxTextWidth = maxTextWidth()

        // Предыдущая фраза тусклой строкой над текущей. Субтитры теперь главный
        // вывод приложения, а одна строка живёт всего пару секунд: отвёл взгляд —
        // фраза уже сменилась и вернуться к ней некуда.
        val previous = TextView(context).apply {
            setTextColor(Color.parseColor("#BCC8D7"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, settings.overlayFontSp - 3f)
            maxWidth = maxTextWidth
            // Две прошлые фразы, каждая может занять две строки.
            maxLines = 4
            visibility = View.GONE
            text = ""
        }

        val translation = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, settings.overlayFontSp)
            setShadowLayer(6f, 0f, 1f, Color.BLACK)
            maxWidth = maxTextWidth
            visibility = View.GONE
            text = ""
        }

        val sourceText = TextView(context).apply {
            setTextColor(Color.parseColor("#BCC8D7"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, settings.overlayFontSp - 3f)
            maxWidth = maxTextWidth
            visibility = View.GONE
            text = ""
        }

        val partial = TextView(context).apply {
            setTextColor(Color.parseColor("#A9B6C7"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, settings.overlayFontSp - 4f)
            maxWidth = maxTextWidth
            maxLines = 2
            visibility = View.GONE
            text = ""
        }

        container.addView(status)
        container.addView(previous)
        container.addView(translation)
        container.addView(sourceText)
        container.addView(partial)
        attachDragAndCollapse(container)

        windowManager.addView(container, layoutParams)
        root = container
        container.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> clampPosition() }
        statusView = status
        previousView = previous
        translationView = translation
        sourceView = sourceText
        partialView = partial
    }

    /**
     * Перетаскивание и сворачивание по короткому тапу.
     *
     * Отличаем тап от перетаскивания по пройденному расстоянию: касание сдвигом
     * меньше [TAP_SLOP] считаем тапом.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragAndCollapse(container: View) {
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        container.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = layoutParams.x
                    startY = layoutParams.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).roundToInt()
                    val dy = (event.rawY - touchY).roundToInt()
                    if (abs(dx) > TAP_SLOP || abs(dy) > TAP_SLOP) moved = true
                    // Не даём утащить окно целиком за край: полоска шириной
                    // MIN_VISIBLE всегда остаётся на экране, иначе вернуть
                    // оверлей будет нечем.
                    val metrics = context.resources.displayMetrics
                    val minVisible = dp(MIN_VISIBLE_DP)
                    layoutParams.x = (startX + dx).coerceIn(
                        minVisible - container.width,
                        metrics.widthPixels - minVisible,
                    )
                    layoutParams.y = (startY + dy).coerceIn(
                        0,
                        metrics.heightPixels - minVisible,
                    )
                    root?.let { runCatching { windowManager.updateViewLayout(it, layoutParams) } }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        settings.overlayX = layoutParams.x
                        settings.overlayY = layoutParams.y
                    } else {
                        val pending = queue.collapse(!collapsed)
                        if (pending > 0) SessionState.noteHidden(pending)
                        handler.removeCallbacks(pumpRunnable)
                        current.clear()
                        history.clear()
                        render()
                        partialView?.visibility = if (collapsed || partialView?.text.isNullOrBlank()) {
                            View.GONE
                        } else View.VISIBLE
                    }
                    true
                }

                else -> false
            }
        }
    }

    fun setStatus(text: String) {
        statusView?.text = text
    }

    fun setPhrase(phrase: Phrase) {
        val caption = Caption(phrase)
        if (phrase.revision > 0) {
            queue.revise(caption)
            // Строка могла уже уйти с экрана. В таком случае правим только историю.
            for (block in listOf(current, history)) {
                val index = block.indexOfFirst { it.phrase?.id == phrase.id }
                if (index >= 0) {
                    block[index] = caption
                    render()
                    return
                }
            }
            return
        }
        if (!queue.enqueue(caption)) {
            SessionState.noteHidden(1)
            return
        }
        pump()
    }

    /** Проверяем реальные размеры с учётом шрифта, меток и включённого оригинала. */
    private fun fits(a: Caption, b: Caption): Boolean {
        val translation = translationView ?: return false
        val source = sourceView ?: return false
        val screen = context.resources.displayMetrics
        val available = minOf(maxTextWidth(), screen.widthPixels - layoutParams.x.coerceAtLeast(0) - dp(20))
        if (layoutParams.x < 0 || available <= 0) return false
        val pair = listOf(a, b)
        fun fitsLine(view: TextView, line: String) =
            '\n' !in line && view.paint.measureText(line) <= available
        if (!pair.all { fitsLine(translation, it.label) }) return false
        val originals = pair.map { it.original(settings.showSourceText) }.filter { it.isNotBlank() }
        if (!originals.all { fitsLine(source, it) }) return false
        val partial = partialView?.takeIf { it.visibility == View.VISIBLE }?.height ?: 0
        val needed = dp(20) + (statusView?.height ?: dp(26)) + partial +
            2 * translation.lineHeight + originals.size * source.lineHeight
        return needed <= screen.heightPixels - layoutParams.y
    }

    private fun pump() {
        handler.removeCallbacks(pumpRunnable)
        while (root != null && !collapsed) {
            val now = SystemClock.elapsedRealtime()
            val step = queue.poll(now, settings.syncCaptions, ::fits)
            if (step.overflow > 0) SessionState.noteOverlayDropped(step.overflow)
            if (step.missed > step.overflow) SessionState.noteLate(step.missed - step.overflow)
            if (step.delayMs != null) {
                handler.postDelayed(pumpRunnable, step.delayMs)
                return
            }
            val caption = step.caption ?: return
            if (!step.append) {
                history.addAll(current)
                while (history.size > HISTORY_LINES) history.removeAt(0)
                current.clear()
            }
            current.add(caption)
            render()
            caption.phrase?.let { SessionState.captionShown(it, SystemClock.elapsedRealtime()) }
        }
    }

    private fun render() {
        previousView?.apply {
            text = history.joinToString("\n") { it.label }
            // Для двух текущих реплик оставляем всё место, историю сохраняем в приложении.
            visibility = if (!collapsed && current.size == 1 && text.isNotBlank()) View.VISIBLE else View.GONE
        }
        translationView?.apply {
            text = SpannableStringBuilder().apply {
                for (line in current) {
                    if (isNotEmpty()) append('\n')
                    val start = length
                    append(line.label)
                    if (length > start) setSpan(
                        ForegroundColorSpan(colorFor(line.speaker)),
                        start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
            }
            visibility = if (collapsed || text.isBlank()) View.GONE else View.VISIBLE
        }
        sourceView?.apply {
            text = current.map { it.original(settings.showSourceText) }
                .filter { it.isNotBlank() }.joinToString("\n")
            visibility = if (!collapsed && text.isNotBlank()) View.VISIBLE else View.GONE
        }
    }

    /**
     * Цвет по метке голоса. Палитра подобрана так, чтобы все цвета читались на
     * тёмном фоне оверлея и различались между собой, а не только по оттенку.
     */
    private fun colorFor(speaker: String?): Int {
        if (speaker == null) return Color.WHITE
        val index = speaker.filter { it.isDigit() }.toIntOrNull() ?: return Color.WHITE
        return SPEAKER_COLORS[(index - 1).coerceAtLeast(0) % SPEAKER_COLORS.size]
    }

    /**
     * Предварительная гипотеза распознавания — то, что модель слышит прямо
     * сейчас, ещё до перевода. Показывается тусклым, чтобы не путать с готовым
     * переводом, и служит признаком «идёт работа», а не «зависло».
     */
    fun setPartial(text: String) {
        val view = partialView ?: return
        view.text = text
        view.visibility = if (text.isBlank() || collapsed) View.GONE else View.VISIBLE
    }

    /** Применяет изменённые настройки прозрачности, шрифта и второй строки. */
    fun applySettings() {
        (root?.background as? GradientDrawable)?.setColor(backgroundColor())
        translationView?.setTextSize(TypedValue.COMPLEX_UNIT_SP, settings.overlayFontSp)
        previousView?.setTextSize(TypedValue.COMPLEX_UNIT_SP, settings.overlayFontSp - 3f)
        sourceView?.setTextSize(TypedValue.COMPLEX_UNIT_SP, settings.overlayFontSp - 3f)
        // Строка предварительной гипотезы тоже подчиняется настройке шрифта: без
        // этого она оставалась прежнего размера до конца сессии.
        partialView?.setTextSize(TypedValue.COMPLEX_UNIT_SP, settings.overlayFontSp - 4f)

        // Максимальную ширину надо переприсвоить: при повороте экрана прежнее
        // значение считалось по старой ширине.
        val maxTextWidth = maxTextWidth()
        previousView?.maxWidth = maxTextWidth
        translationView?.maxWidth = maxTextWidth
        sourceView?.maxWidth = maxTextWidth
        partialView?.maxWidth = maxTextWidth
        clampPosition()
        render()
        pump()
    }

    fun hide() {
        handler.removeCallbacks(pumpRunnable)
        queue.clear()
        queue.collapse(false)
        history.clear()
        current.clear()
        val view = root ?: return
        runCatching { windowManager.removeView(view) }
        root = null
        statusView = null
        previousView = null
        translationView = null
        sourceView = null
        partialView = null
    }

    private fun clampPosition() {
        val view = root ?: return
        val metrics = context.resources.displayMetrics
        val min = dp(MIN_VISIBLE_DP).coerceAtMost(view.width).coerceAtLeast(1)
        val x = layoutParams.x.coerceIn(min - view.width, (metrics.widthPixels - min).coerceAtLeast(1))
        val y = layoutParams.y.coerceIn(0, (metrics.heightPixels - dp(MIN_VISIBLE_DP)).coerceAtLeast(0))
        if (x != layoutParams.x || y != layoutParams.y) {
            layoutParams.x = x
            layoutParams.y = y
            runCatching { windowManager.updateViewLayout(view, layoutParams) }
        }
    }

    /** Ограничение ширины текста: девять десятых экрана. */
    private fun maxTextWidth(): Int =
        (context.resources.displayMetrics.widthPixels * 0.9f).toInt()

    private fun backgroundColor(): Int {
        val alpha = (settings.overlayOpacity.coerceIn(0f, 1f) * 255).toInt()
        return Color.argb(alpha, 0x12, 0x16, 0x1F)
    }

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density).roundToInt()

    private companion object {
        const val TAP_SLOP = 12
        const val MIN_VISIBLE_DP = 48

        /** Сколько прошлых фраз держать над текущей. */
        const val HISTORY_LINES = 2

        /** Цвета голосов по порядку появления. */
        val SPEAKER_COLORS = intArrayOf(
            0xFFFFFFFF.toInt(), // Голос 1 — белый, самый частый случай
            0xFF9BD1FF.toInt(), // голубой
            0xFFFFD08A.toInt(), // тёплый жёлтый
            0xFFB8F1B0.toInt(), // зелёный
            0xFFFFB3C7.toInt(), // розовый
            0xFFD3BBFF.toInt(), // сиреневый
            0xFF9FE8E0.toInt(), // бирюзовый
            0xFFE8D9A0.toInt(), // песочный
        )
    }
}
