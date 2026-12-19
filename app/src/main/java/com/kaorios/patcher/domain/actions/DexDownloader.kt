package com.kaorios.patcher.domain.actions

import android.content.Context
import com.kaorios.patcher.data.jar.JarDiagnostics
import com.kaorios.patcher.data.log.LogSink
import com.kaorios.patcher.util.FileIo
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipFile

/**
 * HTTP download helper cho asset của GitHub release.
 *
 * - Enforce HTTPS trên request ban đầu và mọi redirect hop.
 * - Giới hạn dung lượng download.
 * - Đối với `downloadToolboxApk`: bắt buộc tải `SHA256SUMS.txt` từ cùng release và xác minh
 *   SHA-256 (fail closed nếu thiếu file checksum hoặc sai hash).
 * - Ghi file atomic qua temp file + rename.
 */
object DexDownloader {

    private const val TAG = "DexDownloader"
    const val TOOLBOX_REPO_OWNER = "hzzmonetvn"
    const val TOOLBOX_REPO_NAME = "Kaorios-Toolbox"
    const val SHA256SUMS_ASSET_NAME = "SHA256SUMS.txt"

    internal const val MAX_API_BYTES = 5L * 1024L * 1024L
    internal const val MAX_SHA256SUMS_BYTES = 1L * 1024L * 1024L
    internal const val MAX_APK_BYTES = 200L * 1024L * 1024L
    internal const val MAX_ASSET_BYTES = 200L * 1024L * 1024L
    private const val MAX_ERROR_BODY_BYTES = 4096L
    private const val MAX_REDIRECTS = 5

    private val SAFE_KEY_RE = Regex("^[A-Za-z0-9._-]+$")
    private val SAFE_EXT_RE = Regex("^[A-Za-z0-9]+$")
    private val SAFE_SEGMENT_RE = Regex("^[A-Za-z0-9._-]+$")
    private val SHA256_LINE_RE = Regex("""^([0-9a-fA-F]{64})\s+\*?(.+)$""")
    private val CLASSES_DEX_RE = Regex("""^classes\d*\.dex$""")
    private val json = Json { ignoreUnknownKeys = true }

    data class Asset(val name: String, val downloadUrl: String, val size: Long)
    internal data class ToolboxReleaseAssets(val tag: String, val apk: Asset, val sha256Sums: Asset?)

    internal fun normalizeReleaseTag(tag: String): String =
        tag.trim().removePrefix("v").removePrefix("V")

    internal fun isToolboxApkAsset(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        return lower.endsWith(".apk") &&
            lower.contains("toolbox") &&
            !lower.contains("framework") &&
            !lower.contains("patcher")
    }

    internal fun requireHttpsUrl(url: String, label: String = "URL"): URL {
        val parsed = URL(url)
        require(parsed.protocol.equals("https", ignoreCase = true)) {
            "Refusing non-HTTPS $label: ${parsed.protocol}://"
        }
        require(!parsed.host.isNullOrBlank()) {
            "Invalid $label host: $url"
        }
        return parsed
    }

