package com.kaorios.patcher.domain.actions.scripts

import android.content.Context
import com.kaorios.patcher.data.log.LogSink
import com.kaorios.patcher.data.workspace.DexEditedStore
import com.kaorios.patcher.domain.actions.ActionScript
import com.kaorios.patcher.domain.actions.ClassesCleanup
import com.kaorios.patcher.domain.actions.ScriptOp
import com.kaorios.patcher.domain.actions.SmaliEngine
import com.kaorios.patcher.domain.actions.smali.ProjectRyuRemover
import com.kaorios.patcher.util.FileIo
import java.io.File

/**
 * Script "Remove Aosp/Custom rom Hooks" — xoá các hook có sẵn trong ROM nguồn, giúp các script
 * khác không bị block bởi check từ cấm.
 *
 * Không check banned keywords vì mục đích chính là GỠ hook.
 */
object RemoveHooksScript : ActionScript {
    override val id = "remove_hooks"
    override val displayName = "Remove Aosp/Custom rom Hooks"
    override val workingDirName = "remove_hooks"

    override val operations: List<ScriptOp> = listOf(
        // Op 1: AndroidKeyStoreSpi.engineGetCertificateChain — chỉ xoá block #Start/#End KaoriosHook
        // hoặc invoke hook đã biết ở phần đầu (trước getKeyMetadata). Tuyệt đối không xoá code stock.
        ScriptOp(
            key = "framework/AndroidKeyStoreSpi.engineGetCertificateChain#headHook",
            classDescriptor = "Landroid/security/keystore2/AndroidKeyStoreSpi;",
            methodSignature = "engineGetCertificateChain(Ljava/lang/String;)[Ljava/security/cert/Certificate;",
            checkBannedWords = false,
            optional = true
        ) { m ->
            val beforeIdx = m.body.indexOfFirst {
                "Landroid/security/keystore2/AndroidKeyStoreSpi;->getKeyMetadata(Ljava/lang/String;)Landroid/system/keystore2/KeyEntryResponse;" in it
            }
            val endExclusive = if (beforeIdx >= 0) beforeIdx else m.body.size
            SmaliEngine.removeRecognizedHooksInRange(m, 0, endExclusive)
        },

        // Op 2: AndroidKeyStoreSpi.engineGetCertificateChain — chỉ xoá block #Start/#End KaoriosHook
        // hoặc invoke hook đã biết giữa aput-object (đỉnh chain) và return-object cùng mảng.
        ScriptOp(
            key = "framework/AndroidKeyStoreSpi.engineGetCertificateChain#tailHook",
            classDescriptor = "Landroid/security/keystore2/AndroidKeyStoreSpi;",
            methodSignature = "engineGetCertificateChain(Ljava/lang/String;)[Ljava/security/cert/Certificate;",
            checkBannedWords = false,
            optional = true
        ) { m ->
            SmaliEngine.removeHookBetweenCertificateChainAputAndReturn(m)
        },

        // Op 3: KeyStore2.getKeyEntry — chỉ xoá block #Start/#End KaoriosHook hoặc invoke hook đã biết
        // ở phần đầu (trước new-instance Lambda nếu có). Giữ nguyên noteDiskRead, .annotation, label, catch.
        ScriptOp(
            key = "framework/KeyStore2.getKeyEntry#headHook",
            classDescriptor = "Landroid/security/KeyStore2;",
            methodSignature = "getKeyEntry(Landroid/system/keystore2/KeyDescriptor;)Landroid/system/keystore2/KeyEntryResponse;",
            checkBannedWords = false,
            optional = true
        ) { m ->
            val beforeIdx = m.body.indexOfFirst {
                "new-instance" in it && "Landroid/security/KeyStore2\$\$ExternalSyntheticLambda" in it
            }
            val endExclusive = if (beforeIdx >= 0) beforeIdx else m.body.size
            SmaliEngine.removeRecognizedHooksInRange(m, 0, endExclusive)
        },

        // Op 4: KeyStore2.getKeyEntry — chỉ xoá block #Start/#End KaoriosHook hoặc invoke hook đã biết
        // sau check-cast KeyEntryResponse cuối cùng và trước return-object cuối cùng.
        // Không bao giờ xoá tuỳ tiện catch handler, label hay invoke stock.
        ScriptOp(
            key = "framework/KeyStore2.getKeyEntry#tailHook",
            classDescriptor = "Landroid/security/KeyStore2;",
            methodSignature = "getKeyEntry(Landroid/system/keystore2/KeyDescriptor;)Landroid/system/keystore2/KeyEntryResponse;",
            checkBannedWords = false,
            optional = true
        ) { m ->
            val checkCastIdx = m.body.indexOfLast {
                Regex("""^\s*check-cast\s+[vp]\d+,\s*Landroid/system/keystore2/KeyEntryResponse;\s*$""").matches(it)
            }
            if (checkCastIdx < 0) return@ScriptOp
            val retIdx = m.body.indexOfLast {
                Regex("""^\s*return-object\s+[vp]\d+\s*$""").matches(it)
            }
            if (retIdx < 0 || retIdx <= checkCastIdx + 1) return@ScriptOp
            SmaliEngine.removeRecognizedHooksInRange(m, checkCastIdx + 1, retIdx)
        },

        // === KaoriosToolbox 1.0.9 Hook Removal ===

        // Op 5: ApplicationPackageManager.hasSystemFeature(String) — thay thế toàn bộ body nếu có hook kaorios
        ScriptOp(
            key = "framework/ApplicationPackageManager.hasSystemFeature_string",
            classDescriptor = "Landroid/app/ApplicationPackageManager;",
            methodSignature = "hasSystemFeature(Ljava/lang/String;)Z",
            checkBannedWords = false,
            optional = true
        ) { m ->
            if (!SmaliEngine.bodyContainsKaorios(m)) return@ScriptOp
            SmaliEngine.replaceBodyWithHasSystemFeatureWrapper(m)
        },

        // Op 6: ApplicationPackageManager.hasSystemFeature(String, I) — xóa block KaoriFeatureOverrides nếu có
        ScriptOp(
            key = "framework/ApplicationPackageManager.hasSystemFeature_string_int",
            classDescriptor = "Landroid/app/ApplicationPackageManager;",
            methodSignature = "hasSystemFeature(Ljava/lang/String;I)Z",
            checkBannedWords = false,
            optional = true
        ) { m ->
            if (!SmaliEngine.bodyContainsKaorios(m)) return@ScriptOp
            SmaliEngine.removeKaoriFeatureOverridesBlock(m)
        },

        // Op 7: Instrumentation.newApplication(Class, Context) — xóa dòng KaoriProps nếu có (Toolbox 1.0.9).
        ScriptOp(
            key = "framework/Instrumentation.newApplication_ClassContext#KaoriProps",
            classDescriptor = "Landroid/app/Instrumentation;",
            methodSignature = "newApplication(Ljava/lang/Class;Landroid/content/Context;)Landroid/app/Application;",
            checkBannedWords = false,
            optional = true
        ) { m ->
            SmaliEngine.removeKaoriPropsInvokeLines(m)
        },

        // Op 8: Instrumentation.newApplication(ClassLoader, String, Context) — xóa dòng KaoriProps nếu có.
        ScriptOp(
            key = "framework/Instrumentation.newApplication_LoaderStringContext#KaoriProps",
            classDescriptor = "Landroid/app/Instrumentation;",
            methodSignature = "newApplication(Ljava/lang/ClassLoader;Ljava/lang/String;Landroid/content/Context;)Landroid/app/Application;",
            checkBannedWords = false,
            optional = true
        ) { m ->
            SmaliEngine.removeKaoriPropsInvokeLines(m)
        },

        // Op 9: Instrumentation.newApplication(Class, Context) — gỡ các void invoke NTManager/NexAlloy/PifEarlyInit.
        ScriptOp(
            key = "framework/Instrumentation.newApplication_ClassContext#ntmanager",
            classDescriptor = "Landroid/app/Instrumentation;",
            methodSignature = "newApplication(Ljava/lang/Class;Landroid/content/Context;)Landroid/app/Application;",
            checkBannedWords = false,
            optional = true
        ) { m ->
            SmaliEngine.removeRecognizedHooksInRange(
                m,
                hookInvokeRe = NTMANAGER_INIT_VOID_HOOK_RE
            )
        },

        // Op 10: Instrumentation.newApplication(ClassLoader, String, Context) — gỡ các void invoke NTManager/NexAlloy/PifEarlyInit.
        ScriptOp(
            key = "framework/Instrumentation.newApplication_LoaderStringContext#ntmanager",
            classDescriptor = "Landroid/app/Instrumentation;",
            methodSignature = "newApplication(Ljava/lang/ClassLoader;Ljava/lang/String;Landroid/content/Context;)Landroid/app/Application;",
            checkBannedWords = false,
            optional = true
        ) { m ->
            SmaliEngine.removeRecognizedHooksInRange(
                m,
                hookInvokeRe = NTMANAGER_INIT_VOID_HOOK_RE
            )
        }
    )

