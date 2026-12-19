package com.kaorios.patcher.data.log

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.kaorios.patcher.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

enum class LogPasteProvider(val id: String, val displayName: String) {
    AUTO("auto", "Auto (NullPaste -> Paste Guru)"),
    NULLPASTE("nullpaste", "NullPaste"),
    PASTEGURU("pasteguru", "Paste Guru");

    companion object {
        fun fromId(id: String?): LogPasteProvider =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: AUTO
    }
}

data class PasteResult(
    val url: String,
    val rawUrl: String?,
    val provider: LogPasteProvider
)

/**
 * Uploads Kaorios Patcher logs to anonymous no-signup paste services
 * (NullPaste https://nullpaste.org/api/v1/pastes and Paste Guru https://pasteguru.com/api/create)
 * and copies the shareable URL to the clipboard.
 */
object LogPasteUploader {
    const val NULLPASTE_ENDPOINT = "https://nullpaste.org/api/v1/pastes"
    const val PASTEGURU_ENDPOINT = "https://pasteguru.com/api/create"
    private const val MAX_PASTE_CHARS = 900_000
    internal const val MAX_RESPONSE_BYTES = 256 * 1024

    private val json = Json { ignoreUnknownKeys = true }

    internal fun validateEndpoint(endpoint: String): URL {
        val url = URL(endpoint)
        val protocol = url.protocol.lowercase()
        val host = url.host.lowercase()
        val isLoopback = host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "[::1]"
        require(protocol == "https" || (protocol == "http" && isLoopback)) {
            "Paste endpoint must use HTTPS: $endpoint"
        }
        return url
    }

