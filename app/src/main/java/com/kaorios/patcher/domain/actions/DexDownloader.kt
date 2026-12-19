package com.kaorios.patcher.domain.actions

import android.content.Context
import com.kaorios.patcher.data.log.LogSink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipFile

/**
 * HTTP download helper cho asset của GitHub release.
 *
 * - `resolveReleaseAsset(owner, repo, tag | null, extension)` — trả `Asset(name, url)` của asset
 *   đầu tiên có đuôi khớp. `tag = null` → dùng endpoint `/releases/latest`.
 * - `downloadAsset(url, cacheKey, ext)` — stream download với cache local.
 *
 * Không thêm dependency mới (dùng `HttpURLConnection`).
 */
object DexDownloader {

    private const val TAG = "DexDownloader"
    const val TOOLBOX_REPO_OWNER = "hzzmonetvn"
    const val TOOLBOX_REPO_NAME = "Kaorios-Toolbox"
    private val json = Json { ignoreUnknownKeys = true }

    data class Asset(val name: String, val downloadUrl: String, val size: Long)

    internal fun normalizeReleaseTag(tag: String): String =
        tag.trim().removePrefix("v").removePrefix("V")

    internal fun isToolboxApkAsset(name: String): Boolean {
        val lower = name.lowercase()
        return lower.endsWith(".apk") &&
            lower.contains("toolbox") &&
            !lower.contains("framework") &&
            !lower.contains("patcher")
    }

