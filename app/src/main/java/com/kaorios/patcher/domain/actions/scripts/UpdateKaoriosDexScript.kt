package com.kaorios.patcher.domain.actions.scripts

import android.content.Context
import com.kaorios.patcher.data.log.LogSink
import com.kaorios.patcher.data.workspace.DexEditedStore
import com.kaorios.patcher.domain.actions.ActionScript
import com.kaorios.patcher.domain.actions.ActionState
import com.kaorios.patcher.domain.actions.ClassesCleanup
import com.kaorios.patcher.domain.actions.KaoriosPayloadAssets
import com.kaorios.patcher.domain.actions.ScriptOp
import com.kaorios.patcher.domain.actions.UpdateKaoriosDexConfig
import com.kaorios.patcher.domain.usecase.ImportDexUseCase
import com.kaorios.patcher.util.FileIo
import java.io.File

/**
 * Script "Update Kaorios Dex" — chỉ chạy được trên framework đã vá KaoriosToolbox 2.0.6+.
 *
 * Luồng:
 * 1. Quét tất cả `classesN/` của mọi root, xóa các thư mục có tên **khớp chính xác** `kaorios`
 *    hoặc `kousei` (gỡ sạch dex KaoriosToolbox cũ trong workspace).
 * 2. Sau cleanup, classesN nào không còn smali nào → loại khỏi workspace + dex_edited.json
 *    (tránh build dex rỗng).
 * 3. Tải dex KaoriosToolbox version mới (tag user nhập, đã validate trước) từ GitHub release
 *    và import vào `framework_dex_decomp` như 1 classesN mới.
 * 4. Lưu tag dùng vào ActionState để Build module pick đúng zip module.
 *
 * Không patch method nào → [operations] rỗng. Toàn bộ công việc thực hiện trong [afterCommit].
 */
object UpdateKaoriosDexScript : ActionScript {
    override val id = ActionState.SCRIPT_ID_UPDATE_KAORIOS_DEX
    override val displayName = "Update Kaorios Dex"
    override val workingDirName = "update_kaorios_dex"

    // Cùng repo với KaoriosToolbox.
    const val REPO_OWNER = KaoriosToolbox206Script.REPO_OWNER
    const val REPO_NAME = KaoriosToolbox206Script.REPO_NAME

    /** Tên thư mục cần xóa (exact, case-sensitive) trong tất cả classesN. */
    private val FORBIDDEN_FOLDER_NAMES = setOf("kaorios", "kousei")

    override val operations: List<ScriptOp> = emptyList()

    override suspend fun afterCommit(
        ctx: Context,
        workDir: File,
        roots: List<File>,
        progress: (String) -> Unit
    ) {
        val frameworkRoot = roots.firstOrNull { it.name.startsWith("framework") }
            ?: error("Update Kaorios Dex requires framework root in workspace")
        val tag = UpdateKaoriosDexConfig.currentTag.ifBlank { KaoriosPayloadAssets.OFFLINE_TAG }
        progress("Extracting offline dex payload ($tag)…")
        LogSink.detail("UpdateKaoriosDex", "offline dex · $tag")

        val dexFile = KaoriosPayloadAssets.extractPayloadDex(ctx, File(workDir, ".payload_cache"))

        // Step 1: remove old kaorios/kousei folders across all classesN
        progress("Removing old kaorios/kousei folders…")
        var totalDeleted = 0
        for (root in roots) {
            val classesDirs = root.listFiles()
                ?.filter { it.isDirectory && it.name.startsWith("classes", ignoreCase = true) }
                ?: continue
            for (cd in classesDirs) {
                val victims = cd.walkTopDown()
                    .filter { it.isDirectory && it.name in FORBIDDEN_FOLDER_NAMES }
                    .toList()
                if (victims.isEmpty()) continue
                victims.forEach { v ->
                    FileIo.deleteRecursively(v)
                    totalDeleted++
                    LogSink.d("UpdateKaoriosDex", "deleted folder: ${v.absolutePath}")
                }
                DexEditedStore.setEditedFlag(root, cd.name, 1)
            }
        }
        progress("Removed $totalDeleted folder(s)")
        LogSink.detail("UpdateKaoriosDex", "deleted $totalDeleted folder(s) named kaorios/kousei")

        // Step 2: prune empty classesN
        progress("Pruning empty classesN folders…")
        val pruned = ClassesCleanup.pruneEmpty(roots)
        if (pruned > 0) {
            progress("Pruned $pruned empty classesN folder(s) from workspace")
            LogSink.detail("UpdateKaoriosDex", "pruned $pruned empty classesN dir(s)")
        }

        // Step 3: import new dex into framework
        progress("Importing dex into ${frameworkRoot.name}…")
        val imported = ImportDexUseCase(ctx).invoke(frameworkRoot, dexFile, ownsFile = false)
        LogSink.detail("UpdateKaoriosDex", "import OK → $imported")

        // Save tag in ActionState so Build module picks matching metadata
        ActionState.setScriptTag(workDir, ActionState.SCRIPT_ID_UPDATE_KAORIOS_DEX, tag)
        progress("Update Kaorios Dex complete → $imported (tag $tag recorded)")
    }
}
