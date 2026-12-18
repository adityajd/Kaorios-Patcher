package com.kaorios.patcher.domain.actions.smali

/**
 * Port của `patch_keystore_security_level` từ `kaorios_patcher.py`.
 *
 * Thêm field `mSecurityLevelInt:I`, khởi tạo `1` trong `<init>(IKeystoreSecurityLevel)V`,
 * setter `setSecurityLevelInt(I)V`, và chèn pre/post hook vào `generateKey(...)`.
 */
object KeyStoreSecurityLevelPatch {

    private const val KSL_CLASS_DESC = "Landroid/security/KeyStoreSecurityLevel;"
    private const val KSL_MAYBE_GEN_HOOK =
        "Landroid/security/kaorios/KaoriosHook;->maybeGenerateKey(" +
            "Landroid/security/KeyStoreSecurityLevel;" +
            "Landroid/system/keystore2/KeyDescriptor;" +
            "Landroid/system/keystore2/KeyDescriptor;" +
            "Ljava/util/Collection;I[BI)Landroid/system/keystore2/KeyMetadata;"
    private const val KSL_POST_GEN_HOOK =
        "Landroid/security/kaorios/KaoriosHook;->postGenerateKey(" +
            "Landroid/system/keystore2/KeyDescriptor;" +
            "Landroid/system/keystore2/KeyMetadata;)Landroid/system/keystore2/KeyMetadata;"

    private const val INIT_SIG = "<init>(Landroid/system/keystore2/IKeystoreSecurityLevel;)V"
    private const val GEN_SIG =
        "generateKey(Landroid/system/keystore2/KeyDescriptor;" +
            "Landroid/system/keystore2/KeyDescriptor;" +
            "Ljava/util/Collection;I[B)Landroid/system/keystore2/KeyMetadata;"

