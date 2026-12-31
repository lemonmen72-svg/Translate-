package ru.translate.overlay.mt

/** Границы для синхронного режима и готовых реплик используют одни правила. */
object TextSplitter {
    private const val ENDINGS = ".!?…。！？"
    private const val CLOSERS = "\"'»)]”’」』】"
    private const val CJK_END = "。！？"
    private const val HARD_LIMIT = 180

    fun isCjk(c: Char): Boolean =
        c in '\u3040'..'\u30ff' || c in '\u3400'..'\u9fff' || c in '\uf900'..'\ufaff'

    private val answer = mapOf(
        "yes" to "Да", "yeah" to "Да", "yep" to "Да", "no" to "Нет", "nope" to "Нет",
        "maybe" to "Может быть", "never" to "Никогда", "ok" to "Хорошо", "okay" to "Хорошо",
        "of course" to "Конечно", "of course not" to "Конечно нет", "not yet" to "Пока нет",
        "not now" to "Не сейчас", "no thanks" to "Нет, спасибо", "no, thanks" to "Нет, спасибо",
        "yes, please" to "Да, пожалуйста", "absolutely not" to "Ни в коем случае",
        "thank you" to "Спасибо", "thanks" to "Спасибо",
    )
    private val replies = setOf(
        "stop", "go", "don't", "do not", "wait", "help", "why", "what", "who", "where", "when",
        "how", "not really", "i don't know", "да", "нет", "не надо", "стой", "стоп", "почему",
        "может быть", "хорошо", "не знаю", "давай", "конечно", "はい", "いいえ", "違う", "好", "不", "对", "是", "不是",
    )
    private fun key(text: String): String =
        text.trim().trimEnd { it in ENDINGS || it in CLOSERS }.trimEnd().lowercase().replace('’', '\'')

    /** Только отдельный английский ответ. Фразы вроде «No problem» остаются модели. */
    fun shortAnswerRu(text: String): String? {
        val value = text.trim()
        if (value.isEmpty() || value.last() in CLOSERS && value.last() != '’') return null
        val translated = answer[key(value)] ?: return null
        val punctuation = value.takeLastWhile { it in ENDINGS }
        return translated + punctuation.ifEmpty { "." }
    }

    fun isStandalone(text: String): Boolean {
        val word = key(text)
        return word in answer || word in replies
    }

    private val needsTail = setOf(
        "a","an","the","my","our","his","her","your","their","its","this","these","those",
        "no","not","never","cannot","can't","don't","won't","isn't","didn't","wasn't",
        "at","on","in","of","by","from","to","about","for","with","without","against","into",
        "before","after","until","since","because","although","if","but","while","when","and","or","that",
        "will","would","could","can","may","might","must","should","shall","did","does","do","have",
        "had","has","is","are","be","been","was","were","being","i","you","we","it","they","he","she",
        "в","на","из","не","ни","к","от","и","а","но","или","что","как","для","с","по","о","об","до",
        "без","через","под","над","же","бы","если","когда","чтобы","ли","у","потому","никогда",
    )

    fun isIncomplete(text: String): Boolean {
        val trimmed = text.trimEnd()
        if (trimmed.isEmpty() || isStandalone(trimmed)) return false
        if (trimmed.last() in ",;:—–，、；") return true
        if (trimmed.last() in ENDINGS || trimmed.last() in CLOSERS) return false
        val tail = key(trimmed.substringAfterLast(' '))
        return tail in needsTail || tail.endsWith("n't") ||
            tail.lastOrNull()?.let { it in "的了和在不没把被がはをにでとも" } == true
    }

    private val shortForms = setOf(
        "mr", "mrs", "ms", "dr", "prof", "sr", "jr", "st", "vs", "etc", "fig", "e.g", "i.e",
        "г", "гг", "т", "т.е", "т.д", "т.п", "проф", "ул", "кв", "д", "рис", "им", "стр", "см",
    )
    private val acronym = Regex("(?:\\p{L}\\.)+\\p{L}")

    /** Одинокая точка на краю черновика после цифры может оказаться частью числа. */
    private fun internalDot(text: String, i: Int, streaming: Boolean): Boolean {
        val previous = text.getOrNull(i - 1) ?: return false
        if (previous.isDigit() && (text.getOrNull(i + 1)?.isDigit() == true ||
                streaming && i == text.lastIndex)) return true
        if (!previous.isLetter()) return false
        var start = i - 1
        while (start > 0 && (text[start - 1].isLetter() || text[start - 1] == '.')) start--
        val token = text.substring(start, i)
        if (token.equals("no", true)) {
            return text.substring(i + 1).trimStart().firstOrNull()?.isDigit() == true
        }
        return token.lowercase() in shortForms || token.length == 1 && previous.isUpperCase() ||
            acronym.matches(token)
    }

