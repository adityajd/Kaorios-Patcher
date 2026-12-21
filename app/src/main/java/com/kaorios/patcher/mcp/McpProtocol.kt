package com.kaorios.patcher.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Pure JVM Model Context Protocol (MCP) JSON-RPC 2.0 dispatcher.
 * Supports MCP protocol versions 2025-03-26 / 2024-11-05 tools and resources.
 */
interface McpBackend {
    suspend fun patcherStatus(workDir: String?): String
    suspend fun getPatchSkill(workDir: String?): String
    suspend fun getScriptsCatalog(): String
    suspend fun listSystemJars(): String
    suspend fun prepareWorkspace(mode: String, paths: List<String>?): String
    suspend fun listFiles(workDir: String?, root: String?, subpath: String?, limit: Int): String
    suspend fun searchSmali(workDir: String?, query: String, searchContent: Boolean, maxResults: Int): String
    suspend fun readSmali(workDir: String?, path: String, startLine: Int?, endLine: Int?): String
    suspend fun writeSmali(workDir: String?, path: String, content: String?, target: String?, replacement: String?): String
    suspend fun decompileToJava(workDir: String?, path: String, includeSiblings: Boolean): String
    suspend fun runActions(workDir: String?, scripts: List<String>, patchMode: String, redivisionLimit: Int?): String
    suspend fun autoPatch(
        androidVersion: Int?,
        exportDir: String?,
        includeToolboxApk: Boolean,
        redivisionLimit: Int?
    ): String
    suspend fun buildOutput(
        workDir: String?,
        kind: String,
        exportDir: String?,
        includeToolboxApk: Boolean = false
    ): String
    suspend fun getLogs(limit: Int, filter: String?): String
}

