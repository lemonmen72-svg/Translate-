package ru.translate.overlay.overlay

import ru.translate.overlay.core.Phrase

internal data class Caption(
    val translated: String,
    val source: String,
    val speaker: String?,
    val endedAtMs: Long,
    val phrase: Phrase? = null,
) {
    constructor(item: Phrase) : this(
        item.translatedText, item.sourceText, item.speaker, item.endedAtMs, item,
    )

    val label: String get() = buildString {
        if (phrase?.uncertain == true || !phrase?.warning.isNullOrBlank()) append("⚠ ")
        if (speaker != null) append("$speaker: ")
        // Если перевод недоступен, сам оригинал будет показан ниже один раз.
        val warning = phrase?.warning
        append(if (translated == source && !warning.isNullOrBlank()) warning else translated)
    }

    fun original(show: Boolean): String =
        if (show || phrase?.uncertain == true || !phrase?.warning.isNullOrBlank()) source else ""
}

/** Время измеряется по одним монотонным часам от кадра захвата до экрана. */
internal class CaptionQueue {
    private val queue = ArrayDeque<Caption>()
    private var lastShownAt: Long? = null
    private var current: Caption? = null
    private var paired = false
    private var lastArrival: Long? = null
    private var pace = 0L
    var collapsed = false
        private set

    data class Step(
        val caption: Caption?,
        val delayMs: Long?,
        val missed: Int,
        val append: Boolean = false,
        val overflow: Int = 0,
    )

    /** Скрытые фразы сохраняются только в истории. При раскрытии начинаем с живой речи. */
    fun collapse(hidden: Boolean): Int {
        collapsed = hidden
        if (!hidden) return 0
        val missed = queue.size
        clear()
        return missed
    }

    fun enqueue(caption: Caption): Boolean {
        if (collapsed) return false
        val arrival = caption.phrase?.readyAtMs ?: caption.endedAtMs
        val interval = lastArrival?.let { arrival - it }
        if (interval != null) {
            // Единичный всплеск распознавания не должен менять темп чтения всей серии.
            if (interval > 3500L) pace = 0L
            else if (interval >= 250L) pace =
                if (pace == 0L) interval else (pace * 2 + interval) / 3
        }
        lastArrival = arrival
        queue.addLast(caption)
        return true
    }

    fun revise(caption: Caption) {
        val id = caption.phrase?.id ?: return
        if (current?.phrase?.id == id) current = caption
        val index = queue.indexOfFirst { it.phrase?.id == id }
        if (index >= 0) queue[index] = caption
    }

    fun poll(now: Long, sync: Boolean, fits: (Caption, Caption) -> Boolean = { _, _ -> false }): Step {
        if (queue.isEmpty()) return Step(null, null, 0)
        val overflow = (queue.size - 400).coerceAtLeast(0)
        repeat(overflow) { queue.removeFirst() }
        var missed = overflow
        // Последнюю фразу всегда показываем, даже если одна модель работала долго.
        while (sync && queue.size > 1 && now - queue.first().endedAtMs >= MAX_LAG_MS) {
            queue.removeFirst()
            missed++
        }
        val previous = current
        val first = queue.first()
        val append = previous != null && !paired &&
            now - (lastShownAt ?: now) in 0L..1_200L &&
            first.endedAtMs - previous.endedAtMs in 0L..1_400L &&
            fits(previous, first)
        // Учитываем приход готового перевода уже при выборе выдержки предыдущего текста.
        val letters = previous?.translated?.length ?: 0
        val normal = (750L + letters * 30L).coerceIn(950L, 3_400L)
        val minimum = (letters * 19L).coerceIn(750L, 1_850L)
        val target = if (pace == 0L) normal else minOf(normal, pace).coerceAtLeast(minimum)
        val visible = if (sync) (target / queue.size).coerceAtLeast(750L) else target
        val remaining = lastShownAt?.let { it + visible - now } ?: 0L
        val deadline = queue.first().endedAtMs + MAX_LAG_MS - now
        // Даже если перевод уже запоздал, оставляем время прочесть предыдущую строку.
        val floor = lastShownAt?.let { it + 750L - now } ?: 0L
        val wait = if (sync) maxOf(floor, minOf(remaining, deadline)) else remaining
        if (!append && wait > 0) return Step(null, wait, missed, overflow = overflow)

        val next = queue.removeFirst()
        lastShownAt = now
        current = next
        paired = append
        return Step(next, null, missed, append, overflow)
    }

    fun clear() {
        queue.clear()
        lastShownAt = null
        lastArrival = null
        current = null
        paired = false
        pace = 0L
    }

    private companion object {
        const val MAX_LAG_MS = 3000L
    }
}
