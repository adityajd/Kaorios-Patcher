package com.kaorios.patcher.mcp

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL

class KaoriosMcpTest {

    private class FakeBackend : McpBackend {
        override suspend fun patcherStatus(workDir: String?) = """{"offlinePayloadTag":"v2.0.6.4"}"""
        override suspend fun getPatchSkill(workDir: String?) = "# Kaorios Patcher Skill\nAsk Android, ROM, old hooks, patches."
        override suspend fun getScriptsCatalog() = """{"scripts":[{"id":"kaoriostoolbox_206"}]}"""
        override suspend fun listSystemJars() = """{"readable":true,"jars":[{"name":"framework.jar"}]}"""
        override suspend fun prepareWorkspace(mode: String, paths: List<String>?) = """{"ok":true,"mode":"$mode"}"""
        override suspend fun listFiles(workDir: String?, root: String?, subpath: String?, limit: Int) = """{"entries":[]}"""
        override suspend fun searchSmali(workDir: String?, query: String, searchContent: Boolean, maxResults: Int) = """{"query":"$query","count":0}"""
        override suspend fun readSmali(workDir: String?, path: String, startLine: Int?, endLine: Int?) = """{"path":"$path","content":""}"""
        override suspend fun writeSmali(workDir: String?, path: String, content: String?, target: String?, replacement: String?) = """{"ok":true,"path":"$path"}"""
        override suspend fun decompileToJava(workDir: String?, path: String, includeSiblings: Boolean) = """{"java":"class Foo {}"}"""
        override suspend fun runActions(workDir: String?, scripts: List<String>, patchMode: String, redivisionLimit: Int?) = """{"ok":true,"scripts":${scripts.size}}"""
        override suspend fun buildOutput(workDir: String?, kind: String, exportDir: String?, includeToolboxApk: Boolean) = """{"ok":true,"kind":"$kind"}"""
        override suspend fun getLogs(limit: Int, filter: String?) = "line1\nline2"
    }

    @Test
    fun mcpHandlerSupportsInitializeToolsAndResources() = runBlocking {
        val handler = McpHandler(FakeBackend())

        val initRes = handler.handlePayload("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}""")
        assertFalse(initRes.isNotification)
        val initJson = Json.parseToJsonElement(initRes.responseJson!!).jsonObject
        assertEquals("2025-03-26", initJson["result"]!!.jsonObject["protocolVersion"]!!.jsonPrimitive.content)

        val notifRes = handler.handlePayload("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        assertTrue(notifRes.isNotification)
        assertNull(notifRes.responseJson)

        val listRes = handler.handlePayload("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""")
        val tools = Json.parseToJsonElement(listRes.responseJson!!).jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray
        val toolNames = tools.map { it.jsonObject["name"]!!.jsonPrimitive.content }.toSet()
        assertTrue(toolNames.containsAll(listOf("get_patch_skill", "patcher_status", "prepare_workspace", "run_actions", "build_output", "decompile_to_java")))

        val skillCall = handler.handlePayload("""{"jsonrpc":"2.0","id":21,"method":"tools/call","params":{"name":"get_patch_skill","arguments":{}}}""")
        val skillText = Json.parseToJsonElement(skillCall.responseJson!!).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(skillText.contains("Kaorios Patcher Skill"))

        val promptsList = handler.handlePayload("""{"jsonrpc":"2.0","id":22,"method":"prompts/list"}""")
        val prompts = Json.parseToJsonElement(promptsList.responseJson!!).jsonObject["result"]!!.jsonObject["prompts"]!!.jsonArray
        assertEquals("kaorios_patch_workflow", prompts[0].jsonObject["name"]!!.jsonPrimitive.content)

        val promptGet = handler.handlePayload("""{"jsonrpc":"2.0","id":23,"method":"prompts/get","params":{"name":"kaorios_patch_workflow","arguments":{"android_version":"17","rom_name":"HyperOS"}}}""")
        val promptMsgs = Json.parseToJsonElement(promptGet.responseJson!!).jsonObject["result"]!!.jsonObject["messages"]!!.jsonArray
        assertTrue(promptMsgs[0].jsonObject["content"]!!.jsonObject["text"]!!.jsonPrimitive.content.contains("HyperOS"))

        val callRes = handler.handlePayload("""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"run_actions","arguments":{"scripts":["kaoriostoolbox_206"],"patchMode":"ORIGINAL"}}}""")
        val resultObj = Json.parseToJsonElement(callRes.responseJson!!).jsonObject["result"]!!.jsonObject
        assertEquals("false", resultObj["isError"]!!.jsonPrimitive.content)
        val text = resultObj["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(text.contains("\"ok\":true"))

        val resRead = handler.handlePayload("""{"jsonrpc":"2.0","id":4,"method":"resources/read","params":{"uri":"kaorios://logs/recent"}}""")
        val contents = Json.parseToJsonElement(resRead.responseJson!!).jsonObject["result"]!!.jsonObject["contents"]!!.jsonArray
        assertTrue(contents[0].jsonObject["text"]!!.jsonPrimitive.content.contains("line1"))

        val skillRes = handler.handlePayload("""{"jsonrpc":"2.0","id":5,"method":"resources/read","params":{"uri":"kaorios://skill/patch-workflow"}}""")
        val skillContents = Json.parseToJsonElement(skillRes.responseJson!!).jsonObject["result"]!!.jsonObject["contents"]!!.jsonArray
        assertTrue(skillContents[0].jsonObject["text"]!!.jsonPrimitive.content.contains("Kaorios Patcher Skill"))
    }

