package ru.translate.overlay.asr

import ru.translate.overlay.asr.StreamingAsr.Update
import ru.translate.overlay.mt.TextSplitter

/**
 * Один идентификатор на все исправления одного черновика и его окончательный текст.
 * На входе — полная гипотеза текущего участка Sherpa. Время в мс от начала захвата.
 */
internal class StreamingText {
    var reduced = false
    private var id = 1L
    private var base = 0L
    private var tokenBase = 0L
    private var carried = ""
    private var carriedMarks = emptyList<Mark>()
    private var lastEnd = 0L
    private var previous = ""
    private var committed = emptyList<String>()
    private var shown = ""
    private var latest = ""
    private var stable = 0
    private var startMs = 0L
    private var endMs = 0L
    private var deadline = Long.MAX_VALUE
    private var postponed = false
    private var marks = emptyList<Mark>()

    /** Граница токена в отображаемой строке и метка его начала на звуковой дорожке. */
    private data class Mark(val index: Int, val atMs: Long)

    fun reset() {
        clearSegment(0L)
        lastEnd = 0L
        id++
    }

    private fun clearSegment(at: Long) {
        committed = emptyList()
        previous = ""
        latest = ""
        shown = ""
        stable = 0
        base = at
        tokenBase = at
        carried = ""
        carriedMarks = emptyList()
        marks = emptyList()
        deadline = Long.MAX_VALUE
        postponed = false
    }

    /**
     * Служебный сброс внутри монолога может пройти даже внутри слова.
     * Оставляем только ещё не выданный хвост, его идентификатор и время.
     * Следующий токен с пробелом начинает слово, без пробела продолжает его.
     */
    fun checkpoint(nowMs: Long) {
        tokenBase = nowMs
        carried = previous
        carriedMarks = marks
        committed = emptyList()
        postponed = false
    }

    fun atContextLimit(nowMs: Long): Boolean = nowMs - tokenBase >= CONTEXT_MS

    /**
     * Декодер отстаёт от звука. К моменту паузы после «before» или «не»
     * в PCM уже может быть продолжение. Даём ему ровно один шаг декодера.
     */
    fun confirmEndpoint(suggested: Boolean, text: String, nowMs: Long, lastSoundMs: Long): Boolean {
        val wait = suggested && !postponed && lastSoundMs > 0L &&
            nowMs - lastSoundMs < 160L && TextSplitter.isIncomplete(text)
        postponed = wait
        return suggested && !wait
    }

    fun accept(
        text: String, tokens: Array<String>, timestamps: FloatArray,
        nowMs: Long, endpoint: Boolean, lastSoundMs: Long,
    ): Update {
        val raw = text.trim()
        val token = tokens.firstOrNull().orEmpty()
        val space = carried.isNotEmpty() && raw.isNotEmpty() &&
            (token.startsWith(' ') || token.startsWith('▁') || text.startsWith(' '))
        val whole = when {
            carried.isEmpty() -> raw
            space -> "$carried $raw"
            else -> carried + raw
        }
        val words = word.findAll(whole).toList()
        val pos = uncommitted(words)
        if (pos == words.size) {
            val empty = if (shown.isNotEmpty()) Update.Partial("", id) else Update.Nothing
            latest = ""
            previous = ""
            shown = ""
            deadline = Long.MAX_VALUE
            if (endpoint) clearSegment(nowMs)
            return empty
        }
        val offset = if (pos == 0) 0 else words[pos].range.first
        val rest = whole.substring(offset)
        val fresh = latest.isEmpty()
        latest = rest
        stable = previous.commonPrefixWith(rest).length
        previous = rest
        val shift = whole.length - raw.length
        val freshMarks = tokenPositions(raw, tokens, timestamps, offset - shift)
        marks = if (carriedMarks.isEmpty()) freshMarks else carriedMarks
            .filter { it.index >= offset }.map { Mark(it.index - offset, it.atMs) } + freshMarks
        if (fresh) {
            // Метки Sherpa показывают шаг декодера. У короткого «Yes» первая
            // метка бывает уже после речи. Оставляем запас слева, а точные
            // границы звука определяет SpeechClock по кадрам захвата.
            val estimated = marks.firstOrNull()?.atMs ?: nowMs
            startMs = maxOf(lastEnd, base, estimated - 1000L)
                .coerceAtMost(nowMs)
        }
        endMs = when {
            lastSoundMs > startMs -> lastSoundMs
            marks.isNotEmpty() -> marks.last().atMs + 120L
            else -> nowMs
        }.coerceIn(startMs, nowMs)

        if (endpoint) {
            val result = commit(rest.length, false)
            clearSegment(nowMs)
            return result
        }
        // Точка на самом краю может оказаться десятичной или исчезнуть при уточнении.
        // Для ранней выдачи ждём устойчивого начала следующего предложения.
        val boundary = TextSplitter.confirmedBoundary(rest, stable)
        if (boundary > 0) {
            return commit(boundary, false)
        }
        deadline = maxOf(nowMs, startMs + 4400L)
        val due = tick(nowMs)
        return if (due != Update.Nothing) due else partial()
    }

