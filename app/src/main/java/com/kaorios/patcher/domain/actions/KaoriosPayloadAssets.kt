package com.kaorios.patcher.domain.actions

import android.content.Context
import java.io.File
import java.io.FileOutputStream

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
    const val OFFLINE_FRAMEWORK_COMMIT = "cbaf2e0"
    const val DEX_ASSET_PATH = "kaorios-payload/classes.dex"

    val NATIVE_LIB_RELATIVE_PATHS = listOf(
        "system/lib64/libkaoripif.so",
        "system/lib/libkaoripif.so",
        "system/lib64/libkaoripif_diagnostic.so",
        "system/lib/libkaoripif_diagnostic.so"
    )

    fun extractPayloadDex(ctx: Context, cacheDir: File = File(ctx.cacheDir, "offline-payload")): File {
        if (!cacheDir.exists()) cacheDir.mkdirs()
        val dest = File(cacheDir, "kaorios_classes.dex")
        val tmp = File(cacheDir, "kaorios_classes.dex.tmp")
        tmp.delete()
        ctx.assets.open(DEX_ASSET_PATH).use { input ->
            FileOutputStream(tmp).use { output ->
                input.copyTo(output)
            }
        }
        require(tmp.isFile && tmp.length() > 0L) {
            "Bundled offline payload DEX is missing or empty: $DEX_ASSET_PATH"
        }
        if (dest.exists()) dest.delete()
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
        return dest
    }
}