    internal fun prepareContent(raw: String, maxChars: Int = MAX_PASTE_CHARS): String {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "Log is empty" }
        if (trimmed.length <= maxChars) return trimmed
        val notice = "[Log truncated to latest $maxChars characters]\n"
        val budget = (maxChars - notice.length).coerceAtLeast(1)
        return notice + trimmed.takeLast(budget)
    }

    suspend fun uploadLog(
        content: String,
        provider: LogPasteProvider = LogPasteProvider.AUTO,
        nullPasteUrl: String = NULLPASTE_ENDPOINT,
        pasteGuruUrl: String = PASTEGURU_ENDPOINT,
        timeoutMs: Int = 15_000
    ): PasteResult = withContext(Dispatchers.IO) {
        val body = prepareContent(content)
        when (provider) {
            LogPasteProvider.NULLPASTE -> uploadToNullPaste(body, nullPasteUrl, timeoutMs)
            LogPasteProvider.PASTEGURU -> uploadToPasteGuru(body, pasteGuruUrl, timeoutMs)
            LogPasteProvider.AUTO -> {
                val npErr = try {
                    return@withContext uploadToNullPaste(body, nullPasteUrl, timeoutMs)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    t
                }
                runCatching { LogSink.w("LogPaste", "NullPaste failed, falling back to Paste Guru: ${npErr.message}") }
                val pgErr = try {
                    return@withContext uploadToPasteGuru(body, pasteGuruUrl, timeoutMs)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    t
                }
                throw IOException(
                    "All paste services failed — NullPaste: ${npErr.message}; Paste Guru: ${pgErr.message}"
                )
            }
        }
    }

    suspend fun uploadAndCopyCurrentLog(
        ctx: Context,
        providerId: String?,
        nullPasteUrl: String = NULLPASTE_ENDPOINT,
        pasteGuruUrl: String = PASTEGURU_ENDPOINT
    ): PasteResult {
        val snapshot = LogSink.snapshot()
        val result = uploadLog(
            content = snapshot,
            provider = LogPasteProvider.fromId(providerId),
            nullPasteUrl = nullPasteUrl,
            pasteGuruUrl = pasteGuruUrl
        )
        copyToClipboard(ctx, "Kaorios Patcher Log", result.url)
        return result
    }

    suspend fun shareCurrentLogMessage(
        ctx: Context,
        providerId: String?,
        nullPasteUrl: String = NULLPASTE_ENDPOINT,
        pasteGuruUrl: String = PASTEGURU_ENDPOINT
    ): String {
        return try {
            val res = uploadAndCopyCurrentLog(ctx, providerId, nullPasteUrl, pasteGuruUrl)
            ctx.getString(R.string.log_link_copied_fmt, res.provider.displayName, res.url)
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            if (err.message == "Log is empty") {
                ctx.getString(R.string.log_empty)
            } else {
                ctx.getString(R.string.log_upload_failed_fmt, err.message ?: "error")
            }
        }
    }

    fun copyToClipboard(ctx: Context, label: String, text: String) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    internal fun uploadToNullPaste(
        content: String,
        endpoint: String = NULLPASTE_ENDPOINT,
        timeoutMs: Int = 15_000
    ): PasteResult {
        val url = validateEndpoint(endpoint)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            instanceFollowRedirects = false
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "text/plain; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("NP-Expiry", "1w")
            setRequestProperty("NP-Language", "text")
            setRequestProperty("User-Agent", "KaoriosPatcher/2.0.6.4")
        }
        return executePasteRequest(conn, content.toByteArray(Charsets.UTF_8), LogPasteProvider.NULLPASTE)
    }

    internal fun uploadToPasteGuru(
        content: String,
        endpoint: String = PASTEGURU_ENDPOINT,
        timeoutMs: Int = 15_000
    ): PasteResult {
        val url = validateEndpoint(endpoint)
        val payload = buildJsonObject {
            put("content", content)
            put("title", "Kaorios Patcher Log")
            put("syntax", "text")
            put("expiry", "1W")
            put("private", 1)
        }.toString()
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            instanceFollowRedirects = false
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "KaoriosPatcher/2.0.6.4")
        }
        return executePasteRequest(conn, payload.toByteArray(Charsets.UTF_8), LogPasteProvider.PASTEGURU)
    }

    private fun readStreamCapped(
        stream: InputStream?,
        maxBytes: Int = MAX_RESPONSE_BYTES,
        failOnOverflow: Boolean = false
    ): String {
        if (stream == null) return ""
        return stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var total = 0
            while (true) {
                val remaining = maxBytes - total
                if (remaining <= 0) {
                    if (failOnOverflow && input.read() != -1) {
                        throw IOException("Response exceeded $maxBytes bytes")
                    }
                    break
                }
                val n = input.read(buf, 0, minOf(buf.size, remaining))
                if (n == -1) break
                out.write(buf, 0, n)
                total += n
            }
            out.toString(Charsets.UTF_8.name())
        }
    }

    private fun JsonObject.stringOrNull(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun executePasteRequest(
        conn: HttpURLConnection,
        bodyBytes: ByteArray,
        provider: LogPasteProvider
    ): PasteResult {
        try {
            conn.setFixedLengthStreamingMode(bodyBytes.size)
            conn.outputStream.use { it.write(bodyBytes) }
            val code = conn.responseCode
            val isSuccess = code in 200..299
            val stream = if (isSuccess) {
                runCatching { conn.inputStream }.getOrNull()
            } else {
                runCatching { conn.errorStream }.getOrNull()
            }
            val responseText = readStreamCapped(stream, failOnOverflow = isSuccess)
            if (!isSuccess) {
                throw IOException("${provider.displayName} HTTP $code: ${responseText.take(200)}")
            }
            val obj = (json.parseToJsonElement(responseText) as? JsonObject)
                ?: throw IOException("${provider.displayName} returned non-object JSON: ${responseText.take(200)}")
            val url = obj.stringOrNull("url")?.takeIf { it.isNotBlank() }
                ?: obj.stringOrNull("raw_url")?.takeIf { it.isNotBlank() }
                ?: obj.stringOrNull("raw")?.takeIf { it.isNotBlank() }
                ?: throw IOException("${provider.displayName} returned no URL: ${responseText.take(200)}")
            val rawUrl = obj.stringOrNull("raw_url")
                ?: obj.stringOrNull("raw")
            return PasteResult(url = url, rawUrl = rawUrl, provider = provider)
        } finally {
            conn.disconnect()
        }
    }
}
