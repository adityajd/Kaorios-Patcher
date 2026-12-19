package com.kaorios.patcher.domain.actions.smali

/**
 * Port của `patch_content_provider_transport` từ `kaorios_patcher.py`.
 *
 * Chèn `maybeSpoofSettingsCall` trước mỗi `return-object` của `call(...)` và
 * `maybeSpoofSettingsQuery` trước mỗi `return-object` của `query(...)`.
 */
object ContentProviderTransportPatch {

    private val CALL_SIGS = listOf(
        "call(Landroid/content/AttributionSource;Ljava/lang/String;" +
            "Ljava/lang/String;Ljava/lang/String;Landroid/os/Bundle;)Landroid/os/Bundle;",
        "call(Ljava/lang/String;Ljava/lang/String;" +
            "Ljava/lang/String;Ljava/lang/String;Landroid/os/Bundle;)Landroid/os/Bundle;"
    )
    private val QUERY_SIGS = listOf(
        "query(Landroid/content/AttributionSource;Landroid/net/Uri;" +
            "[Ljava/lang/String;Landroid/os/Bundle;Landroid/os/ICancellationSignal;)" +
            "Landroid/database/Cursor;",
        "query(Ljava/lang/String;Landroid/net/Uri;" +
            "[Ljava/lang/String;Landroid/os/Bundle;Landroid/os/ICancellationSignal;)" +
            "Landroid/database/Cursor;"
    )

    private const val CALL_HOOK =
        "Landroid/security/kaorios/KaoriosHook;->maybeSpoofSettingsCall(" +
            "Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;" +
            "Landroid/os/Bundle;)Landroid/os/Bundle;"
    private const val QUERY_HOOK =
        "Landroid/security/kaorios/KaoriosHook;->maybeSpoofSettingsQuery(" +
            "Ljava/lang/Object;Landroid/net/Uri;Landroid/database/Cursor;)Landroid/database/Cursor;"

    fun patch(content: String, update: Boolean = false): Pair<String, Boolean> {
        var text = content
        var changed = false

        val callSpan = CALL_SIGS.firstNotNullOfOrNull { SmaliOps.findMethodSpanBySig(text, it) }
            ?: error("call anchor method not found in ContentProvider\$Transport")
        if (CALL_HOOK !in callSpan.body) {
            val norm = SmaliOps.normalizeWithPreserved(
                callSpan.body,
                listOf("obj", "obj", "obj", "obj", "obj", "obj"),
                5,
                listOf(1, 2, 3, 4)
            )
            val s = norm.scratch
            val (patchedC, _) = SmaliOps.injectBeforeObjectReturns(norm.body) { reg, indent, nl ->
                "${indent}move-object/16 v$s, v${norm.saved.getValue(1)}$nl" +
                    "${indent}move-object/16 v${s + 1}, v${norm.saved.getValue(2)}$nl" +
                    "${indent}move-object/16 v${s + 2}, v${norm.saved.getValue(3)}$nl" +
                    "${indent}move-object/16 v${s + 3}, v${norm.saved.getValue(4)}$nl" +
                    "${indent}move-object/16 v${s + 4}, $reg$nl" +
                    "${indent}invoke-static/range {v$s .. v${s + 4}}, $CALL_HOOK$nl" +
                    "${indent}move-result-object $reg$nl"
            }
            text = text.substring(0, callSpan.start) + patchedC +
                text.substring(callSpan.end - ".end method".length)
            changed = true
        }

        val querySpan = QUERY_SIGS.firstNotNullOfOrNull { SmaliOps.findMethodSpanBySig(text, it) }
        if (querySpan != null && QUERY_HOOK !in querySpan.body) {
            val norm = SmaliOps.normalizeWithPreserved(
                querySpan.body,
                listOf("obj", "obj", "obj", "obj", "obj", "obj"),
                3,
                listOf(1, 2)
            )
            val s = norm.scratch
            val (patchedQ, _) = SmaliOps.injectBeforeObjectReturns(norm.body) { reg, indent, nl ->
                "${indent}move-object/16 v$s, v${norm.saved.getValue(1)}$nl" +
                    "${indent}move-object/16 v${s + 1}, v${norm.saved.getValue(2)}$nl" +
                    "${indent}move-object/16 v${s + 2}, $reg$nl" +
                    "${indent}invoke-static/range {v$s .. v${s + 2}}, $QUERY_HOOK$nl" +
                    "${indent}move-result-object $reg$nl"
            }
            text = text.substring(0, querySpan.start) + patchedQ +
                text.substring(querySpan.end - ".end method".length)
            changed = true
        }

        verify(text)
        return text to changed
    }