    private val NTMANAGER_INIT_VOID_HOOK_RE = Regex(
        """^\s*invoke-static(?:/range)?\s+\{[^}]*\},\s*Landroid/security/ntmanager/(?:NTHooks;->initContext|NexAlloyRuntime;->initBeforeApplication|PifEarlyInit;->init)\(Landroid/content/Context;\)V\s*$"""
    )

    /** Danh sách tên thư mục (exact, case-sensitive) cần xóa để loại bỏ hook bên trong. */
    private val FORBIDDEN_FOLDER_NAMES = setOf("kaorios", "kousei")

    /**
     * Sau khi commit các chỉnh sửa method: quét tất cả `classesN/` của mọi root,
     * xóa toàn bộ thư mục có tên **khớp chính xác** `kaorios` hoặc `kousei` (`KaoriosA`,
     * `kouseiB` không bị xóa). Đánh dấu dex chứa các folder bị xóa là cần build lại.
     */
    override suspend fun afterCommit(
        ctx: Context,
        workDir: File,
        roots: List<File>,
        progress: (String) -> Unit
    ) {
        progress("Scanning forbidden package folders…")
        var totalDeleted = 0
        for (root in roots) {
            val classesDirs = root.listFiles()
                ?.filter { it.isDirectory && it.name.startsWith("classes", ignoreCase = true) }
                ?: continue
            for (cd in classesDirs) {
                val victims = cd.walkTopDown()
                    .filter { it.isDirectory && it.name in FORBIDDEN_FOLDER_NAMES }
                    .toList() // materialize before deleting to avoid ConcurrentModification
                if (victims.isEmpty()) continue
                victims.forEach { v ->
                    val before = totalDeleted
                    FileIo.deleteRecursively(v)
                    totalDeleted++
                    LogSink.d("RemoveHooks", "deleted folder: ${v.absolutePath}")
                    if (before + 1 != totalDeleted) { /* keep counter active */ }
                }
                DexEditedStore.setEditedFlag(root, cd.name, 1)
            }
        }
        progress("Removed $totalDeleted forbidden folder(s)")
        if (totalDeleted > 0) {
            LogSink.detail("RemoveHooks", "removed $totalDeleted forbidden folder(s)")
        }

        progress("Removing ProjectRYU wrappers/hooks…")
        val ryu = ProjectRyuRemover.cleanupRoots(roots) { msg ->
            LogSink.detail("RemoveHooks", msg)
        }
        if (ryu.modifiedFiles > 0 || ryu.deletedItems > 0) {
            progress("ProjectRYU: unwrapped ${ryu.unwrappedMethods} method(s), removed ${ryu.strippedCalls} call(s), deleted ${ryu.deletedItems} item(s)")
        }

        progress("Pruning empty classesN folders…")
        val pruned = ClassesCleanup.pruneEmpty(roots)
        if (pruned > 0) {
            progress("Pruned $pruned empty classesN folder(s) from workspace")
            LogSink.detail("RemoveHooks", "pruned $pruned empty classesN dir(s)")
        }
    }
}
