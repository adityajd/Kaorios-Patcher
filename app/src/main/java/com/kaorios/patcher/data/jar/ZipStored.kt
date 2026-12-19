package com.kaorios.patcher.data.jar

import com.kaorios.patcher.util.FileIo
import java.io.File
import java.io.FileInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Writes ZIP entries with method **STORED** (uncompressed) and optional Android zipalign
 * padding in the local file header `extra` field (`0xD935` TLV):
 * - `.dex` entries are aligned to 4 bytes (required for ART direct `mmap`).
 * - `.so` entries are aligned to 16384 bytes (satisfies both 4 KB and 16 KB page kernels).
 */
object ZipStored {

    private const val BUF = 256 * 1024
    private const val LOCAL_FILE_HEADER_FIXED_SIZE = 30L
    private const val ALIGN_DEX = 4
    private const val ALIGN_SO = 16384
    private const val ZIPALIGN_EXTRA_ID_LO: Byte = 0x35
    private const val ZIPALIGN_EXTRA_ID_HI: Byte = 0xD9.toByte()

    /** Tracks the exact number of bytes written to the underlying stream. */
    class CountingOutputStream(out: OutputStream) : FilterOutputStream(out) {
        var bytesWritten: Long = 0L
            private set

        override fun write(b: Int) {
            out.write(b)
            bytesWritten++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            bytesWritten += len
        }
    }

    internal fun alignmentForEntry(entryName: String): Int = when {
        entryName.endsWith(".dex", ignoreCase = true) -> ALIGN_DEX
        entryName.endsWith(".so", ignoreCase = true) -> ALIGN_SO
        else -> 1
    }

    /**
     * Builds a valid `0xD935` zipalign extra field so that
     * `(currentOffset + 30 + entryNameBytesLen + extra.size) % alignment == 0`.
     */
    internal fun buildAlignmentExtra(
        currentOffset: Long,
        entryNameBytesLen: Int,
        alignment: Int
    ): ByteArray? {
        if (alignment <= 1) return null
        val payloadOffset = currentOffset + LOCAL_FILE_HEADER_FIXED_SIZE + entryNameBytesLen
        val rem = (payloadOffset % alignment).toInt()
        if (rem == 0) return null
        var pad = alignment - rem
        // Extra field TLV header is 4 bytes (2-byte ID + 2-byte data length).
        if (pad < 4) pad += alignment
        val dataLen = pad - 4
        return ByteArray(pad).apply {
            this[0] = ZIPALIGN_EXTRA_ID_LO
            this[1] = ZIPALIGN_EXTRA_ID_HI
            this[2] = (dataLen and 0xFF).toByte()
            this[3] = ((dataLen ushr 8) and 0xFF).toByte()
        }
    }

    private fun prepareEntry(
        entryName: String,
        size: Long,
        crcVal: Long,
        lastModified: Long,
        offsetOut: CountingOutputStream?
    ): ZipEntry {
        val normalized = entryName.replace('\\', '/')
        val alignment = alignmentForEntry(normalized)
        val extraBytes = if (offsetOut != null && alignment > 1) {
            val nameLen = normalized.toByteArray(Charsets.UTF_8).size
            buildAlignmentExtra(offsetOut.bytesWritten, nameLen, alignment)
        } else {
            null
        }
        return ZipEntry(normalized).apply {
            method = ZipEntry.STORED
            this.size = size
            compressedSize = size
            crc = crcVal
            if (lastModified > 0L) time = lastModified
            if (extraBytes != null) extra = extraBytes
        }
    }

    /** CRC32 and file size (two-pass read: hash first, then stream bytes). */
    fun crc32AndSize(file: File): Pair<Long, Long> {
        val crc = CRC32()
        var size = 0L
        FileInputStream(file).use { ins ->
            val buf = ByteArray(BUF)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                crc.update(buf, 0, n)
                size += n
            }
        }
        return crc.value to size
    }

    fun putStoredFile(
        zip: ZipOutputStream,
        entryName: String,
        file: File,
        lastModified: Long = file.lastModified(),
        offsetOut: CountingOutputStream? = null
    ) {
        val (crcVal, size) = crc32AndSize(file)
        val entry = prepareEntry(entryName, size, crcVal, lastModified, offsetOut)
        zip.putNextEntry(entry)
        FileInputStream(file).use { ins -> FileIo.copy(ins, zip) }
        zip.closeEntry()
    }

    /** Writes a STORED entry via two-pass streaming (no full-entry byte array allocation). */
    fun putStoredStream(
        zip: ZipOutputStream,
        entryName: String,
        lastModified: Long,
        offsetOut: CountingOutputStream? = null,
        maxBytes: Long = Long.MAX_VALUE,
        openStream: () -> InputStream
    ) {
        val crc = CRC32()
        var size = 0L
        openStream().use { ins ->
            val buf = ByteArray(BUF)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                size += n
                require(size <= maxBytes) { "Entry $entryName exceeds max size $maxBytes bytes" }
                crc.update(buf, 0, n)
            }
        }
        val entry = prepareEntry(entryName, size, crc.value, lastModified, offsetOut)
        zip.putNextEntry(entry)
        var written = 0L
        openStream().use { ins ->
            val buf = ByteArray(BUF)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                written += n
                require(written <= maxBytes && written <= size) {
                    "Entry $entryName changed size while streaming"
                }
                zip.write(buf, 0, n)
            }
        }
        require(written == size) { "Entry $entryName truncated while streaming ($written != $size)" }
        zip.closeEntry()
    }

    fun putStoredDirectory(zip: ZipOutputStream, entryName: String) {
        val name = entryName.replace('\\', '/').let { if (it.endsWith("/")) it else "$it/" }
        val entry = ZipEntry(name).apply {
            method = ZipEntry.STORED
            size = 0
            compressedSize = 0
            crc = 0
        }
        zip.putNextEntry(entry)
        zip.closeEntry()
    }

    /** Writes a STORED entry from an in-memory byte array. */
    fun putStoredBytes(
        zip: ZipOutputStream,
        entryName: String,
        data: ByteArray,
        lastModified: Long = System.currentTimeMillis(),
        offsetOut: CountingOutputStream? = null
    ) {
        val crc32 = CRC32()
        crc32.update(data)
        val entry = prepareEntry(entryName, data.size.toLong(), crc32.value, lastModified, offsetOut)
        zip.putNextEntry(entry)
        zip.write(data)
        zip.closeEntry()
    }
}
