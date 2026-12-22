package com.kaorios.patcher.domain.actions.smali

/**
 * Port của `patch_keystore2` từ `kaorios_patcher.py`.
 *
 * Chèn `preGetKeyEntry`/`postGetKeyEntry` vào `getKeyEntry`, `deleteKeyIfVirtual` vào
 * `deleteKey`, và forward `securityLevel` qua `setSecurityLevelInt` trong `lambda$getSecurityLevel`.
 */
object KeyStore2Patch {

    private const val KSL_CLASS_DESC = "Landroid/security/KeyStoreSecurityLevel;"
    private const val KS2_PRE_GET_HOOK =
        "Landroid/security/kaorios/KaoriosHook;->preGetKeyEntry(" +
            "Landroid/system/keystore2/KeyDescriptor;)Landroid/system/keystore2/KeyEntryResponse;"
    private const val KS2_POST_GET_HOOK =
        "Landroid/security/kaorios/KaoriosHook;->postGetKeyEntry(" +
            "Landroid/system/keystore2/KeyDescriptor;" +
            "Landroid/system/keystore2/KeyEntryResponse;)Landroid/system/keystore2/KeyEntryResponse;"
    private const val KS2_DELETE_HOOK =
        "Landroid/security/kaorios/KaoriosHook;->deleteKeyIfVirtual(" +
            "Landroid/system/keystore2/KeyDescriptor;)Z"

    private const val GET_SIG =
        "getKeyEntry(Landroid/system/keystore2/KeyDescriptor;)Landroid/system/keystore2/KeyEntryResponse;"
    private const val DEL_SIG = "deleteKey(Landroid/system/keystore2/KeyDescriptor;)V"

    private const val GET_SEC_LEVEL_SIG =
        "getSecurityLevel(I)Landroid/security/KeyStoreSecurityLevel;"
    private const val KSL_INIT_SIG = "$KSL_CLASS_DESC-><init>"

    private val LAMBDA_RE = Regex(
        "(?ms)^(\\.method[^\\r\\n]*(?:lambda\\\$getSecurityLevel|getSecurityLevel\\\$lambda)[^\\r\\n]*\\)Landroid/security/KeyStoreSecurityLevel;[ \\t\\r]*\\r?\\n.*?^[ \\t]*\\.end method[ \\t\\r]*)"
    )

    fun patch(content: String, update: Boolean = false): Pair<String, Boolean> {
        var text = content
        var changed = false
        val nl = if ("\r\n" in text) "\r\n" else "\n"

        val getSpan = SmaliOps.findMethodSpanBySig(text, GET_SIG)
            ?: error("getKeyEntry anchor method not found in KeyStore2")
        if (KS2_PRE_GET_HOOK !in getSpan.body) {
            val norm = SmaliOps.normalizeWithPreserved(getSpan.body, listOf("obj", "obj"), 2, listOf(1))
            val lbl = SmaliOps.uniqueLabel(":cond_kaorios_ks2_get_stock", norm.body)
            val scratch = norm.scratch
            val preBlock = "    move-object/16 v$scratch, v${norm.base + 1}$nl" +
                "    invoke-static/range {v$scratch .. v$scratch}, $KS2_PRE_GET_HOOK$nl" +
                "    move-result-object v$scratch$nl" +
                "    if-eqz v$scratch, $lbl$nl" +
                "    return-object v$scratch$nl" +
                "    $lbl$nl"
            val descReg = norm.saved.getValue(1)
            val (stockPart, _) = SmaliOps.injectBeforeObjectReturns(norm.body.substring(norm.injectAt)) { reg, indent, lineNl ->
                "${indent}move-object/16 v$scratch, v$descReg$lineNl" +
                    "${indent}move-object/16 v${scratch + 1}, $reg$lineNl" +
                    "${indent}invoke-static/range {v$scratch .. v${scratch + 1}}, $KS2_POST_GET_HOOK$lineNl" +
                    "${indent}move-result-object $reg$lineNl"
            }
            text = text.substring(0, getSpan.start) + norm.body.substring(0, norm.injectAt) +
                preBlock + stockPart + text.substring(getSpan.end - ".end method".length)
            changed = true
        }

        SmaliOps.findMethodSpanBySig(text, DEL_SIG)?.let { delSpan ->
            if (KS2_DELETE_HOOK !in delSpan.body) {
                val norm = SmaliOps.normalizeForScratch(delSpan.body, listOf("obj", "obj"), 1)
                val dlbl = SmaliOps.uniqueLabel(":cond_kaorios_ks2_del_stock", norm.body)
                val dscratch = norm.scratch
                val dblock = "    move-object/16 v$dscratch, v${norm.base + 1}$nl" +
                    "    invoke-static/range {v$dscratch .. v$dscratch}, $KS2_DELETE_HOOK$nl" +
                    "    move-result v$dscratch$nl" +
                    "    if-eqz v$dscratch, $dlbl$nl" +
                    "    return-void$nl" +
                    "    $dlbl$nl"
                text = text.substring(0, delSpan.start) +
                    norm.body.substring(0, norm.injectAt) + dblock + norm.body.substring(norm.injectAt) +
                    text.substring(delSpan.end - ".end method".length)
                changed = true
            }
        }

        val secLevelSpan = LAMBDA_RE.find(text)?.let { m ->
            val endTok = m.groupValues[1].replace(Regex("[ \\t]*\\.end method[ \\t\\r]*$"), "")
            Triple(m.range.first, m.range.last + 1, endTok)
        } ?: SmaliOps.findMethodSpanBySig(text, GET_SEC_LEVEL_SIG)?.takeIf {
            "KeyStoreSecurityLevel;-><init>" in it.body
        }?.let { sp ->
            Triple(sp.start, sp.end, sp.body)
        }

        if (secLevelSpan != null) {
            val (lStart, lEnd, lbody) = secLevelSpan
            val headerLine = lbody.lineSequence().first()
            val (ptypes, secSlot) = SmaliOps.parseMethodParamTypes(headerLine)
            if (secSlot != null &&
                "invoke-direct" in lbody &&
                "KeyStoreSecurityLevel;-><init>" in lbody &&
                "setSecurityLevelInt(I)V" !in lbody
            ) {
                val norm = SmaliOps.normalizeWithPreserved(lbody, ptypes, 2, listOf(secSlot))
                val secReg = norm.saved.getValue(secSlot)
                val lscratch = norm.scratch
                var labelIdx = 0
                var usedText = norm.body
                val (patchedL, _) = SmaliOps.injectBeforeObjectReturns(norm.body) { reg, indent, lineNl ->
                    val baseLbl = if (labelIdx == 0) {
                        ":cond_kaorios_ksl_null"
                    } else {
                        ":cond_kaorios_ksl_null_$labelIdx"
                    }
                    labelIdx++
                    val nullLbl = SmaliOps.uniqueLabel(baseLbl, usedText)
                    usedText += "$lineNl    $nullLbl"
                    "${indent}move-object/16 v$lscratch, $reg$lineNl" +
                        "${indent}if-eqz v$lscratch, $nullLbl$lineNl" +
                        "${indent}move/16 v${lscratch + 1}, v$secReg$lineNl" +
                        "${indent}invoke-virtual/range {v$lscratch .. v${lscratch + 1}}, $KSL_CLASS_DESC->setSecurityLevelInt(I)V$lineNl" +
                        "${indent}$nullLbl$lineNl"
                }
                text = text.substring(0, lStart) + patchedL + ".end method" +
                    text.substring(lEnd)
                changed = true
            }
        }

        verify(text)
        return text to changed
    }

