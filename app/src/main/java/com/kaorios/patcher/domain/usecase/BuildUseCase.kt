package com.kaorios.patcher.domain.usecase

import android.content.Context
import android.net.Uri
import com.kaorios.patcher.data.dex.Smali
import com.kaorios.patcher.data.jar.JarArchiver
import com.kaorios.patcher.data.jar.JarDiagnostics
import com.kaorios.patcher.data.jar.ZipStored
import com.kaorios.patcher.data.log.LogSink
import com.kaorios.patcher.data.workspace.DexEditedStore
import com.kaorios.patcher.data.workspace.Workspace
import com.kaorios.patcher.domain.actions.ActionState
import com.kaorios.patcher.R
import com.kaorios.patcher.domain.actions.DexDownloader
import com.kaorios.patcher.domain.actions.KaoriosPayloadAssets
import com.kaorios.patcher.domain.actions.Toolbox206Config
import com.kaorios.patcher.domain.model.WorkMode
import com.kaorios.patcher.util.FileIo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Build lại jar từ workspace.
 *
 * 2 kind:
 * - `BuildKind.JAR`: luồng cũ — compile dex → pack jar → export ra SAF.
 * - `BuildKind.MODULE` (chỉ KAORIOS_PATCHER): sau khi build jar xong, đóng module Magisk từ
 *   template nhúng trong `assets/module-template` (module.prop mang version tag, jar mới nằm ở
 *   `system/framework/`), rồi export ra SAF.
 */
class BuildUseCase(private val ctx: Context) {

