package com.kaorios.patcher.domain.actions

import android.content.Context
import com.kaorios.patcher.data.log.LogSink
import com.kaorios.patcher.data.workspace.DexEditedStore
import com.kaorios.patcher.domain.model.DexEditedEntry
import com.kaorios.patcher.util.FileIo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files

/**
 * Chạy 1 ActionScript với cơ chế snapshot → patch → commit/rollback.
 *
 * 1. Tạo thư mục `<workDir>/<script.workingDirName>/`.
 * 2. Với mỗi op: locate file → copy vào snapshot dir giữ nguyên relative path → khởi tạo entry.json
 *    với key = 0.
 * 3. Chạy transform trên bản snapshot. Gặp lỗi → set entry[key] = 1 (không bỏ dở các op khác).
 * 4. Cuối script: nếu có entry nào = 1 → xoá snapshot dir (rollback toàn bộ, KHÔNG commit).
 *    Nếu tất cả = 0 → ghi atomic snapshot files đè file gốc + cập nhật `dex_edited.json`
 *    (rollback toàn bộ nếu commit lỗi) → xoá snapshot dir trong `finally`.
 */
class ActionRunner(
    private val ctx: Context,
    private val workDir: File,
    private val roots: List<File>,
    private val patchMode: PatchMode = PatchMode.ALL
) {
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    data class RunResult(
        val scriptId: String,
        val ok: Boolean,
        val entries: Map<String, Int>,
        val error: String? = null
    )

    suspend fun run(script: ActionScript, progress: (String) -> Unit): RunResult =
        withContext(Dispatchers.IO) {
            val snapshotDir = File(workDir, script.workingDirName)
            val workCanonical = workDir.canonicalFile.toPath().normalize()
            val snapCanonical = snapshotDir.canonicalFile.toPath().normalize()
            require(snapCanonical.startsWith(workCanonical) && snapCanonical != workCanonical) {
                "Unsafe snapshot directory: ${script.workingDirName}"
            }
            FileIo.deleteRecursively(snapshotDir)
            FileIo.ensureDir(snapshotDir)

            try {
                LogSink.section("Actions", script.id)
                LogSink.d("Actions", "snapshot dir: ${snapshotDir.absolutePath}")

                val entry = linkedMapOf<String, Int>()
                script.operations.forEach { entry[it.key] = 0 }
                writeEntry(snapshotDir, entry)

                // Script chỉ có hook chạy ở mode 2/3 sẽ lọc sạch operation → không được coi là
                // thành công rồi chạy afterCommit (import dex mà chẳng patch gì).
                val ops = script.operations.filter { patchMode.includes(it.patchMode) }
                if (script.operations.isNotEmpty() && ops.isEmpty()) {
                    LogSink.w("Actions", "SKIP · ${script.id} — no operation matches $patchMode")
                    return@withContext RunResult(
                        scriptId = script.id,
                        ok = false,
                        entries = entry,
                        error = "Script ${script.id} has no operations for $patchMode mode"
                    )
                }

                val snapshotMap = mutableMapOf<String, SnapshotFile>() // opKey → snapshot info

                // Pass 1: copy file + init entry
                for (op in ops) {
                    progress("[${script.id}] preparing ${op.key}")
                    try {
                        val matches = SmaliEngine.findAllForClass(roots, op.classDescriptor)
                        // Fail-closed: same class in multiple classesN is ambiguous.
                        check(matches.size <= 1) {
                            "Unsupported layout: ambiguous duplicate target filenames (${op.classDescriptor})"
                        }
                        val srcFile = matches.firstOrNull()
                        if (srcFile == null) {
                            if (op.optional) {
                                LogSink.d("Actions", "prep SKIP · ${op.key} (missing ${op.classDescriptor})")
                                continue
                            }
                            throw IllegalStateException("Target file not found for ${op.classDescriptor}")
                        }
                        check(!Files.isSymbolicLink(srcFile.toPath())) {
                            "Unsupported layout: symbolic-link target (${srcFile.name})"
                        }
                        val rel = srcFile.relativeTo(workDir).path.replace('\\', '/')
                        val snapFile = File(snapshotDir, rel)
                        snapFile.parentFile?.let(FileIo::ensureDir)
                        val origBytes = srcFile.readBytes()
                        FileIo.writeBytesAtomically(snapFile, origBytes)
                        snapshotMap[op.key] = SnapshotFile(srcFile, snapFile, rel, origBytes)
                        LogSink.d("Actions", "prep copy: ${srcFile.name} ← $rel")
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        LogSink.e("Actions", "prep FAIL · ${op.key}", e)
                        entry[op.key] = 1
                    }
                }
                writeEntry(snapshotDir, entry)
                val prepOk = snapshotMap.size
                val prepFail = entry.values.count { it == 1 }
                LogSink.detail("Actions", "prep · $prepOk file(s) ready" + if (prepFail > 0) ", $prepFail failed" else "")

                // Pass 2: patch từng op
                for (op in ops) {
                    if (entry[op.key] == 1) {
                        LogSink.w("Actions", "patch SKIP · ${op.key} (prep failed)")
                        continue
                    }
                    val snap = snapshotMap[op.key] ?: run {
                        if (op.optional) {
                            LogSink.d("Actions", "patch SKIP · ${op.key} (target file missing)")
                            entry[op.key] = 0
                        } else {
                            entry[op.key] = 1
                        }
                        continue
                    }
                    progress("[${script.id}] patch ${op.key}")
                    val opStart = System.currentTimeMillis()
                    val beforeBytes = snap.snapFile.readBytes()
                    try {
                        val applied = applyOp(op, snap.snapFile)
                        val dt = System.currentTimeMillis() - opStart
                        if (applied) {
                            val afterBytes = snap.snapFile.readBytes()
                            val afterText = afterBytes.toString(Charsets.UTF_8)
                            val delta = afterBytes.size - beforeBytes.size
                            val state = if (delta == 0 && afterBytes.contentEquals(beforeBytes)) {
                                "UNCHANGED"
                            } else {
                                "MODIFIED"
                            }
                            val khCount = countOccurrences(afterText, "KaoriosHook")
                            val ntCount = countOccurrences(afterText, "NTHooks")
                            val ntNote = if (ntCount > 0) " NTHooks=$ntCount!" else ""
                            LogSink.detail(
                                "Actions",
                                "patch OK ($state) · ${op.key} file=${snap.relPath} delta=${if (delta >= 0) "+$delta" else "$delta"}B KaoriosHook=$khCount$ntNote (${dt}ms)"
                            )
                        } else {
                            LogSink.d("Actions", "patch SKIP · ${op.key} (optional method missing, ${dt}ms)")
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        val dt = System.currentTimeMillis() - opStart
                        LogSink.e("Actions", "patch FAIL · ${op.key} class=${op.classDescriptor} sig=${op.methodSignature} file=${snap.relPath} (${dt}ms): ${e.message}", e)
                        entry[op.key] = 1
                    }
                }
                writeEntry(snapshotDir, entry)

                val hasError = entry.values.any { it == 1 }
                if (hasError) {
                    val failed = entry.filterValues { it == 1 }.keys.joinToString(", ")
                    LogSink.w("Actions", "ROLLBACK · ${script.id} — failed: $failed")
                    return@withContext RunResult(
                        scriptId = script.id,
                        ok = false,
                        entries = entry,
                        error = "Rolled back due to failed op(s): $failed"
                    )
                }

                // Commit: fail-closed if any target changed between preflight and commit.
                val changedDuringPreflight = snapshotMap.values.filter {
                    !it.originalFile.isFile || !it.originalFile.readBytes().contentEquals(it.originalBytes)
                }
                if (changedDuringPreflight.isNotEmpty()) {
                    val names = changedDuringPreflight.joinToString { it.originalFile.name }
                    LogSink.w("Actions", "ROLLBACK · ${script.id} — target changed during preflight: $names")
                    return@withContext RunResult(
                        scriptId = script.id,
                        ok = false,
                        entries = entry,
                        error = "Target changed during preflight; no files written: $names"
                    )
                }

                progress("[${script.id}] commit ${snapshotMap.size} file(s)")
                val seenTargets = mutableSetOf<File>()
                val pendingCommits = mutableListOf<PendingCommit>()
                for (snap in snapshotMap.values) {
                    if (!seenTargets.add(snap.originalFile)) continue
                    val newBytes = snap.snapFile.readBytes()
                    if (newBytes.contentEquals(snap.originalBytes)) continue
                    pendingCommits.add(
                        PendingCommit(
                            originalFile = snap.originalFile,
                            originalBytes = snap.originalBytes,
                            newBytes = newBytes,
                            relPath = snap.relPath,
                            dexContext = resolveDexContext(snap.originalFile)
                        )
                    )
                }

                val touchedByRoot = pendingCommits
                    .mapNotNull { it.dexContext }
                    .groupBy({ it.first }, { it.second })
                    .mapValues { (_, dexNames) -> dexNames.toSet() }

                // Validate dex_edited.json and snapshot prior entries BEFORE writing any target file.
                val previousEntries = LinkedHashMap<File, Map<String, DexEditedEntry?>>()
                try {
                    for ((root, dexNames) in touchedByRoot) {
                        val existingMap = DexEditedStore.read(root)
                        previousEntries[root] = dexNames.associateWith { existingMap[it] }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    LogSink.e("Actions", "commit ABORT (dex_edited.json invalid) · ${script.id}", e)
                    return@withContext RunResult(
                        scriptId = script.id,
                        ok = false,
                        entries = entry,
                        error = "Commit aborted; dex_edited.json invalid: ${e.message}"
                    )
                }

                val committedFiles = mutableListOf<PendingCommit>()
                val updatedRoots = mutableListOf<File>()
                try {
                    for (pc in pendingCommits) {
                        FileIo.writeBytesAtomically(pc.originalFile, pc.newBytes)
                        committedFiles.add(pc)
                    }
                    for ((root, dexNames) in touchedByRoot) {
                        DexEditedStore.update(root) { map ->
                            for (dexName in dexNames) {
                                val existing = map[dexName] ?: DexEditedEntry()
                                map[dexName] = existing.copy(value = 1)
                            }
                        }
                        updatedRoots.add(root)
                    }
                } catch (t: Throwable) {
                    for (pc in committedFiles.asReversed()) {
                        runCatching { FileIo.writeBytesAtomically(pc.originalFile, pc.originalBytes) }
                            .onFailure { LogSink.e("Actions", "rollback failed for ${pc.relPath}", it) }
                    }
                    for (root in updatedRoots.asReversed()) {
                        val prev = previousEntries[root] ?: continue
                        runCatching {
                            DexEditedStore.update(root) { map ->
                                for ((dexName, oldEntry) in prev) {
                                    if (oldEntry == null) map.remove(dexName) else map[dexName] = oldEntry
                                }
                            }
                        }.onFailure { LogSink.e("Actions", "dex_edited rollback failed for ${root.name}", it) }
                    }
                    if (t is CancellationException || t is Error) throw t
                    LogSink.e("Actions", "commit FAILED & rolled back · ${script.id}", t)
                    return@withContext RunResult(
                        scriptId = script.id,
                        ok = false,
                        entries = entry,
                        error = "Commit failed and rolled back: ${t.message}"
                    )
                }

                val dirtySummary = touchedByRoot.entries.joinToString { (root, dexNames) ->
                    dexNames.joinToString { "${root.name}/$it" }
                }
                LogSink.detail("Actions", "commit · ${pendingCommits.size} file(s) modified → mark dirty: $dirtySummary")
                if (pendingCommits.isNotEmpty()) {
                    LogSink.d("Actions", "  modified files: ${pendingCommits.joinToString { it.relPath }}")
                }

                // Snapshot dir no longer needed before afterCommit.
                runCatching { FileIo.deleteRecursively(snapshotDir) }
                    .onFailure { LogSink.w("Actions", "Failed to clean snapshotDir: ${it.message}") }

                // afterCommit: chạy các bước post-process (download, xóa folder theo tên, ...).
                // Lỗi trong đây không rollback (file gốc đã replace) — chỉ mark ok = false + ghi error.
                try {
                    val acStart = System.currentTimeMillis()
                    LogSink.section("Actions", "${script.id} · afterCommit")
                    script.afterCommit(ctx, workDir, roots) { stage ->
                        LogSink.detail("Actions", stage)
                        progress("[${script.id}] $stage")
                    }
                    LogSink.section("Actions", "${script.id} · done (${System.currentTimeMillis() - acStart}ms)")
                    RunResult(script.id, ok = true, entries = entry)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    LogSink.e("Actions", "afterCommit FAILED · ${script.id}", e)
                    RunResult(
                        scriptId = script.id,
                        ok = false,
                        entries = entry,
                        error = "Post-commit failed: ${e.message}"
                    )
                }
            } finally {
                runCatching { FileIo.deleteRecursively(snapshotDir) }
                    .onFailure { LogSink.w("Actions", "Failed to clean snapshotDir in finally: ${it.message}") }
            }
        }

    private fun countOccurrences(haystack: String, needle: String): Int {
        var count = 0
        var idx = 0
        while (true) {
            val found = haystack.indexOf(needle, idx)
            if (found < 0) return count
            count++
            idx = found + needle.length
        }
    }

    private fun applyOp(op: ScriptOp, snapshotFile: File): Boolean {
        if (op.fileTransform != null) {
            val transformed = op.fileTransform.invoke(snapshotFile.readText(Charsets.UTF_8))
            FileIo.writeTextAtomically(snapshotFile, transformed)
            return true
        }
        val slice = when (val anchor = op.methodAnchorLineContains) {
            null -> SmaliEngine.extractMethod(snapshotFile, op.methodSignature)
                ?: if (op.optional) return false
                else error("Method `${op.methodSignature}` not found in ${snapshotFile.name}")
            else -> SmaliEngine.extractMethodContainingLine(snapshotFile, anchor)
                ?: if (op.optional) return false
                else error("Method containing `$anchor` not found in ${snapshotFile.name}")
        }
        val mut = SmaliEngine.toMutable(slice)
        if (op.checkBannedWords) {
            val bad = SmaliEngine.findBannedKeyword(mut)
            if (bad != null) error("Forbidden keyword `$bad` found in method body — skipped.")
        }
        op.transform(mut)
        SmaliEngine.writeMethodBack(slice, mut)
        return true
    }

    /** Đi ngược từ file smali tới thư mục cha của classesN, trả (rootDecomp, dexName). */
    private fun resolveDexContext(f: File): Pair<File, String>? {
        var cur: File? = f.parentFile
        while (cur != null) {
            val parent = cur.parentFile ?: return null
            if (parent.name.endsWith("_dex_decomp")) return parent to cur.name
            cur = parent
        }
        return null
    }

    private fun writeEntry(dir: File, entries: Map<String, Int>) {
        FileIo.writeTextAtomically(File(dir, "entry.json"), json.encodeToString(entries))
    }

    private data class SnapshotFile(
        val originalFile: File,
        val snapFile: File,
        val relPath: String,
        /** Nội dung gốc lúc preflight — dùng để phát hiện file bị sửa giữa chừng. */
        val originalBytes: ByteArray
    )

    private data class PendingCommit(
        val originalFile: File,
        val originalBytes: ByteArray,
        val newBytes: ByteArray,
        val relPath: String,
        val dexContext: Pair<File, String>?
    )
}
