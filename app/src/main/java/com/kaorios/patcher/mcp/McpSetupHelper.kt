package com.kaorios.patcher.mcp

object McpSetupHelper {

    fun buildCliCommand(url: String, token: String): String {
        val cleanToken = token.trim()
        val cleanUrl = url.trim()
        val isLocalOnly = "127.0.0.1" in cleanUrl || "localhost" in cleanUrl
        val port = cleanUrl.substringAfterLast(':').substringBefore('/').toIntOrNull() ?: 8765
        val authHeader = if (cleanToken.isNotEmpty()) """ --header "Authorization: Bearer $cleanToken"""" else ""
        return buildString {
            if (isLocalOnly) {
                appendLine("# 1) Forward port qua USB/ADB (bỏ qua nếu bật Mở qua LAN):")
                appendLine("adb forward tcp:$port tcp:$port")
                appendLine()
            }
            appendLine("# Claude Code:")
            appendLine("claude mcp add --transport http kaorios-patcher $cleanUrl$authHeader")
            appendLine()
            appendLine("# Codex CLI:")
            append("codex mcp add kaorios-patcher --url $cleanUrl")
        }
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
