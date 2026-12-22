package com.kaorios.patcher.domain.actions.scripts

import android.content.Context
import com.kaorios.patcher.data.log.LogSink
import com.kaorios.patcher.data.workspace.DexEditedStore
import com.kaorios.patcher.domain.actions.ActionScript
import com.kaorios.patcher.domain.actions.ActionState
import com.kaorios.patcher.domain.actions.ClassesCleanup
import com.kaorios.patcher.domain.actions.KaoriosPayloadAssets
import com.kaorios.patcher.domain.actions.PatchMode
import com.kaorios.patcher.domain.actions.ScriptOp
import com.kaorios.patcher.domain.actions.SmaliEngine
import com.kaorios.patcher.domain.actions.Toolbox206Config
import com.kaorios.patcher.domain.actions.smali.PayloadAbiVerifier
import com.kaorios.patcher.domain.actions.smali.TargetPatcher
import com.kaorios.patcher.domain.actions.smali.TargetStatus
import com.kaorios.patcher.domain.actions.smali.TreeVerifier
import com.kaorios.patcher.domain.usecase.ImportDexUseCase
import com.kaorios.patcher.util.FileIo
import java.io.File

/**
 * KaoriosToolbox 2.0.6+ (Offline) — chèn đầy đủ các hook Android 13–17 gọi sang
 * `Landroid/security/kaorios/KaoriosHook;` và import `classes.dex` tích hợp sẵn trong APK
 * (không cần tải qua GitHub / Internet).
 */
object KaoriosToolbox206Script : ActionScript {
    override val id = "kaoriostoolbox_206"
    override val displayName = "KaoriosToolbox 2.0.6+ (Offline)"
    override val workingDirName = "kaoriostoolbox_206"

    const val REPO_OWNER = "hzzmonetvn"
    const val REPO_NAME = "Kaorios-Toolbox"
    private val STALE_KAORIOS_FOLDERS = setOf("kaorios", "kousei")

    /**
     * Removes any previously imported `kaorios`/`kousei` folders across all roots and
     * prunes empty `classesN` directories so older manually imported DEX files cannot
     * shadow the newly imported offline `classes.dex` at runtime.
     */
    internal fun pruneStaleKaoriosFolders(roots: List<File>): Pair<Int, Int> {
        var deletedFolders = 0
        for (root in roots) {
            val classesDirs = root.listFiles()
                ?.filter { it.isDirectory && it.name.startsWith("classes", ignoreCase = true) }
                ?: continue
            for (cd in classesDirs) {
                val victims = cd.walkTopDown()
                    .filter { it.isDirectory && it.name in STALE_KAORIOS_FOLDERS }
                    .toList()
                if (victims.isEmpty()) continue
                victims.forEach { v ->
                    FileIo.deleteRecursively(v)
                    deletedFolders++
                    LogSink.d("Actions", "Toolbox dex: removed stale folder ${v.absolutePath}")
                }
                DexEditedStore.setEditedFlag(root, cd.name, 1)
            }
        }
        val prunedDirs = ClassesCleanup.pruneEmpty(roots)
        return deletedFolders to prunedDirs
    }

    override val operations: List<ScriptOp> = listOf(
        hookOp("framework/ActivityThread", "ActivityThread.smali"),
        hookOp("services/ComputerEngine", "ComputerEngine.smali"),
        hookOp("services/SystemServer", "SystemServer.smali"),
        hookOp("services/AppsFilterBase", "AppsFilterBase.smali"),
        hookOp("services/AccessibilityManagerService", "AccessibilityManagerService.smali"),
        hookOp("framework/Instrumentation", "Instrumentation.smali"),
        hookOp("framework/ApplicationPackageManager", "ApplicationPackageManager.smali"),
        hookOp("framework/Settings\$NameValueCache", "Settings\$NameValueCache.smali"),
        hookOp("framework/KeyStoreSecurityLevel", "KeyStoreSecurityLevel.smali"),
        hookOp("framework/KeyStore2", "KeyStore2.smali"),
        hookOp("framework/ContentProvider\$Transport", "ContentProvider\$Transport.smali"),
        hookOp("framework/AndroidKeyStoreSpi", "AndroidKeyStoreSpi.smali"),
        hookOp("framework/AndroidKeyStoreKeyPairGeneratorSpi", "AndroidKeyStoreKeyPairGeneratorSpi.smali")
    )

    /**
     * Mỗi op patch trọn 1 file qua [TargetPatcher] (port của `apply_target_patch`).
     * `optional = true`: ROM có thể chỉ có framework hoặc chỉ có services — thiếu file
     * thì bỏ qua op thay vì rollback cả script.
     */
    private fun hookOp(key: String, filename: String): ScriptOp {
        val owner = TargetPatcher.TARGETS.getValue(filename)
        return ScriptOp(
            key = key,
            classDescriptor = owner,
            methodSignature = "",
            checkBannedWords = false,
            optional = true,
            patchMode = PatchMode.ORIGINAL,
            fileTransform = { content ->
                val result = TargetPatcher.apply(filename, content, update = false)
                when (result.status) {
                    TargetStatus.PATCHED, TargetStatus.ALREADY_PATCHED -> result.content
                    TargetStatus.NOT_TARGET -> error("$filename is not in the patch target list")
                    else -> error("$filename: ${result.status} — ${result.error}")
                }
            }
        )
    }

