package ru.translate.overlay.models

import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

private val httpStatus = Regex("""\bHTTP\s+([45]\d\d)\b""", RegexOption.IGNORE_CASE)
private val unsafeDetail = Regex("""[/\\?&=\r\n]|https?:|\.com\b""", RegexOption.IGNORE_CASE)

/** Сетевая библиотека может завернуть исходную ошибку в несколько исключений. */
internal fun Throwable.userMessage(fallback: String): String {
    // У повторной попытки может быть своя цепочка причин. Не зацикливаемся
    // на исключениях, которые ссылаются друг на друга.
    val causes = mutableListOf(this)
    var index = 0
    while (index < causes.size && index < 24) {
        val error = causes[index++]
        error.cause?.let { if (it !in causes) causes.add(it) }
        error.suppressed.take(4).forEach { if (it !in causes) causes.add(it) }
    }
    val details = causes.joinToString(" ") { it.message.orEmpty().take(512) }
    // У внешнего набора свои подсказки, включая случай отозванного доступа.
    causes.filterIsInstance<ExternalModelException>().firstOrNull()?.message?.let { return it }
    val http = httpStatus.find(details)?.groupValues?.get(1)
    val dnsErrors = causes.filter {
        it is UnknownHostException || it.message.orEmpty().contains("unable to resolve host", true) ||
            it.message.orEmpty().contains("unknownhostexception", true)
    }
    if (dnsErrors.isNotEmpty()) {
        // HTTP-ответ второго сервера не означает, что его DNS тоже недоступен.
        val hosts = dnsErrors.map { it.message.orEmpty() }
        val api = hosts.any { it.contains("api.github.com", true) }
        val site = hosts.any { it.replace("api.github.com", "", true).contains("github.com", true) }
        val host = when {
            api && site -> "github.com и api.github.com"
            api -> "api.github.com"
            site -> "github.com"
            else -> "сервера моделей"
        }
        return "Не удалось определить адрес $host (DNS). Проверьте интернет и настройки DNS или смените сеть."
    }
    return when {
        details.contains("ENOSPC", true) || details.contains("no space left", true) ->
            "Недостаточно места для моделей. Освободите память на устройстве и повторите подготовку."
        causes.any { it is SSLException } ->
            "Не удалось подтвердить защищённое соединение. Проверьте дату и время на телефоне или смените сеть."
        causes.any { it is SocketTimeoutException } || details.contains("timed out", true) ->
            "Сервер моделей не ответил вовремя. Проверьте интернет и повторите попытку."
        http != null ->
            "Сервер не выдал файл модели (HTTP $http). Повторите попытку позже."
        causes.any { it is SocketException || it is EOFException } ||
            details.contains("network is unreachable", true) ||
            details.contains("перенаправления", true) ->
            "Не удалось получить модели по сети. Проверьте подключение и повторите попытку."
        details.contains("контрольная сумма", true) ->
            "Файл модели не прошёл проверку. Повторите подготовку моделей."
        causes.any { it.javaClass.name.startsWith("com.google.mlkit.") } ->
            "ML Kit не подготовил перевод. Проверьте интернет или выберите «Точный» для перевода без сервисов Google."
        causes.any { it is IOException } ->
            "Не удалось прочитать или сохранить модель. Проверьте подключение и свободное место."
        // Сохраняем короткие подсказки приложения о разрешениях и захвате звука.
        else -> message?.takeIf { text ->
            text.length in 1..140 && text.first() in 'А'..'Я' && !unsafeDetail.containsMatchIn(text)
        } ?: fallback
    }
}