    internal fun parseSha256Sums(text: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith('#')) continue
            val m = SHA256_LINE_RE.matchEntire(line)
                ?: throw SecurityException("Malformed SHA256SUMS.txt line: $line")
            val digest = m.groupValues[1].lowercase(Locale.US)
            val fileName = m.groupValues[2].trim().removePrefix("./")
            require(fileName.isNotEmpty()) { "Empty filename in SHA256SUMS.txt" }
            val existing = map[fileName]
            if (existing != null && existing != digest) {
                throw SecurityException("Conflicting SHA-256 entries for $fileName in SHA256SUMS.txt")
            }
            map[fileName] = digest
        }
        return map
    }

    internal fun verifyFileSha256(file: File, expectedFileName: String, sha256SumsText: String) {
        val sums = parseSha256Sums(sha256SumsText)
        val normalized = expectedFileName.removePrefix("./")
        val expected = sums[normalized]
            ?: throw SecurityException("$SHA256SUMS_ASSET_NAME is missing an entry for $expectedFileName")
        val actual = JarDiagnostics.sha256Hex(file).lowercase(Locale.US)
        if (!MessageDigest.isEqual(actual.toByteArray(Charsets.US_ASCII), expected.toByteArray(Charsets.US_ASCII))) {
            throw SecurityException(
                "SHA-256 verification failed for $expectedFileName: expected=$expected actual=$actual"
            )
        }
    }

    internal fun selectToolboxReleaseAssetsFromReleasesJson(
        releasesJson: String,
        preferredTag: String? = null
    ): ToolboxReleaseAssets {
        val releases = json.parseToJsonElement(releasesJson).jsonArray
        val nonDraft = releases.map { it.jsonObject }.filter { obj ->
            obj["draft"]?.jsonPrimitive?.booleanOrNull != true
        }

        fun pickReleaseAssets(releaseObj: JsonObject): ToolboxReleaseAssets? {
            val assets = releaseObj["assets"]?.jsonArray?.map { it.jsonObject }.orEmpty()
            val candidates = assets.filter { a ->
                val name = a["name"]?.jsonPrimitive?.contentOrNull ?: return@filter false
                isToolboxApkAsset(name)
            }
            if (candidates.isEmpty()) return null
            val chosen = candidates.firstOrNull { a ->
                val n = a["name"]?.jsonPrimitive?.contentOrNull?.lowercase(Locale.US).orEmpty()
                !n.contains("unsigned") && !n.contains("debug")
            } ?: candidates.first()
            val name = chosen["name"]?.jsonPrimitive?.contentOrNull ?: return null
            val url = chosen["browser_download_url"]?.jsonPrimitive?.contentOrNull
                ?: error("Asset $name has no browser_download_url.")
            val size = chosen["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: -1L
            val apkAsset = Asset(name, url, size)

            val shaObj = assets.firstOrNull { a ->
                a["name"]?.jsonPrimitive?.contentOrNull?.equals(SHA256SUMS_ASSET_NAME, ignoreCase = true) == true
            }
            val shaAsset = shaObj?.let { s ->
                val sName = s["name"]?.jsonPrimitive?.contentOrNull ?: SHA256SUMS_ASSET_NAME
                val sUrl = s["browser_download_url"]?.jsonPrimitive?.contentOrNull ?: return@let null
                val sSize = s["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: -1L
                Asset(sName, sUrl, sSize)
            }
            val tag = releaseObj["tag_name"]?.jsonPrimitive?.contentOrNull ?: ""
            return ToolboxReleaseAssets(tag, apkAsset, shaAsset)
        }

        val normalizedPreferred = preferredTag?.let(::normalizeReleaseTag)?.takeIf { it.isNotEmpty() }
        if (normalizedPreferred != null) {
            val preferred = nonDraft.firstOrNull { obj ->
                val tag = obj["tag_name"]?.jsonPrimitive?.contentOrNull ?: return@firstOrNull false
                normalizeReleaseTag(tag).equals(normalizedPreferred, ignoreCase = true)
            }
            if (preferred != null) {
                pickReleaseAssets(preferred)?.let { return it }
            }
        }

        for (releaseObj in nonDraft) {
            pickReleaseAssets(releaseObj)?.let { return it }
        }

        error("No KaoriosToolbox APK asset found in recent GitHub releases.")
    }

    /**
     * Pure-JVM selector over GitHub `/repos/{owner}/{repo}/releases?per_page=15` JSON.
     * Supports pre-releases (unlike `/releases/latest`) and matches tags ignoring leading `v`.
     */
    internal fun selectToolboxApkAssetFromReleasesJson(
        releasesJson: String,
        preferredTag: String? = null
    ): Pair<String, Asset> {
        val selected = selectToolboxReleaseAssetsFromReleasesJson(releasesJson, preferredTag)
        return selected.tag to selected.apk
    }

    internal suspend fun resolveToolboxReleaseAssets(
        repoOwner: String = TOOLBOX_REPO_OWNER,
        repoName: String = TOOLBOX_REPO_NAME,
        preferredTag: String? = null
    ): ToolboxReleaseAssets = withContext(Dispatchers.IO) {
        validateRepoSegment(repoOwner, "repoOwner")
        validateRepoSegment(repoName, "repoName")
        val apiUrl = "https://api.github.com/repos/$repoOwner/$repoName/releases?per_page=15"
        LogSink.d(TAG, "GitHub releases API: $apiUrl (preferredTag=${preferredTag ?: "any"})")
        val body = httpGetText(
            apiUrl = apiUrl,
            maxBytes = MAX_API_BYTES,
            accept = "application/vnd.github+json",
            sendGithubApiVersion = true
        ) { code ->
            if (code == 404) error("Repository $repoOwner/$repoName not found or has no releases.")
        }
        val selected = selectToolboxReleaseAssetsFromReleasesJson(body, preferredTag)
        LogSink.i(
            TAG,
            "resolved Toolbox APK · tag=${selected.tag} asset=${selected.apk.name} (${selected.apk.size}B) sha256sums=${selected.sha256Sums != null}"
        )
        LogSink.d(TAG, "  url: ${selected.apk.downloadUrl}")
        selected
    }

    suspend fun resolveToolboxApkAsset(
        repoOwner: String = TOOLBOX_REPO_OWNER,
        repoName: String = TOOLBOX_REPO_NAME,
        preferredTag: String? = null
    ): Pair<String, Asset> = withContext(Dispatchers.IO) {
        val selected = resolveToolboxReleaseAssets(repoOwner, repoName, preferredTag)
        selected.tag to selected.apk
    }

    suspend fun downloadToolboxApk(
        ctx: Context,
        preferredTag: String? = null,
        repoOwner: String = TOOLBOX_REPO_OWNER,
        repoName: String = TOOLBOX_REPO_NAME,
        progress: (bytes: Long, total: Long) -> Unit = { _, _ -> }
    ): Pair<Asset, File> = withContext(Dispatchers.IO) {
        val release = resolveToolboxReleaseAssets(repoOwner, repoName, preferredTag)
        val asset = release.apk
        requireHttpsUrl(asset.downloadUrl, "APK download URL")
        require(asset.size <= 0L || asset.size <= MAX_APK_BYTES) {
            "APK asset exceeds max allowed size ($MAX_APK_BYTES bytes): ${asset.name} (${asset.size}B)"
        }

        val shaAsset = release.sha256Sums
            ?: throw SecurityException(
                "Release ${release.tag} in $repoOwner/$repoName is missing $SHA256SUMS_ASSET_NAME; " +
                    "refusing to download unverified APK ${asset.name}."
            )
        requireHttpsUrl(shaAsset.downloadUrl, "$SHA256SUMS_ASSET_NAME download URL")
        require(shaAsset.size <= 0L || shaAsset.size <= MAX_SHA256SUMS_BYTES) {
            "$SHA256SUMS_ASSET_NAME exceeds max allowed size ($MAX_SHA256SUMS_BYTES bytes): ${shaAsset.size}B"
        }

        LogSink.d(TAG, "Fetching $SHA256SUMS_ASSET_NAME for ${release.tag}: ${shaAsset.downloadUrl}")
        val sha256SumsText = httpGetText(
            apiUrl = shaAsset.downloadUrl,
            maxBytes = MAX_SHA256SUMS_BYTES,
            accept = "text/plain, application/octet-stream, */*",
            sendGithubApiVersion = false
        ) { code ->
            if (code == 404) {
                throw SecurityException(
                    "Release ${release.tag} returned HTTP 404 for $SHA256SUMS_ASSET_NAME; refusing unverified APK."
                )
            }
        }
        // Fail fast before downloading APK if its checksum entry is absent or malformed.
        val sumsMap = parseSha256Sums(sha256SumsText)
        val expectedKey = asset.name.removePrefix("./")
        if (expectedKey !in sumsMap) {
            throw SecurityException(
                "$SHA256SUMS_ASSET_NAME for release ${release.tag} does not contain an entry for ${asset.name}."
            )
        }

        val safeName = asset.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val cacheKey = "toolbox_apk_${safeName}_${asset.size}"
        val cacheDir = FileIo.ensureDir(File(ctx.cacheDir, "downloads"))
        val dest = File(cacheDir, "$cacheKey.apk")

        if (dest.isFile && dest.length() > 0L && dest.length() <= MAX_APK_BYTES) {
            val cachedValid = runCatching {
                verifyFileSha256(dest, asset.name, sha256SumsText)
                validateApkZip(dest, asset.name)
            }.isSuccess
            if (cachedValid) {
                LogSink.detail(TAG, "verified APK cache hit · ${dest.name} (${dest.length()}B)")
                return@withContext asset to dest
            }
            LogSink.w(TAG, "Cached APK failed integrity check; removing and re-downloading: ${dest.name}")
            runCatching { Files.deleteIfExists(dest.toPath()) }
        }

        val tmp = File.createTempFile("$cacheKey.", ".apk.part", cacheDir)
        try {
            downloadUrlToFile(
                url = asset.downloadUrl,
                destTmp = tmp,
                maxBytes = MAX_APK_BYTES,
                progress = progress
            )
            verifyFileSha256(tmp, asset.name, sha256SumsText)
            validateApkZip(tmp, asset.name)
            FileIo.moveAtomically(tmp, dest)
            LogSink.detail(TAG, "verified & saved · ${dest.name} (${dest.length()}B)")
            asset to dest
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(tmp.toPath()) }
            throw t
        }
    }

    private fun validateApkZip(file: File, displayName: String) {
        ZipFile(file).use { zf ->
            require(zf.getEntry("AndroidManifest.xml") != null) {
                "Downloaded APK is missing AndroidManifest.xml: $displayName"
            }
            val hasDex = zf.entries().asSequence().any { e ->
                CLASSES_DEX_RE.matches(e.name)
            }
            require(hasDex) {
                "Downloaded APK is missing classes.dex: $displayName"
            }
        }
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
        validateRepoSegment(repoOwner, "repoOwner")
        validateRepoSegment(repoName, "repoName")
        val apiUrl = if (tag.isNullOrBlank()) {
            "https://api.github.com/repos/$repoOwner/$repoName/releases/latest"
        } else {
            validateRepoSegment(tag, "tag")
            "https://api.github.com/repos/$repoOwner/$repoName/releases/tags/$tag"
        }
        LogSink.d(TAG, "GitHub API: $apiUrl")

        val body = httpGetText(
            apiUrl = apiUrl,
            maxBytes = MAX_API_BYTES,
            accept = "application/vnd.github+json",
            sendGithubApiVersion = true
        ) { code ->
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
                a["name"]?.jsonPrimitive?.contentOrNull?.endsWith(".$extension", ignoreCase = true) == true
            } ?: error(
            "Release ${tag ?: "(latest)"} has no .$extension asset. " +
                "Available assets: ${assets.joinToString { it.jsonObject["name"]?.jsonPrimitive?.contentOrNull ?: "?" }}"
        )

        val name = match["name"]?.jsonPrimitive?.contentOrNull ?: "?"
        val url = match["browser_download_url"]?.jsonPrimitive?.contentOrNull
            ?: error("Asset $name has no browser_download_url.")
        requireHttpsUrl(url, "asset download URL")
        val size = match["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: -1L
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
    ): File = withContext(Dispatchers.IO) {
        val asset = resolveReleaseAsset(repoOwner, repoName, tag, "dex")
        downloadAsset(ctx, asset.downloadUrl, cacheKey, "dex", progress)
    }

    /**
     * Download [url] về `<ctx.cacheDir>/downloads/<cacheKey>.<ext>`. Cache hit nếu file tồn tại & > 0 bytes.
     */
    suspend fun downloadAsset(
        ctx: Context,
        url: String,
        cacheKey: String,
        ext: String,
        progress: (bytes: Long, total: Long) -> Unit = { _, _ -> },
        maxBytes: Long = MAX_ASSET_BYTES
    ): File = withContext(Dispatchers.IO) {
        require(SAFE_KEY_RE.matches(cacheKey)) { "Unsafe cacheKey: $cacheKey" }
        require(SAFE_EXT_RE.matches(ext)) { "Unsafe extension: $ext" }
        requireHttpsUrl(url, "download URL")

        val cacheDir = FileIo.ensureDir(File(ctx.cacheDir, "downloads"))
        val dest = File(cacheDir, "$cacheKey.$ext")
        if (dest.isFile && dest.length() > 0L && dest.length() <= maxBytes) {
            LogSink.detail(TAG, "download cache hit · ${dest.name} (${dest.length()}B)")
            return@withContext dest
        }
        runCatching { Files.deleteIfExists(dest.toPath()) }
        val tmp = File.createTempFile("$cacheKey.", ".$ext.part", cacheDir)
        LogSink.i(TAG, "downloading → ${dest.name}")
        LogSink.d(TAG, "  $url")
        try {
            downloadUrlToFile(url, tmp, maxBytes, progress)
            FileIo.moveAtomically(tmp, dest)
            LogSink.detail(TAG, "saved · ${dest.name} (${dest.length()}B)")
            dest
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(tmp.toPath()) }
            throw t
        }
    }

    private fun downloadUrlToFile(
        url: String,
        destTmp: File,
        maxBytes: Long,
        progress: (bytes: Long, total: Long) -> Unit
    ) {
        val conn = openHttpsWithRedirects(
            initialUrl = url,
            connectTimeoutMs = 30_000,
            readTimeoutMs = 60_000,
            accept = "application/octet-stream",
            sendGithubApiVersion = false
        )
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = readBoundedText(conn.errorStream, MAX_ERROR_BODY_BYTES)
                error("HTTP $code ${conn.responseMessage ?: ""}${if (err.isNotEmpty()) " — $err" else ""}")
            }
            val total = conn.contentLengthLong
            if (total > maxBytes) {
                error("Download exceeds max allowed size ($maxBytes bytes): content-length=$total")
            }
            LogSink.d(TAG, "HTTP OK, length=$total")

            var downloaded = 0L
            conn.inputStream.use { ins ->
                FileOutputStream(destTmp).use { fos ->
                    fos.buffered(128 * 1024).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = ins.read(buf)
                            if (n < 0) break
                            downloaded += n
                            if (downloaded > maxBytes) {
                                error("Download exceeded max allowed size ($maxBytes bytes)")
                            }
                            out.write(buf, 0, n)
                            progress(downloaded, total)
                        }
                        out.flush()
                        runCatching { fos.fd.sync() }
                    }
                }
            }
            if (total > 0L && downloaded != total) {
                error("Incomplete download: received $downloaded of $total bytes")
            }
            if (downloaded == 0L) {
                error("Downloaded file is empty: $url")
            }
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun httpGetText(
        apiUrl: String,
        maxBytes: Long,
        accept: String,
        sendGithubApiVersion: Boolean,
        onErrorCode: (Int) -> Unit
    ): String {
        val conn = openHttpsWithRedirects(
            initialUrl = apiUrl,
            connectTimeoutMs = 20_000,
            readTimeoutMs = 30_000,
            accept = accept,
            sendGithubApiVersion = sendGithubApiVersion
        )
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                onErrorCode(code)
                val err = readBoundedText(conn.errorStream, MAX_ERROR_BODY_BYTES)
                error("HTTP $code ${conn.responseMessage ?: ""}${if (err.isNotEmpty()) " — $err" else ""}")
            }
            val contentLen = conn.contentLengthLong
            if (contentLen > maxBytes) {
                error("Response exceeds max allowed size ($maxBytes bytes): content-length=$contentLen")
            }
            return readBoundedTextStrict(conn.inputStream, maxBytes)
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun openHttpsWithRedirects(
        initialUrl: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        accept: String,
        sendGithubApiVersion: Boolean
    ): HttpURLConnection {
        var currentUrl = requireHttpsUrl(initialUrl, "URL")
        repeat(MAX_REDIRECTS + 1) { hop ->
            val conn = (currentUrl.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = "GET"
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                setRequestProperty("User-Agent", "KaoriosPatcher")
                setRequestProperty("Accept", accept)
                if (sendGithubApiVersion) {
                    setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                }
            }
            conn.connect()
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")
                runCatching { conn.disconnect() }
                if (location.isNullOrBlank()) {
                    error("Redirect HTTP $code missing Location header")
                }
                if (hop >= MAX_REDIRECTS) {
                    error("Too many HTTP redirects (> $MAX_REDIRECTS)")
                }
                val next = URL(currentUrl, location)
                currentUrl = requireHttpsUrl(next.toString(), "redirect URL")
            } else {
                return conn
            }
        }
        error("Redirect loop exceeded max hops ($MAX_REDIRECTS)")
    }

    private fun readBoundedText(stream: InputStream?, maxBytes: Long): String {
        if (stream == null) return ""
        return runCatching {
            stream.use { ins ->
                val baos = ByteArrayOutputStream()
                val buf = ByteArray(1024)
                var total = 0L
                while (total < maxBytes) {
                    val toRead = minOf(buf.size.toLong(), maxBytes - total).toInt()
                    val n = ins.read(buf, 0, toRead)
                    if (n < 0) break
                    baos.write(buf, 0, n)
                    total += n
                }
                baos.toString(Charsets.UTF_8.name())
            }
        }.getOrDefault("")
    }

    private fun readBoundedTextStrict(stream: InputStream, maxBytes: Long): String {
        stream.use { ins ->
            val baos = ByteArrayOutputStream()
            val buf = ByteArray(8 * 1024)
            var total = 0L
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    error("Response exceeded max allowed size ($maxBytes bytes)")
                }
                baos.write(buf, 0, n)
            }
            return baos.toString(Charsets.UTF_8.name())
        }
    }

    private fun validateRepoSegment(value: String, label: String) {
        require(value.isNotEmpty() && SAFE_SEGMENT_RE.matches(value) && value != "." && value != ".." && !value.contains("..")) {
            "Invalid $label: $value"
        }
    }

    fun clearCache(ctx: Context) {
        FileIo.deleteRecursively(File(ctx.cacheDir, "downloads"))
    }
}
