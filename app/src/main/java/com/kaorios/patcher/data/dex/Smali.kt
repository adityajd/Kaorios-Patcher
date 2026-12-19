package com.kaorios.patcher.data.dex

import com.android.tools.smali.smali.SmaliOptions
import com.kaorios.patcher.data.log.LogSink
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.io.PrintStream
import java.lang.reflect.Method

/**
 * Compile smali directory → .dex bytes, dùng `com.android.tools.smali.smali.Smali` (smali 3.0.x).
 *
 * API trong smali 3.0.x:
 * ```
 * public static boolean assemble(SmaliOptions options, List<String> input)
 * public static boolean assemble(SmaliOptions options, String... input)
 * ```
 *
 * Options quan trọng:
 * - `apiLevel`: Android API level tương ứng dex version.
 * - `outputDexFile`: path FILE dex output (bắt buộc — assemble ghi kết quả ra đây).
 * - `jobs`: số thread compile song song.
 * - `verboseErrors`: bật log chi tiết lỗi smali.
 */
object Smali {

    private const val TAG = "Smali"
    private const val MAX_CAPTURE_BYTES = 1 * 1024 * 1024
    private val stdStreamLock = Any()

    private class BoundedByteArrayOutputStream(private val maxBytes: Int) : OutputStream() {
        private val buffer = ByteArrayOutputStream(minOf(4096, maxBytes))
        @Volatile
        var truncated: Boolean = false
            private set

        @Synchronized
        override fun write(b: Int) {
            if (buffer.size() < maxBytes) {
                buffer.write(b)
            } else {
                truncated = true
            }
        }

