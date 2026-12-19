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

            // 1) Find all classesN folders (fail closed if directory listing fails)
            val entries = root.listFiles()
                ?: error("DexRedivision: failed to list directory ${root.absolutePath}")
            val classesDirs = entries
                .filter { it.isDirectory && Regex("""^classes(\d*)$""").matches(it.name) }
                .sortedBy {
                    if (it.name == "classes") 1 else it.name.removePrefix("classes").toIntOrNull() ?: Int.MAX_VALUE
                }

            if (classesDirs.size <= 1) {
                LogSink.d("DexRedivision", "${root.name}: only ${classesDirs.size} classes dir(s) — skipped")
                continue
            }

            val totalFiles = classesDirs.sumOf { dir ->
                dir.walkTopDown().count { it.isFile && it.name.endsWith(".smali", ignoreCase = true) }
            }
            if (totalFiles == 0) {
                LogSink.w("DexRedivision", "${root.name}: no .smali files found — skipping without deleting classes dirs")
                continue
            }
            LogSink.i("DexRedivision", "${root.name}: ${classesDirs.size} dex dir(s), $totalFiles smali files")

            // 2) Stage merged smali and redivide inside a temp dir BEFORE touching originals.
            val stageRoot = File(root, ".rediv_stage")
            val backupRoot = File(root, ".rediv_backup")
            FileIo.deleteRecursively(stageRoot)
            FileIo.deleteRecursively(backupRoot)
            val mergeDir = File(stageRoot, "merged").apply {
                check(mkdirs()) { "DexRedivision: cannot create staging dir ${absolutePath}" }
            }

            val names: List<String>
            try {
                // 3) Merge preserving multidex order (classes.dex wins over classes2.dex, etc.).
                var merged = 0
                var skippedDuplicates = 0
                for (classesDir in classesDirs) {
                    progress("Merging ${classesDir.name}…")
                    classesDir.walkTopDown()
                        .filter { it.isFile && it.name.endsWith(".smali", ignoreCase = true) }
                        .forEach { file ->
                            val rel = file.relativeTo(classesDir).path
                            val dest = File(mergeDir, rel)
                            if (dest.exists()) {
                                skippedDuplicates++
                                return@forEach
                            }
                            dest.parentFile?.mkdirs()
                            file.copyTo(dest, overwrite = false)
                            merged++
                        }
                }
                check(merged > 0) { "DexRedivision: staged 0 smali files for ${root.name}" }
                LogSink.d(
                    "DexRedivision",
                    "${root.name}: merged $merged smali files (skipped $skippedDuplicates lower-precedence duplicate(s))"
                )

                // 4) Redivide inside stageRoot while originals stay completely intact.
                names = DexRedivision.redivide(stageRoot, "merged", limit) { stage, cur, total ->
                    progress("[$stage] ${root.name} ($cur/$total)")
                }
                check(names.isNotEmpty() && names.all { File(stageRoot, it).isDirectory }) {
                    "DexRedivision: staged redivision produced incomplete output for ${root.name}"
                }

                // 5) Move originals to backup, then install staged buckets with rollback on error.
                check(backupRoot.mkdirs()) { "DexRedivision: cannot create backup dir ${backupRoot.absolutePath}" }
                val backedUp = mutableListOf<Pair<File, File>>()
                val installed = mutableListOf<File>()
                try {
                    for (classesDir in classesDirs) {
                        val bak = File(backupRoot, classesDir.name)
                        moveDirOrCopy(classesDir, bak)
                        backedUp += classesDir to bak
                    }
                    for (name in names) {
                        val stagedDir = File(stageRoot, name)
                        val targetDir = File(root, name)
                        moveDirOrCopy(stagedDir, targetDir)
                        installed += targetDir
                    }
                } catch (t: Throwable) {
                    for (dir in installed.asReversed()) {
                        FileIo.deleteRecursively(dir)
                    }
                    for ((orig, bak) in backedUp.asReversed()) {
                        if (bak.exists() && !orig.exists()) {
                            runCatching { moveDirOrCopy(bak, orig) }
                        }
                    }
                    throw t
                }
            } finally {
                FileIo.deleteRecursively(stageRoot)
                FileIo.deleteRecursively(backupRoot)
            }

            // 6) Rewrite dex_edited.json cleanly with only the newly redivided dex folders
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

    private fun moveDirOrCopy(src: File, dest: File) {
        if (src.renameTo(dest)) return
        check(src.copyRecursively(dest, overwrite = true)) {
            "DexRedivision: failed to copy ${src.absolutePath} to ${dest.absolutePath}"
        }
        FileIo.deleteRecursively(src)
    }

    /**
     * Đọc limit từ file config trong workDir.
     */
    private fun readRedivisionLimit(workDir: File): Int? {
        val configFile = File(workDir, "redivision_config.json")
        if (!configFile.exists()) return null
        return runCatching {
            configFile.readText().trim().toIntOrNull()?.takeIf { it > 0 }
        }.getOrNull()
    }

    /**
     * Lưu limit vào config file để afterCommit có thể đọc.
     */
    fun saveRedivisionLimit(workDir: File, limit: Int) {
        require(limit > 0) { "DexRedivision limit must be positive: $limit" }
        val configFile = File(workDir, "redivision_config.json")
        configFile.writeText(limit.toString())
        LogSink.d("DexRedivision", "Saved limit=$limit to config")
    }
}