    fun verify(content: String) {
        val gspan = SmaliOps.findMethodSpanBySig(content, GET_SIG)
        require(gspan != null && gspan.body.split(KS2_PRE_GET_HOOK).size - 1 == 1) {
            "KeyStore2: getKeyEntry missing preGetKeyEntry hook"
        }
        val tail = gspan!!.body.substring(gspan.body.indexOf(KS2_PRE_GET_HOOK))
        val retCnt = Regex("(?m)^[ \\t]*return-object\\b").findAll(tail).count()
        val postCnt = tail.split(KS2_POST_GET_HOOK).size - 1
        require(retCnt >= 1 && postCnt == retCnt - 1) {
            "KeyStore2: getKeyEntry missing postGetKeyEntry hook"
        }
        SmaliOps.findMethodSpanBySig(content, DEL_SIG)?.let { delSpan ->
            require(delSpan.body.split(KS2_DELETE_HOOK).size - 1 == 1) {
                "KeyStore2: deleteKey missing deleteKeyIfVirtual hook"
            }
        }
        val secLevelText = LAMBDA_RE.find(content)?.groupValues?.get(1)
            ?.takeIf { "KeyStoreSecurityLevel;-><init>" in it }
            ?: SmaliOps.findMethodSpanBySig(content, GET_SEC_LEVEL_SIG)?.body
                ?.takeIf { "KeyStoreSecurityLevel;-><init>" in it }
        if (secLevelText != null) {
            val headerLine = secLevelText.lineSequence().first()
            val (_, secSlot) = SmaliOps.parseMethodParamTypes(headerLine)
            if (secSlot != null) {
                val lRetCnt = Regex("(?m)^[ \\t]*return-object\\b").findAll(secLevelText).count()
                val setSecCnt = secLevelText.split("setSecurityLevelInt(I)V").size - 1
                require(lRetCnt >= 1 && setSecCnt == lRetCnt) {
                    "KeyStore2: securityLevel factory missing setSecurityLevelInt(I)V call on all returns ($setSecCnt/$lRetCnt)"
                }
                val labels = Regex("(?m)^[ \\t]*(:[A-Za-z0-9_$]+)[ \\t\\r]*$")
                    .findAll(secLevelText).map { it.groupValues[1] }.toList()
                require(labels.size == labels.toSet().size) {
                    "KeyStore2: securityLevel factory contains duplicate labels"
                }
            }
        } else {
            val codeOnly = content.lineSequence().joinToString("\n") { SmaliOps.stripData(it) }
            require(KSL_INIT_SIG !in codeOnly || "setSecurityLevelInt(I)V" in codeOnly) {
                "KeyStore2: constructs KeyStoreSecurityLevel without wiring setSecurityLevelInt(I)V (unsupported getSecurityLevel/lambda layout)"
            }
        }
    }
}
