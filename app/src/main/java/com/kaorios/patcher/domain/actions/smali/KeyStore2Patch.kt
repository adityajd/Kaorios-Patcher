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

        if ("setSecurityLevelInt(I)V" !in text) {
            val lam = Regex(
                "(?ms)^(\\.method[^\\n]*lambda\\\$getSecurityLevel[^\\n]*\\)Landroid/security/KeyStoreSecurityLevel;.*?\\.end method)"
            ).find(text)
            if (lam != null) {
                val lbody = lam.groupValues[1].removeSuffix(".end method")
                val headerLine = lbody.lineSequence().first()
                val (ptypes, secSlot) = SmaliOps.parseMethodParamTypes(headerLine)
                if (secSlot != null &&
                    "invoke-direct" in lbody &&
                    "KeyStoreSecurityLevel;-><init>" in lbody &&
                    "setSecurityLevelInt" !in lbody
                ) {
                    val norm = SmaliOps.normalizeWithPreserved(lbody, ptypes, 2, listOf(secSlot))
                    val secReg = norm.saved.getValue(secSlot)
                    val lscratch = norm.scratch
                    val nullLbl = SmaliOps.uniqueLabel(":cond_kaorios_ksl_null", norm.body)
                    val (patchedL, _) = SmaliOps.injectBeforeObjectReturns(norm.body) { reg, indent, lineNl ->
                        "${indent}move-object/16 v$lscratch, $reg$lineNl" +
                            "${indent}if-eqz v$lscratch, $nullLbl$lineNl" +
                            "${indent}move/16 v${lscratch + 1}, v$secReg$lineNl" +
                            "${indent}invoke-virtual/range {v$lscratch .. v${lscratch + 1}}, $KSL_CLASS_DESC->setSecurityLevelInt(I)V$lineNl" +
                            "${indent}$nullLbl$lineNl"
                    }
                    text = text.substring(0, lam.range.first) + patchedL + ".end method" +
                        text.substring(lam.range.last + 1)
                    changed = true
                }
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
        val lam = Regex(
            "(?ms)^(\\.method[^\\n]*lambda\\\$getSecurityLevel[^\\n]*\\)Landroid/security/KeyStoreSecurityLevel;.*?\\.end method)"
        ).find(content)
        if (lam != null && "KeyStoreSecurityLevel;-><init>" in lam.groupValues[1]) {
            require("setSecurityLevelInt(I)V" in lam.groupValues[1]) {
                "KeyStore2: lambda\$getSecurityLevel missing setSecurityLevelInt(I)V call"
            }
        }
    }
}
