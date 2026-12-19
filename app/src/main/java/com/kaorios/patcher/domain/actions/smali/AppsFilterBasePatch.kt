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

    private val CLASS_RE = Regex("(?m)^[ \\t]*\\.class\\b[^\\r\\n]*Lcom/android/server/pm/AppsFilterBase;[ \\t\\r]*$")
    private val METHOD_RE = Regex(
        "(?m)^\\.method[^\\r\\n]*[ \\t]shouldFilterApplication" +
            "\\(Lcom/android/server/pm/(?:pkg|snapshot)/PackageDataSnapshot;ILjava/lang/Object;" +
            "Lcom/android/server/pm/pkg/PackageStateInternal;I\\)Z[ \\t\\r]*(?:\\r?\\n|$)"
    )
    private val METHOD_END_RE = Regex("(?m)^[ \\t]*\\.end method[ \\t\\r]*(?:\\r?\\n|$)")
    private val DIRECTIVE_RE = Regex("(?m)^[ \\t]*\\.(locals|registers)[ \\t]+(\\d+)[ \\t\\r]*$")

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
        val codeBody = body.lineSequence().joinToString("\n") { SmaliOps.stripData(it) }
        val codeText = text.lineSequence().joinToString("\n") { SmaliOps.stripData(it) }
        val inBody = codeBody.split(HOOK_TARGET).size - 1
        val inFile = codeText.split(HOOK_TARGET).size - 1
        require(inBody == 1 && inFile == 1) {
            "AppsFilterBase: expected exactly 1 $HOOK_TARGET hook"
        }

        val directive = DIRECTIVE_RE.find(codeBody)
            ?: error("AppsFilterBase: missing .locals/.registers directive")
        val declared = directive.groupValues[2].toInt()
        val localsCount = declared - (if (directive.groupValues[1] == "registers") 6 else 0)
        val scratch = localsCount - 3
        val base = scratch - 6
        require(base >= 0 && scratch + 2 <= 255) {
            "AppsFilterBase: invalid hook register frame"
        }

        val seqRe = Regex(
            "if-eqz\\s+v${base + 4},\\s*(:[A-Za-z0-9_$]+)" +
                "\\s+invoke-interface/range\\s*\\{v${base + 4}\\s*\\.\\.\\s*v${base + 4}\\},\\s*" +
                Regex.escape("$PKG_STATE_INTERNAL_DESC->getPackageName()Ljava/lang/String;") +
                "\\s+move-result-object\\s+v${scratch + 1}" +
                "\\s+if-eqz\\s+v${scratch + 1},\\s*\\1" +
                "\\s+move/16\\s+v$scratch,\\s*v${base + 2}" +
                "\\s+invoke-interface/range\\s*\\{v${base + 4}\\s*\\.\\.\\s*v${base + 4}\\},\\s*" +
                Regex.escape("$PKG_STATE_INTERNAL_DESC->isSystem()Z") +
                "\\s+move-result\\s+v${scratch + 2}" +
                "\\s+invoke-static/range\\s*\\{v$scratch\\s*\\.\\.\\s*v${scratch + 2}\\},\\s*" +
                Regex.escape(HOOK_TARGET) +
                "\\s+move-result\\s+v$scratch" +
                "\\s+if-eqz\\s+v$scratch,\\s*\\1" +
                "\\s+const/16\\s+v$scratch,\\s*0x1" +
                "\\s+return\\s+v$scratch" +
                "\\s+\\1\\b"
        )
        val match = seqRe.find(codeBody)
            ?: error("AppsFilterBase: hook sequence does not match exact fail-closed return structure")
        val label = match.groupValues[1]
        require(Regex("(?m)^[ \\t]*${Regex.escape(label)}[ \\t\\r]*$").findAll(codeBody).count() == 1) {
            "AppsFilterBase: duplicate branch label $label"
        }
    }
}