    private inline fun boundaries(text: String, streaming: Boolean, onBoundary: (Int) -> Unit) {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c !in ENDINGS) { i++; continue }
            var end = i + 1
            while (end < text.length && (text[end] in ENDINGS || text[end] in CLOSERS)) end++
            if ((c in CJK_END || end == text.length || text[end].isWhitespace()) &&
                !(c == '.' && end == i + 1 && internalDot(text, i, streaming))) {
                onBoundary(end)
            }
            i = end
        }
    }

    /** Даже если следующее предложение уже закончилось, подтверждаем фразы по одной. */
    internal fun confirmedBoundary(text: String, stable: Int): Int {
        if (stable <= 0) return 0
        boundaries(text, true) { end ->
            if (end < stable && text.substring(end, stable).any { it.isLetterOrDigit() }) return end
        }
        return 0
    }

    fun lastSentenceBoundary(text: String): Int {
        var last = 0
        boundaries(text, true) { last = it }
        return last
    }

    /**
     * Для монолога без точек сначала ищем законченную часть фразы. Отсчёт ведётся
     * по звуку. У длинной быстрой речи окно меньше, чем у редких коротких слов.
     * Возвращаем только границу до неустойчивого хвоста распознавателя.
     */
    fun forcedBoundary(rest: String, waitedMs: Long): Int {
        val text = rest.trimEnd()
        if (text.isEmpty()) return 0
        val cjk = text.any(::isCjk)
        val quick = text.length >= if (cjk) 56 else 125
        val target = if (quick) 4400L else 6000L
        if (waitedMs < target) return 0
        val floor = if (cjk) 5 else 12
        if (text.length <= floor + 2) return 0
        val limit = text.offsetByCodePoints(text.length, -2)
        val clause = text.lastIndexOfAny(charArrayOf(',', ';', ':', '—', '–', '，', '、', '；'), limit - 1)
        if (clause >= floor && clause >= text.length / 3 &&
            !(text[clause - 1].isDigit() && text[clause + 1].isDigit()) &&
            !isIncomplete(text.take(clause))) return clause + 1
        if (waitedMs < target + 500L) return 0
        var reserve = 0
        // Режем перед началом нового оборота, оставив в черновике не менее двух слов.
        var spaces = 0
        for (i in limit downTo floor) {
            if (text[i].isWhitespace()) {
                if (++spaces < 2) continue
            } else if (!(isCjk(text[i - 1]) && isCjk(text[i]) &&
                    Character.getType(text[i]) != Character.NON_SPACING_MARK.toInt())) continue
            if (reserve == 0) reserve = i
            if (!isIncomplete(text.take(i))) return i
        }
        return if (waitedMs >= 8000L) reserve else 0
    }

    /** Короткие вопросы и ответы образуют самостоятельные единицы перевода. */
    fun split(text: String): List<String> {
        val parts = ArrayList<String>()
        var start = 0
        fun add(end: Int) {
            val part = text.substring(start, end).trim()
            if (part.length > HARD_LIMIT) parts.addAll(splitLong(part))
            else if (part.isNotEmpty()) parts.add(part)
            start = end
        }
        boundaries(text, false) { add(it) }
        if (start < text.length) add(text.length)
        return parts
    }

    private fun splitLong(piece: String): List<String> {
        // Сначала пробуем запятые и тире — естественные границы клауз.
        val byComma = splitKeepingDelimiters(piece, ",;:—–，、；")
        val out = ArrayList<String>()
        val buffer = StringBuilder()
        for (part in byComma) {
            if (buffer.isEmpty()) {
                buffer.append(part)
            } else if (buffer.length + part.length <= HARD_LIMIT) {
                buffer.append(part)
            } else {
                out.add(buffer.toString().trim())
                buffer.setLength(0)
                buffer.append(part)
            }
        }
        if (buffer.isNotEmpty()) out.add(buffer.toString().trim())

        // Если и после этого куски огромные — режем по словам.
        val final = ArrayList<String>()
        for (part in out) {
            if (part.length <= HARD_LIMIT) {
                final.add(part)
            } else {
                final.addAll(splitByWords(part))
            }
        }
        return final.filter { it.isNotBlank() }.flatMap { part ->
            if (part.length <= HARD_LIMIT) listOf(part) else buildList {
                val boundaries = java.text.BreakIterator.getCharacterInstance(java.util.Locale.ROOT)
                boundaries.setText(part)
                var start = 0
                while (start < part.length) {
                    val end = if (part.length - start <= HARD_LIMIT) part.length else {
                        val safe = boundaries.preceding(start + HARD_LIMIT + 1)
                        if (safe > start) safe else boundaries.following(start)
                    }
                    add(part.substring(start, end))
                    start = end
                }
            }
        }
    }

    private fun splitKeepingDelimiters(text: String, delimiters: String): List<String> {
        val out = ArrayList<String>()
        val buffer = StringBuilder()
        for (ch in text) {
            buffer.append(ch)
            if (ch in delimiters) {
                out.add(buffer.toString())
                buffer.setLength(0)
            }
        }
        if (buffer.isNotEmpty()) out.add(buffer.toString())
        return out
    }

    private fun splitByWords(text: String): List<String> {
        val words = text.split(' ')
        val out = ArrayList<String>()
        val buffer = StringBuilder()
        for (word in words) {
            if (buffer.isNotEmpty() && buffer.length + word.length + 1 > HARD_LIMIT) {
                out.add(buffer.toString().trim())
                buffer.setLength(0)
            }
            if (buffer.isNotEmpty()) buffer.append(' ')
            buffer.append(word)
        }
        if (buffer.isNotEmpty()) out.add(buffer.toString().trim())
        return out
    }
}