class McpHandler(
    private val backend: McpBackend,
    internal val serverVersion: String = "2.0.6.4-offline",
    private val onStats: (method: String) -> Unit = {}
) {
    companion object {
        const val LATEST_PROTOCOL_VERSION = "2025-03-26"
        private val SUPPORTED_VERSIONS = setOf("2025-06-18", "2025-03-26", "2024-11-05")

        val JSON = Json {
            ignoreUnknownKeys = true
            prettyPrint = false
            encodeDefaults = true
        }
    }

    data class RpcOutcome(
        val responseJson: String?,
        val isNotification: Boolean
    )

    suspend fun handlePayload(rawBody: String): RpcOutcome {
        val parsed = try {
            JSON.parseToJsonElement(rawBody)
        } catch (t: Throwable) {
            return RpcOutcome(
                errorJson(JsonNull, -32700, "Parse error: ${t.message}"),
                isNotification = false
            )
        }

        if (parsed is JsonArray) {
            if (parsed.isEmpty()) {
                return RpcOutcome(errorJson(JsonNull, -32600, "Empty batch"), false)
            }
            val replies = mutableListOf<JsonElement>()
            for (item in parsed) {
                val obj = item as? JsonObject
                if (obj == null) {
                    replies += JSON.parseToJsonElement(errorJson(JsonNull, -32600, "Invalid Request"))
                } else {
                    val reply = dispatchSingle(obj)
                    if (reply != null) replies += reply
                }
            }
            return if (replies.isEmpty()) RpcOutcome(null, true)
            else RpcOutcome(JsonArray(replies).toString(), false)
        }

        val obj = parsed as? JsonObject
            ?: return RpcOutcome(errorJson(JsonNull, -32600, "Invalid Request"), false)

        val reply = dispatchSingle(obj)
        return RpcOutcome(reply?.toString(), isNotification = reply == null)
    }

    private suspend fun dispatchSingle(req: JsonObject): JsonObject? {
        val id = req["id"]
        val method = req["method"]?.jsonPrimitive?.contentOrNull
        if (method.isNullOrBlank()) {
            return if (id == null) null else errorObject(id, -32600, "Missing method")
        }

        val isNotification = id == null || id is JsonNull
        onStats(method)

        if (method.startsWith("notifications/")) {
            return null
        }

        val params = req["params"] as? JsonObject ?: JsonObject(emptyMap())
        val resultElement: JsonElement = try {
            when (method) {
                "initialize" -> handleInitialize(params)
                "ping" -> JsonObject(emptyMap())
                "tools/list" -> handleToolsList()
                "tools/call" -> handleToolsCall(params)
                "resources/list" -> handleResourcesList()
                "resources/read" -> handleResourcesRead(params)
                "prompts/list" -> handlePromptsList()
                "prompts/get" -> handlePromptsGet(params)
                else -> {
                    return if (isNotification) null
                    else errorObject(id!!, -32601, "Method not found: $method")
                }
            }
        } catch (e: IllegalArgumentException) {
            return if (isNotification) null
            else errorObject(id!!, -32602, e.message ?: "Invalid params")
        } catch (t: Throwable) {
            return if (isNotification) null
            else errorObject(id!!, -32603, t.message ?: t.javaClass.simpleName)
        }

        if (isNotification) return null
        return buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id!!)
            put("result", resultElement)
        }
    }

    private fun handleInitialize(params: JsonObject): JsonObject {
        val clientVer = params["protocolVersion"]?.jsonPrimitive?.contentOrNull
        val negotiated = if (clientVer != null && clientVer in SUPPORTED_VERSIONS) clientVer else LATEST_PROTOCOL_VERSION
        return buildJsonObject {
            put("protocolVersion", negotiated)
            putJsonObject("capabilities") {
                putJsonObject("tools") { put("listChanged", false) }
                putJsonObject("resources") { put("listChanged", false) }
                putJsonObject("prompts") { put("listChanged", false) }
            }
            putJsonObject("serverInfo") {
                put("name", "kaorios-patcher-mcp")
                put("title", "Kaorios Patcher MCP Server")
                put("version", serverVersion)
            }
            put(
                "instructions",
                "Offline Android framework/services smali patcher & Magisk/KernelSU module builder. " +
                    "ALWAYS start by calling `get_patch_skill` (or reading resource `kaorios://skill/patch-workflow` / prompt `kaorios_patch_workflow`). " +
                    "AUTO MODE is the default: ask the user ONLY their Android version (13..17), then call `auto_patch(androidVersion=N)` — " +
                    "it prepares from /system jars, auto-detects and strips conflicting ROM hooks, picks the script set and patch mode from the version, " +
                    "retries failed runs with a forced hook strip, and builds the MODULE zip in one call. " +
                    "Only fall back to manual `prepare_workspace`/`run_actions`/`build_output` if auto_patch reports ok:false; " +
                    "then inspect `get_logs` + smali/Java, repair with `write_smali`, and re-run `auto_patch`."
            )
        }
    }

    private fun handleToolsList(): JsonObject = buildJsonObject {
        putJsonArray("tools") {
            add(toolSchema("get_patch_skill", "Get the interactive Kaorios Patcher AI Agent Skill (SOP), user interview checklist, live ROM telemetry, script catalog, and debug-log self-repair guide.") {
                prop("workDir", "string", "Optional explicit workspace directory path")
            })
            add(toolSchema("patcher_status", "Get active workspace, ActionState, dex_edited summary, available actions, and device API/ABI.") {
                prop("workDir", "string", "Optional explicit workspace directory path; defaults to latest session")
            })
            add(toolSchema("list_system_jars", "List .jar files available in /system/framework with file sizes and readability.") {})
            add(
                toolSchema("prepare_workspace", "Extract and baksmali-decompile target jar(s) into a Kaorios Patcher workspace.") {
                    prop("mode", "string", "KAORIOS_PATCHER (framework.jar + services.jar) or OTHER_JAR (single jar). Default KAORIOS_PATCHER")
                    propArray("paths", "Optional explicit filesystem paths (defaults to /system/framework/framework.jar and services.jar)")
                }
            )
            add(
                toolSchema("list_files", "List directories or files inside the workspace or a specific decompiled root.") {
                    prop("workDir", "string", "Optional workspace path")
                    prop("root", "string", "Optional root directory name (e.g. framework_dex_decomp, services_dex_decomp)")
                    prop("subpath", "string", "Optional relative path inside root or workDir")
                    prop("limit", "integer", "Max entries to return (default 100)")
                }
            )
            add(
                toolSchema("search_smali", "Search smali filenames or file content inside the workspace.") {
                    prop("query", "string", "Search query (case-insensitive)", required = true)
                    prop("workDir", "string", "Optional workspace path")
                    prop("searchContent", "boolean", "If true searches inside smali file text; otherwise searches file paths (default false)")
                    prop("maxResults", "integer", "Maximum matches (default 50)")
                }
            )
            add(
                toolSchema("read_smali", "Read a workspace smali/config file with optional line range.") {
                    prop("path", "string", "Path relative to workspace root (or absolute inside workspace)", required = true)
                    prop("workDir", "string", "Optional workspace path")
                    prop("startLine", "integer", "1-based start line (default 1)")
                    prop("endLine", "integer", "1-based end line inclusive (optional)")
                }
            )
            add(
                toolSchema("write_smali", "Write full file content or apply exact target->replacement edit to a smali file, auto-marking its dex in dex_edited.json.") {
                    prop("path", "string", "Path relative to workspace root", required = true)
                    prop("workDir", "string", "Optional workspace path")
                    prop("content", "string", "Full replacement text (mutually exclusive with target/replacement)")
                    prop("target", "string", "Exact substring to replace")
                    prop("replacement", "string", "Replacement substring")
                }
            )
            add(
                toolSchema("decompile_to_java", "Decompile a workspace .smali file (and optional inner/anonymous siblings) to Java using embedded JADX.") {
                    prop("path", "string", "Path to .smali file relative to workspace", required = true)
                    prop("workDir", "string", "Optional workspace path")
                    prop("includeSiblings", "boolean", "Include Foo$*.smali siblings for full context (default true)")
                }
            )
            add(
                toolSchema("run_actions", "Run one or more ActionScripts (e.g. kaoriostoolbox_206, remove_hooks, dex_redivision) with rollback protection and verification.") {
                    propArray("scripts", "Ordered or selected script IDs (e.g. ['kaoriostoolbox_206'])", required = true)
                    prop("workDir", "string", "Optional workspace path")
                    prop("patchMode", "string", "ORIGINAL (Android 13-17), BUILD (Android 17 only), or ALL (default ORIGINAL)")
                    prop("redivisionLimit", "integer", "Optional method limit (20000..64000) when running dex_redivision")
                }
            )
            add(
                toolSchema("auto_patch", "ONE-SHOT auto mode: prepare from /system jars, scan for conflicting ROM hooks (NTHooks/old Kaorios/custom) and strip them, pick scripts + patch mode from the Android version, run with conflict-repair retry, and build the module. Only needs the Android version.") {
                    prop("androidVersion", "integer", "Android version (13..17). Omit to use the host device's SDK_INT.")
                    prop("exportDir", "string", "Optional output dir on device storage (e.g. /sdcard/Download/KaoriosOut)")
                    prop("includeToolboxApk", "boolean", "Bundle latest KaoriosToolbox APK into priv-app (default false)")
                    prop("redivisionLimit", "integer", "Optional method limit (20000..64000) for dex_redivision")
                }
            )
            add(
                toolSchema("build_output", "Compile marked classes*.dex (value=1), pack jar(s), and optionally create Magisk/KernelSU module zip.") {
                    prop("kind", "string", "MODULE or JAR (default MODULE)")
                    prop("workDir", "string", "Optional workspace path")
                    prop("exportDir", "string", "Optional output directory on device storage (e.g. /sdcard/Download/KaoriosOut)")
                    prop("includeToolboxApk", "boolean", "Download latest KaoriosToolbox APK from hzzmonetvn/Kaorios-Toolbox GitHub releases and bundle into system/priv-app (default false)")
                }
            )
            add(
                toolSchema("get_logs", "Read recent KaoriosPatcher log lines from the in-memory ring buffer.") {
                    prop("limit", "integer", "Max trailing lines (default 100)")
                    prop("filter", "string", "Optional case-insensitive substring filter")
                }
            )
        }
    }

    private suspend fun handleToolsCall(params: JsonObject): JsonObject {
        val name = params["name"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("Missing tool name")
        val args = params["arguments"] as? JsonObject ?: JsonObject(emptyMap())

        return try {
            val text = when (name) {
                "get_patch_skill" -> backend.getPatchSkill(args.str("workDir"))
                "patcher_status" -> backend.patcherStatus(args.str("workDir"))
                "list_system_jars" -> backend.listSystemJars()
                "prepare_workspace" -> backend.prepareWorkspace(
                    mode = args.str("mode") ?: "KAORIOS_PATCHER",
                    paths = args.strList("paths")
                )
                "list_files" -> backend.listFiles(
                    workDir = args.str("workDir"),
                    root = args.str("root"),
                    subpath = args.str("subpath"),
                    limit = (args.int("limit") ?: 100).coerceIn(1, 500)
                )
                "search_smali" -> backend.searchSmali(
                    workDir = args.str("workDir"),
                    query = args.reqStr("query"),
                    searchContent = args.bool("searchContent") ?: false,
                    maxResults = (args.int("maxResults") ?: 50).coerceIn(1, 200)
                )
                "read_smali" -> backend.readSmali(
                    workDir = args.str("workDir"),
                    path = args.reqStr("path"),
                    startLine = args.int("startLine"),
                    endLine = args.int("endLine")
                )
                "write_smali" -> backend.writeSmali(
                    workDir = args.str("workDir"),
                    path = args.reqStr("path"),
                    content = args.str("content"),
                    target = args.str("target"),
                    replacement = args.str("replacement")
                )
                "decompile_to_java" -> backend.decompileToJava(
                    workDir = args.str("workDir"),
                    path = args.reqStr("path"),
                    includeSiblings = args.bool("includeSiblings") ?: true
                )
                "run_actions" -> backend.runActions(
                    workDir = args.str("workDir"),
                    scripts = args.strList("scripts") ?: throw IllegalArgumentException("Missing scripts array"),
                    patchMode = args.str("patchMode") ?: "ORIGINAL",
                    redivisionLimit = args.int("redivisionLimit")
                )
                "auto_patch" -> backend.autoPatch(
                    androidVersion = args.int("androidVersion"),
                    exportDir = args.str("exportDir"),
                    includeToolboxApk = args.bool("includeToolboxApk") ?: false,
                    redivisionLimit = args.int("redivisionLimit")
                )
                "build_output" -> backend.buildOutput(
                    workDir = args.str("workDir"),
                    kind = args.str("kind") ?: "MODULE",
                    exportDir = args.str("exportDir"),
                    includeToolboxApk = args.bool("includeToolboxApk") ?: false
                )
                "get_logs" -> backend.getLogs(
                    limit = (args.int("limit") ?: 100).coerceIn(1, 2000),
                    filter = args.str("filter")
                )
                else -> return toolResult("Unknown tool: $name", isError = true)
            }
            toolResult(text, isError = false)
        } catch (t: Throwable) {
            toolResult("Tool '$name' failed: ${t.message ?: t.javaClass.simpleName}", isError = true)
        }
    }

    private fun handleResourcesList(): JsonObject = buildJsonObject {
        putJsonArray("resources") {
            add(buildJsonObject {
                put("uri", "kaorios://skill/patch-workflow")
                put("name", "Kaorios Patcher Agent Skill")
                put("description", "Mandatory AI Agent workflow: interview user (Android, ROM, old hooks, desired patches), patch, analyze debug logs, and self-repair smali for the target ROM.")
                put("mimeType", "text/markdown")
            })
            add(buildJsonObject {
                put("uri", "kaorios://catalog/scripts")
                put("name", "Patch Scripts Catalog")
                put("description", "Full list of built-in ActionScripts with IDs, Android version compatibility, and hook conflict rules.")
                put("mimeType", "application/json")
            })
            add(buildJsonObject {
                put("uri", "kaorios://workspace/status")
                put("name", "Workspace Status")
                put("description", "Active workspace path, roots, ActionState, and edited dex entries.")
                put("mimeType", "application/json")
            })
            add(buildJsonObject {
                put("uri", "kaorios://logs/recent")
                put("name", "Recent Logs")
                put("description", "Latest 200 log entries from KaoriosPatcher.")
                put("mimeType", "text/plain")
            })
        }
    }

    private suspend fun handleResourcesRead(params: JsonObject): JsonObject {
        val uri = params["uri"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("Missing resource uri")
        val (mime, content) = when (uri) {
            "kaorios://skill/patch-workflow" -> "text/markdown" to backend.getPatchSkill(null)
            "kaorios://catalog/scripts" -> "application/json" to backend.getScriptsCatalog()
            "kaorios://workspace/status" -> "application/json" to backend.patcherStatus(null)
            "kaorios://logs/recent" -> "text/plain" to backend.getLogs(200, null)
            else -> throw IllegalArgumentException("Unknown resource uri: $uri")
        }
        return buildJsonObject {
            putJsonArray("contents") {
                add(buildJsonObject {
                    put("uri", uri)
                    put("mimeType", mime)
                    put("text", content)
                })
            }
        }
    }

    private fun handlePromptsList(): JsonObject = buildJsonObject {
        putJsonArray("prompts") {
            add(buildJsonObject {
                put("name", "kaorios_patch_workflow")
                put("title", "Kaorios Patcher Interactive ROM Workflow")
                put("description", "Guided skill for interviewing the user (Android version, ROM, existing Kaorios/custom hooks, desired patches), building, debugging logs, and adapting smali to fit their ROM.")
                putJsonArray("arguments") {
                    add(buildJsonObject {
                        put("name", "android_version")
                        put("description", "Target Android version (e.g. 14, 15, 16, 17)")
                        put("required", false)
                    })
                    add(buildJsonObject {
                        put("name", "rom_name")
                        put("description", "Target ROM/firmware (e.g. HyperOS, AOSP, Pixel, OneUI)")
                        put("required", false)
                    })
                    add(buildJsonObject {
                        put("name", "has_old_kaorios")
                        put("description", "Whether the ROM already ships older Kaorios, NTHooks, or custom ROM hooks")
                        put("required", false)
                    })
                    add(buildJsonObject {
                        put("name", "patches")
                        put("description", "Comma-separated requested patches/scripts")
                        put("required", false)
                    })
                }
            })
        }
    }

    private suspend fun handlePromptsGet(params: JsonObject): JsonObject {
        val name = params["name"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("Missing prompt name")
        if (name != "kaorios_patch_workflow") {
            throw IllegalArgumentException("Unknown prompt: $name")
        }
        val args = params["arguments"] as? JsonObject ?: JsonObject(emptyMap())
        val skill = backend.getPatchSkill(null)
        val contextHint = buildString {
            val av = args.str("android_version")
            val rom = args.str("rom_name")
            val old = args.str("has_old_kaorios")
            val patches = args.str("patches")
            if (!av.isNullOrBlank() || !rom.isNullOrBlank() || !old.isNullOrBlank() || !patches.isNullOrBlank()) {
                appendLine("## User-supplied parameters")
                av?.let { appendLine("- android_version: $it") }
                rom?.let { appendLine("- rom_name: $it") }
                old?.let { appendLine("- has_old_kaorios: $it") }
                patches?.let { appendLine("- patches: $it") }
                appendLine()
            }
        }
        return buildJsonObject {
            put("description", "Kaorios Patcher Interactive ROM Workflow Skill")
            putJsonArray("messages") {
                add(buildJsonObject {
                    put("role", "user")
                    putJsonObject("content") {
                        put("type", "text")
                        put("text", contextHint + skill)
                    }
                })
            }
        }
    }

    private fun toolResult(text: String, isError: Boolean): JsonObject = buildJsonObject {
        putJsonArray("content") {
            add(buildJsonObject {
                put("type", "text")
                put("text", text)
            })
        }
        put("isError", isError)
    }

    private fun errorObject(id: JsonElement, code: Int, message: String): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        putJsonObject("error") {
            put("code", code)
            put("message", message)
        }
    }

    private fun errorJson(id: JsonElement, code: Int, message: String): String =
        errorObject(id, code, message).toString()

    private class SchemaBuilder {
        val props = linkedMapOf<String, JsonObject>()
        val reqs = mutableListOf<String>()

        fun prop(name: String, type: String, description: String, required: Boolean = false) {
            props[name] = buildJsonObject {
                put("type", type)
                put("description", description)
            }
            if (required) reqs += name
        }

        fun propArray(name: String, description: String, required: Boolean = false) {
            props[name] = buildJsonObject {
                put("type", "array")
                putJsonObject("items") { put("type", "string") }
                put("description", description)
            }
            if (required) reqs += name
        }
    }

    private fun toolSchema(name: String, description: String, block: SchemaBuilder.() -> Unit): JsonObject {
        val builder = SchemaBuilder().apply(block)
        return buildJsonObject {
            put("name", name)
            put("description", description)
            putJsonObject("inputSchema") {
                put("type", "object")
                putJsonObject("properties") {
                    builder.props.forEach { (k, v) -> put(k, v) }
                }
                if (builder.reqs.isNotEmpty()) {
                    putJsonArray("required") {
                        builder.reqs.forEach { add(JsonPrimitive(it)) }
                    }
                }
                put("additionalProperties", false)
            }
        }
    }

    private fun JsonObject.str(key: String): String? =
        this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull

    private fun JsonObject.reqStr(key: String): String =
        str(key)?.takeIf { it.isNotEmpty() } ?: throw IllegalArgumentException("Missing required parameter '$key'")

    private fun JsonObject.int(key: String): Int? =
        this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.intOrNull

    private fun JsonObject.bool(key: String): Boolean? =
        this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.booleanOrNull

    private fun JsonObject.strList(key: String): List<String>? =
        (this[key] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }
}
