package com.kaorios.patcher.mcp

import android.content.Context
import android.os.Build
import android.os.Environment
import com.kaorios.patcher.data.framework.SystemFrameworkReader
import com.kaorios.patcher.data.log.LogSink
import com.kaorios.patcher.data.workspace.DexEditedStore
import com.kaorios.patcher.data.workspace.Workspace
import com.kaorios.patcher.domain.actions.ActionRunner
import com.kaorios.patcher.domain.actions.ActionState
import com.kaorios.patcher.domain.actions.ActionsRegistry
import com.kaorios.patcher.domain.actions.KaoriosPayloadAssets
import com.kaorios.patcher.domain.actions.PatchMode
import com.kaorios.patcher.domain.actions.Toolbox206Config
import com.kaorios.patcher.domain.actions.UpdateKaoriosDexConfig
import com.kaorios.patcher.domain.actions.scripts.DexRedivisionScript
import com.kaorios.patcher.domain.model.WorkMode
import com.kaorios.patcher.domain.usecase.BuildUseCase
import com.kaorios.patcher.domain.usecase.PrepareWorkspaceUseCase
import com.kaorios.patcher.editor.Smali2Java
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Connects [McpHandler] tool calls to KaoriosPatcher's real workspace,
 * action scripts, JADX decompiler, and Magisk/KernelSU module builder.
 */
class AndroidMcpBackend(private val ctx: Context) : McpBackend {

    private val mutationMutex = Mutex()
    @Volatile
    private var activeWorkDir: File? = null

    internal companion object {
        internal val CONFLICT_MARKERS = listOf(
            "NTHooks", "ntmanager/NTHooks", "Landroid/security/ntmanager/",
            "KaoriosHook", "KaoriosHooks", "Landroid/security/kaorios/",
            "com/android/internal/util/kaorios", "KaoriProps", "KaoriKeybox",
            "KaoriFeatureOverrides",
            "ProjectRYUHook", "Landroid/security/ProjectRYUHook;", "com/projectryu/",
            "projectryu\$stock\$"
        )

        internal fun normalizeAndroidVersionToSdk(versionOrSdk: Int): Int = when {
            versionOrSdk == 12 -> 31
            versionOrSdk in 13..27 -> versionOrSdk + 20
            versionOrSdk >= 28 -> versionOrSdk
            else -> throw IllegalArgumentException(
                "Unsupported androidVersion '$versionOrSdk'. Pass Android version 12..17 or SDK_INT >= 28."
            )
        }

        internal fun autoScriptsFor(sdkInt: Int, hasConflicts: Boolean): List<String> {
            val scripts = mutableListOf<String>()
            if (hasConflicts) scripts += "remove_hooks"
            if (sdkInt >= 35) scripts += "remove_invoke_custom" // A15+ R8 invoke-custom
            if (sdkInt >= 37) scripts += "remove_build_flag"    // A17 Build$VERSION flags
            scripts += "dex_redivision"
            scripts += "kaoriostoolbox_206"
            scripts += "hide_dev_options"
            scripts += "hide_app"
            scripts += "spoof_installed_source"
            return scripts
        }

        internal fun autoPatchModeFor(sdkInt: Int): String =
            if (sdkInt >= 37) "ALL" else "ORIGINAL"

        internal fun isJsonOk(rawJson: String): Boolean = runCatching {
            Json.parseToJsonElement(rawJson).jsonObject["ok"]?.jsonPrimitive?.booleanOrNull == true
        }.getOrDefault(false)

        internal fun shouldBuildAfterAutoRun(runOk: Boolean): Boolean = runOk

        internal fun resolveWorkDirContained(
            rootDir: File,
            explicit: String?,
            activeWorkDir: File?,
            required: Boolean = true
        ): File? {
            val rootCanonical = rootDir.canonicalFile
            val rootPath = rootCanonical.toPath()

            if (!explicit.isNullOrBlank()) {
                require('\u0000' !in explicit) { "Invalid workDir: contains null byte" }
                val raw = File(explicit)
                val candidate = (if (raw.isAbsolute) raw else File(rootCanonical, explicit)).canonicalFile
                val candPath = candidate.toPath()
                require(candPath.startsWith(rootPath) && candPath != rootPath) {
                    "workDir escapes workspace root: $explicit"
                }
                require(candidate.isDirectory) {
                    "Workspace directory not found: $explicit"
                }
                return candidate
            }

            if (activeWorkDir != null) {
                val activeCanon = activeWorkDir.canonicalFile
                val activePath = activeCanon.toPath()
                if (activePath.startsWith(rootPath) && activePath != rootPath && activeCanon.isDirectory) {
                    return activeCanon
                }
            }

            val latest = rootCanonical.listFiles()
                ?.filter { it.isDirectory }
                ?.map { it.canonicalFile }
                ?.filter { it.toPath().startsWith(rootPath) && it.toPath() != rootPath }
                ?.maxByOrNull { it.lastModified() }
            if (latest != null) return latest

            if (required) {
                error("No active workspace found. Call prepare_workspace first or pass workDir.")
            }
            return null
        }

        internal fun resolveSafeExportDir(exportDir: String, allowedRoots: List<File>): File {
            require(exportDir.isNotBlank() && '\u0000' !in exportDir) {
                "Invalid exportDir"
            }
            val destDir = File(exportDir).canonicalFile
            val destPath = destDir.toPath()
            val allowed = allowedRoots.map { it.canonicalFile.toPath() }
                .any { base -> destPath.startsWith(base) }
            require(allowed) {
                "exportDir is outside allowed directories (workspace output or Downloads): $exportDir"
            }
            return destDir
        }

        internal fun copyOutputsSafely(
            outputs: List<File>,
            exportDir: String,
            allowedRoots: List<File>
        ): List<String> {
            val destDir = resolveSafeExportDir(exportDir, allowedRoots)
            if (!destDir.exists() && !destDir.mkdirs()) {
                error("Cannot create exportDir: $exportDir")
            }
            val destDirPath = destDir.toPath()
            val copiedPaths = mutableListOf<String>()
            outputs.forEach { outFile ->
                val srcCanon = outFile.canonicalFile
                val dest = File(destDir, outFile.name).canonicalFile
                require(dest.toPath().startsWith(destDirPath)) {
                    "Output filename escapes exportDir: ${outFile.name}"
                }
                val sameFile = srcCanon == dest ||
                    (srcCanon.exists() && dest.exists() && runCatching {
                        Files.isSameFile(srcCanon.toPath(), dest.toPath())
                    }.getOrDefault(false))
                if (!sameFile) {
                    srcCanon.copyTo(dest, overwrite = true)
                }
                copiedPaths += dest.absolutePath
            }
            return copiedPaths
        }

        internal fun applySmaliEdit(
            path: String,
            existing: String,
            content: String?,
            target: String?,
            replacement: String?
        ): String {
            require(!(content != null && (target != null || replacement != null))) {
                "Provide either 'content' or both 'target' and 'replacement', not both."
            }
            return when {
                content != null -> content
                target != null && replacement != null -> {
                    require(target.isNotEmpty()) { "Target snippet must not be empty" }
                    val firstIdx = existing.indexOf(target)
                    require(firstIdx >= 0) { "Target snippet not found in $path" }
                    val secondIdx = existing.indexOf(target, firstIdx + target.length)
                    require(secondIdx < 0) {
                        "Target snippet matched multiple locations in $path; provide a more specific target."
                    }
                    existing.substring(0, firstIdx) + replacement + existing.substring(firstIdx + target.length)
                }
                else -> throw IllegalArgumentException("Provide either 'content' or both 'target' and 'replacement'.")
            }
        }
    }