    fun patch(content: String, update: Boolean = false): Pair<String, Boolean> {
        var text = content
        var changed = false
        val nl = if ("\r\n" in text) "\r\n" else "\n"

        if ("mSecurityLevelInt:I" !in text) {
            val fieldDecl = ".field private blacklist mSecurityLevelInt:I$nl"
            val mPos = Regex("(?m)^(?:# (?:direct|virtual|instance) methods|\\.method\\b)").find(text)
            val insertAt = mPos?.range?.first ?: text.length
            text = text.substring(0, insertAt) + fieldDecl + nl + text.substring(insertAt)
            changed = true
        }

        SmaliOps.findMethodSpanBySig(text, INIT_SIG)?.let { initSpan ->
            var ibody = initSpan.body
            if ("mSecurityLevelInt:I" !in ibody) {
                val dmatch = Regex("(?m)^([ \\t]*)\\.(locals|registers)[ \\t]+(\\d+)([^\\n]*)").find(ibody)
                    ?: error("KeyStoreSecurityLevel.<init>: register directive not found")
                val cnt = dmatch.groupValues[3].toInt()
                val base = if (dmatch.groupValues[2] == "locals") cnt else cnt - 2
                val retRe = Regex("(?m)^(?<indent>[ \\t]*)return-void\\b[ \\t]*(?:#[^\\r\\n]*)?[ \\t\\r]*$")
                if (base < 2) {
                    val norm = SmaliOps.normalizeForScratch(ibody, listOf("obj", "obj"), 2)
                    val rets = retRe.findAll(norm.body).toList()
                    require(rets.isNotEmpty()) { "KeyStoreSecurityLevel.<init>: return-void not found" }
                    ibody = norm.body
                    for (retM in rets.reversed()) {
                        val ind = retM.groups["indent"]!!.value
                        val setup = "${ind}const/4 v${norm.scratch}, 0x1$nl" +
                            "${ind}iput v${norm.scratch}, v${norm.base}, $KSL_CLASS_DESC->mSecurityLevelInt:I$nl"
                        ibody = ibody.substring(0, retM.range.first) + setup + ibody.substring(retM.range.first)
                    }
                } else {
                    val rets = retRe.findAll(ibody).toList()
                    require(rets.isNotEmpty()) { "KeyStoreSecurityLevel.<init>: return-void not found" }
                    for (retM in rets.reversed()) {
                        val ind = retM.groups["indent"]!!.value
                        val setup = "${ind}const/4 v0, 0x1$nl" +
                            "${ind}move-object/16 v1, p0$nl" +
                            "${ind}iput v0, v1, $KSL_CLASS_DESC->mSecurityLevelInt:I$nl"
                        ibody = ibody.substring(0, retM.range.first) + setup + ibody.substring(retM.range.first)
                    }
                }
                text = text.substring(0, initSpan.start) + ibody +
                    text.substring(initSpan.end - ".end method".length)
                changed = true
            }
        }

        if ("setSecurityLevelInt(I)V" !in text) {
            val setter = "$nl.method public blacklist setSecurityLevelInt(I)V$nl" +
                "    .locals 0$nl$nl" +
                "    iput p1, p0, $KSL_CLASS_DESC->mSecurityLevelInt:I$nl" +
                "    return-void$nl" +
                ".end method$nl"
            text = text.trimEnd() + nl + setter
            changed = true
        }

        val genSpan = SmaliOps.findMethodSpanBySig(text, GEN_SIG)
            ?: error("generateKey anchor method not found in KeyStoreSecurityLevel")
        if (KSL_MAYBE_GEN_HOOK !in genSpan.body) {
            val norm = SmaliOps.normalizeWithPreserved(
                genSpan.body,
                listOf("obj", "obj", "obj", "obj", "int", "obj"),
                7,
                listOf(1)
            )
            val lbl = SmaliOps.uniqueLabel(":cond_kaorios_ksl_gen_stock", norm.body)
            val scratch = norm.scratch
            val base = norm.base
            val readSecLevel = if (base == 0) {
                "    iget v${scratch + 6}, v0, $KSL_CLASS_DESC->mSecurityLevelInt:I$nl"
            } else {
                "    move-object/16 v0, v$base$nl" +
                    "    iget v0, v0, $KSL_CLASS_DESC->mSecurityLevelInt:I$nl" +
                    "    move/16 v${scratch + 6}, v0$nl"
            }
            val preBlock = "    move-object/16 v$scratch, v$base$nl" +
                "    move-object/16 v${scratch + 1}, v${base + 1}$nl" +
                "    move-object/16 v${scratch + 2}, v${base + 2}$nl" +
                "    move-object/16 v${scratch + 3}, v${base + 3}$nl" +
                "    move/16 v${scratch + 4}, v${base + 4}$nl" +
                "    move-object/16 v${scratch + 5}, v${base + 5}$nl" +
                readSecLevel +
                "    invoke-static/range {v$scratch .. v${scratch + 6}}, $KSL_MAYBE_GEN_HOOK$nl" +
                "    move-result-object v$scratch$nl" +
                "    if-eqz v$scratch, $lbl$nl" +
                "    return-object v$scratch$nl" +
                "    $lbl$nl"
            val descriptorReg = norm.saved.getValue(1)
            val (stockPart, _) = SmaliOps.injectBeforeObjectReturns(norm.body.substring(norm.injectAt)) { reg, indent, lineNl ->
                "${indent}move-object/16 v$scratch, v$descriptorReg$lineNl" +
                    "${indent}move-object/16 v${scratch + 1}, $reg$lineNl" +
                    "${indent}invoke-static/range {v$scratch .. v${scratch + 1}}, $KSL_POST_GEN_HOOK$lineNl" +
                    "${indent}move-result-object $reg$lineNl"
            }
            val newBody = norm.body.substring(0, norm.injectAt) + preBlock + stockPart
            text = text.substring(0, genSpan.start) + newBody +
                text.substring(genSpan.end - ".end method".length)
            changed = true
        }

        verify(text)
        return text to changed
    }

    fun verify(content: String) {
        require("mSecurityLevelInt:I" in content && "setSecurityLevelInt(I)V" in content) {
            "KeyStoreSecurityLevel: missing mSecurityLevelInt state or setter"
        }
        val gspan = SmaliOps.findMethodSpanBySig(content, GEN_SIG)
        require(gspan != null && gspan.body.split(KSL_MAYBE_GEN_HOOK).size - 1 == 1) {
            "KeyStoreSecurityLevel: generateKey missing maybeGenerateKey pre-hook"
        }
        val stockTail = gspan!!.body.substring(gspan.body.indexOf(KSL_MAYBE_GEN_HOOK))
        val retCnt = Regex("(?m)^[ \\t]*return-object\\b").findAll(stockTail).count()
        val postCnt = stockTail.split(KSL_POST_GEN_HOOK).size - 1
        require(retCnt >= 1 && postCnt == retCnt - 1) {
            "KeyStoreSecurityLevel: generateKey missing postGenerateKey hook"
        }
    }
}
