package com.kaorios.patcher.data.log

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.kaorios.patcher.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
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

    private val json = Json { ignoreUnknownKeys = true }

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
                val npResult = runCatching { uploadToNullPaste(body, nullPasteUrl, timeoutMs) }
                if (npResult.isSuccess) return@withContext npResult.getOrThrow()
                val npErr = npResult.exceptionOrNull()
                runCatching { LogSink.w("LogPaste", "NullPaste failed, falling back to Paste Guru: ${npErr?.message}") }
                val pgResult = runCatching { uploadToPasteGuru(body, pasteGuruUrl, timeoutMs) }
                if (pgResult.isSuccess) return@withContext pgResult.getOrThrow()
                val pgErr = pgResult.exceptionOrNull()
                throw IOException(
                    "All paste services failed — NullPaste: ${npErr?.message}; Paste Guru: ${pgErr?.message}"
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
        return runCatching {
            uploadAndCopyCurrentLog(ctx, providerId, nullPasteUrl, pasteGuruUrl)
        }.fold(
            onSuccess = { res ->
                ctx.getString(R.string.log_link_copied_fmt, res.provider.displayName, res.url)
            },
            onFailure = { err ->
                if (err.message == "Log is empty") {
                    ctx.getString(R.string.log_empty)
                } else {
                    ctx.getString(R.string.log_upload_failed_fmt, err.message ?: "error")
                }
            }
        )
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
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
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
        val payload = buildJsonObject {
            put("content", content)
            put("title", "Kaorios Patcher Log")
            put("syntax", "text")
            put("expiry", "1W")
            put("private", 1)
        }.toString()
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "KaoriosPatcher/2.0.6.4")
        }
        return executePasteRequest(conn, payload.toByteArray(Charsets.UTF_8), LogPasteProvider.PASTEGURU)
    }

    private fun executePasteRequest(
        conn: HttpURLConnection,
        bodyBytes: ByteArray,
        provider: LogPasteProvider
    ): PasteResult {
        try {
            conn.setFixedLengthStreamingMode(bodyBytes.size)
            conn.outputStream.use { it.write(bodyBytes) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val responseText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IOException("${provider.displayName} HTTP $code: ${responseText.take(200)}")
            }
            val obj = json.parseToJsonElement(responseText).jsonObject
            val url = obj["url"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                ?: obj["raw_url"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                ?: obj["raw"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                ?: throw IOException("${provider.displayName} returned no URL: ${responseText.take(200)}")
            val rawUrl = obj["raw_url"]?.jsonPrimitive?.content
                ?: obj["raw"]?.jsonPrimitive?.content
            return PasteResult(url = url, rawUrl = rawUrl, provider = provider)
        } finally {
            conn.disconnect()
        }
    }
}
