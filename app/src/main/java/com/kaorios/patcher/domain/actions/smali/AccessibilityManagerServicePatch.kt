package com.kaorios.patcher.domain.actions.smali

/**
 * Port của `patch-accessibility-a17.py`.
 *
 * Chèn `maybeSpoofAccessibilityState(IJ)J` vào `AccessibilityManagerService.addClient(...)` và
 * `shouldHideAccessibilityForUid(I)Z` vào `getEnabledAccessibilityServiceList` /
 * `getInstalledAccessibilityServiceList`.
 */
object AccessibilityManagerServicePatch {

    private const val STATE_HOOK =
        "Landroid/security/kaorios/KaoriosHook;->maybeSpoofAccessibilityState(IJ)J"
    private const val HIDE_HOOK =
        "Landroid/security/kaorios/KaoriosHook;->shouldHideAccessibilityForUid(I)Z"

    private const val ADD_CLIENT_SIG =
        "addClient(Landroid/view/accessibility/IAccessibilityManagerClient;I)J"
    private const val ENABLED_LIST_SIG =
        "getEnabledAccessibilityServiceList(II)Ljava/util/List;"
    private const val INSTALLED_LIST_PARCELED_SIG =
        "getInstalledAccessibilityServiceList(I)Landroid/content/pm/ParceledListSlice;"
    private const val INSTALLED_LIST_LIST_SIG =
        "getInstalledAccessibilityServiceList(I)Ljava/util/List;"

    private val CLASS_RE = Regex(
        "(?m)^[ \\t]*\\.class\\b[^\\r\\n]*Lcom/android/server/accessibility/AccessibilityManagerService;[ \\t\\r]*$"
    )
    private val METHOD_END_RE = Regex("(?m)^[ \\t]*\\.end method[ \\t\\r]*(?:\\r?\\n|$)")

    private fun methodSpan(text: String, sig: String): Pair<Int, Int>? {
        val m = Regex("(?m)^\\.method[^\\r\\n]*[ \\t]" + Regex.escape(sig) + "[ \\t\\r]*(?:\\r?\\n|$)")
            .find(text) ?: return null
        val end = METHOD_END_RE.find(text, m.range.last + 1)
            ?: error("unterminated method: $sig")
        return m.range.first to end.range.last + 1
    }

    fun patch(content: String): Pair<String, Boolean> {
        require(CLASS_RE.containsMatchIn(content)) { "expected AccessibilityManagerService class" }
        var text = content
        var changed = false
        var matched = 0
        val nl = if ("\r\n" in text) "\r\n" else "\n"

        methodSpan(text, ADD_CLIENT_SIG)?.let { (s, e) ->
            matched++
            val body = text.substring(s, e)
            if (STATE_HOOK !in body) {
                val norm = SmaliOps.normalizeForScratch(body, listOf("obj", "obj", "int"), 3)
                val rets = Regex("(?m)^(?<indent>[ \\t]*)return-wide[ \\t]+(?<reg>[vp]\\d+)[ \\t]*(?:#[^\\r\\n]*)?[ \\t\\r]*$")
                    .findAll(norm.body).toList()
                require(rets.isNotEmpty()) { "AccessibilityManagerService.addClient: return-wide not found" }
                var patchedBody = norm.body
                val scratch = norm.scratch
                for (m in rets.reversed()) {
                    val reg = m.groups["reg"]!!.value
                    val ind = m.groups["indent"]!!.value
                    val hook = "${ind}invoke-static {}, Landroid/os/Binder;->getCallingUid()I$nl" +
                        "${ind}move-result v$scratch$nl" +
                        "${ind}move-wide/16 v${scratch + 1}, $reg$nl" +
                        "${ind}invoke-static/range {v$scratch .. v${scratch + 2}}, $STATE_HOOK$nl" +
                        "${ind}move-result-wide $reg$nl"
                    patchedBody = patchedBody.substring(0, m.range.first) + hook + patchedBody.substring(m.range.first)
                }
                text = text.substring(0, s) + patchedBody + text.substring(e)
                changed = true
            }
        }

        val listSpecs = listOf(
            Triple(
                ENABLED_LIST_SIG,
                listOf("obj", "int", "int"),
                "invoke-static {}, Ljava/util/Collections;->emptyList()Ljava/util/List;" to ":cond_kaorios_a11y_enabled_stock"
            ),
            Triple(
                INSTALLED_LIST_PARCELED_SIG,
                listOf("obj", "int"),
                "invoke-static {}, Landroid/content/pm/ParceledListSlice;->emptyList()Landroid/content/pm/ParceledListSlice;" to ":cond_kaorios_a11y_installed_stock"
            ),
            Triple(
                INSTALLED_LIST_LIST_SIG,
                listOf("obj", "int"),
                "invoke-static {}, Ljava/util/Collections;->emptyList()Ljava/util/List;" to ":cond_kaorios_a11y_installed_stock"
            )
        )

        for ((sig, ptypes, stmtAndLabel) in listSpecs) {
            val (emptyStmt, baseLbl) = stmtAndLabel
            val (s, e) = methodSpan(text, sig) ?: continue
            matched++
            val body = text.substring(s, e)
            if (HIDE_HOOK in body) continue
            val norm = SmaliOps.normalizeForScratch(body, ptypes, 1)
            val scratch = norm.scratch
            val lblName = SmaliOps.uniqueLabel(baseLbl, norm.body)
            val block = "    invoke-static {}, Landroid/os/Binder;->getCallingUid()I$nl" +
                "    move-result v$scratch$nl" +
                "    invoke-static/range {v$scratch .. v$scratch}, $HIDE_HOOK$nl" +
                "    move-result v$scratch$nl" +
                "    if-eqz v$scratch, $lblName$nl" +
                "    $emptyStmt$nl" +
                "    move-result-object v$scratch$nl" +
                "    return-object v$scratch$nl" +
                "    $lblName$nl"
            text = text.substring(0, s) +
                norm.body.substring(0, norm.injectAt) + block + norm.body.substring(norm.injectAt) +
                text.substring(e)
            changed = true
        }

        require(matched >= 1) { "AccessibilityManagerService: no target methods found" }
        verify(text)
        return text to changed
    }

