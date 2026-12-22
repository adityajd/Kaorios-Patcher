package com.kaorios.patcher.domain.actions.smali

import com.kaorios.patcher.data.workspace.DexEditedStore
import com.kaorios.patcher.util.FileIo
import java.io.File

/**
 * Unwraps ProjectRYU custom-ROM trampoline hooks (`projectryu$stock$<method>`) back to their
 * stock method bodies and removes standalone void `ProjectRYUHook` lifecycle calls.
 *
 * Deletion of `com/projectryu/` and `android/security/ProjectRYUHook*.smali` is strictly gated
 * on a full-tree scan confirming zero remaining references across all loaded roots so no caller
 * can crash with `NoClassDefFoundError`.
 */
object ProjectRyuRemover {

    const val HOOK_DESC = "Landroid/security/ProjectRYUHook;"
    const val HOOK_PREFIX = "Landroid/security/ProjectRYUHook$"
    const val PKG_DESC_PREFIX = "Lcom/projectryu/"
    const val STOCK_PREFIX = "projectryu\$stock\$"

    private val METHOD_RE = Regex(
        "(?ms)^(?<header>\\.method[ \\t]+(?:(?<mods>[^\\r\\n]*?)[ \\t]+)?(?<sig>[^\\s(]+\\([^\\r\\n]*?\\)\\S+))[ \\t\\r]*\\r?\\n(?<body>.*?)^[ \\t]*\\.end method[ \\t\\r]*"
    )
    private val VOID_HOOK_LINE_RE = Regex(
        "^[ \\t]*invoke-static(?:/range)?[ \\t]+\\{[^}]*\\},[ \\t]*" +
            Regex.escape(HOOK_DESC) +
            "->(?:initContext\\(Landroid/content/Context;\\)V|onSystemServerReady\\(\\)V|onCertificateChainRequested\\(\\)V)[ \\t]*(?:#[^\\r\\n]*)?$"
    )
    private val CLASSES_DIR_RE = Regex("^classes(\\d*)$", RegexOption.IGNORE_CASE)

    private data class ParsedMethod(
        val start: Int,
        val end: Int,
        val header: String,
        val mods: Set<String>,
        val sig: String,
        val body: String
    )

    data class CleanupSummary(
        val modifiedFiles: Int,
        val unwrappedMethods: Int,
        val strippedCalls: Int,
        val deletedItems: Int,
        val remainingRefFiles: List<String>
    )

    private fun isProjectRyuOwnedFile(file: File): Boolean {
        val norm = file.invariantSeparatorsPath
        return "/com/projectryu/" in norm ||
            norm.endsWith("/android/security/ProjectRYUHook.smali") ||
            (norm.contains("/android/security/ProjectRYUHook$") && norm.endsWith(".smali"))
    }

    private fun parseMethods(text: String): List<ParsedMethod> =
        METHOD_RE.findAll(text).map { m ->
            val mods = m.groups["mods"]?.value.orEmpty()
                .split(Regex("\\s+"))
                .filter { it.isNotEmpty() }
                .toSet()
            ParsedMethod(
                start = m.range.first,
                end = m.range.last + 1,
                header = m.groups["header"]!!.value,
                mods = mods,
                sig = m.groups["sig"]!!.value,
                body = m.groups["body"]!!.value
            )
        }.toList()

    private fun codeContains(text: String, needle: String): Boolean =
        text.lineSequence().any { needle in SmaliOps.stripData(it) }