    private val DIRECTIVE_RE = Regex("(?m)^[ \\t]*\\.(locals|registers)[ \\t]+(\\d+)[ \\t\\r]*$")
    private val RET_OBJ_RE = Regex("(?m)^[ \\t]*return-object[ \\t]+([vp]\\d+)[ \\t]*(?:#[^\\r\\n]*)?[ \\t\\r]*$")

    fun verify(content: String) {
        val cspan = CALL_SIGS.firstNotNullOfOrNull { SmaliOps.findMethodSpanBySig(content, it) }
            ?: error("ContentProvider\$Transport: call method not found")
        verifyHookedReturns(
            methodBody = cspan.body,
            methodName = "call",
            hookDesc = CALL_HOOK,
            extraLocals = 5,
            preservedCount = 4
        )

        val qspan = QUERY_SIGS.firstNotNullOfOrNull { SmaliOps.findMethodSpanBySig(content, it) }
        if (qspan != null) {
            verifyHookedReturns(
                methodBody = qspan.body,
                methodName = "query",
                hookDesc = QUERY_HOOK,
                extraLocals = 3,
                preservedCount = 2
            )
        }
    }

    private fun verifyHookedReturns(
        methodBody: String,
        methodName: String,
        hookDesc: String,
        extraLocals: Int,
        preservedCount: Int
    ) {
        val directive = DIRECTIVE_RE.find(methodBody)
            ?: error("ContentProvider\$Transport: $methodName missing register directive")
        val declared = directive.groupValues[2].toInt()
        val totalLocals = declared - (if (directive.groupValues[1] == "registers") 6 else 0)
        val scratch = totalLocals - extraLocals - preservedCount
        require(scratch >= 6 && totalLocals <= 255) {
            "ContentProvider\$Transport: $methodName invalid hook register frame"
        }

        val returns = RET_OBJ_RE.findAll(methodBody).toList()
        val chooks = methodBody.split(hookDesc).size - 1
        require(returns.isNotEmpty() && chooks == returns.size) {
            "ContentProvider\$Transport: incomplete $methodName hook coverage ($chooks/${returns.size})"
        }
        val gap = "(?:\\r?\\n[ \\t]*(?:\\.line\\b[^\\r\\n]*|#[^\\r\\n]*)?)*\\r?\\n"
        val saveBase = scratch + extraLocals
        for (ret in returns) {
            val reg = Regex.escape(ret.groupValues[1])
            val moves = (0 until preservedCount).joinToString(gap) { idx ->
                "[ \\t]*move-object/16[ \\t]+v${scratch + idx},[ \\t]+v${saveBase + idx}[ \\t]*(?:#[^\\r\\n]*)?"
            }
            val retMove = "[ \\t]*move-object/16[ \\t]+v${scratch + preservedCount},[ \\t]+$reg[ \\t]*(?:#[^\\r\\n]*)?"
            val invoke = "[ \\t]*invoke-static/range[ \\t]+\\{v$scratch[ \\t]*\\.\\.[ \\t]*v${scratch + preservedCount}\\},[ \\t]*" +
                Regex.escape(hookDesc) + "[ \\t]*(?:#[^\\r\\n]*)?"
            val res = "[ \\t]*move-result-object[ \\t]+$reg[ \\t]*(?:#[^\\r\\n]*)?"
            val siteRe = Regex(
                "$moves$gap$retMove$gap$invoke$gap$res(?:\\r?\\n[ \\t]*(?:\\.line\\b[^\\r\\n]*|#[^\\r\\n]*)?)*\\z"
            )
            require(siteRe.containsMatchIn(methodBody.substring(0, ret.range.first))) {
                "ContentProvider\$Transport: $methodName hook must directly feed return-object ${ret.groupValues[1]}"
            }
        }
    }
}
