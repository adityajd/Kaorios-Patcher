package com.kaorios.patcher.data.log

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference

class LogPasteUploaderTest {

    @Test
    fun prepareContentRejectsEmptyAndKeepsTrailingLogs() {
        val err = runCatching { LogPasteUploader.prepareContent("   \n  ") }.exceptionOrNull()
        assertTrue(err is IllegalArgumentException)
        assertEquals("Log is empty", err?.message)

        val oversized = "A".repeat(100) + "TAIL_MARKER"
        val truncated = LogPasteUploader.prepareContent(oversized, maxChars = 70)
        assertTrue(truncated.length <= 70)
        assertTrue(truncated.endsWith("TAIL_MARKER"))
    }

    @Test
    fun uploadsToNullPasteAndFallsBackToPasteGuruOnError() = runBlocking {
        val receivedNullPasteBody = AtomicReference<String>()
        val receivedNullPasteContentType = AtomicReference<String>()
        val receivedGuruBody = AtomicReference<String>()

        var failNullPaste = false
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/pastes") { ex ->
            receivedNullPasteContentType.set(ex.requestHeaders.getFirst("Content-Type"))
            receivedNullPasteBody.set(ex.requestBody.readBytes().toString(Charsets.UTF_8))
            if (failNullPaste) {
                val errBytes = """{"error":"rate_limited"}""".toByteArray()
                ex.sendResponseHeaders(429, errBytes.size.toLong())
                ex.responseBody.use { it.write(errBytes) }
            } else {
                val okBytes = """{"id":"abc","url":"http://127.0.0.1/np/abc","raw_url":"http://127.0.0.1/np/raw/abc"}""".toByteArray()
                ex.sendResponseHeaders(201, okBytes.size.toLong())
                ex.responseBody.use { it.write(okBytes) }
            }
        }
        server.createContext("/api/create") { ex ->
            receivedGuruBody.set(ex.requestBody.readBytes().toString(Charsets.UTF_8))
            val okBytes = """{"id":"xyz","url":"http://127.0.0.1/pg/xyz","raw":"http://127.0.0.1/pg/raw/xyz"}""".toByteArray()
            ex.sendResponseHeaders(201, okBytes.size.toLong())
            ex.responseBody.use { it.write(okBytes) }
        }
        server.start()
        try {
            val port = server.address.port
            val npEndpoint = "http://127.0.0.1:$port/api/v1/pastes"
            val pgEndpoint = "http://127.0.0.1:$port/api/create"

            val r1 = LogPasteUploader.uploadLog(
                content = "line1\nline2",
                provider = LogPasteProvider.AUTO,
                nullPasteUrl = npEndpoint,
                pasteGuruUrl = pgEndpoint
            )
            assertEquals(LogPasteProvider.NULLPASTE, r1.provider)
            assertEquals("http://127.0.0.1/np/abc", r1.url)
            assertEquals("line1\nline2", receivedNullPasteBody.get())
            assertTrue(receivedNullPasteContentType.get().startsWith("text/plain"))

            failNullPaste = true
            val r2 = LogPasteUploader.uploadLog(
                content = "fallback log text",
                provider = LogPasteProvider.AUTO,
                nullPasteUrl = npEndpoint,
                pasteGuruUrl = pgEndpoint
            )
            assertEquals(LogPasteProvider.PASTEGURU, r2.provider)
            assertEquals("http://127.0.0.1/pg/xyz", r2.url)
            assertTrue(receivedGuruBody.get().contains("\"content\":\"fallback log text\""))
            assertTrue(receivedGuruBody.get().contains("\"private\":1"))
        } finally {
            server.stop(0)
        }
    }
}
