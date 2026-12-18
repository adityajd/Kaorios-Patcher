package com.kaorios.patcher.domain.actions

import com.kaorios.patcher.domain.actions.smali.AccessibilityManagerServicePatch
import com.kaorios.patcher.domain.actions.smali.AppPkgManagerPatch
import com.kaorios.patcher.domain.actions.smali.AppsFilterBasePatch
import com.kaorios.patcher.domain.actions.smali.ComputerEnginePatch
import com.kaorios.patcher.domain.actions.smali.ContentProviderTransportPatch
import com.kaorios.patcher.domain.actions.smali.KeyStore2Patch
import com.kaorios.patcher.domain.actions.smali.KeyStoreSecurityLevelPatch
import com.kaorios.patcher.domain.actions.smali.TargetPatcher
import com.kaorios.patcher.domain.actions.smali.TargetStatus
import com.kaorios.patcher.domain.usecase.BuildUseCase
import org.junit.Assert.assertEquals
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
            val propText = zf.getInputStream(zf.getEntry("module.prop")).readBytes().toString(Charsets.UTF_8)
            assertTrue(propText.contains("version=2.0.6.3"))
            assertTrue(propText.contains("versionCode=2063"))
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
        assertTrue(ceRes.content.contains("generatePackageInfo\$kaoriosOrig"))
        assertTrue(ceRes.content.contains("KaoriosHook;->spoofFakeGAppsPackageInfo"))
        assertEquals(false, ComputerEnginePatch.patch(ceRes.content).second)
    }
}
