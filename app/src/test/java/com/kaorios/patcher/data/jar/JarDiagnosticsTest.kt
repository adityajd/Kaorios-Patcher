package com.kaorios.patcher.data.jar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class JarDiagnosticsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun inspectArchiveReportsDexStatsMarkersAlignmentAndElfPageSize() {
        val src = tmp.newFolder("jar-src")

        // Minimal synthetic DEX v039 with NTHooks marker.
        val dexBytes = ByteArray(256)
        "dex\n039\u0000".toByteArray(Charsets.US_ASCII).copyInto(dexBytes, 0)
        val db = ByteBuffer.wrap(dexBytes).order(ByteOrder.LITTLE_ENDIAN)
        db.putInt(80, 12)    // field_ids_size
        db.putInt(88, 345)   // method_ids_size
        db.putInt(96, 7)     // class_defs_size
        "Landroid/security/ntmanager/NTHooks;".toByteArray(Charsets.US_ASCII).copyInto(dexBytes, 120)
        File(src, "classes.dex").writeBytes(dexBytes)

        // Minimal synthetic ELF64 LE with one PT_LOAD p_align = 16384.
        val soDir = File(src, "lib/arm64-v8a").apply { mkdirs() }
        val soBytes = ByteArray(256)
        soBytes[0] = 0x7F
        soBytes[1] = 'E'.code.toByte()
        soBytes[2] = 'L'.code.toByte()
        soBytes[3] = 'F'.code.toByte()
        soBytes[4] = 2 // ELF64
        soBytes[5] = 1 // little endian
        val sb = ByteBuffer.wrap(soBytes).order(ByteOrder.LITTLE_ENDIAN)
        sb.putLong(32, 64L)  // e_phoff
        sb.putShort(54, 56)  // e_phentsize
        sb.putShort(56, 1)   // e_phnum
        sb.putInt(64, 1)     // PT_LOAD
        sb.putLong(64 + 48, 16384L) // p_align
        File(soDir, "libtest.so").writeBytes(soBytes)

        val outJar = File(tmp.root, "framework.jar")
        JarArchiver.pack(src, outJar, compress = false)

        val report = JarDiagnostics.inspectArchive(outJar, "framework test")
        assertNull(report.zipError)
        assertEquals(64, report.sha256.length)
        assertEquals(1, report.dexEntries.size)
        assertEquals(1, report.soEntries.size)

        val dex = report.dexEntries.single()
        assertEquals("classes.dex", dex.name)
        assertEquals("dex mod4 off=${dex.dataOffset}", 0, dex.mod4)
        assertEquals("039", dex.dexVersion)
        assertEquals(7, dex.classCount)
        assertEquals(345, dex.methodCount)
        assertEquals(12, dex.fieldCount)
        assertTrue(dex.markers.contains("NTHooks"))
        assertTrue(dex.markers.contains("ntmanager"))

        val so = report.soEntries.single()
        assertEquals(0, so.mod16384)
        assertEquals(64, so.elfBits)
        assertEquals(listOf(16384L), so.ptLoadAligns)

        // Ensure logging helper runs safely on plain JVM.
        JarDiagnostics.logInspection("Test", report)
        assertNotNull(report.fileName)
    }
}
