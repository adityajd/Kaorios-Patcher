package com.kaorios.patcher.mcp

object McpSetupHelper {

    fun buildAgentPrompt(url: String, localUrl: String?, token: String): String {
        val cleanToken = token.trim()
        val cleanUrl = url.trim()
        val cleanLocal = localUrl?.trim()?.takeIf { it.isNotEmpty() && it != cleanUrl }
        val sseUrl = cleanUrl.removeSuffix("/mcp") + "/sse"
        return buildString {
            appendLine("Hãy kết nối tới MCP server của Kaorios Patcher để hỗ trợ mình patch framework/services:")
            appendLine("- Streamable HTTP MCP: $cleanUrl")
            if (cleanLocal != null) {
                appendLine("- Localhost trên cùng thiết bị: $cleanLocal")
            }
            appendLine("- Legacy SSE fallback: $sseUrl")
            if (cleanToken.isNotEmpty()) {
                appendLine("- Header xác thực: Authorization: Bearer $cleanToken")
            }
            appendLine()
            appendLine("Quy trình bắt buộc sau khi kết nối:")
            appendLine("1. Gọi `initialize`, sau đó gọi tool `get_patch_skill` (hoặc đọc resource `kaorios://skill/patch-workflow` / prompt `kaorios_patch_workflow`) và `patcher_status`.")
            appendLine("2. Trước khi chạy action hay build, hãy hỏi rõ mình:")
            appendLine("   - Phiên bản Android (13/14/15/16/17) và bản ROM đang dùng (HyperOS/MIUI, AOSP, Pixel, OneUI, Custom ROM...).")
            appendLine("   - ROM nguồn có chứa sẵn hook Kaorios bản cũ / NTHooks / custom hook nào không.")
            appendLine("   - Danh sách các patch muốn áp dụng (KaoriosToolbox 2.0.6+, Remove Hooks, Remove invoke-custom (A15), Remove Build Flag (A17), Disable SecureFlag, Hide Dev Options, Hide App, Spoof Installer Source, Dex Redivision...).")
            appendLine("3. Sau khi mình xác nhận, dùng `prepare_workspace` -> `run_actions` -> `build_output`, đọc `get_logs` + `read_smali`/`decompile_to_java` nếu gặp lỗi/xung đột hook hoặc tràn thanh ghi và dùng `write_smali` tự sửa cho tương thích hoàn toàn với bản ROM của mình.")
        }.trimEnd()
    }

    fun buildJsonConfig(url: String, token: String): String {
        val cleanToken = token.trim()
        val cleanUrl = url.trim()
        val tokenPart = if (cleanToken.isNotEmpty()) {
            """,
      "headers": { "Authorization": "Bearer $cleanToken" }"""
        } else {
            ""
        }
        return """
            {
              "mcpServers": {
                "kaorios-patcher": {
                  "url": "$cleanUrl"$tokenPart
                }
              }
            }
        """.trimIndent()
    }
}
