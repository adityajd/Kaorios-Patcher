package com.kaorios.patcher.ui.screen.picker

import android.app.Application
import android.net.Uri
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.kaorios.patcher.R
import com.kaorios.patcher.data.framework.SystemFrameworkReader
import com.kaorios.patcher.data.log.LogSink
import com.kaorios.patcher.domain.actions.AutoPatchExecutor
import com.kaorios.patcher.domain.actions.AutoPatchPlan
import com.kaorios.patcher.domain.model.WorkMode
import com.kaorios.patcher.domain.usecase.BuildUseCase
import com.kaorios.patcher.domain.usecase.PrepareWorkspaceUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

class JarPickerViewModel(app: Application) : AndroidViewModel(app) {

    data class JarEntry(
        val source: PrepareWorkspaceUseCase.Input.Source? = null,
        val displayName: String,
        val logicalName: String
    )

    data class AutoPatchSuccessUi(
        val workDir: String,
        val androidVersion: Int,
        val sdkInt: Int,
        val moduleTag: String,
        val outputName: String,
        val conflictsDetected: List<String>,
        val retriedWithRemoveHooks: Boolean,
        val toolboxApkName: String?
    )

    data class UiState(
        val mode: WorkMode = WorkMode.KAORIOS_PATCHER,
        val entries: List<JarEntry> = emptyList(),
        val detectedSdkInt: Int = Build.VERSION.SDK_INT,
        val detectedAndroidVersion: Int = AutoPatchPlan.sdkIntToAndroidVersion(Build.VERSION.SDK_INT),
        val selectedAndroidVersion: Int = AutoPatchPlan.sdkIntToAndroidVersion(Build.VERSION.SDK_INT),
        val running: Boolean = false,
        val progressStage: String = "",
        val progressCurrent: Int = 0,
        val progressTotal: Int = 0,
        val error: String? = null,
        val workDir: String? = null,
        val autoPatchSuccess: AutoPatchSuccessUi? = null,
        val systemFrameworkAvailable: Boolean = false
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var buildJob: Job? = null

    /**
     * Cancel running extraction/patch/build job if active.
     */
    fun cancelBuild() {
        val hadJob = buildJob?.isActive == true
        buildJob?.cancel()
        buildJob = null
        if (hadJob || _state.value.running) {
            _state.value = _state.value.copy(running = false)
            LogSink.d("JarPicker", "Job cancelled by user")
        }
    }

    override fun onCleared() {
        super.onCleared()
        cancelBuild()
    }

    fun setMode(mode: WorkMode) {
        val current = _state.value
        if (current.mode == mode && current.entries.isNotEmpty()) return
        val app = getApplication<Application>()
        val defaults = when (mode) {
            WorkMode.KAORIOS_PATCHER -> listOf(
                JarEntry(null, app.getString(R.string.picker_placeholder_framework), "framework"),
                JarEntry(null, app.getString(R.string.picker_placeholder_services), "services")
            )
            WorkMode.OTHER_JAR -> listOf(JarEntry(null, app.getString(R.string.picker_placeholder_jar), "input"))
        }
        val detectedSdk = Build.VERSION.SDK_INT
        val detectedVer = AutoPatchPlan.sdkIntToAndroidVersion(detectedSdk)
        _state.value = UiState(
            mode = mode,
            entries = defaults,
            detectedSdkInt = detectedSdk,
            detectedAndroidVersion = detectedVer,
            selectedAndroidVersion = detectedVer,
            systemFrameworkAvailable = SystemFrameworkReader.isAvailable()
        )
    }

    fun selectAndroidVersion(version: Int) {
        if (version !in AutoPatchPlan.SUPPORTED_ANDROID_VERSIONS) return
        _state.value = _state.value.copy(selectedAndroidVersion = version, error = null)
    }

    fun consumeAutoPatchSuccess() {
        _state.value = _state.value.copy(autoPatchSuccess = null)
    }

    fun onSafPicked(index: Int, uri: Uri, displayName: String) {
        updateEntry(index) { entry ->
            val logical = if (_state.value.mode == WorkMode.KAORIOS_PATCHER) entry.logicalName
            else sanitizeName(displayName)
            JarEntry(
                source = PrepareWorkspaceUseCase.Input.Source.Saf(uri),
                displayName = displayName,
                logicalName = logical
            )
        }
    }

    fun onSystemPicked(index: Int, filePath: String, displayName: String) {
        updateEntry(index) { entry ->
            val logical = if (_state.value.mode == WorkMode.KAORIOS_PATCHER) entry.logicalName
            else sanitizeName(displayName)
            JarEntry(
                source = PrepareWorkspaceUseCase.Input.Source.FilePath(filePath),
                displayName = getApplication<Application>().getString(
                    R.string.picker_display_system_fmt,
                    displayName
                ),
                logicalName = logical
            )
        }
    }

    private fun updateEntry(index: Int, mutator: (JarEntry) -> JarEntry) {
        val current = _state.value
        val updated = current.entries.toMutableList().apply {
            this[index] = mutator(this[index])
        }
        _state.value = current.copy(entries = updated, error = null)
    }

    fun listSystemFramework(): List<SystemFrameworkReader.Entry> = SystemFrameworkReader.listJars()

    fun start(onDone: (workDir: String) -> Unit) {
        val s = _state.value
        if (s.entries.any { it.source == null }) {
            _state.value = s.copy(error = getApplication<Application>().getString(R.string.picker_fill_all))
            return
        }
        if (s.running) return
        _state.value = s.copy(
            running = true,
            error = null,
            autoPatchSuccess = null,
            progressCurrent = 0,
            progressTotal = s.entries.size
        )

        buildJob = viewModelScope.launch {
            try {
                val input = PrepareWorkspaceUseCase.Input(
                    mode = s.mode,
                    inputs = s.entries.map {
                        PrepareWorkspaceUseCase.Input.JarInput(
                            logicalName = it.logicalName,
                            displayName = it.displayName,
                            source = it.source!!
                        )
                    }
                )
                val session = PrepareWorkspaceUseCase(getApplication()).invoke(input) { stage, cur, total ->
                    _state.value = _state.value.copy(
                        progressStage = stage,
                        progressCurrent = cur,
                        progressTotal = total
                    )
                }
                _state.value = _state.value.copy(running = false, workDir = session.workDir)
                onDone(session.workDir)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                LogSink.e("JarPicker", "Prepare workspace failed", t)
                _state.value = _state.value.copy(running = false, error = t.message ?: t.toString())
            }
        }
    }

    /**
     * One-shot UI flow for `KAORIOS_PATCHER`:
     * prepare -> conflict scan -> Android-version-derived scripts (with 1 forced remove_hooks retry)
     * -> fail-closed verify -> build & export Magisk/KernelSU module ZIP.
     */
    fun startAutoPatchAndBuild(
        exportTreeUri: Uri,
        includeToolboxApk: Boolean
    ) {
        val s = _state.value
        if (s.mode != WorkMode.KAORIOS_PATCHER) return
        val app = getApplication<Application>()
        if (s.entries.any { it.source == null }) {
            _state.value = s.copy(error = app.getString(R.string.picker_fill_all))
            return
        }
        if (s.running) return

        val androidVersion = s.selectedAndroidVersion
        _state.value = s.copy(
            running = true,
            error = null,
            autoPatchSuccess = null,
            progressStage = app.getString(R.string.progress_starting),
            progressCurrent = 0,
            progressTotal = s.entries.size
        )

        buildJob = viewModelScope.launch {
            try {
                // 1. Prepare workspace
                val input = PrepareWorkspaceUseCase.Input(
                    mode = WorkMode.KAORIOS_PATCHER,
                    inputs = s.entries.map {
                        PrepareWorkspaceUseCase.Input.JarInput(
                            logicalName = it.logicalName,
                            displayName = it.displayName,
                            source = it.source!!
                        )
                    }
                )
                val session = PrepareWorkspaceUseCase(app).invoke(input) { stage, cur, total ->
                    _state.value = _state.value.copy(
                        progressStage = stage,
                        progressCurrent = cur,
                        progressTotal = total
                    )
                }
                val workDir = File(session.workDir)
                val roots = session.slots.map { File(it.dexDecompDir) }

                // 2. Auto-patch using the exact shared Android-version-only plan
                _state.value = _state.value.copy(
                    workDir = session.workDir,
                    progressCurrent = 0,
                    progressTotal = 0
                )
                val patchOutcome = AutoPatchExecutor.run(
                    ctx = app,
                    workDir = workDir,
                    roots = roots,
                    androidVersion = androidVersion
                ) { stage ->
                    _state.value = _state.value.copy(progressStage = stage)
                }

                // 3. Fail closed: never package stock or half-patched jars into a module zip.
                if (!patchOutcome.ok) {
                    val reason = patchOutcome.error ?: app.getString(R.string.browser_unknown_error)
                    LogSink.e("AutoPatch", "ABORT module build — $reason")
                    _state.value = _state.value.copy(
                        running = false,
                        error = app.getString(R.string.auto_patch_aborted_fmt, reason)
                    )
                    return@launch
                }

                // 4. Build & export module zip
                _state.value = _state.value.copy(
                    progressStage = app.getString(R.string.auto_patch_progress_build_module)
                )
                val buildRes = BuildUseCase(app).invoke(
                    workDir = workDir,
                    mode = WorkMode.KAORIOS_PATCHER,
                    kind = BuildUseCase.BuildKind.MODULE,
                    exportTreeUri = exportTreeUri,
                    includeToolboxApk = includeToolboxApk
                ) { stage ->
                    _state.value = _state.value.copy(progressStage = stage)
                }
                val outputName = buildRes.outputs.firstOrNull()?.name.orEmpty()
                val tag = buildRes.moduleTag ?: app.getString(R.string.label_latest)
                _state.value = _state.value.copy(
                    running = false,
                    error = null,
                    autoPatchSuccess = AutoPatchSuccessUi(
                        workDir = session.workDir,
                        androidVersion = patchOutcome.androidVersion,
                        sdkInt = patchOutcome.sdkInt,
                        moduleTag = tag,
                        outputName = outputName,
                        conflictsDetected = patchOutcome.conflictsDetected,
                        retriedWithRemoveHooks = patchOutcome.retriedWithRemoveHooks,
                        toolboxApkName = buildRes.toolboxApkName
                    )
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                LogSink.e("AutoPatch", "Auto patch & build failed", t)
                _state.value = _state.value.copy(
                    running = false,
                    error = t.message ?: t.toString()
                )
            }
        }
    }

    private fun sanitizeName(displayName: String): String {
        val base = displayName.substringBeforeLast('.').ifEmpty { displayName }
        return base.replace(Regex("[^A-Za-z0-9_]"), "_").ifEmpty { "input" }
    }
}