    /**
     * Unwraps verified `projectryu$stock$<sig>` method pairs and removes standalone void
     * `ProjectRYUHook` calls inside one smali file.
     *
     * @return pair of `(updatedContent, unwrappedMethods to strippedCalls)`.
     */
    fun unwrapTextWithStats(content: String): Pair<String, Pair<Int, Int>> {
        val nl = if ("\r\n" in content) "\r\n" else "\n"
        var text = content
        var unwrapped = 0

        if (STOCK_PREFIX in text && HOOK_DESC in text) {
            val methods = parseMethods(text)
            val stockMethods = methods.filter { it.sig.startsWith(STOCK_PREFIX) }
            val replacements = mutableListOf<Triple<Int, Int, String>>()

            for (stock in stockMethods) {
                val origSig = stock.sig.removePrefix(STOCK_PREFIX)
                val wrapper = methods.singleOrNull { it.sig == origSig } ?: continue
                if ("abstract" in stock.mods || "native" in stock.mods ||
                    "abstract" in wrapper.mods || "native" in wrapper.mods
                ) {
                    continue
                }
                if (("static" in stock.mods) != ("static" in wrapper.mods)) continue

                val stockCall = "->${stock.sig}"
                if (!codeContains(wrapper.body, stockCall) || !codeContains(wrapper.body, HOOK_DESC)) {
                    continue
                }
                // Fail closed if any method other than this wrapper calls the renamed stock method.
                val calledElsewhere = methods.any { other ->
                    other !== wrapper && other !== stock && codeContains(other.body, stockCall)
                }
                if (calledElsewhere) continue

                val restored = "${wrapper.header}$nl${stock.body}.end method"
                replacements += Triple(wrapper.start, wrapper.end, restored)
                replacements += Triple(stock.start, stock.end, "")
                unwrapped++
            }

            if (replacements.isNotEmpty()) {
                replacements.sortByDescending { it.first }
                val sb = StringBuilder(text)
                for ((start, end, replacement) in replacements) {
                    var delEnd = end
                    if (replacement.isEmpty()) {
                        while (delEnd < sb.length && (sb[delEnd] == '\r' || sb[delEnd] == '\n')) {
                            delEnd++
                        }
                    }
                    sb.replace(start, delEnd, replacement)
                }
                text = sb.toString()
            }
        }

        var stripped = 0
        if (HOOK_DESC in text) {
            val lines = text.split('\n').toMutableList()
            val hasCr = lines.any { it.endsWith('\r') }
            var i = lines.lastIndex
            while (i >= 0) {
                val raw = lines[i].trimEnd('\r')
                if (VOID_HOOK_LINE_RE.matches(raw)) {
                    var next = i + 1
                    while (next < lines.size) {
                        val t = lines[next].trim()
                        if (t.isNotEmpty() && !t.startsWith("#") && !t.startsWith(".line")) break
                        next++
                    }
                    val nextLine = lines.getOrNull(next)?.trim().orEmpty()
                    if (!nextLine.startsWith("move-result")) {
                        lines.removeAt(i)
                        stripped++
                        // Remove a single extra blank line left immediately behind.
                        if (i < lines.size && lines[i].trim().isEmpty() &&
                            i > 0 && lines[i - 1].trim().isEmpty()
                        ) {
                            lines.removeAt(i)
                        }
                    }
                }
                i--
            }
            if (stripped > 0) {
                text = lines.joinToString("\n")
                if (!hasCr) text = text.replace("\r\n", "\n")
            }
        }

        return text to (unwrapped to stripped)
    }

    fun unwrapText(content: String): Pair<String, Int> {
        val (updated, stats) = unwrapTextWithStats(content)
        return updated to (stats.first + stats.second)
    }

