package ru.translate.overlay.models

import java.io.IOException
import java.net.URL
import java.net.UnknownHostException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ModelSourcesTest {
    @Test fun dnsFailureUsesAssetIdAndRemembersWorkingHost() = runBlocking {
        val source = ModelSources { if (it == "a") 17L else 18L }
        val tried = mutableListOf<String>()
        for (name in listOf("a", "b")) {
            source.fetch(name) { url ->
                tried += URL(url).host
                if (URL(url).host == "github.com") throw UnknownHostException("github.com")
                assertTrue(url.endsWith(if (name == "a") "/assets/17" else "/assets/18"))
            }
        }
        assertEquals(listOf("github.com", "api.github.com", "api.github.com"), tried)
    }

    @Test fun errorsIncludeBothAttempts() {
        val failure = runCatching {
            runBlocking {
                ModelSources { 23L }.fetch("m") { throw UnknownHostException(URL(it).host) }
            }
        }.exceptionOrNull()
        assertTrue(failure is UnknownHostException)
        assertEquals("github.com", failure!!.suppressed.single().message)
    }

    @Test fun noRetryOnCancelOrDiskFull() {
        for (cause in listOf(CancellationException("Стоп"), IOException("ENOSPC"))) {
            var attempts = 0
            val failure = runCatching {
                runBlocking {
                    ModelSources { 25L }.fetch("m") { attempts++; throw cause }
                }
            }.exceptionOrNull()
            assertSame(cause, failure)
            assertEquals(1, attempts)
        }
    }
}
