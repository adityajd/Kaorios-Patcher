package com.kaorios.patcher.domain.actions

import java.io.File

/**
 * Single source of truth for the Android-version-only auto-patch pipeline
 * shared by the Compose UI and MCP `auto_patch`.
 *
 * ProjectRYU markers are intentionally excluded from [CONFLICT_MARKERS] so
 * ProjectRYU wrappers stay in coexist-only mode.
 */
object AutoPatchPlan {

    val SUPPORTED_ANDROID_VERSIONS: List<Int> = listOf(12, 13, 14, 15, 16, 17)

    val CONFLICT_MARKERS: List<String> = listOf(
        "NTHooks", "ntmanager/NTHooks", "Landroid/security/ntmanager/",
        "KaoriosHook", "KaoriosHooks", "Landroid/security/kaorios/",
        "com/android/internal/util/kaorios", "KaoriProps", "KaoriKeybox",
        "KaoriFeatureOverrides"
    )

    data class BatchOutcome<T>(
        val ok: Boolean,
        val payload: T
    )

    data class RetryOutcome<T>(
        val ok: Boolean,
        val sdkInt: Int,
        val patchMode: PatchMode,
        val scripts: List<String>,
        val retriedWithRemoveHooks: Boolean,
        val payload: T
    )

    fun normalizeAndroidVersionToSdk(versionOrSdk: Int): Int = when {
        versionOrSdk == 12 -> 31
        versionOrSdk in 13..27 -> versionOrSdk + 20
        versionOrSdk >= 28 -> versionOrSdk
        else -> throw IllegalArgumentException(
            "Unsupported androidVersion '$versionOrSdk'. Pass Android version 12..17 or SDK_INT >= 28."
        )
    }

    /** Maps a runtime `Build.VERSION.SDK_INT` to the closest selectable version in 12..17. */
    fun sdkIntToAndroidVersion(sdkInt: Int): Int = when {
        sdkInt <= 32 -> 12
        sdkInt == 33 -> 13
        sdkInt == 34 -> 14
        sdkInt == 35 -> 15
        sdkInt == 36 -> 16
        else -> 17
    }

    fun autoScriptsFor(sdkInt: Int, hasConflicts: Boolean): List<String> {
        val scripts = mutableListOf<String>()
        if (hasConflicts) scripts += "remove_hooks"
        if (sdkInt == 35) scripts += "remove_invoke_custom" // A15 only R8 invoke-custom
        if (sdkInt >= 37) scripts += "remove_build_flag"    // A17 Build$VERSION flags
        scripts += "dex_redivision"
        scripts += "kaoriostoolbox_206"
        scripts += "hide_dev_options"
        scripts += "hide_app"
        scripts += "spoof_installed_source"
        return scripts
    }

    fun autoPatchModeFor(sdkInt: Int): PatchMode =
        if (sdkInt >= 37) PatchMode.ALL else PatchMode.ORIGINAL

    /** Scans decompiled smali roots for legacy/conflicting ROM or old Kaorios hook markers. */
    fun scanConflicts(roots: List<File>): List<String> {
        val hits = linkedSetOf<String>()
        for (root in roots) {
            if (!root.isDirectory) continue
            val seq = root.walkTopDown()
                .filter { it.isFile && it.name.endsWith(".smali", ignoreCase = true) }
            for (file in seq) {
                val rel = file.invariantSeparatorsPath
                if (rel.contains("/com/android/internal/util/kaorios/", ignoreCase = true)) {
                    hits += "com/android/internal/util/kaorios"
                }
                if (rel.contains("/android/security/kaorios/", ignoreCase = true)) {
                    hits += "Landroid/security/kaorios/"
                }
                val lines = runCatching { file.readLines() }.getOrDefault(emptyList())
                for (line in lines) {
                    val t = line.trimStart()
                    if (!t.startsWith("invoke-")) continue
                    for (marker in CONFLICT_MARKERS) {
                        if (marker !in hits && line.contains(marker, ignoreCase = true)) {
                            hits += marker
                        }
                    }
                }
            }
        }
        return hits.toList()
    }

    /**
     * Runs the derived script plan and retries once with `remove_hooks` prepended
     * if the first run fails and `remove_hooks` was not already included.
     */
    suspend fun <T> runWithConflictRetry(
        sdkInt: Int,
        hasConflicts: Boolean,
        onRetry: () -> Unit = {},
        runBatch: suspend (scripts: List<String>, mode: PatchMode) -> BatchOutcome<T>
    ): RetryOutcome<T> {
        val mode = autoPatchModeFor(sdkInt)
        var scripts = autoScriptsFor(sdkInt, hasConflicts)
        var outcome = runBatch(scripts, mode)
        var retried = false
        if (!outcome.ok && !scripts.contains("remove_hooks")) {
            retried = true
            onRetry()
            scripts = listOf("remove_hooks") + scripts
            outcome = runBatch(scripts, mode)
        }
        return RetryOutcome(
            ok = outcome.ok,
            sdkInt = sdkInt,
            patchMode = mode,
            scripts = scripts,
            retriedWithRemoveHooks = retried,
            payload = outcome.payload
        )
    }
}