    /** Между декодированиями нет новых строк JNI и повторной проверки всего текста. */
    fun tick(nowMs: Long): Update {
        if (nowMs < deadline || latest.isEmpty()) return Update.Nothing
        deadline = nowMs + 160L
        val waited = nowMs - startMs - if (reduced) 1000L else 0L
        val cut = TextSplitter.forcedBoundary(latest, waited)
        // Подтверждена должна быть и граница слова, иначе «can» может стать «cannot».
        if (cut > 0 && cut < stable) return commit(cut, true)
        return Update.Nothing
    }

    private fun partial(): Update {
        if (shown == latest) return Update.Nothing
        shown = latest
        return Update.Partial(latest, id)
    }

    private fun commit(count: Int, forced: Boolean): Update.Final {
        val value = latest.take(count).trim()
        val nextMark = marks.firstOrNull { it.index >= count }
        val end = when {
            count == latest.length -> endMs
            nextMark != null -> nextMark.atMs - 200L
            else -> startMs + (endMs - startMs) * count / latest.length
        }.coerceIn(startMs, endMs)
        val result = Update.Final(value, forced, id++, startMs, end)
        committed = committed + word.findAll(value).map { it.value.lowercase() }.toList()
        lastEnd = end
        previous = latest.drop(count).trim()
        val skipped = latest.length - previous.length
        marks = marks.filter { it.index >= skipped }.map { Mark(it.index - skipped, it.atMs) }
        latest = ""
        shown = ""
        stable = 0
        deadline = Long.MAX_VALUE
        return result
    }

    /**
     * Не сбрасываем смещение из-за изменения пробелов, пунктуации или длины слова.
     * При вставке/удалении ищем ближайшее совпадение последних подтверждённых слов.
     */
    private fun uncommitted(words: List<MatchResult>): Int {
        if (committed.isEmpty()) return 0
        val expected = minOf(committed.size, words.size)
        fun same(n: Int, k: Int): Boolean = (1..k).all { d ->
            committed[committed.size - d].equals(words[n - d].value, ignoreCase = true)
        }
        val anchor = minOf(3, committed.size)
        if (expected >= anchor && same(expected, anchor)) return expected
        for (k in anchor downTo minOf(2, anchor)) {
            for (shift in 0..5) {
                val a = expected - shift
                val b = expected + shift
                if (a >= k && same(a, k)) return a
                if (b in k..words.size && same(b, k)) return b
            }
        }
        return expected
    }

    /** Пробелы в исходных токенах и строке Sherpa различаются, особенно у знаков препинания. */
    private fun tokenPositions(
        whole: String, tokens: Array<String>, timestamps: FloatArray, offset: Int,
    ): List<Mark> {
        if (timestamps.isEmpty()) return emptyList()
        val result = ArrayList<Mark>(tokens.size)
        var cursor = 0
        for (i in 0 until minOf(tokens.size, timestamps.size)) {
            val piece = tokens[i].trim().trimStart('▁')
            if (piece.isEmpty() || !timestamps[i].isFinite()) continue
            val index = whole.indexOf(piece, cursor, ignoreCase = true)
            if (index < 0) continue
            cursor = index + piece.length
            if (index >= offset && piece.any { it.isLetterOrDigit() }) {
                result += Mark(index - offset, tokenBase + (timestamps[i] * 1000).toLong())
            }
        }
        return result
    }

    companion object {
        const val CONTEXT_MS = 45_000L
        // Отдельно учитываем иероглифы там, где нет разделения пробелами.
        private val word = Regex("[ぁ-ヿ㐀-鿿豈-﫿]|[\\p{L}\\p{N}&&[^ぁ-ヿ㐀-鿿豈-﫿]]+(?:['’][\\p{L}]+)?")
    }
}

