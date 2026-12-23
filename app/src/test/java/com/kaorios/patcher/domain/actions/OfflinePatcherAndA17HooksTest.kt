package com.kaorios.patcher.domain.actions

import com.kaorios.patcher.domain.actions.scripts.DisableSecureFlagScript
import com.kaorios.patcher.domain.actions.scripts.HideDevOptionsScript
import com.kaorios.patcher.domain.actions.scripts.RemoveInvokeCustomScript
import com.kaorios.patcher.domain.actions.smali.AccessibilityManagerServicePatch
import com.kaorios.patcher.domain.actions.smali.AppPkgManagerPatch
import com.kaorios.patcher.domain.actions.smali.AppsFilterBasePatch
import com.kaorios.patcher.domain.actions.smali.ComputerEnginePatch
import com.kaorios.patcher.domain.actions.smali.ContentProviderTransportPatch
import com.kaorios.patcher.domain.actions.smali.KeyStore2Patch
import com.kaorios.patcher.domain.actions.smali.KeyStoreSecurityLevelPatch
import com.kaorios.patcher.domain.actions.smali.KeystorePatch
import com.kaorios.patcher.domain.actions.smali.NameValueCachePatch
import com.kaorios.patcher.domain.actions.smali.SmaliOps
import com.kaorios.patcher.domain.actions.smali.TargetPatcher
import com.kaorios.patcher.domain.actions.smali.TargetStatus
import com.kaorios.patcher.domain.usecase.BuildUseCase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile

class OfflinePatcherAndA17HooksTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun bundledOfflinePayloadAssetsExistAndAreValid() {
        val assetRoot = listOf(
            File("src/main/assets/kaorios-payload"),
            File("app/src/main/assets/kaorios-payload")
        ).firstOrNull { it.isDirectory }
        requireNotNull(assetRoot) { "kaorios-payload asset directory not found" }

        val dex = File(assetRoot, "classes.dex")
        assertTrue("Bundled classes.dex must exist and be non-empty", dex.isFile && dex.length() > 1000L)
        val magic = ByteArray(4)
        dex.inputStream().use { it.read(magic) }
        assertEquals("dex\n", String(magic, Charsets.US_ASCII))