    internal companion object {
        private const val PRIV_APP_APK_ENTRY = "system/priv-app/KaoriosToolbox/KaoriosToolbox.apk"
        private const val PRIV_APP_LIB_PREFIX = "system/priv-app/KaoriosToolbox/lib"
        private const val PERMISSIONS_XML_ENTRY = "system/etc/permissions/com.kousei.kaorios.xml"
        private val APK_LIB_SO_REGEX = Regex("""^lib/([^/]+)/([^/]+\.so)$""")

        internal fun mapApkAbiToPrivAppDir(apkAbi: String): String? = when (apkAbi.lowercase(Locale.US)) {
            "arm64-v8a" -> "arm64"
            "armeabi-v7a", "armeabi" -> "arm"
            "x86" -> "x86"
            "x86_64" -> "x86_64"
            else -> null
        }

        private val MODULE_TEMPLATE_FILES = listOf(
            "META-INF/com/google/android/update-binary",
            "META-INF/com/google/android/updater-script",
            "customize.sh",
            "post-fs-data.sh",
            "service.sh",
            "action.sh",
            "sepolicy.rule",
            "system.prop",
            PERMISSIONS_XML_ENTRY
        )

        fun writeModuleZip(
            outZip: File,
            newJars: List<File>,
            tag: String,
            readTemplateAsset: (String) -> ByteArray,
            readNativeLibAsset: (String) -> ByteArray,
            toolboxApk: File? = null
        ) {
            val now = System.currentTimeMillis()
            java.io.BufferedOutputStream(FileOutputStream(outZip)).use { bout ->
                val counting = ZipStored.CountingOutputStream(bout)
                ZipOutputStream(counting).use { zout ->
                    for (name in MODULE_TEMPLATE_FILES) {
                        val bytes = readTemplateAsset(name)
                        if (name == PERMISSIONS_XML_ENTRY) {
                            require(bytes.isNotEmpty()) {
                                "Mandatory permissions XML asset is empty: $PERMISSIONS_XML_ENTRY"
                            }
                        }
                        ZipStored.putStoredBytes(zout, name, bytes, now, offsetOut = counting)
                    }
                    for (relPath in KaoriosPayloadAssets.NATIVE_LIB_RELATIVE_PATHS) {
                        ZipStored.putStoredBytes(zout, relPath, readNativeLibAsset(relPath), now, offsetOut = counting)
                    }
                    ZipStored.putStoredBytes(zout, "module.prop", buildModulePropBytes(tag), now, offsetOut = counting)
                    for (jar in newJars) {
                        ZipStored.putStoredFile(zout, "system/framework/${jar.name}", jar, offsetOut = counting)
                    }
                    if (toolboxApk != null) {
                        require(toolboxApk.isFile && toolboxApk.length() > 0L) {
                            "Toolbox APK file missing or empty: ${toolboxApk.absolutePath}"
                        }
                        ZipFile(toolboxApk).use { zf ->
                            require(zf.getEntry("AndroidManifest.xml") != null) {
                                "Toolbox APK is missing AndroidManifest.xml: ${toolboxApk.name}"
                            }
                            ZipStored.putStoredFile(zout, PRIV_APP_APK_ENTRY, toolboxApk, offsetOut = counting)
                            val libEntries = zf.entries().asSequence()
                                .filter { !it.isDirectory }
                                .mapNotNull { entry ->
                                    val m = APK_LIB_SO_REGEX.matchEntire(entry.name) ?: return@mapNotNull null
                                    val mappedAbi = mapApkAbiToPrivAppDir(m.groupValues[1]) ?: return@mapNotNull null
                                    Triple(entry, mappedAbi, m.groupValues[2])
                                }
                                .sortedBy { "${it.second}/${it.third}" }
                                .toList()
                            for ((entry, mappedAbi, soName) in libEntries) {
                                val bytes = zf.getInputStream(entry).use { it.readBytes() }
                                ZipStored.putStoredBytes(
                                    zout,
                                    "$PRIV_APP_LIB_PREFIX/$mappedAbi/$soName",
                                    bytes,
                                    now,
                                    offsetOut = counting
                                )
                            }
                        }
                    }
                }
            }
        }

        internal fun staleDexFilesToRemove(
            dexDecompDir: File,
            jarDecompDir: File,
            editedMap: Map<String, com.kaorios.patcher.domain.model.DexEditedEntry>
        ): List<File> {
            val expectedFiles = editedMap.keys
                .filter { File(dexDecompDir, it).isDirectory }
                .map { "$it.dex" }
                .toSet()
            return jarDecompDir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".dex") && it.name !in expectedFiles }
                ?: emptyList()
        }

        fun buildModulePropBytes(tag: String): ByteArray {
            val version = Regex("^[vV]?\\d+(\\.\\d+){0,3}").find(tag.trim())?.value
                ?.removePrefix("v")?.removePrefix("V") ?: tag.trim()
            val parts = version.split('.').mapNotNull { it.toIntOrNull() }
            val padded = (parts + List(4 - parts.size.coerceAtMost(4)) { 0 }).take(4)
            val versionCode = if (padded.size == 4) {
                padded[0] * 1000 + padded[1] * 100 + padded[2] * 10 + padded[3]
            } else 0
            return buildString {
                appendLine("id=kaoriostoolbox")
                appendLine("name=KaoriosToolbox")
                appendLine("author=Kousei_VN")
                appendLine("version=$version")
                appendLine("versionCode=$versionCode")
                appendLine("description=Kaorios Toolbox")
            }.toByteArray(Charsets.UTF_8)
        }
    }

    enum class BuildKind { JAR, MODULE }

    data class Result(
        val outputs: List<File>,
        val compiledDex: Int,
        val kind: BuildKind,
        val moduleTag: String? = null,
        val toolboxApkName: String? = null
    )

    suspend fun invoke(
        workDir: File,
        mode: WorkMode,
        kind: BuildKind,
        exportTreeUri: Uri?,
        includeToolboxApk: Boolean = false,
        progress: (stage: String) -> Unit = {}
    ): Result = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        LogSink.section("Build", "start · $kind · $mode")
        LogSink.detail("Build", workDir.absolutePath)

        val outputsDir = Workspace.outputDir(workDir)
        FileIo.deleteRecursively(outputsDir)
        FileIo.ensureDir(outputsDir)

        val slotDirs = workDir.listFiles()
            ?.filter { it.isDirectory && it.name.endsWith("_jar_decomp") }
            ?.sortedBy { it.name }
            ?: emptyList()
        LogSink.detail("Build", "slots: ${slotDirs.joinToString { it.name }}")

        var compiled = 0
        val producedJars = mutableListOf<File>()
        slotDirs.forEach { jarDecompDir ->
            val logicalName = jarDecompDir.name.removeSuffix("_jar_decomp")
            val dexDecompDir = File(workDir, "${logicalName}_dex_decomp")
            LogSink.section("Build", "slot · $logicalName")
            progress(ctx.getString(R.string.build_progress_logical_fmt, logicalName))
            val slotCompiled = try {
                buildPerDex(dexDecompDir, jarDecompDir, progress)
            } catch (t: Throwable) {
                LogSink.e("Build", "slot $logicalName FAILED", t); throw t
            }
            compiled += slotCompiled

            val outJar = File(outputsDir, "$logicalName.jar")
            progress(ctx.getString(R.string.build_progress_pack_jar_fmt, logicalName))
            val entries = JarArchiver.pack(jarDecompDir, outJar)
            LogSink.detail("Build", "pack jar · ${outJar.name} (${outJar.length()}B, $entries entries)")
            JarDiagnostics.logInspection(
                "Build",
                JarDiagnostics.inspectArchive(outJar, "$logicalName output")
            )
            producedJars.add(outJar)
        }

        if (kind == BuildKind.MODULE && mode != WorkMode.KAORIOS_PATCHER) {
            throw IllegalStateException(ctx.getString(R.string.build_module_only_kaorios))
        }

        val finalOutputs: List<File>
        val moduleTag: String?
        var toolboxApkName: String? = null
        if (kind == BuildKind.JAR) {
            finalOutputs = producedJars
            moduleTag = null
        } else {
            progress(ctx.getString(R.string.build_progress_resolve_module_tag))
            val tag = ActionState.preferredModuleTag(workDir) ?: KaoriosPayloadAssets.OFFLINE_TAG
            LogSink.detail("Build", "module zip version: $tag")

            var downloadedApk: File? = null
            if (includeToolboxApk) {
                progress(ctx.getString(R.string.build_progress_download_toolbox_apk))
                var lastPct = -1
                val (asset, apkFile) = try {
                    DexDownloader.downloadToolboxApk(ctx, preferredTag = tag) { bytes, total ->
                        if (total > 0L) {
                            val pct = ((bytes * 100L) / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct && (pct % 10 == 0 || pct == 100)) {
                                lastPct = pct
                                progress(
                                    ctx.getString(
                                        R.string.build_progress_download_toolbox_apk_fmt,
                                        String.format(Locale.US, "%.1f", bytes / (1024f * 1024f)),
                                        String.format(Locale.US, "%.1f", total / (1024f * 1024f))
                                    )
                                )
                            }
                        }
                    }
                } catch (t: Throwable) {
                    LogSink.e("Build", "Toolbox APK download failed", t)
                    throw IllegalStateException(
                        ctx.getString(R.string.build_toolbox_apk_download_failed_fmt, t.message ?: "?"),
                        t
                    )
                }
                LogSink.detail("Build", "toolbox apk · ${asset.name} (${apkFile.length()}B)")
                downloadedApk = apkFile
                toolboxApkName = asset.name
            }

            progress(ctx.getString(R.string.build_progress_write_module_zip))
            val outZip = buildModuleZip(outputsDir, producedJars, tag, downloadedApk)
            LogSink.detail("Build", "module zip · ${outZip.name} (${outZip.length()}B)")
            JarDiagnostics.logInspection(
                "Build",
                JarDiagnostics.inspectArchive(outZip, "module zip")
            )
            finalOutputs = listOf(outZip)
            moduleTag = tag
        }

        if (exportTreeUri != null) {
            progress(ctx.getString(R.string.build_progress_export_storage))
            try {
                SafUtils.exportFilesToTree(ctx, exportTreeUri, finalOutputs)
                LogSink.detail("Build", "export · ${finalOutputs.size} file(s) → SAF")
            } catch (t: Throwable) {
                LogSink.e("Build", "Export SAF failed", t); throw t
            }
        }

        val dt = System.currentTimeMillis() - t0
        LogSink.section("Build", "done · $compiled dex · ${finalOutputs.size} output · ${dt}ms")
        Result(finalOutputs, compiled, kind, moduleTag, toolboxApkName)
    }

    /**
     * Đóng module Magisk/KernelSU offline từ `assets/module-template` + native `.so` nhúng trong
     * `assets/kaorios-payload/system/...`; `module.prop` mang version payload, `system/framework/<name>.jar`
     * là các jar vừa build. Khi [toolboxApk] được cung cấp, APK và thư viện native trong `lib/<abi>/` được
     * nhúng vào `system/priv-app/KaoriosToolbox/`.
     */
    private fun buildModuleZip(
        outputsDir: File,
        newJars: List<File>,
        tag: String,
        toolboxApk: File? = null
    ): File {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val outZip = File(outputsDir, "kaoriostoolbox_${tag.replace('/', '_')}_$ts.zip")
        writeModuleZip(
            outZip = outZip,
            newJars = newJars,
            tag = tag,
            readTemplateAsset = { name -> ctx.assets.open("module-template/$name").use { it.readBytes() } },
            readNativeLibAsset = { relPath -> ctx.assets.open("kaorios-payload/$relPath").use { it.readBytes() } },
            toolboxApk = toolboxApk
        )
        return outZip
    }

    private fun moduleProp(tag: String): ByteArray = buildModulePropBytes(tag)

    // ---------------- jar build (reused) ----------------

    private fun buildPerDex(
        dexDecompDir: File,
        jarDecompDir: File,
        progress: (String) -> Unit
    ): Int {
        val map = DexEditedStore.read(dexDecompDir)
        if (map.isEmpty()) {
            LogSink.w("Build", "dex_edited.json empty · ${dexDecompDir.name}"); return 0
        }
        val toBuild = map.filterValues { it.value == 1 }
        val kept = map.filterValues { it.value != 1 }
        LogSink.detail("Build", "dex_edited · compile=${toBuild.size} [${toBuild.entries.joinToString { "${it.key}:v${it.value.version}" }}] keep=${kept.size} [${kept.keys.joinToString()}]")

        // Remove stale .dex files from jar_decomp whose smali dir no longer exists or is absent from dex_edited.
        staleDexFilesToRemove(dexDecompDir, jarDecompDir, map).forEach {
            it.delete()
            LogSink.d("Build", "removed stale dex: ${it.name}")
        }
        var compiled = 0
        toBuild.forEach { (dexName, entry) ->
            val smaliRoot = File(dexDecompDir, dexName)
            if (!smaliRoot.isDirectory) {
                LogSink.w("Build", "SKIP $dexName — missing smali directory"); return@forEach
            }
            progress(ctx.getString(R.string.build_progress_compile_dex_fmt, dexName, entry.version))
            val t0 = System.currentTimeMillis()
            try {
                val bytes = Smali.assemble(smaliRoot, entry.version)
                val outDex = File(jarDecompDir, "$dexName.dex")
                outDex.writeBytes(bytes)
                LogSink.detail("Build", "smali OK · $dexName (${bytes.size}B, ${System.currentTimeMillis() - t0}ms)")
                compiled++
            } catch (t: Throwable) {
                LogSink.e("Build", "smali FAIL · $dexName: ${t.message}", t)
                throw IllegalStateException(
                    ctx.getString(R.string.build_compile_failed_fmt, dexName, t.message ?: "?"),
                    t
                )
            }
        }
        return compiled
    }

    private fun buildMerged(
        dexDecompDir: File,
        jarDecompDir: File,
        progress: (String) -> Unit
    ): Int {
        val smaliRoot = File(dexDecompDir, "classes")
        if (!smaliRoot.isDirectory) return 0
        progress(ctx.getString(R.string.build_progress_compile_merged))
        val t0 = System.currentTimeMillis()
        try {
            val bytes = Smali.assemble(smaliRoot, 39)
            val outDex = File(jarDecompDir, "classes.dex")
            outDex.writeBytes(bytes)
            LogSink.detail("Build", "smali OK · merged (${bytes.size}B, ${System.currentTimeMillis() - t0}ms)")
            return 1
        } catch (t: Throwable) {
            LogSink.e("Build", "smali FAIL · merged: ${t.message}", t)
            throw IllegalStateException(ctx.getString(R.string.build_compile_merged_failed_fmt, t.message ?: "?"), t)
        }
    }
}
