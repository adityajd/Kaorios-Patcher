package com.kaorios.patcher.domain.actions.scripts

import android.content.Context
import com.kaorios.patcher.data.dex.DexIo
import com.kaorios.patcher.data.dex.DexRedivision
import com.kaorios.patcher.data.log.LogSink
import com.kaorios.patcher.data.workspace.DexEditedStore
import com.kaorios.patcher.domain.actions.ActionScript
import com.kaorios.patcher.domain.actions.ScriptOp
import com.kaorios.patcher.domain.model.DexEditedEntry
import com.kaorios.patcher.util.FileIo
import java.io.File

/**
 * Script "Dex Redivision" — phân phối lại các thư mục classes trong workspace.
 *
 * Chạy sau khi các script khác hoàn tất (hoặc chạy độc lập trong workspace đã có sẵn).
 *
 * Với mỗi slot (framework, services, hoặc input):
 * - Tìm tất cả thư mục `classes[N]/` trong `*_dex_decomp/`.
 * - Gộp tất cả smali vào `classes/` tạm thời (bên trong thư mục ẩn .rediv_merge/).
 * - Redivide lại thành các thư mục classes, classes2, ... theo limit.
 * - Xóa thư mục tạm và các thư mục classesN cũ.
 * - Đánh dấu các dex đã thay đổi value=1.
 *
 * Lưu ý: Script này chỉ hoạt động khi workspace có cấu trúc `*_dex_decomp/`.
 */
object DexRedivisionScript : ActionScript {
    override val id = "dex_redivision"
    override val displayName = "Dex Redivision"
    override val workingDirName = "dex_redivision"

    /** Số method/field tối đa trong mỗi dex (giới hạn dex cổ điển). */
    const val DEFAULT_LIMIT = 64_000

    /**
     * Operations rỗng — script này thực hiện redivision ở cấp độ thư mục,
     * không tác động lên method cụ thể nào.
     */
    override val operations: List<ScriptOp> = emptyList()

    /**
     * Thực hiện redivision cho tất cả slots trong workspace.
     */
    override suspend fun afterCommit(
        ctx: Context,
        workDir: File,
        roots: List<File>,
        progress: (String) -> Unit
    ) {
        val limit = readRedivisionLimit(workDir) ?: DEFAULT_LIMIT

        progress("Starting Dex Redivision (limit=$limit)…")

        var totalRedivided = 0
        for (root in roots) {
            progress("Analyzing ${root.name}…")

            // 1) Find all classesN folders
            val classesDirs = root.listFiles()
                ?.filter { it.isDirectory && Regex("""^classes(\d*)$""").matches(it.name) }
                ?.sortedBy {
                    if (it.name == "classes") 0 else it.name.removePrefix("classes").toIntOrNull() ?: Int.MAX_VALUE
                }
                ?: emptyList()

            if (classesDirs.size <= 1) {
                LogSink.d("DexRedivision", "${root.name}: only ${classesDirs.size} classes dir(s) — skipped")
                continue
            }

            val totalFiles = classesDirs.sumOf { dir ->
                dir.walkTopDown().count { it.isFile && it.name.endsWith(".smali", ignoreCase = true) }
            }
            LogSink.i("DexRedivision", "${root.name}: ${classesDirs.size} dex dir(s), $totalFiles smali files")

            // 2) Create temporary merge dir
            val mergeDir = File(root, ".rediv_merge/classes").apply { deleteRecursively(); mkdirs() }

            // 3) Merge all smali into mergeDir
            var merged = 0
            for (classesDir in classesDirs) {
                progress("Merging ${classesDir.name}…")
                classesDir.walkTopDown()
                    .filter { it.isFile && it.name.endsWith(".smali", ignoreCase = true) }
                    .forEach { file ->
                        val rel = file.relativeTo(classesDir).path
                        val dest = File(mergeDir, rel)
                        dest.parentFile?.mkdirs()
                        file.copyTo(dest, overwrite = true)
                        merged++
                    }
            }
            LogSink.d("DexRedivision", "${root.name}: merged $merged smali files")

            // 4) Remove old classesN directories
            for (classesDir in classesDirs) {
                FileIo.deleteRecursively(classesDir)
            }

            // 5) Redivide merged smali
            val names = DexRedivision.redivide(root, ".rediv_merge/classes", limit) { stage, cur, total ->
                progress("[$stage] ${root.name} ($cur/$total)")
            }

            // 6) Clean up temp merge dir
            FileIo.deleteRecursively(File(root, ".rediv_merge"))

            // 7) Rewrite dex_edited.json cleanly with only the newly redivided dex folders
            val oldMap = DexEditedStore.read(root)
            val version = oldMap.values.maxOfOrNull { it.version } ?: DexIo.DEFAULT_DEX_VERSION
            val updatedMap = linkedMapOf<String, DexEditedEntry>()
            for (name in names) {
                updatedMap[name] = DexEditedEntry(value = 1, version = version)
            }
            DexEditedStore.write(root, updatedMap)

            totalRedivided += names.size
            LogSink.i("DexRedivision", "${root.name}: redivided → ${names.size} dex (${names.joinToString()})")
        }

        progress("Dex Redivision finished — $totalRedivided dex")
        LogSink.i("DexRedivision", "Completed: $totalRedivided dex across ${roots.size} root(s)")
    }

    /**
     * Đọc limit từ file config trong workDir.
     */
    private fun readRedivisionLimit(workDir: File): Int? {
        val configFile = File(workDir, "redivision_config.json")
        if (!configFile.exists()) return null
        return runCatching {
            configFile.readText().trim().toIntOrNull()
        }.getOrNull()
    }

    /**
     * Lưu limit vào config file để afterCommit có thể đọc.
     */
    fun saveRedivisionLimit(workDir: File, limit: Int) {
        val configFile = File(workDir, "redivision_config.json")
        configFile.writeText(limit.toString())
        LogSink.d("DexRedivision", "Saved limit=$limit to config")
    }
}
