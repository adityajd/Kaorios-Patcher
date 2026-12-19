package com.kaorios.patcher.data.jar

import com.kaorios.patcher.data.log.LogSink
import com.kaorios.patcher.util.FileIo
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Giải nén/đóng gói file .jar bằng java.util.zip, giữ nguyên cấu trúc entries. */
object JarArchiver {

    internal const val MAX_EXTRACT_ENTRIES = 100_000
    internal const val MAX_EXTRACT_ENTRY_BYTES = 512L * 1024L * 1024L
    internal const val MAX_EXTRACT_TOTAL_BYTES = 2L * 1024L * 1024L * 1024L
    internal const val MAX_COMPRESSION_RATIO = 100L
    private const val RATIO_CHECK_MIN_BYTES = 1L * 1024L * 1024L
    private val DRIVE_PREFIX_RE = Regex("^[A-Za-z]:")

    /** Trả về số entry đã giải nén. */
    fun extract(
        src: File,
        outDir: File,
        maxEntries: Int = MAX_EXTRACT_ENTRIES,
        maxEntryBytes: Long = MAX_EXTRACT_ENTRY_BYTES,
        maxTotalBytes: Long = MAX_EXTRACT_TOTAL_BYTES
    ): Int {
        FileIo.ensureDir(outDir)
        val rootDir = outDir.canonicalFile
        val rootPath = rootDir.toPath().normalize()
        val symlinkNames = findUnixSymlinkEntries(src)
        var count = 0
        var totalBytes = 0L
        ZipFile(src).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                val rawName = e.name
                if (rawName in symlinkNames) {
                    throw SecurityException("Refusing to extract symlink ZIP entry: $rawName")
                }
                val safeRel = validateEntryName(rawName, e.isDirectory) ?: continue
                count++
                if (count > maxEntries) {
                    throw IllegalStateException("ZIP entry count exceeds limit ($maxEntries): ${src.name}")
                }
                val dest = File(rootDir, safeRel)
                val destAbs = dest.toPath().toAbsolutePath().normalize()
                if (!destAbs.startsWith(rootPath) || destAbs == rootPath) {
                    throw SecurityException("Refusing zip-slip entry: $rawName")
                }
                assertNoSymlinkBetween(rootDir, dest)
                val destCanonical = dest.canonicalFile.toPath().normalize()
                if (!destCanonical.startsWith(rootPath) || destCanonical == rootPath) {
                    throw SecurityException("Refusing zip-slip entry (canonical escape): $rawName")
                }
                if (e.isDirectory) {
                    FileIo.ensureDir(dest)
                } else {
                    dest.parentFile?.let { parent ->
                        assertNoSymlinkBetween(rootDir, parent)
                        val parentCanonical = parent.canonicalFile.toPath().normalize()
                        if (!parentCanonical.startsWith(rootPath)) {
                            throw SecurityException("Refusing zip-slip parent directory: $rawName")
                        }
                        FileIo.ensureDir(parent)
                    }
                    if (Files.isSymbolicLink(dest.toPath())) {
                        throw SecurityException("Refusing to overwrite symlink target: $rawName")
                    }
                    var entryBytes = 0L
                    try {
                        zip.getInputStream(e).use { ins ->
                            BufferedOutputStream(FileOutputStream(dest)).use { out ->
                                val buf = ByteArray(64 * 1024)
                                val compressedSize = e.compressedSize
                                while (true) {
                                    val n = ins.read(buf)
                                    if (n < 0) break
                                    entryBytes += n
                                    totalBytes += n
                                    if (entryBytes > maxEntryBytes) {
                                        throw IllegalStateException(
                                            "ZIP entry exceeds max size ($maxEntryBytes bytes): $rawName"
                                        )
                                    }
                                    if (totalBytes > maxTotalBytes) {
                                        throw IllegalStateException(
                                            "ZIP total extracted size exceeds limit ($maxTotalBytes bytes): ${src.name}"
                                        )
                                    }
                                    if (compressedSize > 0L &&
                                        entryBytes > RATIO_CHECK_MIN_BYTES &&
                                        entryBytes > compressedSize * MAX_COMPRESSION_RATIO
                                    ) {
                                        throw IllegalStateException(
                                            "Suspicious compression ratio (possible zip bomb): $rawName"
                                        )
                                    }
                                    out.write(buf, 0, n)
                                }
                                out.flush()
                            }
                        }
                    } catch (t: Throwable) {
                        runCatching { Files.deleteIfExists(dest.toPath()) }
                        throw t
                    }
                }
            }
        }
        LogSink.detail("JarArchiver", "extract · ${src.name} → $count entries ($totalBytes B)")
        LogSink.d("JarArchiver", "  ${outDir.absolutePath}")
        return count
    }

    internal fun validateEntryName(rawName: String, isDirectory: Boolean): String? {
        if (rawName.contains('\u0000')) {
            throw SecurityException("ZIP entry contains NUL byte")
        }
        if (rawName.contains('\\')) {
            throw SecurityException("ZIP entry contains backslash: $rawName")
        }
        if (rawName.startsWith('/') || DRIVE_PREFIX_RE.containsMatchIn(rawName)) {
            throw SecurityException("ZIP entry uses absolute path: $rawName")
        }
        val trimmed = if (isDirectory) rawName.trimEnd('/') else rawName
        if (trimmed.isEmpty()) {
            return if (isDirectory) null else throw SecurityException("ZIP entry name is empty")
        }
        if (trimmed.endsWith('/')) {
            throw SecurityException("ZIP file entry ends with '/': $rawName")
        }
        val segments = trimmed.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
            throw SecurityException("ZIP entry contains unsafe path segment: $rawName")
        }
        return trimmed
    }

    private fun assertNoSymlinkBetween(root: File, target: File) {
        val rootPath = root.toPath().toAbsolutePath().normalize()
        var cur: Path? = target.toPath().toAbsolutePath().normalize()
        while (cur != null && cur != rootPath && cur.startsWith(rootPath)) {
            if (Files.isSymbolicLink(cur)) {
                throw SecurityException("Refusing to traverse symbolic link: $cur")
            }
            cur = cur.parent
        }
    }

    private fun findUnixSymlinkEntries(file: File): Set<String> {
        val symlinks = HashSet<String>()
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            if (len < 22L) return symlinks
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
            if (eocdOffset < 0) return symlinks
            val eocd = ByteBuffer.wrap(tail, eocdOffset, 22).slice().order(ByteOrder.LITTLE_ENDIAN)
            val totalEntries = eocd.getShort(10).toInt() and 0xFFFF
            val cdSize = eocd.getInt(12).toLong() and 0xFFFFFFFFL
            val cdOffset = eocd.getInt(16).toLong() and 0xFFFFFFFFL
            if (totalEntries == 0xFFFF || cdOffset == 0xFFFFFFFFL || cdOffset + cdSize > len) {
                return symlinks
            }
            var pos = cdOffset
            val cdFixed = ByteArray(46)
            for (idx in 0 until totalEntries) {
                if (pos + 46L > len) break
                raf.seek(pos)
                raf.readFully(cdFixed)
                val cb = ByteBuffer.wrap(cdFixed).order(ByteOrder.LITTLE_ENDIAN)
                if (cb.getInt(0) != 0x02014B50) break
                val versionMadeBy = cb.getShort(4).toInt() and 0xFFFF
                val nameLen = cb.getShort(28).toInt() and 0xFFFF
                val extraLen = cb.getShort(30).toInt() and 0xFFFF
                val commentLen = cb.getShort(32).toInt() and 0xFFFF
                val extAttr = cb.getInt(38)
                val nameBytes = ByteArray(nameLen)
                raf.readFully(nameBytes)
                val creatorOs = versionMadeBy ushr 8
                val unixFileType = (extAttr ushr 16) and 0xF000
                if (creatorOs == 3 && unixFileType == 0xA000) {
                    symlinks.add(String(nameBytes, Charsets.UTF_8))
                }
                pos += 46L + nameLen + extraLen + commentLen
            }
        }
        return symlinks
    }

    /**
     * Đóng gói thư mục thành jar (ghi file tạm rồi rename atomic).
     * Mặc định **STORED** (không nén, đúng method zip).
     * `compress = true` → DEFLATED (nén mặc định).
     */
    fun pack(srcDir: File, outJar: File, compress: Boolean = false): Int {
        require(srcDir.isDirectory) { "Source is not a directory: ${srcDir.absolutePath}" }
        val parent = outJar.parentFile?.let(FileIo::ensureDir) ?: File(".").canonicalFile
        val tmp = File.createTempFile("${outJar.name}.", ".tmp", parent)
        val rootPath = srcDir.canonicalFile.toPath().normalize()
        var count = 0
        try {
            FileOutputStream(tmp).use { fos ->
                BufferedOutputStream(fos).use { fileOut ->
                    val counting = ZipStored.CountingOutputStream(fileOut)
                    ZipOutputStream(counting).use { zip ->
                        if (compress) {
                            zip.setLevel(Deflater.DEFAULT_COMPRESSION)
                            writeDirectoryDeflated(zip, rootPath, srcDir) { count++ }
                        } else {
                            writeDirectoryStored(zip, counting, rootPath, srcDir) { count++ }
                        }
                        zip.finish()
                        zip.flush()
                        fileOut.flush()
                        runCatching { fos.fd.sync() }
                    }
                }
            }
            FileIo.moveAtomically(tmp, outJar)
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(tmp.toPath()) }
            throw t
        }
        LogSink.detail("JarArchiver", "pack · ${outJar.name} ($count entries)")
        return count
    }

    private val CLASSES_DEX_RE = Regex("""^classes(\d*)\.dex$""", RegexOption.IGNORE_CASE)

    private fun entrySortKey(f: File): Triple<Int, Int, String> {
        if (!f.isDirectory) {
            val match = CLASSES_DEX_RE.matchEntire(f.name)
            if (match != null) {
                val idx = match.groupValues[1].ifEmpty { "1" }.toIntOrNull() ?: Int.MAX_VALUE
                return Triple(0, idx, f.name)
            }
        }
        return Triple(1, 0, f.name)
    }

    private fun relativeEntryPath(rootPath: Path, f: File): String {
        val path = f.toPath()
        if (Files.isSymbolicLink(path)) {
            throw SecurityException("Refusing to pack symbolic link: ${f.absolutePath}")
        }
        val canonical = f.canonicalFile.toPath().normalize()
        if (!canonical.startsWith(rootPath) || canonical == rootPath) {
            throw SecurityException("Refusing to pack path outside source root: ${f.absolutePath}")
        }
        return rootPath.relativize(canonical).toString().replace('\\', '/')
    }

    private fun writeDirectoryStored(
        zip: ZipOutputStream,
        counting: ZipStored.CountingOutputStream,
        rootPath: Path,
        current: File,
        onEntry: () -> Unit
    ) {
        val children = current.listFiles()
            ?: throw IOException("Failed to list directory: ${current.absolutePath}")
        children
            .sortedWith(compareBy({ entrySortKey(it).first }, { entrySortKey(it).second }, { entrySortKey(it).third }))
            .forEach { f ->
                val relPath = relativeEntryPath(rootPath, f)
                if (relPath.isEmpty()) return@forEach
                if (f.isDirectory) {
                    ZipStored.putStoredDirectory(zip, relPath)
                    onEntry()
                    writeDirectoryStored(zip, counting, rootPath, f, onEntry)
                } else {
                    ZipStored.putStoredFile(zip, relPath, f, offsetOut = counting)
                    onEntry()
                }
            }
    }

    private fun writeDirectoryDeflated(
        zip: ZipOutputStream,
        rootPath: Path,
        current: File,
        onEntry: () -> Unit
    ) {
        val children = current.listFiles()
            ?: throw IOException("Failed to list directory: ${current.absolutePath}")
        children.sortedBy { it.name }.forEach { f ->
            val relPath = relativeEntryPath(rootPath, f)
            if (relPath.isEmpty()) return@forEach
            if (f.isDirectory) {
                val entry = ZipEntry("$relPath/")
                zip.putNextEntry(entry)
                zip.closeEntry()
                onEntry()
                writeDirectoryDeflated(zip, rootPath, f, onEntry)
            } else {
                val entry = ZipEntry(relPath)
                zip.putNextEntry(entry)
                f.inputStream().use { ins -> FileIo.copy(ins, zip) }
                zip.closeEntry()
                onEntry()
            }
        }
    }
}