    fun verify(text: String) {
        require(CLASS_RE.containsMatchIn(text)) { "expected AccessibilityManagerService class" }
        var matched = 0
        methodSpan(text, ADD_CLIENT_SIG)?.let { (s, e) ->
            matched++
            val body = text.substring(s, e)
            val rets = Regex("(?m)^[ \\t]*return-wide[ \\t]+([vp]\\d+)[ \\t]*(?:#[^\\r\\n]*)?[ \\t\\r]*$")
                .findAll(body).toList()
            val hooks = body.split(STATE_HOOK).size - 1
            require(rets.isNotEmpty() && hooks == rets.size) {
                "AccessibilityManagerService.addClient: incomplete maybeSpoofAccessibilityState hook coverage"
            }
            for (ret in rets) {
                val reg = Regex.escape(ret.groupValues[1])
                val preceding = body.substring(0, ret.range.first)
                val siteRe = Regex(
                    "invoke-static/range\\s*\\{v\\d+\\s*\\.\\.\\s*v\\d+\\},\\s*" +
                        Regex.escape(STATE_HOOK) +
                        "\\s+move-result-wide\\s+$reg[ \\t]*(?:#[^\\r\\n]*)?\\s*\\z"
                )
                require(siteRe.containsMatchIn(preceding)) {
                    "AccessibilityManagerService.addClient: hook must directly feed return-wide ${ret.groupValues[1]}"
                }
            }
        }
        for ((sig, label) in listOf(
            ENABLED_LIST_SIG to "getEnabledAccessibilityServiceList",
            INSTALLED_LIST_PARCELED_SIG to "getInstalledAccessibilityServiceList",
            INSTALLED_LIST_LIST_SIG to "getInstalledAccessibilityServiceList"
        )) {
            methodSpan(text, sig)?.let { (s, e) ->
                matched++
                val body = text.substring(s, e)
                require(body.split(HIDE_HOOK).size - 1 == 1) {
                    "AccessibilityManagerService.$label: missing shouldHideAccessibilityForUid hook"
                }
                val hideSeq = Regex(
                    "invoke-static/range\\s*\\{(v\\d+)\\s*\\.\\.\\s*\\1\\},\\s*" +
                        Regex.escape(HIDE_HOOK) +
                        "\\s+move-result\\s+\\1" +
                        "\\s+if-eqz\\s+\\1,\\s*(:[A-Za-z0-9_$]+)" +
                        "\\s+invoke-static\\s*\\{\\},\\s*(?:Ljava/util/Collections;|Landroid/content/pm/ParceledListSlice;)->emptyList\\(\\)[^\\r\\n]+" +
                        "\\s+move-result-object\\s+\\1" +
                        "\\s+return-object\\s+\\1" +
                        "\\s+\\2\\b"
                ).find(body)
                require(hideSeq != null) {
                    "AccessibilityManagerService.$label: invalid shouldHideAccessibilityForUid control flow"
                }
                val branchLabel = hideSeq!!.groupValues[2]
                require(
                    Regex("(?m)^[ \\t]*${Regex.escape(branchLabel)}[ \\t\\r]*$").findAll(body).count() == 1
                ) {
                    "AccessibilityManagerService.$label: duplicate branch target label $branchLabel"
                }
            }
        }
        require(matched >= 1) { "AccessibilityManagerService: no target methods found" }
    }
}
