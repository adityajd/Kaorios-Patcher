package com.kaorios.patcher.data.log

import android.content.Context
import android.net.Uri
import android.os.Build
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.kaorios.patcher.BuildConfig
import com.kaorios.patcher.domain.actions.KaoriosPayloadAssets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Simple in-memory log sink: every patcher event (smali edits, jar inspection, build, errors)
 * is appended to the ring buffer and forwarded to logcat.
 */
object LogSink {
    private const val TAG_ROOT = "KaoriosPatcher"
    private const val MAX_UI_LINES = 5000
    internal const val MAX_BUFFER_CHARS = 512 * 1024 // 512 KiB for ASCII logs (<= 1 MiB UTF-16)
    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val buffer = StringBuilder()
    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    @Volatile private var initialized = false

    fun init(context: Context) {
        if (initialized) return
        initialized = true
        i("LogSink", "Log buffer initialised — pkg=${context.packageName}")
        logDeviceEnvironment(context)
    }

    /** Logs app version, device identity, Android/OS build, kernel, ABIs, page size, and heap limits. */
    fun logDeviceEnvironment(context: Context) {
        runCatching {
            val pageSize = runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) }.getOrDefault(-1L)
            val rt = Runtime.getRuntime()
            val maxMb = rt.maxMemory() / (1024L * 1024L)
            val freeMb = (rt.maxMemory() - (rt.totalMemory() - rt.freeMemory())) / (1024L * 1024L)
            val patch = runCatching { Build.VERSION.SECURITY_PATCH }.getOrDefault("?")
            val abis = runCatching { Build.SUPPORTED_ABIS.joinToString(",") }.getOrDefault("?")
            val kernel = System.getProperty("os.version") ?: "?"
            section("Env", "device & patcher environment")
            detail("Env", "app=${context.packageName} version=${BuildConfig.VERSION_NAME} code=${BuildConfig.VERSION_CODE} payload=${KaoriosPayloadAssets.OFFLINE_TAG} (fw=${KaoriosPayloadAssets.OFFLINE_FRAMEWORK_COMMIT})")
            detail("Env", "device=${Build.MANUFACTURER} ${Build.MODEL} brand=${Build.BRAND} codename=${Build.DEVICE} product=${Build.PRODUCT} hw=${Build.HARDWARE} board=${Build.BOARD}")
            detail("Env", "android=${Build.VERSION.RELEASE} sdk=${Build.VERSION.SDK_INT} patch=$patch type=${Build.TYPE} tags=${Build.TAGS}")
            detail("Env", "display=${Build.DISPLAY}")
            detail("Env", "fingerprint=${Build.FINGERPRINT}")
            detail("Env", "kernel=$kernel abis=[$abis] pageSize=${pageSize}B cpus=${rt.availableProcessors()} heapFree=${freeMb}MB/${maxMb}MB locale=${Locale.getDefault()}")
            if (pageSize >= 16384L) {
                w("Env", "16KB page-size kernel detected — verify every embedded .so has PT_LOAD p_align >= 16384!")
            }
        }
    }

    @Synchronized
    fun append(level: String, tag: String, msg: String, t: Throwable? = null) {
        val time = fmt.format(Date())
        val line = buildString {
            append(time).append(' ')
            append(level).append('/')
            append(tag).append(": ")
            append(msg)
            if (t != null) {
                append('\n')
                append(runCatching { Log.getStackTraceString(t) }.getOrElse { t.stackTraceToString() })
            }
        }
        buffer.append(line).append('\n')
        trimBufferIfNeeded()
        val snapshot = _lines.value
        val newList = if (snapshot.size > MAX_UI_LINES) snapshot.drop(500) + line else snapshot + line
        _lines.value = newList
        runCatching {
            when (level) {
                "E" -> Log.e("$TAG_ROOT/$tag", msg, t)
                "W" -> Log.w("$TAG_ROOT/$tag", msg, t)
                "D" -> Log.d("$TAG_ROOT/$tag", msg, t)
                else -> Log.i("$TAG_ROOT/$tag", msg, t)
            }
        }
    }

    private fun trimBufferIfNeeded() {
        val overflow = buffer.length - MAX_BUFFER_CHARS
        if (overflow <= 0) return
        val nextNewline = buffer.indexOf("\n", overflow)
        val cutIndex = if (nextNewline in 0 until buffer.length - 1) nextNewline + 1 else overflow
        buffer.delete(0, cutIndex.coerceAtMost(buffer.length))
    }

    fun i(tag: String, msg: String) = append("I", tag, msg)
    fun d(tag: String, msg: String) = append("D", tag, msg)
    fun w(tag: String, msg: String, t: Throwable? = null) = append("W", tag, msg, t)
    fun e(tag: String, msg: String, t: Throwable? = null) = append("E", tag, msg, t)

    /**
     * Phân tầng trong buffer: dễ quét mắt (một khối = một bước lớn).
     * Dùng cho script, build, chuẩn bị workspace.
     */
    fun section(tag: String, title: String) {
        i(tag, "──────── $title ────────")
    }

    /** Dòng phụ (thụt ·) — chi tiết gọn, không trùng với [section]. */
    fun detail(tag: String, message: String) {
        i(tag, "  · $message")
    }

    fun snapshot(): String = synchronized(this) { buffer.toString() }

    suspend fun export(ctx: Context, uri: Uri) = withContext(Dispatchers.IO) {
        val data = snapshot().toByteArray(Charsets.UTF_8)
        ctx.contentResolver.openOutputStream(uri)?.use { it.write(data) }
            ?: throw IllegalStateException("ContentResolver returned null stream for $uri")
    }

    fun clear() {
        synchronized(this) {
            buffer.setLength(0)
            _lines.value = emptyList()
        }
    }
}
