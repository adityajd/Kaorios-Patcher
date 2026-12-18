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

    fun verify(content: String) {
        val cspan = CALL_SIGS.firstNotNullOfOrNull { SmaliOps.findMethodSpanBySig(content, it) }
            ?: error("ContentProvider\$Transport: call method not found")
        val cret = Regex("(?m)^[ \\t]*return-object\\b").findAll(cspan.body).count()
        val chooks = cspan.body.split(CALL_HOOK).size - 1
        require(cret > 0 && chooks == cret) {
            "ContentProvider\$Transport: incomplete maybeSpoofSettingsCall hook coverage"
        }

        val qspan = QUERY_SIGS.firstNotNullOfOrNull { SmaliOps.findMethodSpanBySig(content, it) }
        if (qspan != null) {
            val qret = Regex("(?m)^[ \\t]*return-object\\b").findAll(qspan.body).count()
            val qhooks = qspan.body.split(QUERY_HOOK).size - 1
            require(qret > 0 && qhooks == qret) {
                "ContentProvider\$Transport: incomplete maybeSpoofSettingsQuery hook coverage"
            }
        }
    }
}
