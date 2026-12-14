package ru.translate.overlay.overlay

internal data class Caption(
    val translated: String,
    val source: String,
    val speaker: String?,
    val endedAtMs: Long,
)

/** Время измеряется по одним монотонным часам от кадра захвата до экрана. */
internal class CaptionQueue {
    private val queue = ArrayDeque<Caption>()
    private var lastShownAt: Long? = null
    private var duration = 0L

    data class Step(val caption: Caption?, val delayMs: Long?, val missed: Int)

    fun enqueue(caption: Caption) { queue.addLast(caption) }

    fun poll(now: Long, sync: Boolean): Step {
        if (queue.isEmpty()) return Step(null, null, 0)
        var missed = 0
        // Последнюю фразу всегда показываем, даже если одна модель работала долго.
        while (queue.size > 1 && (queue.size > 100 ||
                sync && now - queue.first().endedAtMs >= MAX_LAG_MS)) {
            queue.removeFirst()
            missed++
        }
        val visible = if (sync) (duration / queue.size).coerceAtLeast(750L) else duration
        val remaining = lastShownAt?.let { it + visible - now } ?: 0L
        val deadline = queue.first().endedAtMs + MAX_LAG_MS - now
        // Даже если перевод уже запоздал, оставляем время прочесть предыдущую строку.
        val floor = lastShownAt?.let { it + 750L - now } ?: 0L
        val wait = if (sync) maxOf(floor, minOf(remaining, deadline)) else remaining
        if (wait > 0) return Step(null, wait, missed)

        val next = queue.removeFirst()
        lastShownAt = now
        duration = (1100L + next.translated.length * 28L).coerceIn(1500L, 3400L)
        return Step(next, null, missed)
    }

    fun clear() {
        queue.clear()
        lastShownAt = null
    }

    private companion object {
        const val MAX_LAG_MS = 3000L
    }
}
