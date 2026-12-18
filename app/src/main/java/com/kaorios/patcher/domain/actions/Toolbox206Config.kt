package com.kaorios.patcher.domain.actions

/**
 * Cấu hình động cho KaoriosToolbox 2.0.6 — tag release GitHub user đã xác thực trước khi chạy.
 *
 * `FileBrowserViewModel` set `currentTag` SAU khi validate qua GitHub API thành công.
 * Script `KaoriosToolbox206Script.afterCommit` đọc giá trị này để download dex asset.
 */
object Toolbox206Config {
    const val DEFAULT_TAG = KaoriosPayloadAssets.OFFLINE_TAG

    @Volatile
    var currentTag: String = DEFAULT_TAG
        private set

    fun update(tag: String) {
        currentTag = tag.trim().ifEmpty { DEFAULT_TAG }
    }

    /** Chỉ release Toolbox 2.0.6+ được hỗ trợ; tag cũ không còn đường chạy. */
    fun isSupported(tag: String): Boolean {
        val parts = Regex("^[vV]?(\\d+)\\.(\\d+)\\.(\\d+)").find(tag.trim())
            ?.groupValues?.drop(1)?.mapNotNull { it.toIntOrNull() } ?: return false
        if (parts.size != 3) return false
        val (major, minor, patch) = parts
        return when {
            major != 2 -> major > 2
            minor != 0 -> minor > 0
            else -> patch >= 6
        }
    }
}