    private val REQUIRED_KEYSTORE2_TARGETS = listOf(
        "KeyStoreSecurityLevel.smali",
        "KeyStore2.smali"
    )

    internal fun verifyStagedAndPayload(
        staged: File,
        stagedNames: Set<String>,
        payloadRoot: File,
        hasFrameworkRoot: Boolean,
        hasServicesRoot: Boolean
    ): Int {
        val abiCalls = PayloadAbiVerifier.verifyCalls(staged, payloadRoot)
        TreeVerifier.verifyPayload(payloadRoot)

        if (hasFrameworkRoot) {
            TreeVerifier.verifyFramework(staged, requireCallee = false, requireAdvancedPolicy = false)
            val missingKs = REQUIRED_KEYSTORE2_TARGETS.filter { it !in stagedNames }
            require(missingKs.isEmpty()) {
                "Framework missing mandatory Keystore2 hook target(s): $missingKs"
            }
        }
        if (hasServicesRoot) {
            require("ComputerEngine.smali" in stagedNames) {
                "Services missing mandatory hook target: ComputerEngine.smali"
            }
            require("SystemServer.smali" in stagedNames) {
                "Services missing mandatory hook target: SystemServer.smali"
            }
            TreeVerifier.verifyServices(staged)
            TreeVerifier.verifySystemServer(staged)
        }
        return abiCalls
    }

    /**
     * Sau khi commit OK: import payload `classes.dex` nhúng sẵn vào `framework_dex_decomp`
     * như 1 classesN mới và verify đầy đủ payload + caller hook.
     */
    override suspend fun afterCommit(
        ctx: Context,
        workDir: File,
        roots: List<File>,
        progress: (String) -> Unit
    ) {
        val frameworkRoot = roots.firstOrNull { it.name.startsWith("framework") }
        if (frameworkRoot == null) {
            LogSink.w("Actions", "Toolbox dex: no framework root — skipping import")
            return
        }
        val tag = Toolbox206Config.currentTag.ifBlank { KaoriosPayloadAssets.OFFLINE_TAG }
        progress("Extracting offline dex payload ($tag)…")
        LogSink.detail("Actions", "Toolbox offline dex · $tag")

        val dexFile = KaoriosPayloadAssets.extractPayloadDex(ctx, File(workDir, ".payload_cache"))

        val (deletedFolders, prunedDirs) = pruneStaleKaoriosFolders(roots)
        if (deletedFolders > 0 || prunedDirs > 0) {
            LogSink.detail("Actions", "Toolbox dex: pruned $deletedFolders stale kaorios/kousei folder(s), $prunedDirs empty classesN dir(s)")
            progress("Removed $deletedFolders stale Kaorios folder(s) before import…")
        }

        progress("Importing Toolbox dex into ${frameworkRoot.name}…")
        val imported = ImportDexUseCase(ctx).invoke(frameworkRoot, dexFile, ownsFile = false)
        LogSink.detail("Actions", "Toolbox dex import OK → $imported")

        val payloadRoot = File(frameworkRoot, imported)
        val hasServicesRoot = roots.any { it.name.startsWith("services") }
        val (staged, stagedNames) = stageCallers(roots)
        try {
            val missingOptional = TargetPatcher.TARGETS.keys.filter { it !in stagedNames }
            if (missingOptional.isNotEmpty()) {
                LogSink.w("Actions", "Toolbox targets absent from workspace: ${missingOptional.joinToString()}")
            }
            val abiCalls = verifyStagedAndPayload(
                staged = staged,
                stagedNames = stagedNames,
                payloadRoot = payloadRoot,
                hasFrameworkRoot = true,
                hasServicesRoot = hasServicesRoot
            )
            LogSink.detail("Actions", "payload ABI PASS · $abiCalls call(s) across ${stagedNames.size} target(s)")
            LogSink.detail("Actions", "framework + payload verifier PASS (core + Keystore2 + AdvancedPolicy)")
            if (hasServicesRoot) {
                LogSink.detail("Actions", "services + SystemServer verifier PASS")
            }
        } finally {
            staged.deleteRecursively()
        }

        ActionState.setScriptTag(workDir, ActionState.SCRIPT_ID_TOOLBOX_206, tag)
        progress("Offline Toolbox dex imported → $imported ($tag)")
    }

    /**
     * Gom các file mục tiêu đã patch vào một thư mục tạm, giữ nguyên relative path —
     * tương ứng `staged_root` của `process_files` bên Python. Nhờ vậy verifier chỉ nhìn
     * thấy caller, không quét lẫn payload vừa import.
     *
     * Trả kèm tập tên file đã stage — đây là `processed_filenames` mà
     * `run_directory_verifiers` dùng làm cổng, không phải đường dẫn phẳng.
     */
    private fun stageCallers(roots: List<File>): Pair<File, Set<String>> {
        val staged = kotlin.io.path.createTempDirectory("kaorios-preflight-").toFile()
        val names = mutableSetOf<String>()
        for ((filename, desc) in TargetPatcher.TARGETS) {
            val source = SmaliEngine.findAllForClass(roots, desc).firstOrNull() ?: continue
            val root = roots.firstOrNull { source.startsWith(it) } ?: roots.first()
            val rel = source.relativeTo(root).path
            val dest = File(staged, rel).apply { parentFile?.mkdirs() }
            source.copyTo(dest, overwrite = true)
            names += filename
        }
        return staged to names
    }
}
