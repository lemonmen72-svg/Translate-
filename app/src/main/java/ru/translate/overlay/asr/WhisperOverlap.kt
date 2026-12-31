package ru.translate.overlay.asr

/** Убираем совпадение только у соседних окон с реальным перекрытием по аудио. */
object WhisperOverlap {
    private val words = Regex("[ぁ-ヿ㐀-鿿豈-﫿]|[\\p{L}\\p{N}&&[^ぁ-ヿ㐀-鿿豈-﫿]]+(?:['’][\\p{L}]+)?")
    private val keep = setOf("no", "yes", "not", "never", "нет", "да", "не", "никогда", "不", "好", "はい", "いいえ")

    fun clean(previous: String, current: String, overlapMs: Long): String {
        if (overlapMs <= 0L || previous.isBlank() || current.isBlank()) return current
        val cap = (1 + overlapMs / 90).coerceIn(1L, 10L).toInt()
        val left = words.findAll(previous).toList().takeLast(cap)
        val right = words.findAll(current).take(cap).toList()
        for (n in minOf(left.size, right.size) downTo 1) {
            if (!(0 until n).all { left[left.size - n + it].value.equals(right[it].value, true) }) continue
            if (n == 1 && (right[0].value.length < 4 || right[0].value.lowercase() in keep)) break
            val first = right[0].value.lowercase()
            if (first in keep && right.take(n).all { it.value.lowercase() == first }) break
            return current.substring(right[n - 1].range.last + 1).trimStart {
                it.isWhitespace() || it in ".,;:!?，。、！？…"
            }
        }
        return current
    }
}

