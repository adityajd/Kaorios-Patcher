package com.kaorios.patcher.mcp

object McpSetupHelper {

    fun buildAgentPrompt(url: String, localUrl: String?, token: String): String {
        val cleanToken = token.trim()
        val cleanUrl = url.trim()
        val cleanLocal = localUrl?.trim()?.takeIf { it.isNotEmpty() && it != cleanUrl }
        val sseUrl = cleanUrl.removeSuffix("/mcp") + "/sse"
        return buildString {
            appendLine("Please connect to the Kaorios Patcher MCP server to help me patch framework/services:")
            appendLine("- Streamable HTTP MCP: $cleanUrl")
            if (cleanLocal != null) {
                appendLine("- Localhost on the same device: $cleanLocal")
            }
            appendLine("- Legacy SSE fallback: $sseUrl")
            if (cleanToken.isNotEmpty()) {
                appendLine("- Auth header: Authorization: Bearer $cleanToken")
            }
            appendLine()
            appendLine("Required workflow after connecting:")
            appendLine("1. Call `initialize`, then call `get_patch_skill` (or read resource `kaorios://skill/patch-workflow` / prompt `kaorios_patch_workflow`) and `patcher_status`.")
            appendLine("2. Before running actions or building, ask me to confirm:")
            appendLine("   - Android version (13/14/15/16/17) and ROM (HyperOS/MIUI, AOSP, Pixel, OneUI, Custom ROM, etc.).")
            appendLine("   - Whether the source ROM already contains older Kaorios hooks, NTHooks, or custom hooks.")
            appendLine("   - Which patches to apply (KaoriosToolbox 2.0.6+, Remove Hooks, Remove invoke-custom (A15), Remove Build Flag (A17), Disable SecureFlag, Hide Dev Options, Hide App, Spoof Installer Source, Dex Redivision, etc.).")
            appendLine("3. After I confirm, run `prepare_workspace` -> `run_actions` -> `build_output`, inspect `get_logs` + `read_smali`/`decompile_to_java` if any hook conflict, register overflow, or ROM mismatch occurs, and fix compatibility with `write_smali`.")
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