    @Test
    fun mcpHttpServerHandlesHealthAuthAndStreamablePost() {
        val handler = McpHandler(FakeBackend())
        val server = McpHttpServer(handler = handler, host = "127.0.0.1", port = 0, authToken = "secret-token")
        val boundPort = server.start()
        try {
            val root = URL("http://127.0.0.1:$boundPort/").openConnection() as HttpURLConnection
            assertEquals(200, root.responseCode)

            val health = URL("http://127.0.0.1:$boundPort/health").openConnection() as HttpURLConnection
            assertEquals(200, health.responseCode)
            val healthBody = health.inputStream.bufferedReader().readText()
            assertTrue(healthBody.contains("kaorios-patcher-mcp"))
            assertTrue(healthBody.contains("2.0.6.4-offline"))

            val skillHttp = (URL("http://127.0.0.1:$boundPort/skill").openConnection() as HttpURLConnection).apply {
                setRequestProperty("Authorization", "Bearer secret-token")
            }
            assertEquals(200, skillHttp.responseCode)
            assertTrue(skillHttp.inputStream.bufferedReader().readText().contains("Kaorios Patcher Skill"))

            val unauth = (URL("http://127.0.0.1:$boundPort/mcp").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                outputStream.write("""{"jsonrpc":"2.0","id":1,"method":"ping"}""".toByteArray())
            }
            assertEquals(401, unauth.responseCode)

            val authed = (URL("http://127.0.0.1:$boundPort/mcp").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Authorization", "Bearer secret-token")
                outputStream.write("""{"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"patcher_status","arguments":{}}}""".toByteArray())
            }
            assertEquals(200, authed.responseCode)
            val reply = authed.inputStream.bufferedReader().readText()
            assertTrue(reply.contains("v2.0.6.4"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun mcpSetupHelperFormatsAgentPromptAndJsonForLocalAndLan() {
        val localPrompt = McpSetupHelper.buildAgentPrompt("http://127.0.0.1:8765/mcp", "http://127.0.0.1:8765/mcp", "")
        assertTrue(localPrompt.contains("http://127.0.0.1:8765/mcp"))
        assertTrue(localPrompt.contains("get_patch_skill"))
        assertFalse(localPrompt.contains("Localhost on the same device"))
        assertFalse(localPrompt.contains("adb forward"))

        val lanPrompt = McpSetupHelper.buildAgentPrompt("http://192.168.3.84:8765/mcp", "http://127.0.0.1:8765/mcp", "tok123")
        assertTrue(lanPrompt.contains("http://192.168.3.84:8765/mcp"))
        assertTrue(lanPrompt.contains("Localhost on the same device: http://127.0.0.1:8765/mcp"))
        assertTrue(lanPrompt.contains("Authorization: Bearer tok123"))

        val json = McpSetupHelper.buildJsonConfig("http://192.168.3.84:8765/mcp", "tok123")
        assertTrue(json.contains("\"Bearer tok123\""))
    }
}
