package com.kaorios.patcher.domain.actions

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AutoPatchPlanTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun supportedVersionsNormalizeAndClampDeviceSdkCorrectly() {
        assertEquals(listOf(12, 13, 14, 15, 16, 17), AutoPatchPlan.SUPPORTED_ANDROID_VERSIONS)

        assertEquals(31, AutoPatchPlan.normalizeAndroidVersionToSdk(12))
        assertEquals(33, AutoPatchPlan.normalizeAndroidVersionToSdk(13))
        assertEquals(34, AutoPatchPlan.normalizeAndroidVersionToSdk(14))
        assertEquals(35, AutoPatchPlan.normalizeAndroidVersionToSdk(15))
        assertEquals(36, AutoPatchPlan.normalizeAndroidVersionToSdk(16))
        assertEquals(37, AutoPatchPlan.normalizeAndroidVersionToSdk(17))
        assertEquals(32, AutoPatchPlan.normalizeAndroidVersionToSdk(32))
        assertNotNull(runCatching { AutoPatchPlan.normalizeAndroidVersionToSdk(11) }.exceptionOrNull())
        assertNotNull(runCatching { AutoPatchPlan.normalizeAndroidVersionToSdk(0) }.exceptionOrNull())

        assertEquals(12, AutoPatchPlan.sdkIntToAndroidVersion(29))
        assertEquals(12, AutoPatchPlan.sdkIntToAndroidVersion(31))
        assertEquals(12, AutoPatchPlan.sdkIntToAndroidVersion(32))
        assertEquals(13, AutoPatchPlan.sdkIntToAndroidVersion(33))
        assertEquals(14, AutoPatchPlan.sdkIntToAndroidVersion(34))
        assertEquals(15, AutoPatchPlan.sdkIntToAndroidVersion(35))
        assertEquals(16, AutoPatchPlan.sdkIntToAndroidVersion(36))
        assertEquals(17, AutoPatchPlan.sdkIntToAndroidVersion(37))
        assertEquals(17, AutoPatchPlan.sdkIntToAndroidVersion(38))
    }

    @Test
    fun autoScriptsExistInRegistryAndSortInProvenOrderForAndroid12Through17() {
        val registryById = ActionsRegistry.all.associateBy { it.script.id }

        for (version in AutoPatchPlan.SUPPORTED_ANDROID_VERSIONS) {
            val sdk = AutoPatchPlan.normalizeAndroidVersionToSdk(version)
            val expectedMode = if (version >= 17) PatchMode.ALL else PatchMode.ORIGINAL
            assertEquals(expectedMode, AutoPatchPlan.autoPatchModeFor(sdk))

            for (hasConflicts in listOf(false, true)) {
                val ids = AutoPatchPlan.autoScriptsFor(sdk, hasConflicts)
                assertEquals(hasConflicts, "remove_hooks" in ids)
                assertEquals(version == 15, "remove_invoke_custom" in ids)
                assertEquals(version >= 17, "remove_build_flag" in ids)
                assertTrue(ids.contains("dex_redivision"))
                assertTrue(ids.contains("kaoriostoolbox_206"))
                assertTrue(ids.contains("hide_dev_options"))
                assertTrue(ids.contains("hide_app"))
                assertTrue(ids.contains("spoof_installed_source"))
                assertFalse(ids.contains("update_kaorios_dex"))

                val ordered = ActionsRegistry.sortForExecution(ids.map { registryById.getValue(it) })
                    .map { it.script.id }
                val tbIdx = ordered.indexOf("kaoriostoolbox_206")
                assertTrue(ordered.indexOf("dex_redivision") < tbIdx)
                if (hasConflicts) assertTrue(ordered.indexOf("remove_hooks") < tbIdx)
                if (version == 15) assertTrue(ordered.indexOf("remove_invoke_custom") < tbIdx)
                if (version >= 17) assertTrue(ordered.indexOf("remove_build_flag") < tbIdx)
                assertTrue(tbIdx < ordered.indexOf("hide_dev_options"))
                assertTrue(tbIdx < ordered.indexOf("hide_app"))
                assertTrue(tbIdx < ordered.indexOf("spoof_installed_source"))
            }
        }
    }

    @Test
    fun scanConflictsDetectsLegacyHooksAndIgnoresProjectRyu() {
        val cleanRoot = tmp.newFolder("clean_dex_decomp")
        val ryuFile = File(cleanRoot, "classes/com/projectryu/ProjectRYUHook.smali").apply {
            parentFile?.mkdirs()
            writeText(
                """
                .class public Lcom/projectryu/ProjectRYUHook;
                .super Ljava/lang/Object;
                # comment mentioning KaoriosHook should not trigger
                invoke-static {}, Lcom/projectryu/ProjectRYUHook;->projectryu${'$'}stock${'$'}check()V
                """.trimIndent()
            )
        }
        assertTrue(ryuFile.isFile)
        assertTrue(AutoPatchPlan.scanConflicts(listOf(cleanRoot)).isEmpty())

        val dirtyRoot = tmp.newFolder("dirty_dex_decomp")
        File(dirtyRoot, "classes2/android/security/ntmanager/Caller.smali").apply {
            parentFile?.mkdirs()
            writeText("invoke-static {}, Landroid/security/ntmanager/NTHooks;->run()V\n")
        }
        File(dirtyRoot, "classes3/com/android/internal/util/kaorios/Old.smali").apply {
            parentFile?.mkdirs()
            writeText(".class public Lcom/android/internal/util/kaorios/Old;\n")
        }
        val hits = AutoPatchPlan.scanConflicts(listOf(dirtyRoot))
        assertTrue("NTHooks" in hits)
        assertTrue("com/android/internal/util/kaorios" in hits)
        assertFalse(hits.any { it.contains("projectryu", ignoreCase = true) })
    }

    @Test
    fun runWithConflictRetryMatchesFailClosedSemantics() = runBlocking {
        // 1. Clean first pass succeeds without retry
        val seen1 = mutableListOf<List<String>>()
        val out1 = AutoPatchPlan.runWithConflictRetry(sdkInt = 35, hasConflicts = false) { scripts, mode ->
            assertEquals(PatchMode.ORIGINAL, mode)
            seen1 += scripts
            AutoPatchPlan.BatchOutcome(ok = true, payload = "ok")
        }
        assertTrue(out1.ok)
        assertFalse(out1.retriedWithRemoveHooks)
        assertEquals(1, seen1.size)
        assertFalse("remove_hooks" in seen1[0])

        // 2. Clean first pass fails -> retries once with remove_hooks prepended and recovers
        val seen2 = mutableListOf<List<String>>()
        val out2 = AutoPatchPlan.runWithConflictRetry(sdkInt = 37, hasConflicts = false) { scripts, mode ->
            assertEquals(PatchMode.ALL, mode)
            seen2 += scripts
            AutoPatchPlan.BatchOutcome(ok = seen2.size == 2, payload = seen2.size)
        }
        assertTrue(out2.ok)
        assertTrue(out2.retriedWithRemoveHooks)
        assertEquals(2, seen2.size)
        assertFalse("remove_hooks" in seen2[0])
        assertEquals("remove_hooks", seen2[1].first())

        // 3. Clean first pass fails and retry fails -> fail-closed (ok = false)
        var calls3 = 0
        val out3 = AutoPatchPlan.runWithConflictRetry(sdkInt = 34, hasConflicts = false) { _, _ ->
            calls3++
            AutoPatchPlan.BatchOutcome(ok = false, payload = "boom")
        }
        assertFalse(out3.ok)
        assertTrue(out3.retriedWithRemoveHooks)
        assertEquals(2, calls3)

        // 4. Conflicts already triggered remove_hooks -> no redundant retry
        var calls4 = 0
        val out4 = AutoPatchPlan.runWithConflictRetry(sdkInt = 36, hasConflicts = true) { scripts, _ ->
            calls4++
            assertEquals("remove_hooks", scripts.first())
            AutoPatchPlan.BatchOutcome(ok = false, payload = "boom")
        }
        assertFalse(out4.ok)
        assertFalse(out4.retriedWithRemoveHooks)
        assertEquals(1, calls4)
    }
}
