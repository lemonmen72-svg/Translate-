package ru.translate.overlay.models

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class UserFacingErrorTest {
    @Test fun externalSourceErrorPreservesActionInsteadOfProviderDetails() {
        val hint = "Выберите папку с моделями повторно или отключите её."
        val external = ExternalModelException(hint, IOException("content://private/file"))
        assertEquals(hint, IllegalStateException(external).userMessage("Сбой"))
    }

    @Test fun githubDnsFailureIncludesOnlyHostname() {
        for (host in listOf("github.com", "api.github.com")) {
            val cause = UnknownHostException("Unable to resolve host \"$host\": No address")
            val error = IOException("https://$host/models?token=abcd", cause)
            val message = IllegalStateException("Нет файла", error).userMessage("Сбой")
            assertTrue(message.contains(host))
            assertTrue(message.contains("DNS"))
            assertFalse(message.contains("abcd"))
            assertFalse(message.contains("https"))
        }
    }

    @Test fun failedAlternativeDoesNotHideDnsCause() {
        val error = IOException("HTTP 403 при загрузке https://api.github.com/file")
        error.addSuppressed(IllegalStateException(UnknownHostException("github.com")))
        assertTrue(error.userMessage("Сбой").contains("DNS"))
        assertFalse(error.userMessage("Сбой").contains("api.github.com"))
    }

    @Test fun networkAndDiskFailuresGiveDifferentAdvice() {
        val network = RuntimeException(SocketTimeoutException()).userMessage("Сбой")
        assertTrue(network.contains("интернет"))
        assertTrue(IOException("ENOSPC").userMessage("Сбой").contains("места"))
    }

    @Test fun noRawServerDetailsOrLongMessages() {
        val error = IllegalStateException("HTTP 403 при загрузке https://example.net/private")
        val message = error.userMessage("Сбой")
        assertTrue(message.contains("403"))
        assertFalse(message.contains("private"))
        assertEquals("Сбой", RuntimeException("Ошибка " + "а".repeat(200)).userMessage("Сбой"))
        assertEquals("Нет доступа к звуку", IllegalStateException("Нет доступа к звуку").userMessage("Сбой"))
    }
}
