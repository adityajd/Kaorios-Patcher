package com.kaorios.patcher.data.jar

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class JarArchiverTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun createZip(dest: File, entries: List<Pair<String, ByteArray?>>) {
        ZipOutputStream(FileOutputStream(dest)).use { zip ->
            for ((name, bytes) in entries) {
                val entry = ZipEntry(name)
                zip.putNextEntry(entry)
                if (bytes != null) {
                    zip.write(bytes)
                }
                zip.closeEntry()
            }
        }
    }

    private fun createDirAlias(link: File, target: File) {
        try {
            Files.createSymbolicLink(link.toPath(), target.toPath())
            return
        } catch (_: Throwable) {
            // Fall back to Windows directory junction when symlink privileges are unavailable.
        }
        val proc = ProcessBuilder("cmd", "/c", "mklink", "/J", link.absolutePath, target.absolutePath)
            .redirectErrorStream(true)
            .start()
        val output = proc.inputStream.bufferedReader().readText()
        val exit = proc.waitFor()
        check(exit == 0) {
            "Failed to create directory alias ${link.absolutePath} -> ${target.absolutePath}: $output"
        }
    }

    private fun deleteDirAlias(link: File) {
        val path = link.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(path)) return
        if (runCatching { Files.deleteIfExists(path) }.getOrDefault(false)) return
        if (System.getProperty("os.name").lowercase().contains("win")) {
            ProcessBuilder("cmd", "/c", "rmdir", link.absolutePath)
                .redirectErrorStream(true)
                .start()
                .waitFor()
        }
    }

    @Test
    fun extractSucceedsWhenOutDirHasSymlinkAncestor() {
        val realBase = tmp.newFolder("data_data")
        val aliasBase = File(tmp.root, "data_user_0")
        createDirAlias(aliasBase, realBase)
        try {
            assertNotEquals(
                "Expected symlink/junction ancestor to diverge between absolute and canonical paths",
                aliasBase.toPath().toAbsolutePath().normalize(),
                aliasBase.canonicalFile.toPath().normalize()
            )
            val manifestBytes = "Manifest-Version: 1.0\r\n".toByteArray(Charsets.UTF_8)
            val dexBytes = byteArrayOf(0x64, 0x65, 0x78, 0x0A, 0x30, 0x33, 0x39, 0x00)
            val jar = File(tmp.root, "framework.jar")
            createZip(
                jar,
                listOf(
                    "META-INF/" to null,
                    "META-INF/MANIFEST.MF" to manifestBytes,
                    "classes.dex" to dexBytes
                )
            )

            val relOut = "com.kaorios.patcher/files/kaorios_work/framework_jar_decomp"
            val outViaAlias = File(aliasBase, relOut)
            val outViaReal = File(realBase, relOut)

            val count = JarArchiver.extract(jar, outViaAlias)

            assertEquals(3, count)
            assertTrue(File(outViaAlias, "META-INF").isDirectory)
            assertArrayEquals(manifestBytes, File(outViaAlias, "META-INF/MANIFEST.MF").readBytes())
            assertArrayEquals(dexBytes, File(outViaAlias, "classes.dex").readBytes())
            assertArrayEquals(manifestBytes, File(outViaReal, "META-INF/MANIFEST.MF").readBytes())
            assertArrayEquals(dexBytes, File(outViaReal, "classes.dex").readBytes())
        } finally {
            deleteDirAlias(aliasBase)
        }
    }

    @Test
    fun extractRejectsZipSlipEntries() {
        val outDir = tmp.newFolder("out")
        val escaped = File(tmp.root, "escape.txt")
        val zip = File(tmp.root, "slip.jar")
        createZip(zip, listOf("../escape.txt" to "boom".toByteArray(Charsets.UTF_8)))

        try {
            JarArchiver.extract(zip, outDir)
            fail("Expected SecurityException for zip-slip entry")
        } catch (_: SecurityException) {
            // Expected
        }
        assertFalse("Zip-slip file must not be created outside outDir", escaped.exists())
    }

    @Test
    fun extractRejectsInternalSymlinkInsideOutDir() {
        val outDir = tmp.newFolder("out")
        val outsideDir = tmp.newFolder("outside")
        val metaInfLink = File(outDir, "META-INF")
        createDirAlias(metaInfLink, outsideDir)
        try {
            val zip = File(tmp.root, "internal_link.jar")
            createZip(
                zip,
                listOf(
                    "META-INF/" to null,
                    "META-INF/MANIFEST.MF" to "evil".toByteArray(Charsets.UTF_8)
                )
            )

            try {
                JarArchiver.extract(zip, outDir)
                fail("Expected SecurityException for internal symlink/junction inside outDir")
            } catch (_: SecurityException) {
                // Expected
            }
            assertFalse(
                "Must not write through internal symlink/junction into outsideDir",
                File(outsideDir, "MANIFEST.MF").exists()
            )
        } finally {
            deleteDirAlias(metaInfLink)
        }
    }

    @Test
    fun extractAndPackRoundTripWithMetaInf() {
        val src = tmp.newFolder("src")
        val metaInf = File(src, "META-INF").apply { mkdirs() }
        val manifestBytes = "Manifest-Version: 1.0\r\nCreated-By: test\r\n".toByteArray(Charsets.UTF_8)
        val dexBytes = ByteArray(128) { it.toByte() }
        File(metaInf, "MANIFEST.MF").writeBytes(manifestBytes)
        File(src, "classes.dex").writeBytes(dexBytes)

        val jar = File(tmp.root, "roundtrip.jar")
        JarArchiver.pack(src, jar, compress = false)

        val extracted = tmp.newFolder("extracted")
        val count = JarArchiver.extract(jar, extracted)
        assertTrue(count >= 3)
        assertTrue(File(extracted, "META-INF").isDirectory)
        assertArrayEquals(manifestBytes, File(extracted, "META-INF/MANIFEST.MF").readBytes())
        assertArrayEquals(dexBytes, File(extracted, "classes.dex").readBytes())
    }
}