        @Synchronized
        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len <= 0) return
            val remaining = maxBytes - buffer.size()
            if (remaining <= 0) {
                truncated = true
                return
            }
            if (len <= remaining) {
                buffer.write(b, off, len)
            } else {
                buffer.write(b, off, remaining)
                truncated = true
            }
        }

        @Synchronized
        fun toUtf8String(): String {
            val text = buffer.toString(Charsets.UTF_8.name()).trim()
            return if (truncated && text.isNotEmpty()) {
                "$text\n…(capture truncated at $maxBytes bytes)"
            } else {
                text
            }
        }
    }

    /**
     * Biên dịch toàn bộ file `.smali` trong [smaliRoot] thành 1 ByteArray dex.
     */
    fun assemble(smaliRoot: File, dexVersion: Int): ByteArray {
        val t0 = System.currentTimeMillis()
        LogSink.i(TAG, "assemble() start — root=${smaliRoot.absolutePath}, dexVersion=$dexVersion")

        require(smaliRoot.isDirectory) { "smaliRoot is not a directory: $smaliRoot" }

        val files = smaliRoot.walkTopDown()
            .onFail { file, ex -> throw ex }
            .filter { it.isFile && it.name.endsWith(".smali", ignoreCase = true) }
            .toList()
        LogSink.i(TAG, "  found ${files.size} .smali files")
        if (files.isEmpty()) error("No .smali files found under $smaliRoot")

        // Sample 3 file để log (giúp trace nếu có file rỗng / sai path)
        files.take(3).forEach { LogSink.d(TAG, "  sample: ${it.absolutePath} (${it.length()}B)") }
        val zeroByte = files.firstOrNull { it.length() == 0L }
        if (zeroByte != null) LogSink.w(TAG, "  WARN: 0-byte .smali file: ${zeroByte.absolutePath}")

        val apiLvl = apiLevelForDexVersion(dexVersion)
        val tmpOut = File.createTempFile("kaorios_build_", ".dex", smaliRoot.parentFile ?: smaliRoot)
        try {
            LogSink.i(TAG, "  temp output: ${tmpOut.absolutePath} (apiLevel=$apiLvl, threads=${Runtime.getRuntime().availableProcessors()})")

            val options = SmaliOptions().apply {
                apiLevel = apiLvl
                outputDexFile = tmpOut.absolutePath
                jobs = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
                verboseErrors = true
            }
            dumpSmaliOptions(options)

            val paths: List<String> = files.map { it.absolutePath }

            val (ok, capText) = synchronized(stdStreamLock) {
                val origErr = System.err
                val origOut = System.out
                val capBuf = BoundedByteArrayOutputStream(MAX_CAPTURE_BYTES)
                val capStream = PrintStream(capBuf, true, Charsets.UTF_8.name())
                var threw: Throwable? = null
                val assembled = try {
                    System.setErr(capStream)
                    System.setOut(capStream)
                    invokeAssemble(options, paths)
                } catch (t: Throwable) {
                    threw = t
                    false
                } finally {
                    System.setErr(origErr)
                    System.setOut(origOut)
                    runCatching { capStream.flush() }
                    runCatching { capStream.close() }
                }
                val captured = capBuf.toUtf8String()
                if (threw != null) {
                    if (captured.isNotEmpty()) LogSink.e(TAG, "  smali stderr/stdout:\n$captured")
                    LogSink.e(TAG, "assemble throw: ${threw.message}", threw)
                    throw threw
                }
                assembled to captured
            }

            if (capText.isNotEmpty()) {
                // Giới hạn 4KB để tránh spam log.
                val limited = if (capText.length > 4000) capText.take(4000) + "\n…(truncated)" else capText
                LogSink.w(TAG, "  smali stderr/stdout output:\n$limited")
            }
            LogSink.i(TAG, "  Smali.assemble returned = $ok")

            if (!ok) {
                val size = tmpOut.length()
                error("Smali.assemble() returned false — smali error (check logcat/log lines with tag 'smali'). tmpSize=${size}B")
            }

            val bytes = tmpOut.readBytes()
            val dt = System.currentTimeMillis() - t0
            LogSink.i(TAG, "assemble OK — output ${bytes.size} bytes in ${dt}ms")
            if (bytes.isEmpty()) error("Smali assemble produced a 0-byte dex.")
            return bytes
        } finally {
            tmpOut.delete()
        }
    }

    /**
     * Gọi `Smali.assemble(options, List<String>)` qua reflection.
     * Thử cả các variant: `(options, List<String>)`, `(options, String[])`.
     */
    private fun invokeAssemble(options: SmaliOptions, paths: List<String>): Boolean {
        val cls = Class.forName("com.android.tools.smali.smali.Smali")
        val candidates = cls.methods.filter { it.name == "assemble" }
        LogSink.d(TAG, "  Smali class found — assemble methods (${candidates.size}):")
        candidates.forEachIndexed { i, m ->
            LogSink.d(TAG, "    [$i] ${methodSig(m)}")
        }

        if (candidates.isEmpty()) error("Class com.android.tools.smali.smali.Smali has no assemble method")

        var lastError: Throwable? = null
        for (m in candidates) {
            val p = m.parameterTypes
            val variant: Pair<String, Array<Any?>>? = when {
                p.size == 2 && p[0] == SmaliOptions::class.java && p[1] == java.util.List::class.java ->
                    "List<String>" to arrayOf<Any?>(options, paths)

                p.size == 2 && p[0] == SmaliOptions::class.java && p[1] == Iterable::class.java ->
                    "Iterable<String>" to arrayOf<Any?>(options, paths)

                p.size == 2 && p[0] == SmaliOptions::class.java && p[1].isArray && p[1].componentType == String::class.java ->
                    "String[]" to arrayOf<Any?>(options, paths.toTypedArray())

                else -> null
            }
            if (variant == null) {
                LogSink.d(TAG, "    skip ${methodSig(m)} — unknown signature")
                continue
            }
            LogSink.i(TAG, "  calling Smali.assemble(${variant.first}) with ${paths.size} paths…")
            try {
                val result = m.invoke(null, *variant.second)
                return when (result) {
                    is Boolean -> result
                    null -> {
                        LogSink.w(TAG, "  assemble() returned null (void method?) — assuming OK")
                        true
                    }
                    else -> {
                        LogSink.w(TAG, "  assemble() returned ${result.javaClass.simpleName} — assuming OK")
                        true
                    }
                }
            } catch (t: Throwable) {
                val root = rootCause(t)
                if (root is Error) throw root
                LogSink.e(TAG, "  invoke ${methodSig(m)} THREW: ${root.javaClass.simpleName}: ${root.message}", root)
                lastError = root
            }
        }
        if (lastError != null) throw lastError
        error("No compatible Smali.assemble(SmaliOptions, List<String>|String[]) variant found")
    }

    private fun methodSig(m: Method): String {
        val params = m.parameterTypes.joinToString(", ") { it.simpleName }
        return "${m.returnType.simpleName} ${m.name}($params)"
    }

    private fun rootCause(t: Throwable): Throwable {
        var cur: Throwable = t
        while (cur.cause != null && cur.cause !== cur) cur = cur.cause!!
        return cur
    }

    private fun dumpSmaliOptions(o: SmaliOptions) {
        val dump = buildString {
            append("SmaliOptions{")
            append("apiLevel=").append(o.apiLevel).append(", ")
            append("outputDexFile=").append(o.outputDexFile).append(", ")
            append("jobs=").append(o.jobs).append(", ")
            append("verboseErrors=").append(o.verboseErrors)
            append("}")
        }
        LogSink.d(TAG, "  $dump")
    }

    /** Map dex version → android API level gần đúng. */
    private fun apiLevelForDexVersion(dexVersion: Int): Int = when {
        dexVersion >= 41 -> 35
        dexVersion >= 40 -> 34
        dexVersion >= 39 -> 29
        dexVersion >= 38 -> 26
        dexVersion >= 37 -> 24
        dexVersion >= 35 -> 21
        else -> 29
    }
}