    /**
     * Scans all `classes*` directories across [roots], unwraps ProjectRYU wrappers/calls, and
     * deletes `com/projectryu/` + `android/security/ProjectRYUHook*.smali` only if zero external
     * code references remain across all roots.
     */
    fun cleanupRoots(roots: List<File>, onLog: (String) -> Unit = {}): CleanupSummary {
        var modifiedFiles = 0
        var totalUnwrapped = 0
        var totalStripped = 0
        val dirtyDexes = linkedSetOf<Pair<File, String>>()

        // Pass 1: unwrap wrappers and remove standalone void lifecycle calls outside Ryu classes.
        for (root in roots) {
            val classesDirs = root.listFiles()
                ?.filter { it.isDirectory && CLASSES_DIR_RE.matches(it.name) }
                ?: continue
            for (cd in classesDirs) {
                val smaliFiles = cd.walkTopDown()
                    .filter { it.isFile && it.name.endsWith(".smali", ignoreCase = true) }
                    .toList()
                for (file in smaliFiles) {
                    if (isProjectRyuOwnedFile(file)) continue
                    val orig = file.readText(Charsets.UTF_8)
                    if (HOOK_DESC !in orig && STOCK_PREFIX !in orig) continue
                    val (updated, stats) = unwrapTextWithStats(orig)
                    val (unwrapped, stripped) = stats
                    if (unwrapped == 0 && stripped == 0) continue
                    FileIo.writeTextAtomically(file, updated)
                    dirtyDexes += root to cd.name
                    modifiedFiles++
                    totalUnwrapped += unwrapped
                    totalStripped += stripped
                    onLog("ProjectRYU unwrapped ${file.name}: methods=$unwrapped calls=$stripped")
                }
            }
        }

        // Pass 2: verify zero remaining references before deleting Ryu implementation classes.
        val remainingRefFiles = mutableListOf<String>()
        var hasOwnedFiles = false
        for (root in roots) {
            val classesDirs = root.listFiles()
                ?.filter { it.isDirectory && CLASSES_DIR_RE.matches(it.name) }
                ?: continue
            for (cd in classesDirs) {
                cd.walkTopDown()
                    .filter { it.isFile && it.name.endsWith(".smali", ignoreCase = true) }
                    .forEach { file ->
                        if (isProjectRyuOwnedFile(file)) {
                            hasOwnedFiles = true
                            return@forEach
                        }
                        val text = file.readText(Charsets.UTF_8)
                        if (HOOK_DESC !in text && HOOK_PREFIX !in text && PKG_DESC_PREFIX !in text && STOCK_PREFIX !in text) {
                            return@forEach
                        }
                        val hasCodeRef = codeContains(text, HOOK_DESC) ||
                            codeContains(text, HOOK_PREFIX) ||
                            codeContains(text, PKG_DESC_PREFIX) ||
                            codeContains(text, STOCK_PREFIX)
                        if (hasCodeRef) {
                            remainingRefFiles += "${root.name}/${cd.name}/${file.relativeTo(cd).invariantSeparatorsPath}"
                        }
                    }
            }
        }

        var deletedItems = 0
        if (hasOwnedFiles) {
            if (remainingRefFiles.isEmpty()) {
                for (root in roots) {
                    val classesDirs = root.listFiles()
                        ?.filter { it.isDirectory && CLASSES_DIR_RE.matches(it.name) }
                        ?: continue
                    for (cd in classesDirs) {
                        var touched = false
                        val pkgDirs = cd.walkTopDown()
                            .filter { it.isDirectory && it.invariantSeparatorsPath.endsWith("/com/projectryu") }
                            .toList()
                        for (dir in pkgDirs) {
                            FileIo.deleteRecursively(dir)
                            deletedItems++
                            touched = true
                        }
                        val hookFiles = cd.walkTopDown()
                            .filter { it.isFile && isProjectRyuOwnedFile(it) }
                            .toList()
                        for (hf in hookFiles) {
                            FileIo.deleteRecursively(hf)
                            deletedItems++
                            touched = true
                        }
                        if (touched) dirtyDexes += root to cd.name
                    }
                }
                onLog("ProjectRYU removed $deletedItems implementation file(s)/dir(s) (0 external refs left)")
            } else {
                onLog(
                    "ProjectRYU kept implementation classes because ${remainingRefFiles.size} file(s) still reference it: " +
                        remainingRefFiles.take(5).joinToString()
                )
            }
        }

        for ((root, dexName) in dirtyDexes) {
            DexEditedStore.setEditedFlag(root, dexName, 1)
        }

        return CleanupSummary(
            modifiedFiles = modifiedFiles,
            unwrappedMethods = totalUnwrapped,
            strippedCalls = totalStripped,
            deletedItems = deletedItems,
            remainingRefFiles = remainingRefFiles
        )
    }
}
