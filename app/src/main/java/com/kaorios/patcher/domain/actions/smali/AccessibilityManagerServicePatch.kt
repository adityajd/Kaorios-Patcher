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
    private const val ADD_CLIENT_RET_LABEL = ":kaorios_addclient_ret"

    private val CLASS_RE = Regex(
        "(?m)^[ \\t]*\\.class\\b[^\\r\\n]*Lcom/android/server/accessibility/AccessibilityManagerService;[ \\t\\r]*$"
    )
    private val METHOD_END_RE = Regex("(?m)^[ \\t]*\\.end method[ \\t\\r]*(?:\\r?\\n|$)")
    private val LABEL_LINE_RE = Regex("(?m)^[ \\t]*(:[A-Za-z0-9_$.-]+)[ \\t]*(?:#[^\\r\\n]*)?[ \\t]*(?=\\r?$)")
    private val CATCH_RANGE_RE = Regex(
        "(?m)^[ \\t]*\\.(?:catch|catchall)\\b[^\\r\\n]*\\{\\s*(:[A-Za-z0-9_$.-]+)\\s*\\.\\.\\s*(:[A-Za-z0-9_$.-]+)\\s*\\}"
    )
    private val RETURN_WIDE_RE = Regex(
        "(?m)^(?<indent>[ \\t]*)return-wide[ \\t]+(?<reg>[vp]\\d+)[ \\t]*(?:#[^\\r\\n]*)?[ \\t]*(?=\\r?$)"
    )
    private val STATE_HOOK_LINE_RE = Regex(
        "(?m)^[ \\t]*invoke-static/range\\s*\\{[^}]*\\},\\s*" +
            Regex.escape(STATE_HOOK) +
            "[ \\t]*(?:#[^\\r\\n]*)?[ \\t]*(?=\\r?$)"
    )
    private val LEGACY_HOOK_RETURN_RE = Regex(
        "(?m)^(?<indent>[ \\t]*)(?<binder>invoke-static\\s*\\{\\},\\s*Landroid/os/Binder;->getCallingUid\\(\\)I)[ \\t]*(?:#[^\\r\\n]*)?[ \\t]*\\r?\\n" +
            "[ \\t]*move-result\\s+(?<uidReg>[vp]\\d+)[ \\t]*(?:#[^\\r\\n]*)?[ \\t]*\\r?\\n" +
            "(?:[ \\t]*move-wide/16\\s+(?<wideDst>[vp]\\d+),\\s*(?<wideSrc>[vp]\\d+)[ \\t]*(?:#[^\\r\\n]*)?[ \\t]*\\r?\\n)?" +
            "[ \\t]*(?<hook>invoke-static/range\\s*\\{(?<rStart>[vp]\\d+)\\s*\\.\\.\\s*(?<rEnd>[vp]\\d+)\\},\\s*" +
            Regex.escape(STATE_HOOK) + ")[ \\t]*(?:#[^\\r\\n]*)?[ \\t]*\\r?\\n" +
            "[ \\t]*move-result-wide\\s+(?<resReg>[vp]\\d+)[ \\t]*(?:#[^\\r\\n]*)?[ \\t]*\\r?\\n" +
            "[ \\t]*return-wide\\s+(?<retReg>[vp]\\d+)[ \\t]*(?:#[^\\r\\n]*)?[ \\t]*(?=\\r?$)"
    )

    private fun methodSpan(text: String, sig: String): Pair<Int, Int>? {
        val m = Regex("(?m)^\\.method[^\\r\\n]*[ \\t]" + Regex.escape(sig) + "[ \\t\\r]*(?:\\r?\\n|$)")
            .find(text) ?: return null
        val end = METHOD_END_RE.find(text, m.range.last + 1)
            ?: error("unterminated method: $sig")
        return m.range.first to end.range.last + 1
    }

    private fun tryRanges(body: String): List<IntRange> {
        val labelPositions = mutableMapOf<String, MutableList<Int>>()
        LABEL_LINE_RE.findAll(body).forEach { m ->
            labelPositions.getOrPut(m.groupValues[1]) { mutableListOf() }.add(m.range.first)
        }
        val ranges = mutableListOf<IntRange>()
        CATCH_RANGE_RE.findAll(body).forEach { m ->
            val startLbl = m.groupValues[1]
            val endLbl = m.groupValues[2]
            val startPos = labelPositions[startLbl]?.singleOrNull()
            require(startPos != null) {
                "AccessibilityManagerService.addClient: missing or duplicate try label $startLbl"
            }
            val endPos = labelPositions[endLbl]?.singleOrNull()
            require(endPos != null) {
                "AccessibilityManagerService.addClient: missing or duplicate try label $endLbl"
            }
            require(startPos <= endPos) {
                "AccessibilityManagerService.addClient: invalid try range $startLbl..$endLbl"
            }
            ranges += startPos..endPos
        }
        return ranges
    }

    private fun regIndex(reg: String): Int? =
        if (reg.startsWith('v')) reg.substring(1).toIntOrNull() else null

    private fun appendTrampoline(
        body: String,
        lbl: String,
        uidReg: String,
        wideDst: String,
        rEnd: String,
        nl: String
    ): String {
        val endMatch = METHOD_END_RE.findAll(body).lastOrNull()
            ?: error("unterminated method: $ADD_CLIENT_SIG")
        val trampoline = "${nl}    $lbl$nl" +
            "    invoke-static {}, Landroid/os/Binder;->getCallingUid()I$nl" +
            "    move-result $uidReg$nl" +
            "    invoke-static/range {$uidReg .. $rEnd}, $STATE_HOOK$nl" +
            "    move-result-wide $wideDst$nl" +
            "    return-wide $wideDst$nl"
        return body.substring(0, endMatch.range.first) + trampoline + body.substring(endMatch.range.first)
    }

    private fun patchAddClient(body: String, nl: String): Pair<String, Boolean> {
        val existingHooks = STATE_HOOK_LINE_RE.findAll(body).toList()
        if (existingHooks.isEmpty() && STATE_HOOK !in body) {
            val norm = SmaliOps.normalizeForScratch(body, listOf("obj", "obj", "int"), 3)
            val rets = RETURN_WIDE_RE.findAll(norm.body).toList()
            require(rets.isNotEmpty()) { "AccessibilityManagerService.addClient: return-wide not found" }
            val scratch = norm.scratch
            val uidReg = "v$scratch"
            val wideDst = "v${scratch + 1}"
            val rEnd = "v${scratch + 2}"
            val lbl = SmaliOps.uniqueLabel(ADD_CLIENT_RET_LABEL, norm.body)
            var patchedBody = norm.body
            for (m in rets.reversed()) {
                val reg = m.groups["reg"]!!.value
                val ind = m.groups["indent"]!!.value
                val replacement = if (reg == wideDst) {
                    "${ind}goto/32 $lbl"
                } else {
                    "${ind}move-wide/16 $wideDst, $reg$nl${ind}goto/32 $lbl"
                }
                patchedBody = patchedBody.substring(0, m.range.first) + replacement + patchedBody.substring(m.range.last + 1)
            }
            return appendTrampoline(patchedBody, lbl, uidReg, wideDst, rEnd, nl) to true
        }

        val ranges = tryRanges(body)
        val hasHookInTry = existingHooks.any { m -> ranges.any { m.range.first in it } }
        val legacyMatches = LEGACY_HOOK_RETURN_RE.findAll(body).toList()
        val hasBinderInTry = legacyMatches.any { m ->
            val binderPos = m.groups["binder"]!!.range.first
            ranges.any { binderPos in it }
        }
        val hasRetInTry = RETURN_WIDE_RE.findAll(body).any { m -> ranges.any { m.range.first in it } }
        if (!hasHookInTry && !hasBinderInTry && !hasRetInTry) {
            return body to false
        }

        require(legacyMatches.isNotEmpty() && legacyMatches.size == existingHooks.size) {
            "AccessibilityManagerService.addClient: cannot repair unrecognized inline maybeSpoofAccessibilityState hook inside try/catch"
        }
        val allRets = RETURN_WIDE_RE.findAll(body).toList()
        require(allRets.size == legacyMatches.size) {
            "AccessibilityManagerService.addClient: cannot repair partial legacy hook coverage (${legacyMatches.size}/${allRets.size})"
        }

        val first = legacyMatches.first()
        val uidReg = first.groups["uidReg"]!!.value
        val rStart = first.groups["rStart"]!!.value
        val rEnd = first.groups["rEnd"]!!.value
        val uidIdx = regIndex(uidReg)
        val startIdx = regIndex(rStart)
        val endIdx = regIndex(rEnd)
        require(uidIdx != null && startIdx == uidIdx && endIdx == uidIdx + 2) {
            "AccessibilityManagerService.addClient: unexpected legacy hook register range {$rStart .. $rEnd} for uid $uidReg"
        }
        val wideDst = "v${uidIdx + 1}"
        for (m in legacyMatches) {
            val mUid = m.groups["uidReg"]!!.value
            val mStart = m.groups["rStart"]!!.value
            val mEnd = m.groups["rEnd"]!!.value
            val mDst = m.groups["wideDst"]?.value
            val mRes = m.groups["resReg"]!!.value
            val mRet = m.groups["retReg"]!!.value
            require(mUid == uidReg && mStart == rStart && mEnd == rEnd) {
                "AccessibilityManagerService.addClient: inconsistent legacy hook scratch registers across return sites"
            }
            require(mDst == null || mDst == wideDst) {
                "AccessibilityManagerService.addClient: unexpected legacy wide destination $mDst (expected $wideDst)"
            }
            require(mRes == mRet) {
                "AccessibilityManagerService.addClient: legacy hook move-result-wide $mRes does not feed return-wide $mRet"
            }
        }

        val lbl = SmaliOps.uniqueLabel(ADD_CLIENT_RET_LABEL, body)
        var patchedBody = body
        for (m in legacyMatches.reversed()) {
            val ind = m.groups["indent"]!!.value
            val wideSrc = m.groups["wideSrc"]?.value ?: wideDst
            val replacement = if (wideSrc == wideDst) {
                "${ind}goto/32 $lbl"
            } else {
                "${ind}move-wide/16 $wideDst, $wideSrc$nl${ind}goto/32 $lbl"
            }
            patchedBody = patchedBody.substring(0, m.range.first) + replacement + patchedBody.substring(m.range.last + 1)
        }
        return appendTrampoline(patchedBody, lbl, uidReg, wideDst, rEnd, nl) to true
    }

    fun patch(content: String): Pair<String, Boolean> {
        require(CLASS_RE.containsMatchIn(content)) { "expected AccessibilityManagerService class" }
        var text = content
        var changed = false
        var matched = 0
        val nl = if ("\r\n" in text) "\r\n" else "\n"

        methodSpan(text, ADD_CLIENT_SIG)?.let { (s, e) ->
            matched++
            val (patchedBody, bodyChanged) = patchAddClient(text.substring(s, e), nl)
            if (bodyChanged) {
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
            val ranges = tryRanges(body)
            val hookMatches = STATE_HOOK_LINE_RE.findAll(body).toList()
            val rets = RETURN_WIDE_RE.findAll(body).toList()
            require(rets.isNotEmpty() && hookMatches.size == rets.size) {
                "AccessibilityManagerService.addClient: incomplete maybeSpoofAccessibilityState hook coverage"
            }
            for (ret in rets) {
                val regName = ret.groups["reg"]!!.value
                val reg = Regex.escape(regName)
                val preceding = body.substring(0, ret.range.first)
                val siteRe = Regex(
                    "(?m)^[ \\t]*(?<binder>invoke-static\\s*\\{\\},\\s*Landroid/os/Binder;->getCallingUid\\(\\)I)" +
                        "[ \\t]*(?:#[^\\r\\n]*)?[ \\t]*\\r?\\n" +
                        "[ \\t]*move-result\\s+[vp]\\d+[ \\t]*(?:#[^\\r\\n]*)?[ \\t]*\\r?\\n" +
                        "(?:[ \\t]*move-wide/16\\s+[vp]\\d+,\\s*[vp]\\d+[ \\t]*(?:#[^\\r\\n]*)?[ \\t]*\\r?\\n)?" +
                        "[ \\t]*(?<hook>invoke-static/range\\s*\\{v\\d+\\s*\\.\\.\\s*v\\d+\\},\\s*" +
                        Regex.escape(STATE_HOOK) + ")[ \\t]*(?:#[^\\r\\n]*)?[ \\t]*\\r?\\n" +
                        "[ \\t]*move-result-wide\\s+$reg[ \\t]*(?:#[^\\r\\n]*)?\\s*\\z"
                )
                val site = siteRe.find(preceding)
                require(site != null) {
                    "AccessibilityManagerService.addClient: hook must directly feed return-wide $regName"
                }
                val binderPos = site.groups["binder"]!!.range.first
                val hookPos = site.groups["hook"]!!.range.first
                require(ranges.none { binderPos in it }) {
                    "AccessibilityManagerService.addClient: Binder.getCallingUid() must be outside try/catch ranges"
                }
                require(ranges.none { hookPos in it }) {
                    "AccessibilityManagerService.addClient: maybeSpoofAccessibilityState hook must be outside try/catch ranges"
                }
                require(ranges.none { ret.range.first in it }) {
                    "AccessibilityManagerService.addClient: return-wide $regName must be outside try/catch ranges"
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
