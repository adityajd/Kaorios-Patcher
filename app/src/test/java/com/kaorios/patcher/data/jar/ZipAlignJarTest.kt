package com.kaorios.patcher.data.jar

import com.kaorios.patcher.domain.actions.KaoriosPayloadAssets
import com.kaorios.patcher.domain.usecase.BuildUseCase
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

class ZipAlignJarTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private data class RawEntry(
        val name: String,
        val flags: Int,
        val method: Int,
        val dataOffset: Long,
        val compressedSize: Long,
        val uncompressedSize: Long
    )

    private fun parseLocalHeaders(zipFile: File): List<RawEntry> {
        val bytes = zipFile.readBytes()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val entries = mutableListOf<RawEntry>()
        var pos = 0
        while (pos + 4 <= bytes.size && buf.getInt(pos) == 0x04034b50) {
            val flags = buf.getShort(pos + 6).toInt() and 0xFFFF
            val method = buf.getShort(pos + 8).toInt() and 0xFFFF
            val csize = buf.getInt(pos + 18).toLong() and 0xFFFFFFFFL
            val usize = buf.getInt(pos + 22).toLong() and 0xFFFFFFFFL
            val nameLen = buf.getShort(pos + 26).toInt() and 0xFFFF
            val extraLen = buf.getShort(pos + 28).toInt() and 0xFFFF
            val name = String(bytes, pos + 30, nameLen, Charsets.UTF_8)
            val dataOff = (pos + 30 + nameLen + extraLen).toLong()
            entries += RawEntry(name, flags, method, dataOff, csize, usize)
            pos = (dataOff + csize).toInt()
        }
        return entries
    }

    @Test
    fun jarArchiverPackAlignsDexTo4BytesSoTo16KbAndSortsDexNumerically() {
        val src = tmp.newFolder("fw_jar_decomp")
        // Create odd-sized entries before and between dex/so files to force alignment padding.
        File(src, "AndroidManifest.xml").writeBytes(ByteArray(13) { 0x41 })
        File(src, "classes.dex").writeBytes(ByteArray(101) { 1 })
        File(src, "classes2.dex").writeBytes(ByteArray(57) { 2 })
        File(src, "classes10.dex").writeBytes(ByteArray(33) { 10 })
        val nativeDir = File(src, "ntmanager/arm64-v8a").apply { mkdirs() }
        File(nativeDir, "libtest.so").writeBytes(ByteArray(211) { 7 })
        File(nativeDir, "libsecond.so").writeBytes(ByteArray(19) { 8 })
        val nestedDexDir = File(src, "ntmanager").apply { mkdirs() }
        File(nestedDexDir, "NTModernBridge.dex").writeBytes(ByteArray(43) { 9 })

        val outJar = File(tmp.root, "framework.jar")
        JarArchiver.pack(src, outJar, compress = false)

        val rawEntries = parseLocalHeaders(outJar)
        assertTrue("Expected entries in jar", rawEntries.isNotEmpty())

        val rootDexNames = rawEntries
            .map { it.name }
            .filter { Regex("""^classes\d*\.dex$""").matches(it) }
        assertEquals(listOf("classes.dex", "classes2.dex", "classes10.dex"), rootDexNames)

        for (e in rawEntries) {
            assertEquals("Entry ${e.name} must be STORED", 0, e.method)
            assertEquals("Entry ${e.name} must not set data descriptor flag", 0, e.flags and 0x8)
            assertEquals("Entry ${e.name} size mismatch", e.uncompressedSize, e.compressedSize)
            if (e.name.endsWith(".dex")) {
                assertEquals("DEX ${e.name} must be 4-byte aligned (off=${e.dataOffset})", 0L, e.dataOffset % 4L)
            }
            if (e.name.endsWith(".so")) {
                assertEquals("SO ${e.name} must be 16KB aligned (off=${e.dataOffset})", 0L, e.dataOffset % 16384L)
            }
        }

        // Verify ZipFile can read exact original payloads back.
        ZipFile(outJar).use { zf ->
            assertArrayEquals(ByteArray(101) { 1 }, zf.getInputStream(zf.getEntry("classes.dex")).readBytes())
            assertArrayEquals(ByteArray(33) { 10 }, zf.getInputStream(zf.getEntry("classes10.dex")).readBytes())
            assertArrayEquals(ByteArray(211) { 7 }, zf.getInputStream(zf.getEntry("ntmanager/arm64-v8a/libtest.so")).readBytes())
            assertArrayEquals(ByteArray(43) { 9 }, zf.getInputStream(zf.getEntry("ntmanager/NTModernBridge.dex")).readBytes())
        }
    }

    @Test
    fun writeModuleZipAlignsNativeLibrariesAndJars() {
        val outDir = tmp.newFolder("mod")
        val jar = File(outDir, "framework.jar").apply { writeBytes(ByteArray(73) { 0x5A }) }
        val zip = File(outDir, "module.zip")

        BuildUseCase.writeModuleZip(
            outZip = zip,
            newJars = listOf(jar),
            tag = KaoriosPayloadAssets.OFFLINE_TAG,
            readTemplateAsset = { name -> "tmpl:$name".toByteArray() },
            readNativeLibAsset = { rel -> ByteArray(137) { rel.length.toByte() } }
        )

        val entries = parseLocalHeaders(zip)
        for (e in entries) {
            assertEquals("Module entry ${e.name} must be STORED", 0, e.method)
            if (e.name.endsWith(".so")) {
                assertEquals("Module SO ${e.name} must be 16KB aligned (off=${e.dataOffset})", 0L, e.dataOffset % 16384L)
            }
        }
    }
}
