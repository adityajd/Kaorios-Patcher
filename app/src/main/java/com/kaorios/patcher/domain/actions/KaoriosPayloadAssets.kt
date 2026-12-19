package com.kaorios.patcher.domain.actions

import android.content.Context
import com.kaorios.patcher.util.FileIo
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files

/**
 * Tài nguyên KaoriosToolbox nhúng trực tiếp trong APK (patch & đóng module hoàn toàn offline).
 *
 * - `kaorios-payload/classes.dex`: DEX framework KaoriosHook/KaoriosFramework mới nhất.
 * - `kaorios-payload/system/lib64/libkaoripif.so`, `system/lib/libkaoripif.so`,
 *   `system/lib64/libkaoripif_diagnostic.so`, `system/lib/libkaoripif_diagnostic.so`:
 *   Native PIF & hardware spoofing/diagnostic libraries cho arm64-v8a và armeabi-v7a.
 */
object KaoriosPayloadAssets {

    const val OFFLINE_TAG = "v2.0.6.4"
    const val OFFLINE_FRAMEWORK_COMMIT = "3afaf49"
    const val DEX_ASSET_PATH = "kaorios-payload/classes.dex"

    val NATIVE_LIB_RELATIVE_PATHS = listOf(
        "system/lib64/libkaoripif.so",
        "system/lib/libkaoripif.so",
        "system/lib64/libkaoripif_diagnostic.so",
        "system/lib/libkaoripif_diagnostic.so"
    )

    fun extractPayloadDex(ctx: Context, cacheDir: File = File(ctx.cacheDir, "offline-payload")): File {
        val dir = FileIo.ensureDir(cacheDir)
        val dest = File(dir, "kaorios_classes.dex")
        val tmp = File.createTempFile("kaorios_classes.", ".tmp", dir)
        try {
            ctx.assets.open(DEX_ASSET_PATH).use { input ->
                FileOutputStream(tmp).use { output ->
                    FileIo.copy(input, output)
                    runCatching { output.fd.sync() }
                }
            }
            require(tmp.isFile && tmp.length() > 0L) {
                "Bundled offline payload DEX is missing or empty: $DEX_ASSET_PATH"
            }
            FileIo.moveAtomically(tmp, dest)
            return dest
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(tmp.toPath()) }
            throw t
        }
    }
}