    /**
     * Pure-JVM selector over GitHub `/repos/{owner}/{repo}/releases?per_page=15` JSON.
     * Supports pre-releases (unlike `/releases/latest`) and matches tags ignoring leading `v`.
     */
    internal fun selectToolboxApkAssetFromReleasesJson(
        releasesJson: String,
        preferredTag: String? = null
    ): Pair<String, Asset> {
        val releases = json.parseToJsonElement(releasesJson).jsonArray
        val nonDraft = releases.map { it.jsonObject }.filter { obj ->
            obj["draft"]?.jsonPrimitive?.booleanOrNull != true
        }

        fun pickAsset(releaseObj: JsonObject): Asset? {
            val assets = releaseObj["assets"]?.jsonArray?.map { it.jsonObject }.orEmpty()
            val candidates = assets.filter { a ->
                val name = a["name"]?.jsonPrimitive?.contentOrNull ?: return@filter false
                isToolboxApkAsset(name)
            }
            if (candidates.isEmpty()) return null
            val chosen = candidates.firstOrNull { a ->
                val n = a["name"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
                !n.contains("unsigned") && !n.contains("debug")
            } ?: candidates.first()
            val name = chosen["name"]?.jsonPrimitive?.contentOrNull ?: return null
            val url = chosen["browser_download_url"]?.jsonPrimitive?.contentOrNull
                ?: error("Asset $name has no browser_download_url.")
            val size = chosen["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: -1L
            return Asset(name, url, size)
        }

        val normalizedPreferred = preferredTag?.let(::normalizeReleaseTag)?.takeIf { it.isNotEmpty() }
        if (normalizedPreferred != null) {
            val preferred = nonDraft.firstOrNull { obj ->
                val tag = obj["tag_name"]?.jsonPrimitive?.contentOrNull ?: return@firstOrNull false
                normalizeReleaseTag(tag).equals(normalizedPreferred, ignoreCase = true)
            }
            if (preferred != null) {
                val asset = pickAsset(preferred)
                if (asset != null) {
                    val tag = preferred["tag_name"]?.jsonPrimitive?.contentOrNull ?: normalizedPreferred
                    return tag to asset
                }
            }
        }

        for (releaseObj in nonDraft) {
            val asset = pickAsset(releaseObj) ?: continue
            val tag = releaseObj["tag_name"]?.jsonPrimitive?.contentOrNull ?: ""
            return tag to asset
        }

        error("No KaoriosToolbox APK asset found in recent GitHub releases.")
    }

    suspend fun resolveToolboxApkAsset(
        repoOwner: String = TOOLBOX_REPO_OWNER,
        repoName: String = TOOLBOX_REPO_NAME,
        preferredTag: String? = null
    ): Pair<String, Asset> = withContext(Dispatchers.IO) {
        val apiUrl = "https://api.github.com/repos/$repoOwner/$repoName/releases?per_page=15"
        LogSink.d(TAG, "GitHub releases API: $apiUrl (preferredTag=${preferredTag ?: "any"})")
        val body = httpGetText(apiUrl) { code ->
            if (code == 404) error("Repository $repoOwner/$repoName not found or has no releases.")
        }
        val (tag, asset) = selectToolboxApkAssetFromReleasesJson(body, preferredTag)
        LogSink.i(TAG, "resolved Toolbox APK · tag=$tag asset=${asset.name} (${asset.size}B)")
        LogSink.d(TAG, "  url: ${asset.downloadUrl}")
        tag to asset
    }

    suspend fun downloadToolboxApk(
        ctx: Context,
        preferredTag: String? = null,
        repoOwner: String = TOOLBOX_REPO_OWNER,
        repoName: String = TOOLBOX_REPO_NAME,
        progress: (bytes: Long, total: Long) -> Unit = { _, _ -> }
    ): Pair<Asset, File> {
        val (_, asset) = resolveToolboxApkAsset(repoOwner, repoName, preferredTag)
        val safeName = asset.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val cacheKey = "toolbox_apk_${safeName}_${asset.size}"
        val file = downloadAsset(ctx, asset.downloadUrl, cacheKey, "apk", progress)
        try {
            ZipFile(file).use { zf ->
                require(zf.getEntry("AndroidManifest.xml") != null) {
                    "Downloaded APK is missing AndroidManifest.xml: ${asset.name}"
                }
                val hasDex = zf.entries().asSequence().any { e ->
                    Regex("""^classes\d*\.dex$""").matches(e.name)
                }
                require(hasDex) {
                    "Downloaded APK is missing classes.dex: ${asset.name}"
                }
            }
        } catch (t: Throwable) {
            file.delete()
            throw t
        }
        return asset to file
    }

    /**
     * Auto-resolve asset từ GitHub release:
     * - Nếu [tag] != null → gọi `/releases/tags/{tag}`.
     * - Nếu null → `/releases/latest`.
     *
     * Filter assets theo `name.endsWith(".$extension")`, ignoreCase.
     */
    suspend fun resolveReleaseAsset(
        repoOwner: String,
        repoName: String,
        tag: String?,
        extension: String
    ): Asset = withContext(Dispatchers.IO) {
        val apiUrl = if (tag.isNullOrBlank())
            "https://api.github.com/repos/$repoOwner/$repoName/releases/latest"
        else
            "https://api.github.com/repos/$repoOwner/$repoName/releases/tags/$tag"
        LogSink.d(TAG, "GitHub API: $apiUrl")

        val body = httpGetText(apiUrl) { code ->
            if (code == 404) error(
                if (tag == null) "Repository $repoOwner/$repoName has no releases."
                else "Release tag '$tag' not found in $repoOwner/$repoName."
            )
        }

        val release = json.parseToJsonElement(body).jsonObject
        val assets: JsonArray = release["assets"]?.jsonArray
            ?: error("Response missing 'assets' field.")
        if (assets.isEmpty()) error("Release has no assets.")

        val match: JsonObject = assets.map { it.jsonObject }
            .firstOrNull { a ->
                a["name"]?.jsonPrimitive?.content?.endsWith(".$extension", ignoreCase = true) == true
            } ?: error(
                "Release ${tag ?: "(latest)"} has no .$extension asset. " +
                    "Available assets: ${assets.joinToString { it.jsonObject["name"]?.jsonPrimitive?.content ?: "?" }}"
            )

        val name = match["name"]?.jsonPrimitive?.content ?: "?"
        val url = match["browser_download_url"]?.jsonPrimitive?.content
            ?: error("Asset $name has no browser_download_url.")
        val size = match["size"]?.jsonPrimitive?.content?.toLongOrNull() ?: -1L
        LogSink.i(TAG, "asset .$extension · $name (${size}B)")
        LogSink.d(TAG, "  url: $url")
        Asset(name, url, size)
    }

    /** Shortcut: resolve + download theo tag. */
    suspend fun downloadReleaseDex(
        ctx: Context,
        repoOwner: String,
        repoName: String,
        tag: String,
        cacheKey: String,
        progress: (bytes: Long, total: Long) -> Unit = { _, _ -> }
    ): File {
        val asset = resolveReleaseAsset(repoOwner, repoName, tag, "dex")
        return downloadAsset(ctx, asset.downloadUrl, cacheKey, "dex", progress)
    }

    /**
     * Download [url] về `<ctx.cacheDir>/downloads/<cacheKey>.<ext>`. Cache hit nếu file tồn tại & > 0 bytes.
     */
    suspend fun downloadAsset(
        ctx: Context,
        url: String,
        cacheKey: String,
        ext: String,
        progress: (bytes: Long, total: Long) -> Unit = { _, _ -> }
    ): File = withContext(Dispatchers.IO) {
        val cacheDir = File(ctx.cacheDir, "downloads").apply { mkdirs() }
        val dest = File(cacheDir, "$cacheKey.$ext")
        if (dest.exists() && dest.length() > 0L) {
            LogSink.detail(TAG, "download cache hit · ${dest.name} (${dest.length()}B)")
            return@withContext dest
        }
        dest.delete()
        val tmp = File(cacheDir, "$cacheKey.$ext.part")
        tmp.delete()

        LogSink.i(TAG, "downloading → ${dest.name}")
        LogSink.d(TAG, "  $url")
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                requestMethod = "GET"
                connectTimeout = 30_000
                readTimeout = 60_000
                setRequestProperty("User-Agent", "KaoriosPatcher")
                setRequestProperty("Accept", "application/octet-stream")
            }
            conn.connect()
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = runCatching { conn.errorStream?.bufferedReader()?.readText() }.getOrNull()
                error("HTTP $code ${conn.responseMessage ?: ""}${err?.let { " — $it" } ?: ""}")
            }
            val total = conn.contentLengthLong
            LogSink.d(TAG, "HTTP OK, length=$total")

            var downloaded = 0L
            conn.inputStream.use { ins ->
                tmp.outputStream().buffered(128 * 1024).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        downloaded += n
                        progress(downloaded, total)
                    }
                    out.flush()
                }
            }
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true); tmp.delete()
            }
            LogSink.detail(TAG, "saved · ${dest.name} (${dest.length()}B)")
            dest
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun httpGetText(apiUrl: String, onErrorCode: (Int) -> Unit): String {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                requestMethod = "GET"
                connectTimeout = 20_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", "KaoriosPatcher")
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            }
            conn.connect()
            val code = conn.responseCode
            if (code !in 200..299) {
                onErrorCode(code)
                val err = runCatching { conn.errorStream?.bufferedReader()?.readText() }.getOrNull()
                error("GitHub API HTTP $code ${conn.responseMessage ?: ""}${err?.let { " — $it" } ?: ""}")
            }
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    fun clearCache(ctx: Context) {
        File(ctx.cacheDir, "downloads").deleteRecursively()
    }
}