    private fun resolveWorkDir(explicit: String?, required: Boolean = true): File? {
        val resolved = resolveWorkDirContained(
            rootDir = Workspace.rootDir(ctx),
            explicit = explicit,
            activeWorkDir = activeWorkDir,
            required = required
        )
        if (resolved != null) {
            activeWorkDir = resolved
        }
        return resolved
    }

    private fun allowedExportRoots(workDir: File): List<File> = listOfNotNull(
        Workspace.outputDir(workDir),
        runCatching { Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS) }.getOrNull()
    )

    private fun resolveSafePath(baseDir: File, relativeOrChild: String): File {
        require('\u0000' !in relativeOrChild) {
            "Path contains null byte: $relativeOrChild"
        }
        val raw = File(relativeOrChild)
        val resolved = if (raw.isAbsolute) raw.canonicalFile else File(baseDir, relativeOrChild).canonicalFile
        val basePath = baseDir.canonicalFile.toPath()
        require(resolved.toPath().startsWith(basePath)) {
            "Path escapes workspace boundary: $relativeOrChild"
        }
        return resolved
    }

    private fun findDecompRoots(workDir: File): List<File> =
        workDir.listFiles()
            ?.filter { it.isDirectory && it.name.endsWith("_dex_decomp") }
            ?.sortedBy { it.name }
            ?: emptyList()

    private fun detectWorkMode(roots: List<File>): WorkMode {
        val names = roots.map { it.name.removeSuffix("_dex_decomp") }.toSet()
        return if (names.containsAll(setOf("framework", "services"))) WorkMode.KAORIOS_PATCHER else WorkMode.OTHER_JAR
    }

    override suspend fun patcherStatus(workDir: String?): String = withContext(Dispatchers.IO) {
        val wd = resolveWorkDir(workDir, required = false)
        val roots = if (wd != null) findDecompRoots(wd) else emptyList()
        val actionState = wd?.let { ActionState.read(it) }

        buildJsonObject {
            put("offlinePayloadTag", KaoriosPayloadAssets.OFFLINE_TAG)
            put("offlineFrameworkCommit", KaoriosPayloadAssets.OFFLINE_FRAMEWORK_COMMIT)
            putJsonObject("device") {
                put("model", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
                put("androidRelease", Build.VERSION.RELEASE)
                put("sdkInt", Build.VERSION.SDK_INT)
                put("abi", Build.SUPPORTED_ABIS.firstOrNull().orEmpty())
                put("systemFrameworkReadable", SystemFrameworkReader.isAvailable())
            }
            if (wd != null) {
                putJsonObject("workspace") {
                    put("workDir", wd.absolutePath)
                    put("mode", detectWorkMode(roots).name)
                    putJsonArray("roots") {
                        roots.forEach { root ->
                            val edited = DexEditedStore.read(root)
                            add(buildJsonObject {
                                put("name", root.name)
                                put("dexCount", edited.size)
                                putJsonArray("markedForBuild") {
                                    edited.filterValues { it.value == 1 }.keys.forEach {
                                        add(kotlinx.serialization.json.JsonPrimitive(it))
                                    }
                                }
                            })
                        }
                    }
                    putJsonObject("actionState") {
                        actionState?.scripts?.forEach { (id, entry) ->
                            put(id, entry.tag)
                        }
                    }
                }
            } else {
                put("workspace", kotlinx.serialization.json.JsonNull)
            }
            putJsonArray("availableScripts") {
                ActionsRegistry.all.forEach { entry ->
                    add(buildJsonObject {
                        put("id", entry.script.id)
                        put("displayName", entry.script.displayName)
                        put("group", entry.group.name)
                        put("opCount", entry.script.operations.size)
                    })
                }
            }
        }.toString()
    }

    override suspend fun getScriptsCatalog(): String = withContext(Dispatchers.IO) {
        buildJsonObject {
            put("offlinePayloadTag", KaoriosPayloadAssets.OFFLINE_TAG)
            put("offlineFrameworkCommit", KaoriosPayloadAssets.OFFLINE_FRAMEWORK_COMMIT)
            putJsonArray("scripts") {
                ActionsRegistry.all.forEach { entry ->
                    add(buildJsonObject {
                        put("id", entry.script.id)
                        put("displayName", entry.script.displayName)
                        put("group", entry.group.name)
                        put("priorityOrder", entry.priority.order)
                        put("opCount", entry.script.operations.size)
                        put("notes", scriptCompatibilityNote(entry.script.id))
                    })
                }
            }
        }.toString()
    }

    override suspend fun getPatchSkill(workDir: String?): String = withContext(Dispatchers.IO) {
        val wd = resolveWorkDir(workDir, required = false)
        val roots = if (wd != null) findDecompRoots(wd) else emptyList()
        val actionState = wd?.let { ActionState.read(it) }

        buildString {
            appendLine("# Kaorios Patcher MCP Agent Skill (`kaorios-patch-workflow`)")
            appendLine()
            appendLine("## 1. Live Environment Snapshot")
            appendLine("- Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.BRAND}/${Build.DEVICE})")
            appendLine("- Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}), Build: ${Build.DISPLAY}")
            appendLine("- Primary ABI: ${Build.SUPPORTED_ABIS.firstOrNull().orEmpty()}")
            appendLine("- Offline Payload Tag: `${KaoriosPayloadAssets.OFFLINE_TAG}` (Framework commit `${KaoriosPayloadAssets.OFFLINE_FRAMEWORK_COMMIT}`)")
            appendLine("- `/system/framework` readable: ${SystemFrameworkReader.isAvailable()}")
            if (wd != null) {
                appendLine("- Active workspace: `${wd.absolutePath}` (`${detectWorkMode(roots).name}`)")
                if (actionState != null && actionState.scripts.isNotEmpty()) {
                    appendLine("- Applied actions: ${actionState.scripts.entries.joinToString { "${it.key}=${it.value.tag}" }}")
                }
            } else {
                appendLine("- Active workspace: none yet (call `prepare_workspace` after user confirms target)")
            }
            appendLine()
            appendLine("## 2. AUTO MODE — the default. Ask ONLY the Android version.")
            appendLine("Do NOT interview the user about ROM type, existing hooks, patch selection, or output type.")
            appendLine("Everything else is derived automatically:")
            appendLine("- Ask the user ONE question: `Android version? (13 / 14 / 15 / 16 / 17)`.")
            appendLine("  If the user does not know, use the detected host SDK (${Build.VERSION.SDK_INT}) and say so.")
            appendLine("- Then call **`auto_patch(androidVersion=N, includeToolboxApk=true)`** — it does EVERYTHING:")
            appendLine("  prepare from /system jars → scan for conflicting ROM hooks (NTHooks/old Kaorios/custom) and")
            appendLine("  strip them automatically → pick the script set and patch mode from the Android version")
            appendLine("  (A15+ auto-adds `remove_invoke_custom`; A17+ auto-adds `remove_build_flag` + mode ALL) →")
            appendLine("  run with fail-fast + forced `remove_hooks` retry (max 2) → build the MODULE zip.")
            appendLine("- `auto_patch` returns run + build JSON with the output zip path. Hand that path to the user.")
            appendLine("- Only fall back to the manual `run_actions`/`build_output` flow if `auto_patch` reports")
            appendLine("  `ok:false` after its internal retries — then use the Section 4 diagnosis loop, fix with")
            appendLine("  `write_smali`, and re-run `auto_patch`.")
            appendLine("- NEVER combine `kaoriostoolbox_206` and `update_kaorios_dex` in the same call.")
            appendLine()
            appendLine("## 3. Available ActionScripts (reference — auto mode selects them for you)")
            ActionsRegistry.all.forEach { entry ->
                appendLine("- `${entry.script.id}` — **${entry.script.displayName}** (group=${entry.group.name}, ops=${entry.script.operations.size}): ${scriptCompatibilityNote(entry.script.id)}")
            }
            appendLine()
            appendLine("## 4. Manual Execution Workflow (only when auto_patch fails)")
            appendLine("1. Run `list_system_jars` if patching on-device, then `prepare_workspace(mode='KAORIOS_PATCHER', paths=...)` (or `OTHER_JAR` for single jar).")
            appendLine("2. If ROM has old Kaorios/NTHooks/custom ROM hooks, include `remove_hooks` BEFORE/WITH `kaoriostoolbox_206` (`run_actions` sorts by priority automatically).")
            appendLine("3. Pass `patchMode='ALL'` when `remove_build_flag` (A17) is included; otherwise `patchMode='ORIGINAL'` or `patchMode='ALL'` both work.")
            appendLine("4. Call `run_actions(scripts=[...], patchMode='ALL')` and immediately check BOTH the returned JSON `results`/`entries` AND `get_logs(limit=200)`.")
            appendLine("5. Run `build_output(kind='MODULE', exportDir='/sdcard/Download/KaoriosOut')` and check `get_logs(limit=200)` for dex compile counts, verifier pass lines, and output path.")
            appendLine()
            appendLine("## 5. Self-Diagnosis & ROM Adaptation Loop (Read Debug Logs -> Inspect -> Fix Smali -> Rebuild)")
            appendLine("If `run_actions` reports `ok: false`, any op returns non-zero / skipped unexpectedly, verifier fails, or `build_output` fails:")
            appendLine("1. Call `get_logs(limit=300)` to read exact exception stack traces, failing class/method signatures, or banned-keyword conflicts.")
            appendLine("2. Call `search_smali` and `read_smali` on the failing class in `framework_dex_decomp` or `services_dex_decomp`; use `decompile_to_java` when needed to understand ROM-specific logic (`HyperOS`, `OneUI`, `NTHooks`, custom ROM Keystore wrappers).")
            appendLine("3. Common fixes using `write_smali` (remember `write_smali` automatically marks that `classesN` for compilation in `dex_edited.json`):")
            appendLine("   - **Old hook / banned keyword (`NTHooks`, `CertificateChainIfNeeded`, old `Kaorios`)**: inspect the target method via `read_smali`, cleanly strip conflicting ROM hook instructions without breaking `.registers` or local flow, then re-run the script or apply the `KaoriosHook` call manually.")
            appendLine("   - **Register limit / `/range` overflow**: ensure non-range `invoke-*` only uses `v0..v15`/`p0..`, or switch to `invoke-static/range` / increase `.registers` safely.")
            appendLine("   - **Method signature or overload mismatch across ROMs**: locate the actual ROM overload with `search_smali(searchContent=true, query=...)` + `decompile_to_java`, adapt the hook call cleanly with `write_smali`.")
            appendLine("   - **Android 15 `invoke-custom` verifier error**: run `remove_invoke_custom` or locate remaining `invoke-custom` in offending class via `search_smali(searchContent=true, query='invoke-custom')` and patch with `write_smali`.")
            appendLine("   - **DEX 64K method limit overflow during build**: run `run_actions(scripts=['dex_redivision'], redivisionLimit=55000)`, check `get_logs`, then retry `build_output`.")
            appendLine("4. Re-run `build_output` and inspect `get_logs` until build & all verifiers succeed cleanly before delivering the module path to the user.")
        }
    }

    private fun scriptCompatibilityNote(id: String): String = when (id) {
        "kaoriostoolbox_206" -> "Offline KaoriosToolbox 2.0.6+ payload dex + A13-A17 framework/services/systemserver hooks. Mutually exclusive with update_kaorios_dex."
        "remove_hooks" -> "Strips pre-existing AOSP/Custom ROM/NTHooks/old Kaorios 1.0.9 hooks cleanly before patching."
        "remove_invoke_custom" -> "Android 15 (A15) R8 invoke-custom fix for framework/services inner classes."
        "remove_build_flag" -> "Android 17+ Build & Build\$VERSION field spoofing flags (requires patchMode='ALL' or 'BUILD')."
        "dex_redivision" -> "Rebalances classes*.dex method counts when a dex nears the 64K limit."
        "update_kaorios_dex" -> "Refreshes embedded Kaorios dex in a ROM that already has Kaorios hooks wired. Mutually exclusive with kaoriostoolbox_206."
        "hide_dev_options" -> "Hides Developer Options / ADB / USB debugging flags in framework/settings."
        "hide_app" -> "Package visibility / app hiding hooks inside services.jar."
        "spoof_installed_source" -> "Installer package / Play Store install source spoofing hooks."
        "disable_secure_flag" -> "Allows screenshots/screen recording in FLAG_SECURE windows."
        else -> "Custom patch action."
    }

    override suspend fun listSystemJars(): String = withContext(Dispatchers.IO) {
        val entries = SystemFrameworkReader.listJars()
        buildJsonObject {
            put("readable", SystemFrameworkReader.isAvailable())
            putJsonArray("jars") {
                entries.forEach { e ->
                    add(buildJsonObject {
                        put("name", e.file.name)
                        put("path", e.file.absolutePath)
                        put("sizeBytes", e.sizeBytes)
                        put("canRead", e.file.canRead())
                    })
                }
            }
        }.toString()
    }

    override suspend fun prepareWorkspace(mode: String, paths: List<String>?): String =
        mutationMutex.withLock {
            val workMode = runCatching { WorkMode.valueOf(mode.uppercase()) }
                .getOrElse { throw IllegalArgumentException("Unsupported mode '$mode'. Use KAORIOS_PATCHER or OTHER_JAR.") }

            val jarInputs = when (workMode) {
                WorkMode.KAORIOS_PATCHER -> {
                    val targets = if (!paths.isNullOrEmpty()) {
                        require(paths.size == 2) { "KAORIOS_PATCHER requires [framework.jar, services.jar] or omit paths." }
                        paths
                    } else {
                        listOf("/system/framework/framework.jar", "/system/framework/services.jar")
                    }
                    listOf(
                        PrepareWorkspaceUseCase.Input.JarInput(
                            logicalName = "framework",
                            displayName = File(targets[0]).name,
                            source = PrepareWorkspaceUseCase.Input.Source.FilePath(targets[0])
                        ),
                        PrepareWorkspaceUseCase.Input.JarInput(
                            logicalName = "services",
                            displayName = File(targets[1]).name,
                            source = PrepareWorkspaceUseCase.Input.Source.FilePath(targets[1])
                        )
                    )
                }
                WorkMode.OTHER_JAR -> {
                    val target = paths?.firstOrNull()
                        ?: throw IllegalArgumentException("OTHER_JAR requires paths=['/path/to/target.jar'].")
                    val name = File(target).name
                    val logical = name.removeSuffix(".jar").replace(Regex("[^A-Za-z0-9._-]"), "_")
                        .takeIf { it.isNotEmpty() && it != "." && it != ".." }
                        ?: "input"
                    listOf(
                        PrepareWorkspaceUseCase.Input.JarInput(
                            logicalName = logical,
                            displayName = name,
                            source = PrepareWorkspaceUseCase.Input.Source.FilePath(target)
                        )
                    )
                }
            }

            val session = PrepareWorkspaceUseCase(ctx).invoke(
                PrepareWorkspaceUseCase.Input(mode = workMode, inputs = jarInputs)
            )
            val wd = File(session.workDir).canonicalFile
            activeWorkDir = wd

            buildJsonObject {
                put("ok", true)
                put("workDir", session.workDir)
                put("mode", session.mode.name)
                putJsonArray("slots") {
                    session.slots.forEach { slot ->
                        add(buildJsonObject {
                            put("logicalName", slot.logicalName)
                            put("originalFileName", slot.originalFileName)
                            put("dexDecompDir", slot.dexDecompDir)
                        })
                    }
                }
            }.toString()
        }

    override suspend fun listFiles(workDir: String?, root: String?, subpath: String?, limit: Int): String =
        withContext(Dispatchers.IO) {
            val wd = resolveWorkDir(workDir)!!
            val base = if (!root.isNullOrBlank()) resolveSafePath(wd, root) else wd
            val targetDir = if (!subpath.isNullOrBlank()) resolveSafePath(base, subpath) else base
            require(targetDir.isDirectory) { "Not a directory: ${targetDir.relativeTo(wd).path}" }

            val items = targetDir.listFiles()
                ?.sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() }))
                ?.take(limit)
                ?: emptyList()

            buildJsonObject {
                put("workDir", wd.absolutePath)
                put("dir", targetDir.relativeTo(wd).path.replace('\\', '/').ifEmpty { "." })
                putJsonArray("entries") {
                    items.forEach { f ->
                        add(buildJsonObject {
                            put("name", f.name)
                            put("path", f.relativeTo(wd).path.replace('\\', '/'))
                            put("isDir", f.isDirectory)
                            put("sizeBytes", if (f.isFile) f.length() else 0L)
                        })
                    }
                }
            }.toString()
        }

    override suspend fun searchSmali(
        workDir: String?,
        query: String,
        searchContent: Boolean,
        maxResults: Int
    ): String = withContext(Dispatchers.IO) {
        val wd = resolveWorkDir(workDir)!!
        val roots = findDecompRoots(wd)
        val q = query.trim()
        require(q.isNotEmpty()) { "Query must not be empty" }

        val matches = mutableListOf<JsonObject>()
        outer@ for (root in roots) {
            val seq = root.walkTopDown().filter { it.isFile && it.name.endsWith(".smali", ignoreCase = true) }
            for (file in seq) {
                if (matches.size >= maxResults) break@outer
                val rel = file.relativeTo(wd).path.replace('\\', '/')
                if (!searchContent) {
                    if (rel.contains(q, ignoreCase = true)) {
                        matches += buildJsonObject {
                            put("path", rel)
                            put("sizeBytes", file.length())
                        }
                    }
                } else {
                    val lines = file.readLines()
                    lines.forEachIndexed { idx, line ->
                        if (matches.size >= maxResults) return@forEachIndexed
                        if (line.contains(q, ignoreCase = true)) {
                            matches += buildJsonObject {
                                put("path", rel)
                                put("line", idx + 1)
                                put("preview", line.trim().take(200))
                            }
                        }
                    }
                }
            }
        }

        buildJsonObject {
            put("query", q)
            put("searchContent", searchContent)
            put("count", matches.size)
            put("matches", JsonArray(matches))
        }.toString()
    }

    override suspend fun readSmali(workDir: String?, path: String, startLine: Int?, endLine: Int?): String =
        withContext(Dispatchers.IO) {
            val wd = resolveWorkDir(workDir)!!
            val file = resolveSafePath(wd, path)
            require(file.isFile) { "File not found: $path" }
            val allLines = file.readLines()
            val from = (startLine ?: 1).coerceIn(1, maxOf(1, allLines.size))
            val to = (endLine ?: minOf(allLines.size, from + 399)).coerceIn(from, maxOf(1, allLines.size))
            val slice = if (allLines.isEmpty()) emptyList() else allLines.subList(from - 1, to)

            buildJsonObject {
                put("path", file.relativeTo(wd).path.replace('\\', '/'))
                put("totalLines", allLines.size)
                put("startLine", from)
                put("endLine", if (allLines.isEmpty()) 0 else to)
                put("content", slice.joinToString("\n"))
            }.toString()
        }

    override suspend fun writeSmali(
        workDir: String?,
        path: String,
        content: String?,
        target: String?,
        replacement: String?
    ): String = mutationMutex.withLock {
        withContext(Dispatchers.IO) {
            val wd = resolveWorkDir(workDir)!!
            val file = resolveSafePath(wd, path)
            require(file.isFile) { "File not found: $path" }

            val existing = if (content == null) file.readText() else ""
            val newText = applySmaliEdit(path, existing, content, target, replacement)

            val tmp = File(file.parentFile, ".${file.name}.${System.nanoTime()}.tmp")
            try {
                tmp.writeText(newText, Charsets.UTF_8)
                try {
                    Files.move(
                        tmp.toPath(),
                        file.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE
                    )
                } catch (_: Throwable) {
                    Files.move(
                        tmp.toPath(),
                        file.toPath(),
                        StandardCopyOption.REPLACE_EXISTING
                    )
                }
            } finally {
                if (tmp.exists()) tmp.delete()
            }
            val markedDex = markContainingDexIfAny(wd, file)
            LogSink.i("MCP", "write_smali ${file.relativeTo(wd).path} markedDex=$markedDex")

            buildJsonObject {
                put("ok", true)
                put("path", file.relativeTo(wd).path.replace('\\', '/'))
                put("bytes", newText.toByteArray(Charsets.UTF_8).size)
                if (markedDex != null) put("markedDex", markedDex)
            }.toString()
        }
    }

    private fun markContainingDexIfAny(workDir: File, file: File): String? {
        val rel = file.relativeTo(workDir).path.replace('\\', '/')
        val parts = rel.split('/')
        if (parts.size < 3) return null
        val rootDirName = parts[0]
        val dexName = parts[1]
        if (!rootDirName.endsWith("_dex_decomp") || !dexName.startsWith("classes")) return null
        val rootDir = File(workDir, rootDirName)
        DexEditedStore.setEditedFlag(rootDir, dexName, 1)
        return "$rootDirName/$dexName"
    }

    override suspend fun decompileToJava(workDir: String?, path: String, includeSiblings: Boolean): String =
        withContext(Dispatchers.IO) {
            val wd = resolveWorkDir(workDir)!!
            val file = resolveSafePath(wd, path)
            require(file.isFile) { "File not found: $path" }

            val inputs = mutableListOf(file.readText())
            if (includeSiblings && file.parentFile?.isDirectory == true) {
                val base = file.nameWithoutExtension
                val siblings = file.parentFile?.listFiles()
                    ?.filter { it.isFile && it.name.startsWith("$base\$") && it.name.endsWith(".smali") }
                    ?.sortedBy { it.name }
                    ?.take(20)
                    ?: emptyList()
                siblings.forEach { inputs += it.readText() }
            }

            val dexVersion = inferDexVersion(wd, file)
            val res = Smali2Java.translate(inputs, dexVersion = dexVersion)
            buildJsonObject {
                put("primaryType", res.primaryType)
                put("classCount", res.classCount)
                put("java", res.primaryCode)
            }.toString()
        }

    private fun inferDexVersion(workDir: File, file: File): Int {
        val rel = file.relativeTo(workDir).path.replace('\\', '/').split('/')
        if (rel.size >= 2 && rel[0].endsWith("_dex_decomp")) {
            val map = DexEditedStore.read(File(workDir, rel[0]))
            map[rel[1]]?.version?.let { return it }
        }
        return 39
    }

    override suspend fun runActions(
        workDir: String?,
        scripts: List<String>,
        patchMode: String,
        redivisionLimit: Int?
    ): String = mutationMutex.withLock {
        val wd = resolveWorkDir(workDir)!!
        val roots = findDecompRoots(wd)
        require(roots.isNotEmpty()) { "Workspace has no *_dex_decomp directories." }

        val mode = runCatching { PatchMode.valueOf(patchMode.uppercase()) }
            .getOrElse { throw IllegalArgumentException("Invalid patchMode '$patchMode'. Use ORIGINAL, BUILD, or ALL.") }

        val selected = scripts.map { id ->
            ActionsRegistry.all.firstOrNull { it.script.id == id }
                ?: throw IllegalArgumentException("Unknown script id '$id'. Valid: ${ActionsRegistry.all.joinToString { it.script.id }}")
        }

        if (redivisionLimit != null) {
            require(redivisionLimit in 20000..64000) { "redivisionLimit must be between 20000 and 64000" }
            DexRedivisionScript.saveRedivisionLimit(wd, redivisionLimit)
        }
        Toolbox206Config.update(KaoriosPayloadAssets.OFFLINE_TAG)
        UpdateKaoriosDexConfig.update(KaoriosPayloadAssets.OFFLINE_TAG)

        val ordered = ActionsRegistry.sortForExecution(selected)
        val runner = ActionRunner(ctx, wd, roots, patchMode = mode)
        val results = mutableListOf<ActionRunner.RunResult>()
        for (entry in ordered) {
            val res = runner.run(entry.script) { /* logged by ActionRunner */ }
            results += res
            if (!res.ok) break
        }

        buildJsonObject {
            put("ok", results.all { it.ok })
            put("workDir", wd.absolutePath)
            put("patchMode", mode.name)
            putJsonArray("results") {
                results.forEach { r ->
                    add(buildJsonObject {
                        put("scriptId", r.scriptId)
                        put("ok", r.ok)
                        r.error?.let { put("error", it) }
                        putJsonObject("entries") {
                            r.entries.forEach { (k, v) -> put(k, v) }
                        }
                    })
                }
            }
        }.toString()
    }

    override suspend fun buildOutput(
        workDir: String?,
        kind: String,
        exportDir: String?,
        includeToolboxApk: Boolean
    ): String =
        mutationMutex.withLock {
            val wd = resolveWorkDir(workDir)!!
            val roots = findDecompRoots(wd)
            val mode = detectWorkMode(roots)
            val buildKind = runCatching { BuildUseCase.BuildKind.valueOf(kind.uppercase()) }
                .getOrElse { throw IllegalArgumentException("Invalid build kind '$kind'. Use MODULE or JAR.") }

            val res = BuildUseCase(ctx).invoke(
                workDir = wd,
                mode = mode,
                kind = buildKind,
                exportTreeUri = null,
                includeToolboxApk = includeToolboxApk
            )

            val copiedPaths = if (!exportDir.isNullOrBlank()) {
                withContext(Dispatchers.IO) {
                    copyOutputsSafely(res.outputs, exportDir, allowedExportRoots(wd))
                }
            } else {
                emptyList()
            }

            buildJsonObject {
                put("ok", true)
                put("kind", res.kind.name)
                put("compiledDex", res.compiledDex)
                res.moduleTag?.let { put("moduleTag", it) }
                res.toolboxApkName?.let { put("toolboxApk", it) }
                putJsonArray("outputs") {
                    res.outputs.forEach { f ->
                        add(buildJsonObject {
                            put("name", f.name)
                            put("path", f.absolutePath)
                            put("sizeBytes", f.length())
                        })
                    }
                }
                if (copiedPaths.isNotEmpty()) {
                    putJsonArray("exportedPaths") {
                        copiedPaths.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
                    }
                }
            }.toString()
        }

    override suspend fun getLogs(limit: Int, filter: String?): String {
        val snapshot = LogSink.lines.value
        val filtered = if (filter.isNullOrBlank()) {
            snapshot
        } else {
            snapshot.filter { it.contains(filter, ignoreCase = true) }
        }
        return filtered.takeLast(limit).joinToString("\n")
    }

    // ── Auto patch ──────────────────────────────────────────────────────────────
    // One-shot: prepare (system jars) → conflict scan → auto-remove → toolbox →
    // hide/spoof extras → build. Only ask the user for the Android version; every
    // other decision (script set, patch mode, conflict handling) is derived.

    private suspend fun scanConflicts(workDir: File): List<String> =
        withContext(Dispatchers.IO) {
            val hits = linkedSetOf<String>()
            val roots = findDecompRoots(workDir)
            for (root in roots) {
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
                    if (rel.contains("/com/projectryu/", ignoreCase = true)) {
                        hits += "com/projectryu/"
                    }
                    if (rel.endsWith("/android/security/ProjectRYUHook.smali", ignoreCase = true)) {
                        hits += "ProjectRYUHook"
                    }
                    val lines = runCatching { file.readLines() }.getOrDefault(emptyList())
                    for (line in lines) {
                        val t = line.trimStart()
                        if (t.startsWith(".method") && line.contains("projectryu\$stock\$", ignoreCase = true)) {
                            hits += "projectryu\$stock\$"
                            continue
                        }
                        if (!t.startsWith("invoke-")) continue
                        for (marker in CONFLICT_MARKERS) {
                            if (marker !in hits && line.contains(marker, ignoreCase = true)) {
                                hits += marker
                            }
                        }
                    }
                }
            }
            hits.toList()
        }

    override suspend fun autoPatch(
        androidVersion: Int?,
        exportDir: String?,
        includeToolboxApk: Boolean,
        redivisionLimit: Int?
    ): String = mutationMutex.withLock {
        val sdk = if (androidVersion != null) normalizeAndroidVersionToSdk(androidVersion) else Build.VERSION.SDK_INT

        // 1. Prepare from system jars
        LogSink.i("AutoPatch", "── auto: prepare (input=${androidVersion ?: "host"} → SDK $sdk) ──")
        val prep = prepareWorkspaceLocked()

        // 2. Conflict scan on the freshly decompiled tree
        LogSink.i("AutoPatch", "── auto: conflict scan ──")
        val conflicts = scanConflicts(prep.first)
        LogSink.i("AutoPatch", "── auto: conflicts=${conflicts.size} ${conflicts.joinToString()} ──")

        // 3. Derive script plan; resolve conflicts
        val mode = autoPatchModeFor(sdk)
        var scripts = autoScriptsFor(sdk, conflicts.isNotEmpty())
        if (redivisionLimit != null) {
            require(redivisionLimit in 20000..64000) {
                "redivisionLimit must be between 20000 and 64000"
            }
            DexRedivisionScript.saveRedivisionLimit(prep.first, redivisionLimit)
        }

        // 4. Run with fail-fast; retry once with remove_hooks forced in if it was not already run.
        var runReport = runActionsLocked(prep.first, scripts, mode, null)
        var runOk = isJsonOk(runReport)
        if (!runOk && !scripts.contains("remove_hooks")) {
            LogSink.i("AutoPatch", "── auto: run failed, retrying once with remove_hooks prepended ──")
            scripts = listOf("remove_hooks") + scripts
            runReport = runActionsLocked(prep.first, scripts, mode, null)
            runOk = isJsonOk(runReport)
        }

        // 5. Fail closed: never package stock or half-patched jars into a module zip.
        if (!shouldBuildAfterAutoRun(runOk)) {
            LogSink.e("AutoPatch", "── auto: ABORT build — run_actions failed ──")
            return@withLock buildJsonObject {
                put("ok", false)
                put("sdkInt", sdk)
                put("patchMode", mode)
                put("workDir", prep.second)
                put("error", "auto_patch aborted before module build because run_actions failed")
                putJsonArray("conflictsDetected") {
                    conflicts.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
                }
                putJsonArray("scripts") {
                    scripts.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
                }
                put("runActions", runReport.take(4000))
                put("build", kotlinx.serialization.json.JsonNull)
            }.toString()
        }

        // 6. Build module
        LogSink.i("AutoPatch", "── auto: build ──")
        val build = buildOutputLocked(prep.first, "MODULE", exportDir, includeToolboxApk)
        val buildOk = isJsonOk(build)

        buildJsonObject {
            put("ok", buildOk)
            put("sdkInt", sdk)
            put("patchMode", mode)
            put("workDir", prep.second)
            putJsonArray("conflictsDetected") {
                conflicts.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
            }
            putJsonArray("scripts") {
                scripts.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
            }
            put("runActions", runReport.take(4000))
            put("build", build.take(4000))
        }.toString()
    }

    /** prepareWorkspace bypassing the public API's mutex (we hold it already). */
    private suspend fun prepareWorkspaceLocked(): Pair<File, String> {
        val workMode = WorkMode.KAORIOS_PATCHER
        val jarInputs = listOf(
            PrepareWorkspaceUseCase.Input.JarInput(
                logicalName = "framework",
                displayName = "framework.jar",
                source = PrepareWorkspaceUseCase.Input.Source.FilePath("/system/framework/framework.jar")
            ),
            PrepareWorkspaceUseCase.Input.JarInput(
                logicalName = "services",
                displayName = "services.jar",
                source = PrepareWorkspaceUseCase.Input.Source.FilePath("/system/framework/services.jar")
            )
        )
        val session = PrepareWorkspaceUseCase(ctx).invoke(
            PrepareWorkspaceUseCase.Input(mode = workMode, inputs = jarInputs)
        )
        val wd = File(session.workDir).canonicalFile
        activeWorkDir = wd
        return wd to session.workDir
    }

    /** runActions without re-acquiring the mutex. */
    private suspend fun runActionsLocked(
        wd: File,
        scripts: List<String>,
        patchMode: String,
        redivisionLimit: Int?
    ): String {
        val roots = findDecompRoots(wd)
        require(roots.isNotEmpty()) { "Workspace has no *_dex_decomp directories." }
        val mode = runCatching { PatchMode.valueOf(patchMode.uppercase()) }
            .getOrElse { throw IllegalArgumentException("Invalid patchMode '$patchMode'.") }
        val selected = scripts.map { id ->
            ActionsRegistry.all.firstOrNull { it.script.id == id }
                ?: throw IllegalArgumentException("Unknown script id '$id'. Valid: ${ActionsRegistry.all.joinToString { it.script.id }}")
        }
        Toolbox206Config.update(KaoriosPayloadAssets.OFFLINE_TAG)
        UpdateKaoriosDexConfig.update(KaoriosPayloadAssets.OFFLINE_TAG)

        val ordered = ActionsRegistry.sortForExecution(selected)
        val runner = ActionRunner(ctx, wd, roots, patchMode = mode)
        val results = mutableListOf<ActionRunner.RunResult>()
        for (entry in ordered) {
            val res = runner.run(entry.script) { /* logged */ }
            results += res
            if (!res.ok) break
        }
        return buildJsonObject {
            put("ok", results.all { it.ok })
            put("workDir", wd.absolutePath)
            put("patchMode", mode.name)
            putJsonArray("results") {
                results.forEach { r ->
                    add(buildJsonObject {
                        put("scriptId", r.scriptId)
                        put("ok", r.ok)
                        r.error?.let { put("error", it) }
                        putJsonObject("entries") {
                            r.entries.forEach { (k, v) -> put(k, v) }
                        }
                    })
                }
            }
        }.toString()
    }

    /** buildOutput without re-acquiring the mutex. */
    private suspend fun buildOutputLocked(
        wd: File,
        kind: String,
        exportDir: String?,
        includeToolboxApk: Boolean
    ): String {
        val roots = findDecompRoots(wd)
        val mode = detectWorkMode(roots)
        val buildKind = runCatching { BuildUseCase.BuildKind.valueOf(kind.uppercase()) }
            .getOrElse { throw IllegalArgumentException("Invalid build kind '$kind'.") }
        val res = BuildUseCase(ctx).invoke(
            workDir = wd,
            mode = mode,
            kind = buildKind,
            exportTreeUri = null,
            includeToolboxApk = includeToolboxApk
        )
        val copiedPaths = if (!exportDir.isNullOrBlank()) {
            withContext(Dispatchers.IO) {
                copyOutputsSafely(res.outputs, exportDir, allowedExportRoots(wd))
            }
        } else {
            emptyList()
        }
        return buildJsonObject {
            put("ok", true)
            put("kind", buildKind.name)
            res.compiledDex.let { put("compiledDex", it) }
            res.moduleTag?.let { put("moduleTag", it) }
            res.toolboxApkName?.let { put("toolboxApk", it) }
            putJsonArray("outputs") {
                res.outputs.forEach { f ->
                    add(buildJsonObject {
                        put("name", f.name)
                        put("path", f.absolutePath)
                        put("sizeBytes", f.length())
                    })
                }
            }
            if (copiedPaths.isNotEmpty()) {
                putJsonArray("exportedPaths") {
                    copiedPaths.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
                }
            }
        }.toString()
    }
}
