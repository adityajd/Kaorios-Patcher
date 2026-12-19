package com.kaorios.patcher.data.jar

import com.kaorios.patcher.data.log.LogSink
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * Pure-JVM diagnostics helper that inspects JAR / module ZIP archives without Android APIs:
 * - file size & full SHA-256
 * - real local-file-header payload offsets & alignment (`mod4` for `.dex`, `mod4096`/`mod16384` for `.so`)
 * - DEX header stats (version, class/method/field counts) & hook marker detection
 * - ELF `PT_LOAD` `p_align` values for embedded `.so` libraries (4 KB vs 16 KB page support)
 */
object JarDiagnostics {

    private const val LFH_SIGNATURE = 0x04034B50
    private const val LFH_FIXED_SIZE = 30
    private const val DEX_HEADER_MIN_SIZE = 112
    private const val BUF_SIZE = 128 * 1024

    private val HOOK_MARKERS = listOf(
        "KaoriosHook" to "KaoriosHook".toByteArray(Charsets.US_ASCII),
        "NTHooks" to "NTHooks".toByteArray(Charsets.US_ASCII),
        "ntmanager" to "ntmanager".toByteArray(Charsets.US_ASCII),
        "LSPosed" to "LSPosed".toByteArray(Charsets.US_ASCII),
        "TrickyStore" to "TrickyStore".toByteArray(Charsets.US_ASCII)
    )

    data class DexEntryReport(
        val name: String,
        val method: Int,
        val size: Long,
        val dataOffset: Long,
        val mod4: Int,
        val dexVersion: String,
        val classCount: Int,
        val methodCount: Int,
        val fieldCount: Int,
        val markers: List<String>
    )

    data class SoEntryReport(
        val name: String,
        val method: Int,
        val size: Long,
        val dataOffset: Long,
        val mod4096: Int,
        val mod16384: Int,
        val elfBits: Int,
        val ptLoadAligns: List<Long>
    )

    data class JarEntrySummary(
        val name: String,
        val method: Int,
        val size: Long,
        val dataOffset: Long
    )

    data class JarInspection(
        val label: String,
        val fileName: String,
        val sizeBytes: Long,
        val sha256: String,
        val totalEntries: Int,
        val dexEntries: List<DexEntryReport>,
        val soEntries: List<SoEntryReport>,
        val otherEntries: List<JarEntrySummary>,
        val zipError: String? = null
    )

    fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { ins ->
            val buf = ByteArray(BUF_SIZE)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun inspectArchive(file: File, label: String): JarInspection {
        val sizeBytes = file.length()
        val sha = runCatching { sha256Hex(file) }.getOrDefault("ERR")
        if (!file.isFile || sizeBytes == 0L) {
            return JarInspection(
                label = label,
                fileName = file.name,
                sizeBytes = sizeBytes,
                sha256 = sha,
                totalEntries = 0,
                dexEntries = emptyList(),
                soEntries = emptyList(),
                otherEntries = emptyList(),
                zipError = "file missing or empty"
            )
        }

        val dexReports = mutableListOf<DexEntryReport>()
        val soReports = mutableListOf<SoEntryReport>()
        val otherEntries = mutableListOf<JarEntrySummary>()
        var totalEntries = 0

        return try {
            val offsets = readLocalPayloadOffsets(file)
            ZipFile(file).use { zf ->
                val en = zf.entries()
                while (en.hasMoreElements()) {
                    val entry = en.nextElement()
                    totalEntries++
                    val name = entry.name
                    val info = offsets[name]
                    val dataOffset = info?.first ?: -1L
                    val method = entry.method
                    when {
                        name.endsWith(".dex", ignoreCase = true) -> {
                            val bytes = zf.getInputStream(entry).use { it.readBytes() }
                            dexReports += parseDexReport(name, method, entry.size, dataOffset, bytes)
                        }
                        name.endsWith(".so", ignoreCase = true) -> {
                            val bytes = zf.getInputStream(entry).use { it.readBytes() }
                            soReports += parseSoReport(name, method, entry.size, dataOffset, bytes)
                        }
                        name.endsWith(".jar", ignoreCase = true) ||
                            name.endsWith(".apk", ignoreCase = true) ||
                            name.endsWith(".prop", ignoreCase = true) ||
                            name.endsWith(".sh", ignoreCase = true) ||
                            name.endsWith(".xml", ignoreCase = true) -> {
                            otherEntries += JarEntrySummary(name, method, entry.size, dataOffset)
                        }
                    }
                }
            }
            JarInspection(
                label = label,
                fileName = file.name,
                sizeBytes = sizeBytes,
                sha256 = sha,
                totalEntries = totalEntries,
                dexEntries = dexReports,
                soEntries = soReports,
                otherEntries = otherEntries
            )
        } catch (t: Throwable) {
            JarInspection(
                label = label,
                fileName = file.name,
                sizeBytes = sizeBytes,
                sha256 = sha,
                totalEntries = totalEntries,
                dexEntries = dexReports,
                soEntries = soReports,
                otherEntries = otherEntries,
                zipError = "${t.javaClass.simpleName}: ${t.message}"
            )
        }
    }

    fun logInspection(tag: String, info: JarInspection) {
        LogSink.detail(tag, "inspect [${info.label}] file=${info.fileName} size=${info.sizeBytes}B sha256=${info.sha256} entries=${info.totalEntries}")
        if (info.zipError != null) {
            LogSink.e(tag, "inspect [${info.label}] ERROR: ${info.zipError}")
            return
        }
        val unalignedDex = info.dexEntries.count { it.dataOffset >= 0 && it.mod4 != 0 }
        val unalignedSo4k = info.soEntries.count { it.dataOffset >= 0 && it.mod4096 != 0 }
        val unalignedSo16k = info.soEntries.count { it.dataOffset >= 0 && it.mod16384 != 0 }
        if (info.dexEntries.isNotEmpty() || info.soEntries.isNotEmpty()) {
            LogSink.detail(
                tag,
                "  summary · dex=${info.dexEntries.size} (unaligned4B=$unalignedDex) so=${info.soEntries.size} (unaligned4K=$unalignedSo4k unaligned16K=$unalignedSo16k)"
            )
        }
        for (d in info.dexEntries) {
            val alignTag = when {
                d.dataOffset < 0 -> "off=?"
                d.mod4 == 0 -> "off=${d.dataOffset} mod4=0"
                else -> "off=${d.dataOffset} mod4=${d.mod4} UNALIGNED!"
            }
            val methodWarn = if (d.methodCount >= 65500) " NEAR_65K!" else ""
            val markers = if (d.markers.isEmpty()) "-" else d.markers.joinToString(",")
            LogSink.detail(
                tag,
                "  dex · ${d.name} m=${d.method} size=${d.size}B $alignTag v=${d.dexVersion} cls=${d.classCount} mtd=${d.methodCount}$methodWarn fld=${d.fieldCount} markers=[$markers]"
            )
        }
        for (s in info.soEntries) {
            val alignTag = when {
                s.dataOffset < 0 -> "off=?"
                else -> "off=${s.dataOffset} mod4K=${s.mod4096} mod16K=${s.mod16384}"
            }
            val elfAlign = if (s.ptLoadAligns.isEmpty()) "?" else s.ptLoadAligns.joinToString(",")
            val pageWarn = if (s.elfBits == 64 && s.ptLoadAligns.any { it < 16384L }) " ELF_4K_PAGE!" else ""
            LogSink.detail(
                tag,
                "  so · ${s.name} m=${s.method} size=${s.size}B $alignTag elf=${s.elfBits}b PT_LOAD=[$elfAlign]$pageWarn"
            )
        }
        for (o in info.otherEntries) {
            LogSink.detail(tag, "  item · ${o.name} m=${o.method} size=${o.size}B off=${o.dataOffset}")
        }
    }

    private fun parseDexReport(
        name: String,
        method: Int,
        size: Long,
        dataOffset: Long,
        bytes: ByteArray
    ): DexEntryReport {
        val mod4 = if (dataOffset >= 0) (dataOffset % 4L).toInt() else -1
        var ver = "?"
        var cls = 0
        var mtd = 0
        var fld = 0
        if (bytes.size >= DEX_HEADER_MIN_SIZE &&
            bytes[0] == 'd'.code.toByte() &&
            bytes[1] == 'e'.code.toByte() &&
            bytes[2] == 'x'.code.toByte() &&
            bytes[3] == '\n'.code.toByte()
        ) {
            ver = String(bytes, 4, 3, Charsets.US_ASCII)
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            fld = bb.getInt(80)
            mtd = bb.getInt(88)
            cls = bb.getInt(96)
        }
        val markers = HOOK_MARKERS.mapNotNull { (label, needle) ->
            if (containsBytes(bytes, needle)) label else null
        }
        return DexEntryReport(
            name = name,
            method = method,
            size = size,
            dataOffset = dataOffset,
            mod4 = mod4,
            dexVersion = ver,
            classCount = cls,
            methodCount = mtd,
            fieldCount = fld,
            markers = markers
        )
    }

    private fun parseSoReport(
        name: String,
        method: Int,
        size: Long,
        dataOffset: Long,
        bytes: ByteArray
    ): SoEntryReport {
        val mod4k = if (dataOffset >= 0) (dataOffset % 4096L).toInt() else -1
        val mod16k = if (dataOffset >= 0) (dataOffset % 16384L).toInt() else -1
        var bits = 0
        val aligns = mutableListOf<Long>()
        if (bytes.size >= 56 &&
            bytes[0] == 0x7F.toByte() &&
            bytes[1] == 'E'.code.toByte() &&
            bytes[2] == 'L'.code.toByte() &&
            bytes[3] == 'F'.code.toByte()
        ) {
            val eiClass = bytes[4].toInt() and 0xFF
            val eiData = bytes[5].toInt() and 0xFF
            val order = if (eiData == 2) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
            val bb = ByteBuffer.wrap(bytes).order(order)
            if (eiClass == 2 && bytes.size >= 64) {
                bits = 64
                val phOff = bb.getLong(32)
                val phEntSize = bb.getShort(54).toInt() and 0xFFFF
                val phNum = bb.getShort(56).toInt() and 0xFFFF
                for (i in 0 until phNum) {
                    val off = phOff + i.toLong() * phEntSize.toLong()
                    if (off < 0 || off + 56 > bytes.size) break
                    val pType = bb.getInt(off.toInt())
                    if (pType == 1) aligns += bb.getLong(off.toInt() + 48)
                }
            } else if (eiClass == 1 && bytes.size >= 52) {
                bits = 32
                val phOff = bb.getInt(28).toLong() and 0xFFFFFFFFL
                val phEntSize = bb.getShort(42).toInt() and 0xFFFF
                val phNum = bb.getShort(44).toInt() and 0xFFFF
                for (i in 0 until phNum) {
                    val off = phOff + i.toLong() * phEntSize.toLong()
                    if (off < 0 || off + 32 > bytes.size) break
                    val pType = bb.getInt(off.toInt())
                    if (pType == 1) aligns += bb.getInt(off.toInt() + 28).toLong() and 0xFFFFFFFFL
                }
            }
        }
        return SoEntryReport(
            name = name,
            method = method,
            size = size,
            dataOffset = dataOffset,
            mod4096 = mod4k,
            mod16384 = mod16k,
            elfBits = bits,
            ptLoadAligns = aligns
        )
    }

    /**
     * Parses ZIP central directory + local file headers to map entry name → exact payload byte offset.
     */
    private fun readLocalPayloadOffsets(file: File): Map<String, Pair<Long, Int>> {
        val result = LinkedHashMap<String, Pair<Long, Int>>()
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            if (len < 22) return result
            val searchSize = minOf(len, 65557L).toInt()
            val tail = ByteArray(searchSize)
            raf.seek(len - searchSize)
            raf.readFully(tail)
            var eocdOffset = -1
            for (i in searchSize - 22 downTo 0) {
                if (tail[i] == 0x50.toByte() && tail[i + 1] == 0x4B.toByte() &&
                    tail[i + 2] == 0x05.toByte() && tail[i + 3] == 0x06.toByte()
                ) {
                    eocdOffset = i
                    break
                }
            }
            if (eocdOffset < 0) return result
            val eocdBuf = ByteBuffer.wrap(tail, eocdOffset, 22).slice().order(ByteOrder.LITTLE_ENDIAN)
            val totalCdEntries = eocdBuf.getShort(10).toInt() and 0xFFFF
            val cdSize = eocdBuf.getInt(12).toLong() and 0xFFFFFFFFL
            val cdOffset = eocdBuf.getInt(16).toLong() and 0xFFFFFFFFL
            if (cdOffset + cdSize > len) return result

            var pos = cdOffset
            val lfh = ByteArray(LFH_FIXED_SIZE)
            val cdFixed = ByteArray(46)
            for (idx in 0 until totalCdEntries) {
                if (pos + 46 > len) break
                raf.seek(pos)
                raf.readFully(cdFixed)
                val cb = ByteBuffer.wrap(cdFixed).order(ByteOrder.LITTLE_ENDIAN)
                if (cb.getInt(0) != 0x02014B50) break
                val method = cb.getShort(10).toInt() and 0xFFFF
                val nameLen = cb.getShort(28).toInt() and 0xFFFF
                val extraLen = cb.getShort(30).toInt() and 0xFFFF
                val commentLen = cb.getShort(32).toInt() and 0xFFFF
                val lfhOff = cb.getInt(42).toLong() and 0xFFFFFFFFL
                val nameBytes = ByteArray(nameLen)
                raf.readFully(nameBytes)
                val name = String(nameBytes, Charsets.UTF_8)
                if (lfhOff + LFH_FIXED_SIZE <= len) {
                    raf.seek(lfhOff)
                    raf.readFully(lfh)
                    val lb = ByteBuffer.wrap(lfh).order(ByteOrder.LITTLE_ENDIAN)
                    if (lb.getInt(0) == LFH_SIGNATURE) {
                        val lfhNameLen = lb.getShort(26).toInt() and 0xFFFF
                        val lfhExtraLen = lb.getShort(28).toInt() and 0xFFFF
                        result[name] = (lfhOff + LFH_FIXED_SIZE + lfhNameLen + lfhExtraLen) to method
                    }
                }
                pos += 46L + nameLen + extraLen + commentLen
            }
        }
        return result
    }

    private fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || haystack.size < needle.size) return false
        val first = needle[0]
        val max = haystack.size - needle.size
        var i = 0
        while (i <= max) {
            if (haystack[i] == first) {
                var j = 1
                while (j < needle.size && haystack[i + j] == needle[j]) j++
                if (j == needle.size) return true
            }
            i++
        }
        return false
    }
}
