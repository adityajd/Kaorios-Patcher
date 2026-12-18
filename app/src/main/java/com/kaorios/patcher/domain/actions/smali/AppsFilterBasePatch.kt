package com.kaorios.patcher.domain.actions.smali

/**
 * Port của `patch-appsfilter-a17.py`.
 *
 * Chèn hook `KaoriosHook.shouldHidePackageForUid(int callingUid, String pkg, boolean isSystem)`
 * vào `AppsFilterBase.shouldFilterApplication(PackageDataSnapshot, int, Object, PackageStateInternal, int)Z`.
 */
object AppsFilterBasePatch {

    private const val HOOK_TARGET =
        "Landroid/security/kaorios/KaoriosHook;->shouldHidePackageForUid(ILjava/lang/String;Z)Z"
    private const val PKG_STATE_INTERNAL_DESC = "Lcom/android/server/pm/pkg/PackageStateInternal;"
    private const val LABEL = ":cond_kaorios_af_stock"

    private val CLASS_RE = Regex("(?m)^\\s*\\.class\\b[^\\r\\n]*Lcom/android/server/pm/AppsFilterBase;[ \\t\\r]*$")
    private val METHOD_RE = Regex(
        "(?m)^\\.method[^\\r\\n]*[ \\t]shouldFilterApplication" +
            "\\(Lcom/android/server/pm/(?:pkg|snapshot)/PackageDataSnapshot;ILjava/lang/Object;" +
            "Lcom/android/server/pm/pkg/PackageStateInternal;I\\)Z[ \\t]*(?:\\r?\\n|$)"
    )
    private val METHOD_END_RE = Regex("(?m)^[ \\t]*\\.end method[ \\t]*(?:\\r?\\n|$)")

    private fun methodSpan(text: String): Pair<Int, Int> {
        val matches = METHOD_RE.findAll(text).toList()
        require(matches.size == 1) {
            "AppsFilterBase.shouldFilterApplication expected once; found ${matches.size}"
        }
        val end = METHOD_END_RE.find(text, matches[0].range.last + 1)
            ?: error("unterminated AppsFilterBase.shouldFilterApplication")
        return matches[0].range.first to end.range.last + 1
    }

    fun patch(text: String): Pair<String, Boolean> {
        require(CLASS_RE.containsMatchIn(text)) { "expected AppsFilterBase class" }
        val (start, end) = methodSpan(text)
        val body = text.substring(start, end)
        if (HOOK_TARGET in body) {
            verify(text)
            return text to false
        }
        require(LABEL !in body) { "reserved AppsFilterBase label already exists" }

        val nl = if ("\r\n" in text) "\r\n" else "\n"
        val norm = SmaliOps.normalizeForScratch(
            body,
            listOf("obj", "obj", "int", "obj", "obj", "int"),
            3
        )
        val scratch = norm.scratch
        val base = norm.base
        val prologue = "    if-eqz v${base + 4}, $LABEL$nl" +
            "    invoke-interface/range {v${base + 4} .. v${base + 4}}, $PKG_STATE_INTERNAL_DESC->getPackageName()Ljava/lang/String;$nl" +
            "    move-result-object v${scratch + 1}$nl" +
            "    if-eqz v${scratch + 1}, $LABEL$nl" +
            "    move/16 v$scratch, v${base + 2}$nl" +
            "    invoke-interface/range {v${base + 4} .. v${base + 4}}, $PKG_STATE_INTERNAL_DESC->isSystem()Z$nl" +
            "    move-result v${scratch + 2}$nl" +
            "    invoke-static/range {v$scratch .. v${scratch + 2}}, $HOOK_TARGET$nl" +
            "    move-result v$scratch$nl" +
            "    if-eqz v$scratch, $LABEL$nl" +
            "    const/16 v$scratch, 0x1$nl" +
            "    return v$scratch$nl" +
            "    $LABEL$nl"
        val patched = text.substring(0, start) +
            norm.body.substring(0, norm.injectAt) + prologue + norm.body.substring(norm.injectAt) +
            text.substring(end)
        verify(patched)
        return patched to true
    }

    fun verify(text: String) {
        require(CLASS_RE.containsMatchIn(text)) { "expected AppsFilterBase class" }
        val (start, end) = methodSpan(text)
        val body = text.substring(start, end)
        val inBody = body.split(HOOK_TARGET).size - 1
        val inFile = text.split(HOOK_TARGET).size - 1
        require(inBody == 1 && inFile == 1) {
            "AppsFilterBase: expected exactly 1 $HOOK_TARGET hook"
        }
        require("const/16 v" in body && "return v" in body) {
            "AppsFilterBase: missing fail-closed true return path"
        }
    }
}
