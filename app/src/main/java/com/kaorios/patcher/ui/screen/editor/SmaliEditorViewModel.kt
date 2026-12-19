package com.kaorios.patcher.ui.screen.editor

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.kaorios.patcher.R
import com.kaorios.patcher.data.log.LogSink
import com.kaorios.patcher.data.settings.EditorPrefs
import com.kaorios.patcher.data.workspace.DexEditedStore
import com.kaorios.patcher.editor.SmaliParse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class SmaliEditorViewModel(app: Application) : AndroidViewModel(app) {

    data class UiState(
        val filePath: String = "",
        val fileName: String = "",
        val workDir: String = "",
        val dexDirName: String? = null,
        val rootDecompDir: String? = null,
        val dexVersion: Int = 39,
        val loaded: Boolean = false,
        val content: String = "",
        val originalContent: String = "",
        val dirty: Boolean = false,
        val info: String? = null,
        val prefs: EditorPrefs.Snapshot = EditorPrefs.Snapshot(),
        val methods: List<SmaliParse.MethodEntry> = emptyList(),
        val strings: List<SmaliParse.StringEntry> = emptyList()
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            EditorPrefs.flow(getApplication()).collect { prefs ->
                _state.value = _state.value.copy(prefs = prefs)
            }
        }
    }

    fun load(workDirPath: String, filePath: String) = viewModelScope.launch {
        val workDirCanonical = runCatching { File(workDirPath).canonicalFile }.getOrElse {
            LogSink.e("Editor", "Invalid workDir $workDirPath", it)
            return@launch
        }
        val file = runCatching { File(filePath).canonicalFile }.getOrElse {
            LogSink.e("Editor", "Invalid filePath $filePath", it)
            return@launch
        }
        if (!file.toPath().startsWith(workDirCanonical.toPath())) {
            LogSink.e("Editor", "Refused to open path outside workspace: $filePath")
            _state.value = _state.value.copy(
                filePath = "",
                fileName = File(filePath).name,
                workDir = workDirCanonical.absolutePath,
                loaded = false,
                info = "Path escapes workspace boundary"
            )
            return@launch
        }

        val current = _state.value
        if (current.loaded && current.filePath == file.absolutePath && current.dirty) {
            return@launch
        }

        val text = withContext(Dispatchers.IO) {
            runCatching { file.readText() }.getOrElse {
                LogSink.e("Editor", "Cannot read ${file.absolutePath}", it)
                ""
            }
        }
        val afterRead = _state.value
        if (afterRead.loaded && afterRead.filePath == file.absolutePath && afterRead.dirty) {
            return@launch
        }

        val (root, dexDir) = resolveDexContext(workDirCanonical, file)
        val version = if (root != null && dexDir != null) {
            DexEditedStore.read(root)[dexDir]?.version ?: 39
        } else 39

        val methods = SmaliParse.parseMethods(text)
        val strings = SmaliParse.parseStrings(text)

        _state.value = _state.value.copy(
            filePath = file.absolutePath,
            fileName = file.name,
            workDir = workDirCanonical.absolutePath,
            rootDecompDir = root?.absolutePath,
            dexDirName = dexDir,
            dexVersion = version,
            loaded = true,
            content = text,
            originalContent = text,
            dirty = false,
            methods = methods,
            strings = strings
        )
        LogSink.i("Editor", "Opened ${file.absolutePath} (dex v$version)")
    }

    private fun resolveDexContext(workDir: File, file: File): Pair<File?, String?> {
        var cur: File? = file.parentFile
        while (cur != null) {
            val parent = cur.parentFile ?: break
            if (parent.absolutePath == workDir.absolutePath) break
            if (parent.name.endsWith("_dex_decomp")) {
                return parent to cur.name
            }
            cur = parent
        }
        return null to null
    }

    fun onContentChanged(newText: String) {
        val s = _state.value
        if (newText == s.content) return
        _state.value = s.copy(
            content = newText,
            dirty = newText != s.originalContent,
            methods = SmaliParse.parseMethods(newText),
            strings = SmaliParse.parseStrings(newText)
        )
    }

    suspend fun saveNow(): Boolean {
        val s = _state.value
        if (!s.loaded || s.filePath.isBlank() || s.workDir.isBlank()) return false
        val workRoot = runCatching { File(s.workDir).canonicalFile.toPath() }.getOrNull() ?: return false
        val targetFile = runCatching { File(s.filePath).canonicalFile }.getOrNull() ?: return false
        if (!targetFile.toPath().startsWith(workRoot)) {
            val msg = "Refused to save outside workspace: ${s.fileName}"
            LogSink.e("Editor", msg)
            _state.value = _state.value.copy(dirty = true, info = msg)
            return false
        }

        val contentToSave = s.content
        val writeError = withContext(NonCancellable + Dispatchers.IO) {
            runCatching {
                val parent = targetFile.parentFile
                if (parent != null && !parent.exists()) parent.mkdirs()
                val tmp = File(parent, ".${targetFile.name}.${System.nanoTime()}.tmp")
                try {
                    tmp.writeText(contentToSave, Charsets.UTF_8)
                    try {
                        Files.move(
                            tmp.toPath(),
                            targetFile.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE
                        )
                    } catch (_: Throwable) {
                        Files.move(
                            tmp.toPath(),
                            targetFile.toPath(),
                            StandardCopyOption.REPLACE_EXISTING
                        )
                    }
                } finally {
                    if (tmp.exists()) tmp.delete()
                }
                s.rootDecompDir?.let { root ->
                    s.dexDirName?.let { dir ->
                        DexEditedStore.setEditedFlag(File(root), dir, 1)
                        LogSink.i("Editor", "Marked ${File(root).name}/$dir as edited (value=1)")
                    }
                }
            }.exceptionOrNull()
        }

        if (writeError != null) {
            LogSink.e("Editor", "Save failed for ${s.filePath}", writeError)
            _state.value = _state.value.copy(
                dirty = true,
                info = "Save failed: ${writeError.message ?: writeError.javaClass.simpleName}"
            )
            return false
        }

        _state.value = _state.value.let { cur ->
            val stillDirty = cur.content != contentToSave
            cur.copy(
                originalContent = contentToSave,
                dirty = stillDirty,
                info = getApplication<Application>().getString(R.string.editor_saved_info_fmt, cur.fileName)
            )
        }
        return true
    }

    fun save() = viewModelScope.launch {
        saveNow()
    }

    fun saveAndExit(onResult: (Boolean) -> Unit) = viewModelScope.launch {
        val ok = saveNow()
        onResult(ok)
    }

    fun autoSaveIfNeeded() {
        if (_state.value.prefs.autoSave && _state.value.dirty) save()
    }

    fun consumeInfo() {
        _state.value = _state.value.copy(info = null)
    }

    /**
     * Tìm file smali tương ứng type trong cùng workspace.
     * Ví dụ Lcom/foo/Bar; → tìm trong tất cả *_dex_decomp/<classesN>/com/foo/Bar.smali
     */
    fun resolveTypeToFile(type: String): File? {
        val workDirPath = _state.value.workDir
        if (workDirPath.isBlank()) return null
        val rel = runCatching { SmaliParse.typeToSmaliRelPath(type) }.getOrNull() ?: return null
        val workDir = runCatching { File(workDirPath).canonicalFile }.getOrNull() ?: return null
        val workRoot = workDir.toPath()
        val decompDirs = workDir.listFiles { f -> f.isDirectory && f.name.endsWith("_dex_decomp") }
            ?: return null
        for (dir in decompDirs) {
            val subDirs = dir.listFiles { f -> f.isDirectory } ?: continue
            for (sub in subDirs) {
                val subCanonical = runCatching { sub.canonicalFile }.getOrNull() ?: continue
                if (!subCanonical.toPath().startsWith(workRoot)) continue
                val candidate = runCatching { File(subCanonical, rel).canonicalFile }.getOrNull() ?: continue
                if (candidate.toPath().startsWith(subCanonical.toPath()) &&
                    candidate.toPath().startsWith(workRoot) &&
                    candidate.isFile
                ) {
                    return candidate
                }
            }
        }
        return null
    }
}
