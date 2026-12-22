package com.kaorios.patcher.domain.actions

import android.content.Context
import com.kaorios.patcher.R
import com.kaorios.patcher.data.log.LogSink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Executes the full Android-version-only auto-patch pipeline on a prepared workspace:
 * conflict scan -> derived scripts & patch mode -> fail-fast ActionRunner execution
 * (with one forced `remove_hooks` retry on failure if not already included).
 */
object AutoPatchExecutor {

    data class Result(
        val ok: Boolean,
        val androidVersion: Int,
        val sdkInt: Int,
        val patchMode: PatchMode,
        val conflictsDetected: List<String>,
        val scripts: List<String>,
        val retriedWithRemoveHooks: Boolean,
        val results: List<ActionRunner.RunResult>,
        val error: String? = null
    )

    suspend fun run(
        ctx: Context,
        workDir: File,
        roots: List<File>,
        androidVersion: Int,
        progress: (String) -> Unit = {}
    ): Result {
        require(roots.isNotEmpty()) { "Workspace has no *_dex_decomp directories." }
        val sdk = AutoPatchPlan.normalizeAndroidVersionToSdk(androidVersion)

        progress(ctx.getString(R.string.auto_patch_progress_scan))
        LogSink.section("AutoPatch", "scan conflicts · Android $androidVersion (SDK $sdk)")
        val conflicts = withContext(Dispatchers.IO) {
            AutoPatchPlan.scanConflicts(roots)
        }
        LogSink.i("AutoPatch", "conflicts=${conflicts.size} ${conflicts.joinToString()}")

        val retryOutcome = AutoPatchPlan.runWithConflictRetry(
            sdkInt = sdk,
            hasConflicts = conflicts.isNotEmpty(),
            onRetry = {
                LogSink.i("AutoPatch", "run failed, retrying once with remove_hooks prepended")
                progress(ctx.getString(R.string.auto_patch_progress_retry))
            }
        ) { scripts, mode ->
            val selected = scripts.map { id ->
                ActionsRegistry.all.firstOrNull { it.script.id == id }
                    ?: error("Unknown script id '$id' in auto-patch plan")
            }
            Toolbox206Config.update(KaoriosPayloadAssets.OFFLINE_TAG)
            UpdateKaoriosDexConfig.update(KaoriosPayloadAssets.OFFLINE_TAG)

            val ordered = ActionsRegistry.sortForExecution(selected)
            LogSink.section("AutoPatch", "run ${ordered.size} script(s) · mode=$mode: ${ordered.joinToString { it.script.id }}")
            val runner = ActionRunner(ctx, workDir, roots, patchMode = mode)
            val runResults = mutableListOf<ActionRunner.RunResult>()
            for (entry in ordered) {
                progress(ctx.getString(R.string.progress_action_running_fmt, entry.script.id))
                val res = runner.run(entry.script, progress)
                runResults += res
                if (!res.ok) {
                    LogSink.w("AutoPatch", "stopped after FAIL · ${entry.script.id}: ${res.error}")
                    break
                }
            }
            AutoPatchPlan.BatchOutcome(
                ok = runResults.all { it.ok },
                payload = runResults
            )
        }

        val failedError = if (retryOutcome.ok) null else {
            val failed = retryOutcome.payload.lastOrNull { !it.ok }
            if (failed != null) "${failed.scriptId}: ${failed.error ?: "failed"}"
            else "auto_patch failed"
        }

        return Result(
            ok = retryOutcome.ok,
            androidVersion = androidVersion,
            sdkInt = retryOutcome.sdkInt,
            patchMode = retryOutcome.patchMode,
            conflictsDetected = conflicts,
            scripts = retryOutcome.scripts,
            retriedWithRemoveHooks = retryOutcome.retriedWithRemoveHooks,
            results = retryOutcome.payload,
            error = failedError
        )
    }
}
