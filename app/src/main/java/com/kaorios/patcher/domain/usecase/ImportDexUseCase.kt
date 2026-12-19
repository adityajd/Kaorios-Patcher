package com.kaorios.patcher.domain.usecase

import android.content.Context
import android.net.Uri
import com.kaorios.patcher.data.dex.Baksmali
import com.kaorios.patcher.data.dex.DexIo
import com.kaorios.patcher.data.log.LogSink
import com.kaorios.patcher.data.workspace.DexEditedStore
import com.kaorios.patcher.domain.model.DexEditedEntry
import com.kaorios.patcher.util.FileIo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * Import 1 file .dex từ SAF vào workspace:
 *   1. Copy uri → file tạm.
 *   2. Xác định tên `classesN` tiếp theo (chưa tồn tại) trong [targetRoot].
 *   3. Baksmali → `targetRoot/<classesN>/` (giữ PayloadAbiVerifier và smali browser/editor).
 *   4. Nếu tồn tại thư mục anh em `<logical>_jar_decomp`, copy nguyên bản byte-identical
 *      sang `<logical>_jar_decomp/<classesN>.dex` và ghi `value = 0` trong `dex_edited.json`
 *      để BuildUseCase nhúng trực tiếp không round-trip baksmali+smali; nếu không có thì giữ
 *      fallback `value = 1`.
 *
 * @return tên classesN đã tạo.
 */
class ImportDexUseCase(private val ctx: Context) {

    internal companion object {
        private val CLASSES_DIR_RE = Regex("^classes(\\d*)$", RegexOption.IGNORE_CASE)

        internal fun resolveSiblingJarDecompDir(targetRoot: File): File? {
            if (!targetRoot.name.endsWith("_dex_decomp")) return null
            val parent = targetRoot.parentFile ?: return null
            val sibling = File(parent, targetRoot.name.removeSuffix("_dex_decomp") + "_jar_decomp")
            return sibling.takeIf { it.isDirectory }
        }

        internal suspend fun importFromFile(
            targetRoot: File,
            dexFile: File,
            ownsFile: Boolean = false
        ): String = withContext(Dispatchers.IO) {
            FileIo.ensureDir(targetRoot)
            LogSink.i("ImportDex", "Importing ${dexFile.absolutePath} into ${targetRoot.name}")
            var createdDir: File? = null
            var createdDexFile: File? = null
            try {
                val dexBytes = DexIo.read(dexFile)
                val loaded = DexIo.load(dexBytes)
                // Fail closed before extracting if dex_edited.json is corrupt or unreadable.
                DexEditedStore.read(targetRoot)
                val nextName = nextClassesName(targetRoot)
                val outDir = FileIo.ensureDir(File(targetRoot, nextName))
                createdDir = outDir
                LogSink.i("ImportDex", "Baksmali -> ${outDir.absolutePath} (v${loaded.version})")

                val count = Baksmali.decompile(loaded, outDir)
                LogSink.i("ImportDex", "Extracted $count classes into $nextName")

                val jarDecompDir = resolveSiblingJarDecompDir(targetRoot)
                val editedValue = if (jarDecompDir != null) {
                    val destDex = File(jarDecompDir, "$nextName.dex")
                    FileIo.writeBytesAtomically(destDex, dexBytes)
                    createdDexFile = destDex
                    LogSink.i(
                        "ImportDex",
                        "Preserved verbatim DEX -> ${destDex.absolutePath} (${dexBytes.size}B, v${loaded.version})"
                    )
                    0
                } else {
                    1
                }

                DexEditedStore.putEntry(
                    targetRoot,
                    nextName,
                    DexEditedEntry(value = editedValue, version = loaded.version)
                )
                createdDir = null
                createdDexFile = null
                LogSink.i("ImportDex", "Recorded $nextName (value=$editedValue, v${loaded.version})")
                nextName
            } catch (t: Throwable) {
                createdDexFile?.let { file ->
                    runCatching { Files.deleteIfExists(file.toPath()) }
                        .onFailure { LogSink.w("ImportDex", "Failed to roll back ${file.absolutePath}: ${it.message}") }
                }
                createdDir?.let { dir ->
                    runCatching { FileIo.deleteRecursively(dir) }
                        .onFailure { LogSink.w("ImportDex", "Failed to roll back ${dir.absolutePath}: ${it.message}") }
                }
                throw t
            } finally {
                if (ownsFile && dexFile.exists()) dexFile.delete()
            }
        }

        /** classes, classes2, classes3, … — trả về tên chưa tồn tại. */
        internal fun nextClassesName(root: File): String {
            val children = root.listFiles()
                ?: throw IOException("Failed to list directory: ${root.absolutePath}")
            val existing = children
                .filter { it.isDirectory && CLASSES_DIR_RE.matches(it.name) }
                .map { it.name.lowercase() }
                .toSet()
            if ("classes" !in existing) return "classes"
            var i = 2
            while ("classes$i" in existing) i++
            return "classes$i"
        }
    }

    /** Import từ SAF URI — copy uri vào temp trước. */
    suspend operator fun invoke(targetRoot: File, uri: Uri): String = withContext(Dispatchers.IO) {
        val tmp = File.createTempFile("kaorios_import_", ".dex", ctx.cacheDir)
        try {
            FileIo.copyUriToFile(ctx.contentResolver, uri, tmp)
            LogSink.i("ImportDex", "Copied URI $uri -> ${tmp.absolutePath} (${tmp.length()}B)")
            invoke(targetRoot, tmp, /*ownsFile=*/true)
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    /**
     * Import từ 1 file .dex có sẵn trên filesystem (đã cache trước).
     * Nếu [ownsFile] = true, caller không cần xóa (use case tự delete sau decompile).
     */
    suspend operator fun invoke(
        targetRoot: File,
        dexFile: File,
        ownsFile: Boolean = false
    ): String = importFromFile(targetRoot, dexFile, ownsFile)
}
