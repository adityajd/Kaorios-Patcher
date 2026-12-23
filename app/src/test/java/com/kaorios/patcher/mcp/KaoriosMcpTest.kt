package com.kaorios.patcher.mcp

import com.kaorios.patcher.editor.SmaliParse
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files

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
        override suspend fun autoPatch(androidVersion: Int?, exportDir: String?, includeToolboxApk: Boolean, redivisionLimit: Int?) = """{"ok":true,"sdkInt":$androidVersion}"""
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
            assertNull(authed.getHeaderField("Access-Control-Allow-Origin"))
            val reply = authed.inputStream.bufferedReader().readText()
            assertTrue(reply.contains("v2.0.6.4"))

            fun rawGetHealth(origin: String?): String {
                java.net.Socket("127.0.0.1", boundPort).use { sock ->
                    sock.soTimeout = 5000
                    val originLine = if (origin != null) "Origin: $origin\r\n" else ""
                    val req = "GET /health HTTP/1.1\r\nHost: 127.0.0.1:$boundPort\r\n${originLine}Connection: close\r\n\r\n"
                    sock.getOutputStream().write(req.toByteArray(Charsets.UTF_8))
                    sock.getOutputStream().flush()
                    return sock.getInputStream().bufferedReader(Charsets.UTF_8).readText()
                }
            }

            val evilResp = rawGetHealth("https://evil.example")
            assertTrue(evilResp.startsWith("HTTP/1.1 200"))
            assertFalse(evilResp.contains("Access-Control-Allow-Origin", ignoreCase = true))

            val nullResp = rawGetHealth("null")
            assertTrue(nullResp.startsWith("HTTP/1.1 200"))
            assertFalse(nullResp.contains("Access-Control-Allow-Origin", ignoreCase = true))

            val loopbackResp = rawGetHealth("http://127.0.0.1:3000")
            assertTrue(loopbackResp.startsWith("HTTP/1.1 200"))
            assertTrue(loopbackResp.contains("Access-Control-Allow-Origin: http://127.0.0.1:3000\r\n"))
            assertTrue(loopbackResp.contains("Vary: Origin\r\n"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun mcpHttpServerRequiresNonEmptyTokenAndConstantTimeAuth() {
        val handler = McpHandler(FakeBackend())
        try {
            McpHttpServer(handler = handler, host = "0.0.0.0", port = 0, authToken = "   ")
            fail("Expected IllegalArgumentException for blank token")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        val t1 = McpHttpServer.generateToken()
        val t2 = McpHttpServer.generateToken()
        assertEquals(64, t1.length)
        assertTrue(t1.all { it in '0'..'9' || it in 'a'..'f' })
        assertNotEquals(t1, t2)

        assertTrue(McpHttpServer.isAuthorized("Bearer $t1", t1))
        assertFalse(McpHttpServer.isAuthorized("Bearer ${t1.dropLast(1)}0", t1))
        assertFalse(McpHttpServer.isAuthorized("bearer $t1", t1))
        assertFalse(McpHttpServer.isAuthorized("Bearer $t1 ", t1))
        assertFalse(McpHttpServer.isAuthorized(t1, t1))
        assertFalse(McpHttpServer.isAuthorized(null, t1))
        assertFalse(McpHttpServer.isAuthorized("", t1))

        assertTrue(McpHttpServer.isAllowedLoopbackOrigin("http://localhost"))
        assertTrue(McpHttpServer.isAllowedLoopbackOrigin("http://localhost:8080"))
        assertTrue(McpHttpServer.isAllowedLoopbackOrigin("http://127.0.0.1:65535"))
        assertFalse(McpHttpServer.isAllowedLoopbackOrigin("http://127.0.0.1:99999"))
        assertFalse(McpHttpServer.isAllowedLoopbackOrigin("http://127.0.0.1.evil.com"))
        assertFalse(McpHttpServer.isAllowedLoopbackOrigin("https://evil.example"))
        assertFalse(McpHttpServer.isAllowedLoopbackOrigin("null"))
    }

    @Test
    fun readChunkedBodyValidatesBoundsBeforeAllocation() {
        val valid = "5\r\nhello\r\n6;ext=1\r\n world\r\n0\r\n\r\n"
        val parsed = McpHttpServer.readChunkedBody(
            BufferedInputStream(ByteArrayInputStream(valid.toByteArray(Charsets.UTF_8))),
            maxBytes = 16
        )
        assertEquals("hello world", parsed.toString(Charsets.UTF_8))

        val rejectedCases = listOf(
            "-5\r\nhello\r\n0\r\n\r\n",
            "+5\r\nhello\r\n0\r\n\r\n",
            "7fffffff\r\n",
            "ffffffffffffffff\r\n",
            "11\r\n0123456789abcdef0\r\n0\r\n\r\n",
            "a\r\n0123456789\r\n7\r\n0123456\r\n0\r\n\r\n",
            "zzzz\r\n",
            "\r\n"
        )
        for (raw in rejectedCases) {
            val err = runCatching {
                McpHttpServer.readChunkedBody(
                    BufferedInputStream(ByteArrayInputStream(raw.toByteArray(Charsets.UTF_8))),
                    maxBytes = 16
                )
            }.exceptionOrNull()
            assertNotNull("Expected rejection for chunk payload: $raw", err)
        }
    }

    @Test
    fun androidMcpBackendRejectsTraversalAndSelfCopyAndDuplicateReplace() {
        val tempRoot = Files.createTempDirectory("kp_mcp_test").toFile()
        val outsideDir = Files.createTempDirectory("kp_mcp_outside").toFile()
        try {
            val wsRoot = File(tempRoot, "kaorios_work").apply { mkdirs() }
            val session = File(wsRoot, "2026_kaorios").apply { mkdirs() }
            val outputDir = File(session, "output").apply { mkdirs() }
            val downloadsDir = File(tempRoot, "Downloads").apply { mkdirs() }

            val valid = AndroidMcpBackend.resolveWorkDirContained(wsRoot, session.absolutePath, null)
            assertEquals(session.canonicalFile, valid)

            // Root itself, .., and outside directory must be rejected.
            val badWorkDirs = listOf(
                wsRoot.absolutePath,
                outsideDir.absolutePath,
                "${session.absolutePath}${File.separator}..${File.separator}..${File.separator}${outsideDir.name}",
                "${session.absolutePath}\u0000evil"
            )
            for (bad in badWorkDirs) {
                val err = runCatching {
                    AndroidMcpBackend.resolveWorkDirContained(wsRoot, bad, session)
                }.exceptionOrNull()
                assertNotNull("Expected rejection for workDir=$bad", err)
            }

            // Export allowlist & self-copy truncation protection
            val artifact = File(outputDir, "KaoriosToolbox.zip").apply { writeText("module-zip-data") }
            val rejectedExport = runCatching {
                AndroidMcpBackend.copyOutputsSafely(
                    listOf(artifact),
                    outsideDir.absolutePath,
                    listOf(outputDir, downloadsDir)
                )
            }.exceptionOrNull()
            assertNotNull(rejectedExport)

            val traversalExport = runCatching {
                AndroidMcpBackend.copyOutputsSafely(
                    listOf(artifact),
                    "${downloadsDir.absolutePath}${File.separator}..${File.separator}escape",
                    listOf(outputDir, downloadsDir)
                )
            }.exceptionOrNull()
            assertNotNull(traversalExport)

            val selfCopied = AndroidMcpBackend.copyOutputsSafely(
                listOf(artifact),
                outputDir.absolutePath,
                listOf(outputDir, downloadsDir)
            )
            assertEquals(listOf(artifact.canonicalPath), selfCopied)
            assertEquals("module-zip-data", artifact.readText())

            val exported = AndroidMcpBackend.copyOutputsSafely(
                listOf(artifact),
                File(downloadsDir, "KaoriosOut").absolutePath,
                listOf(outputDir, downloadsDir)
            )
            assertEquals(1, exported.size)
            assertEquals("module-zip-data", File(exported[0]).readText())

            // writeSmali uniqueness check
            val unique = AndroidMcpBackend.applySmaliEdit(
                "Test.smali",
                "const/4 v0, 0x0\nreturn v0",
                content = null,
                target = "const/4 v0, 0x0",
                replacement = "const/4 v0, 0x1"
            )
            assertEquals("const/4 v0, 0x1\nreturn v0", unique)

            assertNotNull(runCatching {
                AndroidMcpBackend.applySmaliEdit("Test.smali", "dup\ndup", null, "dup", "new")
            }.exceptionOrNull())
            assertNotNull(runCatching {
                AndroidMcpBackend.applySmaliEdit("Test.smali", "abc", null, "", "x")
            }.exceptionOrNull())
            assertNotNull(runCatching {
                AndroidMcpBackend.applySmaliEdit("Test.smali", "abc", "full", "a", "b")
            }.exceptionOrNull())
        } finally {
            tempRoot.deleteRecursively()
            outsideDir.deleteRecursively()
        }
    }

    @Test
    fun smaliParseRejectsPathTraversalInTypeDescriptor() {
        assertEquals("com/foo/Bar.smali", SmaliParse.typeToSmaliRelPath("Lcom/foo/Bar;"))
        assertEquals("modsCenter.smali", SmaliParse.typeToSmaliRelPath("LmodsCenter;"))

        val invalidTypes = listOf(
            "",
            "L;",
            "L../Foo;",
            "Lcom/foo/../../Bar;",
            "Lcom/foo/Bar..Baz;",
            "/etc/passwd",
            "L/etc/passwd;",
            "Lcom/foo/;",
            "Lcom//Bar;",
            "Lfoo\\Bar;",
            "Lfoo\u0000Bar;",
            "C:\\Windows\\win.ini"
        )
        for (bad in invalidTypes) {
            val err = runCatching { SmaliParse.typeToSmaliRelPath(bad) }.exceptionOrNull()
            assertNotNull("Expected rejection for type=$bad", err)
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

    @Test
    fun autoPatchHelpersNormalizeAndroidVersionCheckJsonAndMarkers() {
        assertEquals(31, AndroidMcpBackend.normalizeAndroidVersionToSdk(12))
        assertEquals(33, AndroidMcpBackend.normalizeAndroidVersionToSdk(13))
        assertEquals(34, AndroidMcpBackend.normalizeAndroidVersionToSdk(14))
        assertEquals(35, AndroidMcpBackend.normalizeAndroidVersionToSdk(15))
        assertEquals(36, AndroidMcpBackend.normalizeAndroidVersionToSdk(16))
        assertEquals(37, AndroidMcpBackend.normalizeAndroidVersionToSdk(17))
        assertEquals(35, AndroidMcpBackend.normalizeAndroidVersionToSdk(35))
        assertEquals(37, AndroidMcpBackend.normalizeAndroidVersionToSdk(37))
        assertNotNull(runCatching { AndroidMcpBackend.normalizeAndroidVersionToSdk(0) }.exceptionOrNull())
        assertNotNull(runCatching { AndroidMcpBackend.normalizeAndroidVersionToSdk(11) }.exceptionOrNull())

        val s14 = AndroidMcpBackend.autoScriptsFor(AndroidMcpBackend.normalizeAndroidVersionToSdk(14), false)
        assertFalse(s14.contains("remove_invoke_custom"))
        assertFalse(s14.contains("remove_build_flag"))
        assertFalse(s14.contains("remove_hooks"))
        assertEquals("ORIGINAL", AndroidMcpBackend.autoPatchModeFor(AndroidMcpBackend.normalizeAndroidVersionToSdk(14)))

        val s15 = AndroidMcpBackend.autoScriptsFor(AndroidMcpBackend.normalizeAndroidVersionToSdk(15), false)
        assertTrue(s15.contains("remove_invoke_custom"))
        assertFalse(s15.contains("remove_build_flag"))
        assertEquals("ORIGINAL", AndroidMcpBackend.autoPatchModeFor(AndroidMcpBackend.normalizeAndroidVersionToSdk(15)))

        val s16 = AndroidMcpBackend.autoScriptsFor(AndroidMcpBackend.normalizeAndroidVersionToSdk(16), false)
        assertFalse(s16.contains("remove_invoke_custom"))
        assertFalse(s16.contains("remove_build_flag"))
        assertEquals("ORIGINAL", AndroidMcpBackend.autoPatchModeFor(AndroidMcpBackend.normalizeAndroidVersionToSdk(16)))

        val s17 = AndroidMcpBackend.autoScriptsFor(AndroidMcpBackend.normalizeAndroidVersionToSdk(17), true)
        assertTrue(s17.contains("remove_hooks"))
        assertFalse(s17.contains("remove_invoke_custom"))
        assertTrue(s17.contains("remove_build_flag"))
        assertEquals("ALL", AndroidMcpBackend.autoPatchModeFor(AndroidMcpBackend.normalizeAndroidVersionToSdk(17)))

        assertTrue(AndroidMcpBackend.isJsonOk("""{"ok":true}"""))
        assertTrue(AndroidMcpBackend.isJsonOk("""{"ok": true}"""))
        assertFalse(AndroidMcpBackend.isJsonOk("""{"ok":false,"detail":"\"ok\":true"}"""))
        assertFalse(AndroidMcpBackend.isJsonOk("not-json"))
        assertFalse(AndroidMcpBackend.shouldBuildAfterAutoRun(false))
        assertTrue(AndroidMcpBackend.shouldBuildAfterAutoRun(true))

        assertTrue(AndroidMcpBackend.CONFLICT_MARKERS.contains("com/android/internal/util/kaorios"))
        assertFalse(AndroidMcpBackend.CONFLICT_MARKERS.contains("com.android.internal.util.kaorios"))
        assertFalse(AndroidMcpBackend.CONFLICT_MARKERS.contains("ProjectRYUHook"))
        assertFalse(AndroidMcpBackend.CONFLICT_MARKERS.contains("projectryu\$stock\$"))
        assertFalse(AndroidMcpBackend.CONFLICT_MARKERS.contains("com/projectryu/"))
    }
}