        for (rel in KaoriosPayloadAssets.NATIVE_LIB_RELATIVE_PATHS) {
            val lib = File(assetRoot, rel)
            assertTrue("Missing native payload lib: $rel", lib.isFile && lib.length() > 10_000L)
        }
        assertFalse(
            "Redundant libkaoripif_diagnostic.so (arm64) must not be bundled",
            File(assetRoot, "system/lib64/libkaoripif_diagnostic.so").exists()
        )
        assertFalse(
            "Redundant libkaoripif_diagnostic.so (arm32) must not be bundled",
            File(assetRoot, "system/lib/libkaoripif_diagnostic.so").exists()
        )
    }

    @Test
    fun buildModuleZipIncludesTemplateJarsAndAllNativeLibs() {
        val outDir = tmp.newFolder("module-out")
        val fakeJar = File(outDir, "framework.jar").apply { writeText("jar-bytes") }
        val zipFile = File(outDir, "module.zip")

        BuildUseCase.writeModuleZip(
            outZip = zipFile,
            newJars = listOf(fakeJar),
            tag = KaoriosPayloadAssets.OFFLINE_TAG,
            readTemplateAsset = { name -> "template:$name".toByteArray() },
            readNativeLibAsset = { rel -> "so:$rel".toByteArray() }
        )

        ZipFile(zipFile).use { zf ->
            assertTrue(zf.getEntry("module.prop") != null)
            assertTrue(zf.getEntry("customize.sh") != null)
            assertTrue(zf.getEntry("system/framework/framework.jar") != null)
            for (rel in KaoriosPayloadAssets.NATIVE_LIB_RELATIVE_PATHS) {
                assertTrue("Module zip missing $rel", zf.getEntry(rel) != null)
            }
            assertFalse(
                "Module zip must not contain redundant arm64 libkaoripif_diagnostic.so",
                zf.getEntry("system/lib64/libkaoripif_diagnostic.so") != null
            )
            assertFalse(
                "Module zip must not contain redundant arm32 libkaoripif_diagnostic.so",
                zf.getEntry("system/lib/libkaoripif_diagnostic.so") != null
            )
            val propText = zf.getInputStream(zf.getEntry("module.prop")).readBytes().toString(Charsets.UTF_8)
            assertTrue(propText.contains("version=2.0.6.4"))
            assertTrue(propText.contains("versionCode=2064"))
        }
    }

    @Test
    fun keyStoreSecurityLevelAndKeyStore2PatchersWorkIdempotently() {
        val kslSmali = """
            .class public Landroid/security/KeyStoreSecurityLevel;
            .super Ljava/lang/Object;

            # direct methods
            .method public constructor <init>(Landroid/system/keystore2/IKeystoreSecurityLevel;)V
                .locals 0
                invoke-direct {p0}, Ljava/lang/Object;-><init>()V
                return-void
            .end method

            # virtual methods
            .method public generateKey(Landroid/system/keystore2/KeyDescriptor;Landroid/system/keystore2/KeyDescriptor;Ljava/util/Collection;I[B)Landroid/system/keystore2/KeyMetadata;
                .locals 1
                const/4 v0, 0x0
                return-object v0
            .end method
        """.trimIndent() + "\n"

        val r1 = TargetPatcher.apply("KeyStoreSecurityLevel.smali", kslSmali)
        assertEquals(r1.error, TargetStatus.PATCHED, r1.status)
        assertTrue(r1.content.contains("mSecurityLevelInt:I"))
        assertTrue(r1.content.contains(".method public setSecurityLevelInt(I)V"))
        assertFalse(r1.content.contains("blacklist setSecurityLevelInt"))
        assertTrue(r1.content.contains("KaoriosHook;->maybeGenerateKey"))
        assertTrue(r1.content.contains("KaoriosHook;->postGenerateKey"))

        val r2 = TargetPatcher.apply("KeyStoreSecurityLevel.smali", r1.content)
        assertEquals(TargetStatus.ALREADY_PATCHED, r2.status)

        val ks2Smali = """
            .class public Landroid/security/KeyStore2;
            .super Ljava/lang/Object;

            .method public getKeyEntry(Landroid/system/keystore2/KeyDescriptor;)Landroid/system/keystore2/KeyEntryResponse;
                .locals 1
                const/4 v0, 0x0
                return-object v0
            .end method

            .method public deleteKey(Landroid/system/keystore2/KeyDescriptor;)V
                .locals 0
                return-void
            .end method

            .method private static synthetic lambda${'$'}getSecurityLevel(I)Landroid/security/KeyStoreSecurityLevel;
                .locals 1
                new-instance v0, Landroid/security/KeyStoreSecurityLevel;
                invoke-direct {v0}, Landroid/security/KeyStoreSecurityLevel;-><init>()V
                return-object v0
            .end method
        """.trimIndent() + "\n"

        val ksR1 = TargetPatcher.apply("KeyStore2.smali", ks2Smali)
        assertEquals(ksR1.error, TargetStatus.PATCHED, ksR1.status)
        assertTrue(ksR1.content.contains("KaoriosHook;->preGetKeyEntry"))
        assertTrue(ksR1.content.contains("KaoriosHook;->postGetKeyEntry"))
        assertTrue(ksR1.content.contains("KaoriosHook;->deleteKeyIfVirtual"))
        assertTrue(ksR1.content.contains("setSecurityLevelInt(I)V"))

        val ksR2 = KeyStore2Patch.patch(ksR1.content)
        assertEquals(false, ksR2.second)
    }

    @Test
    fun contentProviderAppsFilterAndAccessibilityPatchersWork() {
        val cptSmali = """
            .class Landroid/content/ContentProvider${'$'}Transport;
            .super Landroid/content/ContentProviderNative;

            .method public call(Landroid/content/AttributionSource;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Landroid/os/Bundle;)Landroid/os/Bundle;
                .locals 1
                const/4 v0, 0x0
                return-object v0
            .end method

            .method public query(Landroid/content/AttributionSource;Landroid/net/Uri;[Ljava/lang/String;Landroid/os/Bundle;Landroid/os/ICancellationSignal;)Landroid/database/Cursor;
                .locals 1
                const/4 v0, 0x0
                return-object v0
            .end method
        """.trimIndent() + "\n"

        val cptRes = TargetPatcher.apply("ContentProvider\$Transport.smali", cptSmali)
        assertEquals(cptRes.error, TargetStatus.PATCHED, cptRes.status)
        assertTrue(cptRes.content.contains("KaoriosHook;->maybeSpoofSettingsCall"))
        assertTrue(cptRes.content.contains("KaoriosHook;->maybeSpoofSettingsQuery"))
        assertEquals(false, ContentProviderTransportPatch.patch(cptRes.content).second)

        val afSmali = """
            .class public Lcom/android/server/pm/AppsFilterBase;
            .super Ljava/lang/Object;

            .method public shouldFilterApplication(Lcom/android/server/pm/pkg/PackageDataSnapshot;ILjava/lang/Object;Lcom/android/server/pm/pkg/PackageStateInternal;I)Z
                .locals 1
                const/4 v0, 0x0
                return v0
            .end method
        """.trimIndent() + "\n"

        val afRes = TargetPatcher.apply("AppsFilterBase.smali", afSmali)
        assertEquals(afRes.error, TargetStatus.PATCHED, afRes.status)
        assertTrue(afRes.content.contains("KaoriosHook;->shouldHidePackageForUid"))
        assertEquals(false, AppsFilterBasePatch.patch(afRes.content).second)

        val a11ySmali = """
            .class public Lcom/android/server/accessibility/AccessibilityManagerService;
            .super Ljava/lang/Object;

            .method public addClient(Landroid/view/accessibility/IAccessibilityManagerClient;I)J
                .locals 2
                const-wide/16 v0, 0x0
                return-wide v0
            .end method

            .method public getEnabledAccessibilityServiceList(II)Ljava/util/List;
                .locals 1
                invoke-static {}, Ljava/util/Collections;->emptyList()Ljava/util/List;
                move-result-object v0
                return-object v0
            .end method

            .method public getInstalledAccessibilityServiceList(I)Landroid/content/pm/ParceledListSlice;
                .locals 1
                invoke-static {}, Landroid/content/pm/ParceledListSlice;->emptyList()Landroid/content/pm/ParceledListSlice;
                move-result-object v0
                return-object v0
            .end method
        """.trimIndent() + "\n"

        val a11yRes = TargetPatcher.apply("AccessibilityManagerService.smali", a11ySmali)
        assertEquals(a11yRes.error, TargetStatus.PATCHED, a11yRes.status)
        assertTrue(a11yRes.content.contains("KaoriosHook;->maybeSpoofAccessibilityState"))
        assertTrue(a11yRes.content.contains("KaoriosHook;->shouldHideAccessibilityForUid"))
        assertEquals(false, AccessibilityManagerServicePatch.patch(a11yRes.content).second)
    }

    @Test
    fun appPkgManagerAndComputerEngineIncludeLatestHooks() {
        val apmSmali = """
            .class public Landroid/app/ApplicationPackageManager;
            .super Landroid/content/pm/PackageManager;

            .method public hasSystemFeature(Ljava/lang/String;I)Z
                .locals 1
                const/4 v0, 0x0
                return v0
            .end method

            .method public getInstallerPackageName(Ljava/lang/String;)Ljava/lang/String;
                .locals 1
                const/4 v0, 0x0
                return-object v0
            .end method

            .method public getInstallSourceInfo(Ljava/lang/String;)Landroid/content/pm/InstallSourceInfo;
                .locals 1
                const/4 v0, 0x0
                return-object v0
            .end method
        """.trimIndent() + "\n"

        val apmRes = TargetPatcher.apply("ApplicationPackageManager.smali", apmSmali)
        assertEquals(apmRes.error, TargetStatus.PATCHED, apmRes.status)
        assertTrue(apmRes.content.contains("KaoriosHook;->hasSystemFeature"))
        assertTrue(apmRes.content.contains("KaoriosHook;->maybeSpoofInstallerPackageName"))
        assertTrue(apmRes.content.contains("KaoriosHook;->maybeSpoofInstallSourceInfo"))
        assertEquals(false, AppPkgManagerPatch.patch(apmRes.content).second)

        val ceSmali = """
            .class public final Lcom/android/server/pm/ComputerEngine;
            .super Ljava/lang/Object;

            .method public shouldFilterApplication(Lcom/android/server/pm/pkg/PackageStateInternal;ILandroid/content/ComponentName;IIZZ)Z
                .locals 1
                const/4 v0, 0x0
                return v0
            .end method

            .method public getPackageStates()Landroid/util/ArrayMap;
                .locals 1
                const/4 v0, 0x0
                return-object v0
            .end method

            .method public generatePackageInfo(Lcom/android/server/pm/pkg/PackageStateInternal;JI)Landroid/content/pm/PackageInfo;
                .locals 1
                const/4 v0, 0x0
                return-object v0
            .end method
        """.trimIndent() + "\n"

        val ceRes = TargetPatcher.apply("ComputerEngine.smali", ceSmali)
        assertEquals(ceRes.error, TargetStatus.PATCHED, ceRes.status)
        assertTrue(ceRes.content.contains("KaoriosHook;->shouldHideAppListForCaller"))
        assertTrue(ceRes.content.contains("KaoriosHook;->maybeFilterPackageStateMapForCallingUid"))
        // FakeGApps must NOT be auto-patched by Kaorios-Patcher (use standalone CLI tool instead)
        assertFalse(ceRes.content.contains("generatePackageInfo\$kaoriosOrig"))
        assertFalse(ceRes.content.contains("KaoriosHook;->spoofFakeGAppsPackageInfo"))
        assertEquals(false, ComputerEnginePatch.patch(ceRes.content).second)
    }

    @Test
    fun keystorePatchersHandleRangeAliasesAndVendorChainHooks() {
        val generatorSmali = """
            .class public Landroid/security/keystore2/AndroidKeyStoreKeyPairGeneratorSpi;
            .super Ljava/security/KeyPairGeneratorSpi;

            .method public whitelist test-api generateKeyPair()Ljava/security/KeyPair;
                .registers 16
                invoke-static {p0}, Landroid/security/ntmanager/NTHooks;->initGenerateSoftwareKeyPair(Ljava/lang/Object;)Ljava/security/KeyPair;
                move-result-object v14
                if-eqz v14, :cond_7
                return-object v14
                .line 783
                :cond_7
                iget-object v0, p0, Landroid/security/keystore2/AndroidKeyStoreKeyPairGeneratorSpi;->mKeyStore:Landroid/security/KeyStore2;
                invoke-static/range {v7 .. v12}, Landroid/example/Helper;->touch(IIIIII)V
                invoke-direct {p0}, Landroid/security/keystore2/AndroidKeyStoreKeyPairGeneratorSpi;->constructKeyGenerationArguments()Ljava/util/Collection;
                const/4 v0, 0x0
                return-object v0
            .end method
        """.trimIndent() + "\n"

        val genRes = TargetPatcher.apply("AndroidKeyStoreKeyPairGeneratorSpi.smali", generatorSmali)
        assertEquals(genRes.error, TargetStatus.PATCHED, genRes.status)
        assertTrue(genRes.content.contains("KaoriosHook;->initGenerateSoftwareKeyPair"))
        assertTrue(!genRes.content.contains("NTHooks;->initGenerateSoftwareKeyPair"))
        assertTrue(genRes.content.contains(".registers 16"))
        assertTrue(genRes.content.contains("invoke-static/range {v7 .. v12}"))
        KeystorePatch.verifyGenerator(genRes.content)
        assertEquals(false, KeystorePatch.patchGenerator(genRes.content).second)

        val spiSmali = """
            .class public Landroid/security/keystore2/AndroidKeyStoreSpi;
            .super Ljava/security/KeyStoreSpi;

            .method public whitelist test-api engineGetCertificateChain(Ljava/lang/String;)[Ljava/security/cert/Certificate;
                .registers 11
                const/4 v1, 0x0
                if-nez p1, :cond_4d
                return-object v1
                :cond_4d
                const/4 v5, 0x1
                new-array v3, v5, [Ljava/security/cert/Certificate;
                const/4 v2, 0x0
                const/4 v4, 0x0
                aput-object v2, v3, v4
                invoke-static {p0, p1, v3}, Landroid/security/ntmanager/NTHooks;->CertificateChainIfNeeded(Ljava/lang/Object;Ljava/lang/String;[Ljava/security/cert/Certificate;)[Ljava/security/cert/Certificate;
                move-result-object v3
                .line 215
                return-object v3
                :cond_null
                return-object v1
            .end method

            .method public whitelist test-api engineGetCertificate(Ljava/lang/String;)Ljava/security/cert/Certificate;
                .registers 5
                const/4 v0, 0x0
                return-object v0
            .end method
        """.trimIndent() + "\n"

        val spiRes = TargetPatcher.apply("AndroidKeyStoreSpi.smali", spiSmali)
        assertEquals(spiRes.error, TargetStatus.PATCHED, spiRes.status)
        assertTrue(spiRes.content.contains("KaoriosHook;->CertificateChainIfNeeded"))
        assertTrue(!spiRes.content.contains("NTHooks;->CertificateChainIfNeeded"))
        KeystorePatch.verifySpi(spiRes.content)
        assertEquals(TargetStatus.ALREADY_PATCHED, TargetPatcher.apply("AndroidKeyStoreSpi.smali", spiRes.content).status)
    }

    @Test
    fun canonicalizeParamAliasesHandlesRangeOnAndroidAndJvmRegex() {
        val sample = """
            .method public foo()V
                .registers 5
                invoke-static/range {v0 .. v2}, Landroid/example/Foo;->bar(III)V
                invoke-static {p0}, Landroid/example/Foo;->baz(Ljava/lang/Object;)V
                return-void
            .end method
        """.trimIndent()
        val rewritten = SmaliOps.canonicalizeParamAliases(sample, 5, 1)
        assertTrue(rewritten.contains("invoke-static/range {v0 .. v2}"))
        assertTrue(rewritten.contains("invoke-static {p0}"))
    }

    @Test
    fun removeInvokeCustomHasUniqueOptionalOperations() {
        val keys = RemoveInvokeCustomScript.operations.map { it.key }
        assertEquals("Duplicate operation keys in RemoveInvokeCustomScript", keys.toSet().size, keys.size)
        assertTrue(
            "Every A15 invoke-custom op must be optional so A16/A17 builds do not abort",
            RemoveInvokeCustomScript.operations.all { it.optional }
        )
    }

    @Test
    fun disableSecureFlagSupportsAndroid17CaptureDisplayAndIsIdempotent() {
        val captureOps = DisableSecureFlagScript.operations.filter {
            it.key.startsWith("services/WindowManagerService.captureDisplay")
        }
        assertTrue(captureOps.any { "ScreenCapture\$CaptureArgs" in it.methodSignature && it.optional })
        assertTrue(captureOps.any { "ScreenCaptureInternal\$CaptureArgs" in it.methodSignature && it.optional })

        val sampleBody = """
            .method public captureDisplay(ILandroid/window/ScreenCaptureInternal${'$'}CaptureArgs;Landroid/window/ScreenCaptureInternal${'$'}ScreenCaptureListener;)V
                .registers 11
                invoke-static {}, Lcom/android/server/wm/WindowManagerServiceStub;->get()Lcom/android/server/wm/WindowManagerServiceStub;
                move-result-object v5
                iget-object v6, p0, Lcom/android/server/wm/WindowManagerService;->mRoot:Lcom/android/server/wm/RootWindowContainer;
                invoke-interface {v5, v6, p1}, Lcom/android/server/wm/WindowManagerServiceStub;->notAllowCaptureDisplay(Lcom/android/server/wm/RootWindowContainer;I)Z
                move-result v5
                if-eqz v5, :cond_82
                const/4 v3, 0x2
                :cond_82
                return-void
            .end method
        """.trimIndent()
        val sampleLines = sampleBody.lines()
        val m = SmaliEngine.MutableMethod(sampleLines.first(), sampleLines.drop(1).dropLast(1).toMutableList())
        assertTrue(DisableSecureFlagScript.patchCaptureDisplayMethod(m))
        val rendered = m.render()
        assertTrue(rendered.contains(".registers 12"))
        assertTrue(rendered.contains("KaoriosHook;->isSecureFlag()Z"))
        assertTrue(rendered.contains("const/4 v5, 0x0"))
        assertEquals(false, DisableSecureFlagScript.patchCaptureDisplayMethod(m))
    }

    @Test
    fun hideDevOptionsNameValueCacheProducesToolboxCompatibleHook() {
        val nvcSmali = """
            .class public Landroid/provider/Settings${'$'}NameValueCache;
            .super Ljava/lang/Object;

            .method public greylist getStringForUser(Landroid/content/ContentResolver;Ljava/lang/String;I)Ljava/lang/String;
                .registers 6
                .param p1, "cr"    # Landroid/content/ContentResolver;
                .param p2, "name"    # Ljava/lang/String;
                .param p3, "userId"    # I
                const/4 v0, 0x0
                return-object v0
            .end method
        """.trimIndent() + "\n"

        val nvcOp = HideDevOptionsScript.operations.first {
            it.key == "framework/Settings.NameValueCache.getStringForUser"
        }
        val afterHideDev = nvcOp.fileTransform!!.invoke(nvcSmali)
        NameValueCachePatch.verify(afterHideDev)
        // Re-running HideDevOptions or Toolbox206 must remain idempotent
        assertEquals(afterHideDev, nvcOp.fileTransform!!.invoke(afterHideDev))
        assertEquals(TargetStatus.ALREADY_PATCHED, TargetPatcher.apply("Settings\$NameValueCache.smali", afterHideDev).status)
    }

    @Test
    fun buildUseCaseIdentifiesStaleRedividedDexFilesForDeletion() {
        val decompDir = tmp.newFolder("framework_dex_decomp").apply {
            File(this, "classes").mkdirs()
            File(this, "classes2").mkdirs()
        }
        val jarDir = tmp.newFolder("framework_jar_decomp").apply {
            File(this, "classes.dex").writeText("1")
            File(this, "classes2.dex").writeText("2")
            File(this, "classes8.dex").writeText("stale")
        }
        val map = mapOf(
            "classes" to com.kaorios.patcher.domain.model.DexEditedEntry(value = 1),
            "classes2" to com.kaorios.patcher.domain.model.DexEditedEntry(value = 0),
            "classes8" to com.kaorios.patcher.domain.model.DexEditedEntry(value = 0)
        )
        val stale = BuildUseCase.staleDexFilesToRemove(decompDir, jarDir, map)
        assertEquals(listOf("classes8.dex"), stale.map { it.name })
    }

    @Test
    fun sortForExecutionRunsRemoveHooksAndRedivisionBeforeToolboxAndHelpers() {
        val selected = listOf(
            com.kaorios.patcher.domain.actions.scripts.DisableSecureFlagScript.id,
            com.kaorios.patcher.domain.actions.scripts.KaoriosToolbox206Script.id,
            "dex_redivision",
            com.kaorios.patcher.domain.actions.scripts.RemoveHooksScript.id,
            HideDevOptionsScript.id,
            RemoveInvokeCustomScript.id
        ).map { id -> ActionsRegistry.all.first { it.script.id == id } }

        val orderedIds = ActionsRegistry.sortForExecution(selected).map { it.script.id }
        assertTrue(orderedIds.indexOf("remove_hooks") < orderedIds.indexOf("kaoriostoolbox_206"))
        assertTrue(orderedIds.indexOf("remove_invoke_custom") < orderedIds.indexOf("kaoriostoolbox_206"))
        assertTrue(orderedIds.indexOf("dex_redivision") < orderedIds.indexOf("kaoriostoolbox_206"))
        assertTrue(orderedIds.indexOf("kaoriostoolbox_206") < orderedIds.indexOf("hide_dev_options"))
        assertTrue(orderedIds.indexOf("kaoriostoolbox_206") < orderedIds.indexOf("disable_secure_flag"))

        val updateOrder = ActionsRegistry.sortForExecution(
            listOf("update_kaorios_dex", "remove_hooks", "dex_redivision")
                .map { id -> ActionsRegistry.all.first { it.script.id == id } }
        ).map { it.script.id }
        assertEquals(listOf("remove_hooks", "dex_redivision", "update_kaorios_dex"), updateOrder)
    }

    @Test
    fun hideDevOptionsGuardsNullResolverAndHandlesMultiAndMissingAnnotations() {
        val multiAnnMethod = """
            .method public static getInt(Landroid/content/ContentResolver;Ljava/lang/String;)I
                .registers 3
                .annotation runtime Landroid/compat/annotation/UnsupportedAppUsage;
                .end annotation
                .annotation build Landroid/annotation/SystemApi;
                .end annotation
                const/4 v0, 0x0
                return v0
            .end method
        """.trimIndent().lines()
        val m1 = SmaliEngine.MutableMethod(multiAnnMethod.first(), multiAnnMethod.drop(1).dropLast(1).toMutableList())
        val op = HideDevOptionsScript.operations.first { it.key == "framework/Settings.Secure.getInt_ContentResolver_String" }
        op.transform.invoke(m1)
        val rendered1 = m1.render()
        assertTrue(rendered1.contains("if-eqz p0, :cond_kaorios"))
        val secondAnnEnd = rendered1.indexOf(".end annotation", rendered1.indexOf(".end annotation") + 1)
        val hookStart = rendered1.indexOf("#Start KaoriosHook")
        assertTrue("Hook must be inserted after the last preamble annotation", hookStart > secondAnnEnd)

        // Idempotent re-run
        op.transform.invoke(m1)
        assertEquals(rendered1, m1.render())

        // No annotation at all (AOSP/custom ROM variant)
        val noAnnMethod = """
            .method public static getInt(Landroid/content/ContentResolver;Ljava/lang/String;)I
                .registers 2
                const/4 v0, 0x0
                return v0
            .end method
        """.trimIndent().lines()
        val m2 = SmaliEngine.MutableMethod(noAnnMethod.first(), noAnnMethod.drop(1).dropLast(1).toMutableList())
        op.transform.invoke(m2)
        val rendered2 = m2.render()
        assertTrue(rendered2.contains("if-eqz p0, :cond_kaorios"))
        assertTrue(rendered2.contains("KaoriosHook;->shouldHideDevStatus"))
    }

    @Test
    fun moduleTemplateContainsMandatoryPermissionsXmlAndPrivAppSetup() {
        val tmplRoot = listOf(
            File("src/main/assets/module-template"),
            File("app/src/main/assets/module-template")
        ).firstOrNull { it.isDirectory }
        requireNotNull(tmplRoot) { "module-template asset directory not found" }

        val xmlFile = File(tmplRoot, "system/etc/permissions/com.kousei.kaorios.xml")
        assertTrue("Mandatory permissions XML must exist", xmlFile.isFile && xmlFile.length() > 100L)
        val xmlText = xmlFile.readText(Charsets.UTF_8)
        assertTrue(xmlText.contains("""<privapp-permissions package="com.kousei.kaorios">"""))

        val customizeText = File(tmplRoot, "customize.sh").readText(Charsets.UTF_8)
        assertTrue(customizeText.contains("system/etc/permissions"))
        assertTrue(customizeText.contains("system/priv-app"))
    }

    @Test
    fun writeModuleZipAlwaysIncludesXmlAndOptionallyBundlesToolboxApkAndLibs() {
        val outDir = tmp.newFolder("module-apk-test")
        val fakeJar = File(outDir, "framework.jar").apply { writeBytes("jar-bytes".toByteArray()) }
        val xmlBytes = """<permissions><privapp-permissions package="com.kousei.kaorios"/></permissions>""".toByteArray()

        // 1. Offline mode (no toolboxApk): XML mandatory, no priv-app/
        val zipWithoutApk = File(outDir, "without-apk.zip")
        BuildUseCase.writeModuleZip(
            outZip = zipWithoutApk,
            newJars = listOf(fakeJar),
            tag = KaoriosPayloadAssets.OFFLINE_TAG,
            readTemplateAsset = { name -> if (name.endsWith(".xml")) xmlBytes else "t:$name".toByteArray() },
            readNativeLibAsset = { rel -> "so:$rel".toByteArray() },
            toolboxApk = null
        )
        ZipFile(zipWithoutApk).use { zf ->
            assertTrue(zf.getEntry("system/etc/permissions/com.kousei.kaorios.xml") != null)
            assertTrue(zf.getEntry("system/priv-app/KaoriosToolbox/KaoriosToolbox.apk") == null)
        }

        // 2. With synthetic Toolbox APK containing manifest, dex, and arm64-v8a .so
        val fakeApk = File(outDir, "KaoriosToolbox-test.apk")
        val soBytes = ByteArray(128) { (it and 0x7F).toByte() }
        java.util.zip.ZipOutputStream(fakeApk.outputStream()).use { zos ->
            zos.putNextEntry(java.util.zip.ZipEntry("AndroidManifest.xml"))
            zos.write("manifest".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(java.util.zip.ZipEntry("classes.dex"))
            zos.write("dex\n039\u0000".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(java.util.zip.ZipEntry("lib/arm64-v8a/libkaorios_toolbox.so"))
            zos.write(soBytes)
            zos.closeEntry()
        }

        val zipWithApk = File(outDir, "with-apk.zip")
        BuildUseCase.writeModuleZip(
            outZip = zipWithApk,
            newJars = listOf(fakeJar),
            tag = KaoriosPayloadAssets.OFFLINE_TAG,
            readTemplateAsset = { name -> if (name.endsWith(".xml")) xmlBytes else "t:$name".toByteArray() },
            readNativeLibAsset = { rel -> "so:$rel".toByteArray() },
            toolboxApk = fakeApk
        )
        ZipFile(zipWithApk).use { zf ->
            val xmlEntry = zf.getEntry("system/etc/permissions/com.kousei.kaorios.xml")
            assertTrue(xmlEntry != null)
            assertEquals(xmlBytes.toList(), zf.getInputStream(xmlEntry).readBytes().toList())

            val apkEntry = zf.getEntry("system/priv-app/KaoriosToolbox/KaoriosToolbox.apk")
            assertTrue(apkEntry != null)
            assertEquals(fakeApk.readBytes().toList(), zf.getInputStream(apkEntry).readBytes().toList())

            val soEntry = zf.getEntry("system/priv-app/KaoriosToolbox/lib/arm64/libkaorios_toolbox.so")
            assertTrue(soEntry != null)
            assertEquals(soBytes.toList(), zf.getInputStream(soEntry).readBytes().toList())
        }

        val report = com.kaorios.patcher.data.jar.JarDiagnostics.inspectArchive(zipWithApk, "module-with-apk")
        val bundledSo = report.soEntries.firstOrNull {
            it.name == "system/priv-app/KaoriosToolbox/lib/arm64/libkaorios_toolbox.so"
        }
        assertTrue("Bundled priv-app .so must be 16KB aligned", bundledSo != null && bundledSo.mod16384 == 0)
        assertTrue(report.otherEntries.any { it.name == "system/priv-app/KaoriosToolbox/KaoriosToolbox.apk" })
    }

    @Test
    fun selectToolboxApkAssetMatchesPreReleaseAndExcludesFrameworkOrPatcher() {
        val releasesJson = """
            [
              {
                "tag_name": "2.0.6.5-draft",
                "draft": true,
                "assets": [
                  {"name": "KaoriosToolbox-2.0.6.5-release.apk", "browser_download_url": "https://example.invalid/draft.apk", "size": 100}
                ]
              },
              {
                "tag_name": "2.0.6.4",
                "prerelease": true,
                "draft": false,
                "assets": [
                  {"name": "KaoriosFramework-2.0.6.4-gcbaf2e0-release.apk", "browser_download_url": "https://example.invalid/fw.apk", "size": 1453443},
                  {"name": "KaoriosPatcher-2.0.6.4-release.apk", "browser_download_url": "https://example.invalid/patcher.apk", "size": 19000000},
                  {"name": "KaoriosToolbox-2.0.6.4-g1b29837-unsigned.apk", "browser_download_url": "https://example.invalid/unsigned.apk", "size": 10120000},
                  {"name": "KaoriosToolbox-2.0.6.4-g1b29837-release.apk", "browser_download_url": "https://example.invalid/tb.apk", "size": 10129874}
                ]
              },
              {
                "tag_name": "v2.0.6.2",
                "prerelease": false,
                "draft": false,
                "assets": [
                  {"name": "KaoriosToolbox-2.0.6.2-release.apk", "browser_download_url": "https://example.invalid/old.apk", "size": 9000000}
                ]
              }
            ]
        """.trimIndent()

        // Leading 'v' matches tag '2.0.6.4' (pre-release) and picks signed release over unsigned/framework/patcher
        val (tag1, asset1) = DexDownloader.selectToolboxApkAssetFromReleasesJson(releasesJson, preferredTag = "v2.0.6.4")
        assertEquals("2.0.6.4", tag1)
        assertEquals("KaoriosToolbox-2.0.6.4-g1b29837-release.apk", asset1.name)
        assertEquals(10129874L, asset1.size)

        // Unknown preferred tag falls back to newest non-draft release with Toolbox APK
        val (tag2, asset2) = DexDownloader.selectToolboxApkAssetFromReleasesJson(releasesJson, preferredTag = "v9.9.9.9")
        assertEquals("2.0.6.4", tag2)
        assertEquals("KaoriosToolbox-2.0.6.4-g1b29837-release.apk", asset2.name)

        // Matching older tag picks that release
        val (tag3, asset3) = DexDownloader.selectToolboxApkAssetFromReleasesJson(releasesJson, preferredTag = "v2.0.6.2")
        assertEquals("v2.0.6.2", tag3)
        assertEquals("KaoriosToolbox-2.0.6.2-release.apk", asset3.name)
    }

    @Test
    fun buildModuleZipIncludesSepolicyAndPostFsData() {
        val outDir = tmp.newFolder("module-sepolicy")
        val fakeJar = File(outDir, "framework.jar").apply { writeText("jar-bytes") }
        val zipFile = File(outDir, "module.zip")

        BuildUseCase.writeModuleZip(
            outZip = zipFile,
            newJars = listOf(fakeJar),
            tag = KaoriosPayloadAssets.OFFLINE_TAG,
            readTemplateAsset = { name -> "template:$name".toByteArray() },
            readNativeLibAsset = { rel -> "so:$rel".toByteArray() }
        )

        ZipFile(zipFile).use { zf ->
            assertTrue("Missing sepolicy.rule", zf.getEntry("sepolicy.rule") != null)
            assertTrue("Missing post-fs-data.sh", zf.getEntry("post-fs-data.sh") != null)
        }
    }

    @Test
    fun keyStore2PatchNullGuardsLambdaAndVerifyRejectsUnpatchedLambda() {
        val ks2Smali = """
            .class public Landroid/security/KeyStore2;
            .super Ljava/lang/Object;

            .method public getKeyEntry(Landroid/system/keystore2/KeyDescriptor;)Landroid/system/keystore2/KeyEntryResponse;
                .locals 1
                const/4 v0, 0x0
                return-object v0
            .end method

            .method public deleteKey(Landroid/system/keystore2/KeyDescriptor;)V
                .locals 0
                return-void
            .end method

            .method private static synthetic lambda${'$'}getSecurityLevel(I)Landroid/security/KeyStoreSecurityLevel;
                .locals 1
                new-instance v0, Landroid/security/KeyStoreSecurityLevel;
                invoke-direct {v0}, Landroid/security/KeyStoreSecurityLevel;-><init>()V
                return-object v0
            .end method
        """.trimIndent() + "\n"

        val (patched, changed) = KeyStore2Patch.patch(ks2Smali)
        assertTrue(changed)
        assertTrue("Expected null check before setSecurityLevelInt", patched.contains("if-eqz v"))
        assertTrue(patched.contains("setSecurityLevelInt(I)V"))

        val broken = patched.replace("setSecurityLevelInt(I)V", "noop(I)V")
        var rejected = false
        try {
            KeyStore2Patch.verify(broken)
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue("Expected verify() to reject lambda missing setSecurityLevelInt(I)V", rejected)
    }

    @Test
    fun keystorePatchInsertsEngineGetCertificateAfterPreamble() {
        val spiSmali = """
            .class public Landroid/security/keystore2/AndroidKeyStoreSpi;
            .super Ljava/security/KeyStoreSpi;

            .method public engineGetCertificateChain(Ljava/lang/String;)[Ljava/security/cert/Certificate;
                .locals 3
                const/4 v0, 0x0
                if-nez p1, :cond_ret
                return-object v0
                :cond_ret
                const/4 v1, 0x1
                new-array v2, v1, [Ljava/security/cert/Certificate;
                aput-object v0, v2, v0
                return-object v2
                return-object v0
            .end method

            .method public engineGetCertificate(Ljava/lang/String;)Ljava/security/cert/Certificate;
                .locals 2
                .param p1, "alias"    # Ljava/lang/String;
                    .annotation build Landroid/annotation/NonNull;
                    .end annotation
                .end param
                .prologue
                const/4 v0, 0x0
                return-object v0
            .end method
        """.trimIndent() + "\n"

        val (patched, changed) = KeystorePatch.patchSpi(spiSmali)
        assertTrue(changed)
        val prologueIdx = patched.indexOf(".prologue")
        val hookIdx = patched.indexOf("->engineGetCertificateChain(Ljava/lang/String;)[Ljava/security/cert/Certificate;", prologueIdx - 10)
        assertTrue("Hook must appear after .param/.annotation/.prologue preamble", prologueIdx >= 0 && hookIdx > prologueIdx)
    }

    @Test
    fun pruneStaleKaoriosFoldersRemovesLegacyDexDuplicatesAcrossRoots() {
        val fwRoot = tmp.newFolder("framework_dex_decomp")
        val svcRoot = tmp.newFolder("services_dex_decomp")
        val fwOnlyKaorios = File(fwRoot, "classes7/android/security/kaorios").apply { mkdirs() }
        File(fwOnlyKaorios, "Old.smali").writeText(".class public Lold;\n")
        val svcMixed = File(svcRoot, "classes5/android/security/kaorios").apply { mkdirs() }
        File(svcMixed, "Old.smali").writeText(".class public Lold;\n")
        val svcKeep = File(svcRoot, "classes5/com/android/server/Keep.smali").apply {
            parentFile?.mkdirs()
            writeText(".class public Lcom/android/server/Keep;\n")
        }

        val (deleted, pruned) = com.kaorios.patcher.domain.actions.scripts.KaoriosToolbox206Script
            .pruneStaleKaoriosFolders(listOf(fwRoot, svcRoot))
        assertEquals(2, deleted)
        assertEquals(1, pruned)
        assertTrue("Empty classes7 must be pruned", !File(fwRoot, "classes7").exists())
        assertTrue("Non-empty classes5 must remain", svcKeep.isFile)
        assertTrue("Stale kaorios dir must be removed", !svcMixed.exists())
    }

    @Test
    fun accessibilityAddClientUsesTrampolineOutsideTryCatchAndRepairsLegacy() {
        val syncedSmali = """
            .class public Lcom/android/server/accessibility/AccessibilityManagerService;
            .super Ljava/lang/Object;

            .method public addClient(Landroid/view/accessibility/IAccessibilityManagerClient;I)J
                .locals 4
                iget-object v2, p0, Lcom/android/server/accessibility/AccessibilityManagerService;->mLock:Ljava/lang/Object;
                monitor-enter v2
                :try_start_77
                const-wide/16 v0, 0x1
                monitor-exit v2
                return-wide v0
                :try_end_13d
                .catchall {:try_start_77 .. :try_end_13d} :catchall_139
                :catchall_139
                move-exception v0
                monitor-exit v2
                throw v0
            .end method
        """.trimIndent() + "\n"

        val (patched, changed) = AccessibilityManagerServicePatch.patch(syncedSmali)
        assertTrue(changed)
        AccessibilityManagerServicePatch.verify(patched)
        assertTrue("Must branch with goto/32", patched.contains("goto/32 :kaorios_addclient_ret"))
        assertFalse("Must not emit 8-bit goto", Regex("(?m)^[ \\t]*goto[ \\t]+:kaorios_addclient_ret").containsMatchIn(patched))
        val retLabelDefRe = Regex("(?m)^[ \\t]*:kaorios_addclient_ret[ \\t]*$")
        val tryEndIdx = patched.indexOf(":try_end_13d")
        val catchIdx = patched.indexOf(".catchall {:try_start_77 .. :try_end_13d} :catchall_139")
        val throwIdx = patched.indexOf("throw v0")
        val lblIdx = retLabelDefRe.find(patched)?.range?.first ?: -1
        val binderIdx = patched.indexOf("Landroid/os/Binder;->getCallingUid()I")
        val hookIdx = patched.indexOf("KaoriosHook;->maybeSpoofAccessibilityState(IJ)J")
        assertTrue("Trampoline label must follow :try_end_13d, .catchall, and catch handler", lblIdx > tryEndIdx && lblIdx > catchIdx && lblIdx > throwIdx)
        assertTrue("Binder.getCallingUid() must sit inside trampoline after catch handler", binderIdx > lblIdx)
        assertTrue("STATE_HOOK must sit inside trampoline after Binder.getCallingUid()", hookIdx > binderIdx)
        assertEquals(1, Regex("KaoriosHook;->maybeSpoofAccessibilityState\\(IJ\\)J").findAll(patched).count())
        assertEquals(1, Regex("(?m)^[ \\t]*return-wide[ \\t]+").findAll(patched).count())

        // Idempotency
        val (second, secondChanged) = AccessibilityManagerServicePatch.patch(patched)
        assertFalse("Re-running patch on trampoline output must be idempotent", secondChanged)
        assertEquals(patched, second)

        // Legacy inline-in-try hook must be rejected by verify(), then repaired cleanly by patch()
        val legacySmali = """
            .class public Lcom/android/server/accessibility/AccessibilityManagerService;
            .super Ljava/lang/Object;

            .method public addClient(Landroid/view/accessibility/IAccessibilityManagerClient;I)J
                .locals 10
                move-object/16 v4, p0
                move-object/16 v5, p1
                move/16 v6, p2
                iget-object v2, v4, Lcom/android/server/accessibility/AccessibilityManagerService;->mLock:Ljava/lang/Object;
                monitor-enter v2
                :try_start_77
                const-wide/16 v0, 0x1
                monitor-exit v2
                invoke-static {}, Landroid/os/Binder;->getCallingUid()I
                move-result v7
                move-wide/16 v8, v0
                invoke-static/range {v7 .. v9}, Landroid/security/kaorios/KaoriosHook;->maybeSpoofAccessibilityState(IJ)J
                move-result-wide v0
                return-wide v0
                :try_end_13d
                .catchall {:try_start_77 .. :try_end_13d} :catchall_139
                :catchall_139
                move-exception v0
                monitor-exit v2
                throw v0
            .end method
        """.trimIndent() + "\n"

        var legacyError: String? = null
        try {
            AccessibilityManagerServicePatch.verify(legacySmali)
        } catch (e: IllegalArgumentException) {
            legacyError = e.message
        }
        assertTrue(
            "verify() must reject legacy inline-in-try hook for being inside try/catch, got: $legacyError",
            legacyError?.contains("outside try/catch") == true
        )

        val (repaired, repairedChanged) = AccessibilityManagerServicePatch.patch(legacySmali)
        assertTrue("patch() must repair legacy inline-in-try hook", repairedChanged)
        AccessibilityManagerServicePatch.verify(repaired)
        assertTrue(repaired.contains("move-wide/16 v8, v0"))
        assertTrue(repaired.contains("goto/32 :kaorios_addclient_ret"))
        val repairedLblIdx = retLabelDefRe.find(repaired)?.range?.first ?: -1
        assertTrue(repairedLblIdx > repaired.indexOf("throw v0"))
        assertFalse(AccessibilityManagerServicePatch.patch(repaired).second)

        // Multi-return: 2 return-wide instructions with different registers route to a single trampoline
        val multiRetSmali = """
            .class public Lcom/android/server/accessibility/AccessibilityManagerService;
            .super Ljava/lang/Object;

            .method public addClient(Landroid/view/accessibility/IAccessibilityManagerClient;I)J
                .locals 6
                iget-object v4, p0, Lcom/android/server/accessibility/AccessibilityManagerService;->mLock:Ljava/lang/Object;
                monitor-enter v4
                :try_start_1
                if-eqz p2, :cond_alt
                const-wide/16 v0, 0x1
                monitor-exit v4
                return-wide v0
                :cond_alt
                const-wide/16 v2, 0x2
                monitor-exit v4
                return-wide v2
                :try_end_1
                .catchall {:try_start_1 .. :try_end_1} :catchall_1
                :catchall_1
                move-exception v0
                monitor-exit v4
                throw v0
            .end method
        """.trimIndent() + "\n"

        val (multiPatched, multiChanged) = AccessibilityManagerServicePatch.patch(multiRetSmali)
        assertTrue(multiChanged)
        AccessibilityManagerServicePatch.verify(multiPatched)
        assertEquals(2, Regex("goto/32 :kaorios_addclient_ret").findAll(multiPatched).count())
        assertTrue(multiPatched.contains("move-wide/16 v10, v0"))
        assertTrue(multiPatched.contains("move-wide/16 v10, v2"))
        assertEquals(1, Regex("KaoriosHook;->maybeSpoofAccessibilityState\\(IJ\\)J").findAll(multiPatched).count())
        assertEquals(1, Regex("(?m)^[ \\t]*return-wide[ \\t]+").findAll(multiPatched).count())
    }

    @Test
    fun importDexPreservesVerbatimBytesInSiblingJarDecompAndPassesStaleCheck() {
        val assetRoot = listOf(
            File("src/main/assets/kaorios-payload"),
            File("app/src/main/assets/kaorios-payload")
        ).firstOrNull { it.isDirectory }
        requireNotNull(assetRoot) { "kaorios-payload asset directory not found" }
        val payloadDex = File(assetRoot, "classes.dex")
        val originalBytes = payloadDex.readBytes()

        val ws = tmp.newFolder("ws")
        val decompDir = File(ws, "framework_dex_decomp").apply { mkdirs() }
        val jarDir = File(ws, "framework_jar_decomp").apply { mkdirs() }
        for (name in listOf("classes", "classes2", "classes3", "classes4", "classes5", "classes6")) {
            File(decompDir, name).mkdirs()
            File(jarDir, "$name.dex").writeBytes("stock-$name".toByteArray())
        }
        val initialMap = listOf("classes", "classes2", "classes3", "classes4", "classes5", "classes6")
            .associateWith { com.kaorios.patcher.domain.model.DexEditedEntry(value = 0, version = 39) }
        com.kaorios.patcher.data.workspace.DexEditedStore.write(decompDir, initialMap)

        val imported = kotlinx.coroutines.runBlocking {
            com.kaorios.patcher.domain.usecase.ImportDexUseCase.importFromFile(
                targetRoot = decompDir,
                dexFile = payloadDex,
                ownsFile = false
            )
        }
        assertEquals("classes7", imported)
        val preserved = File(jarDir, "classes7.dex")
        assertTrue("Sibling jar_decomp must receive verbatim classes7.dex", preserved.isFile)
        assertTrue("Preserved classes7.dex must be byte-identical", originalBytes.contentEquals(preserved.readBytes()))
        assertTrue(
            "Decompiled smali dir must still exist for PayloadAbiVerifier/editor",
            File(decompDir, "classes7").isDirectory && File(decompDir, "classes7").walkTopDown().any { it.extension == "smali" }
        )

        val editedMap = com.kaorios.patcher.data.workspace.DexEditedStore.read(decompDir)
        assertEquals(0, editedMap.getValue("classes7").value)
        assertTrue(
            "staleDexFilesToRemove must keep value=0 imported classes7.dex",
            BuildUseCase.staleDexFilesToRemove(decompDir, jarDir, editedMap).isEmpty()
        )

        // Fallback when sibling *_jar_decomp directory does not exist: value = 1
        val standaloneRoot = File(ws, "standalone_dex_decomp").apply { mkdirs() }
        val fallbackName = kotlinx.coroutines.runBlocking {
            com.kaorios.patcher.domain.usecase.ImportDexUseCase.importFromFile(
                targetRoot = standaloneRoot,
                dexFile = payloadDex,
                ownsFile = false
            )
        }
        assertEquals("classes", fallbackName)
        assertEquals(
            1,
            com.kaorios.patcher.data.workspace.DexEditedStore.read(standaloneRoot).getValue("classes").value
        )
    }

    @Test
    fun customizeShUsesLfOnlyAndClearsArtApexDataCaches() {
        val tmplRoot = listOf(
            File("src/main/assets/module-template"),
            File("app/src/main/assets/module-template")
        ).firstOrNull { it.isDirectory }
        requireNotNull(tmplRoot) { "module-template asset directory not found" }

        val customizeBytes = File(tmplRoot, "customize.sh").readBytes()
        assertEquals("customize.sh must use LF-only (0 CR bytes)", 0, customizeBytes.count { it == '\r'.code.toByte() })

        val text = customizeBytes.toString(Charsets.UTF_8)
        assertTrue(text.contains("JAR_COUNT"))
        assertTrue(text.contains("LIBKAORI_64"))
        assertTrue(text.contains("LIBKAORI_32"))
        assertTrue(text.contains("set_perm_recursive"))
        assertTrue(text.contains("chcon -R u:object_r:system_file:s0"))
        assertTrue(text.contains("system/priv-app"))
        assertTrue(text.contains("rm -rf /data/system/package_cache/*"))
        assertTrue(text.contains("rm -rf /data/dalvik-cache/arm64/system@framework@* /data/dalvik-cache/arm64/system_ext@framework@*"))
        assertTrue(text.contains("rm -rf /data/dalvik-cache/arm/system@framework@* /data/dalvik-cache/arm/system_ext@framework@*"))
        assertTrue(text.contains("rm -rf /data/misc/apexdata/com.android.art/dalvik-cache/arm64/system@framework@* /data/misc/apexdata/com.android.art/dalvik-cache/arm64/system_ext@framework@*"))
        assertTrue(text.contains("rm -rf /data/misc/apexdata/com.android.art/dalvik-cache/arm/system@framework@* /data/misc/apexdata/com.android.art/dalvik-cache/arm/system_ext@framework@*"))
    }

    @Test
    fun removeHooksAllOptionalAndKeyStore2HandlesAlternateFactoryAndRejectsUnwiredInit() {
        assertTrue(
            "All RemoveHooksScript cleanup ops must be optional so missing legacy methods do not abort patching",
            com.kaorios.patcher.domain.actions.scripts.RemoveHooksScript.operations.all { it.optional }
        )

        val directFactory = """
            .class public Landroid/security/KeyStore2;
            .super Ljava/lang/Object;

            .method public getKeyEntry(Landroid/system/keystore2/KeyDescriptor;)Landroid/system/keystore2/KeyEntryResponse;
                .locals 1
                const/4 v0, 0x0
                return-object v0
            .end method

            .method public getSecurityLevel(I)Landroid/security/KeyStoreSecurityLevel;
                .locals 1
                new-instance v0, Landroid/security/KeyStoreSecurityLevel;
                invoke-direct {v0}, Landroid/security/KeyStoreSecurityLevel;-><init>()V
                return-object v0
            .end method
        """.trimIndent() + "\n"
        val (directPatched, directChanged) = KeyStore2Patch.patch(directFactory)
        assertTrue(directChanged)
        assertTrue(directPatched.contains("setSecurityLevelInt(I)V"))
        KeyStore2Patch.verify(directPatched)

        val kotlinLambda = """
            .class public Landroid/security/KeyStore2;
            .super Ljava/lang/Object;

            .method public getKeyEntry(Landroid/system/keystore2/KeyDescriptor;)Landroid/system/keystore2/KeyEntryResponse;
                .locals 1
                const/4 v0, 0x0
                return-object v0
            .end method

            .method private static final getSecurityLevel${'$'}lambda${'$'}0(I)Landroid/security/KeyStoreSecurityLevel;
                .locals 1
                new-instance v0, Landroid/security/KeyStoreSecurityLevel;
                invoke-direct {v0}, Landroid/security/KeyStoreSecurityLevel;-><init>()V
                return-object v0
            .end method
        """.trimIndent() + "\n"
        val (lamPatched, lamChanged) = KeyStore2Patch.patch(kotlinLambda)
        assertTrue(lamChanged)
        assertTrue(lamPatched.contains("setSecurityLevelInt(I)V"))
        KeyStore2Patch.verify(lamPatched)

        val unwiredHelper = """
            .class public Landroid/security/KeyStore2;
            .super Ljava/lang/Object;

            .method public getKeyEntry(Landroid/system/keystore2/KeyDescriptor;)Landroid/system/keystore2/KeyEntryResponse;
                .locals 1
                const/4 v0, 0x0
                return-object v0
            .end method

            .method private makeLevel()Landroid/security/KeyStoreSecurityLevel;
                .locals 1
                new-instance v0, Landroid/security/KeyStoreSecurityLevel;
                invoke-direct {v0}, Landroid/security/KeyStoreSecurityLevel;-><init>()V
                return-object v0
            .end method
        """.trimIndent() + "\n"
        val unwiredErr = runCatching { KeyStore2Patch.patch(unwiredHelper) }.exceptionOrNull()
        assertTrue("Expected failure when KeyStoreSecurityLevel.<init> is unwired", unwiredErr is IllegalArgumentException)
    }

    @Test
    fun buildUseCaseRejectsUnpatchedFrameworkJarForModule() {
        val stockInfo = com.kaorios.patcher.data.jar.JarDiagnostics.JarInspection(
            label = "framework output",
            fileName = "framework.jar",
            sizeBytes = 100L,
            sha256 = "abc",
            totalEntries = 1,
            dexEntries = listOf(
                com.kaorios.patcher.data.jar.JarDiagnostics.DexEntryReport(
                    name = "classes.dex",
                    method = 0,
                    size = 100L,
                    dataOffset = 48L,
                    mod4 = 0,
                    dexVersion = "039",
                    classCount = 1,
                    methodCount = 1,
                    fieldCount = 1,
                    markers = emptyList()
                )
            ),
            soEntries = emptyList(),
            otherEntries = emptyList()
        )
        val missingDir = File(tmp.root, "absent_fw_dex")
        val noMarkerErr = runCatching {
            BuildUseCase.validateKaoriosModuleFrameworkJar(stockInfo, missingDir)
        }.exceptionOrNull()
        assertTrue(noMarkerErr is IllegalArgumentException)

        val brokenZipInfo = stockInfo.copy(zipError = "corrupt zip")
        val zipErr = runCatching {
            BuildUseCase.validateKaoriosModuleFrameworkJar(brokenZipInfo, missingDir)
        }.exceptionOrNull()
        assertTrue(zipErr is IllegalArgumentException)

        val patchedInfo = stockInfo.copy(
            dexEntries = listOf(stockInfo.dexEntries.first().copy(markers = listOf("KaoriosHook")))
        )
        BuildUseCase.validateKaoriosModuleFrameworkJar(patchedInfo, missingDir)
    }

    @Test
    fun verifyStagedAndPayloadRejectsIncompleteFrameworkOrPayload() {
        val staged = tmp.newFolder("staged")
        val payload = tmp.newFolder("payload")
        val hookFile = File(payload, "android/security/kaorios/KaoriosHook.smali").apply {
            parentFile?.mkdirs()
            writeText(
                """
                .class public final Landroid/security/kaorios/KaoriosHook;
                .super Ljava/lang/Object;
                .method public static initActivityThread(Ljava/lang/Object;)V
                    .locals 0
                    return-void
                .end method
                """.trimIndent()
            )
        }
        assertTrue(hookFile.isFile)
        val missingHooksErr = runCatching {
            com.kaorios.patcher.domain.actions.scripts.KaoriosToolbox206Script.verifyStagedAndPayload(
                staged = staged,
                stagedNames = setOf("ActivityThread.smali"),
                payloadRoot = payload,
                hasFrameworkRoot = true,
                hasServicesRoot = false
            )
        }.exceptionOrNull()
        assertTrue("Expected failure when KaoriosHooks.smali or AdvancedPolicy is missing", missingHooksErr is IllegalArgumentException)
    }
}
