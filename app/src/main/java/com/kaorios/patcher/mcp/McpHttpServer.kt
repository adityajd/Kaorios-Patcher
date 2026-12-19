package com.kaorios.patcher.mcp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Lightweight embedded HTTP/1.1 + Streamable HTTP + legacy SSE server for MCP.
 * - POST /mcp              (MCP Streamable HTTP JSON-RPC endpoint)
 * - GET  /mcp              (MCP Streamable HTTP SSE heartbeat stream)
 * - DELETE /mcp            (Session close)
 * - GET  /sse              (Legacy MCP HTTP+SSE endpoint event)
 * - POST /messages         (Legacy MCP HTTP+SSE JSON-RPC message intake)
 * - GET  /health           (Health & endpoint discovery)
 */
class McpHttpServer(
    private val handler: McpHandler,
    private val host: String = "127.0.0.1",
    private val port: Int = 8765,
    private val authToken: String = "",
    private val onLog: (String) -> Unit = {}
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sseSessions = ConcurrentHashMap<String, SseSession>()
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    val actualPort: Int
        get() = serverSocket?.localPort ?: port

    val isRunning: Boolean
        get() = serverSocket?.let { !it.isClosed } == true

    private class SseSession(
        val id: String,
        private val out: OutputStream,
        private val socket: Socket
    ) {
        private val lock = Any()
        @Volatile var closed = false

        fun sendEvent(event: String, data: String) {
            if (closed || socket.isClosed) return
            val payload = buildString {
                append("event: ").append(event).append("\r\n")
                data.lineSequence().forEach { line ->
                    append("data: ").append(line).append("\r\n")
                }
                append("\r\n")
            }.toByteArray(Charsets.UTF_8)
            synchronized(lock) {
                runCatching {
                    out.write(payload)
                    out.flush()
                }.onFailure {
                    closed = true
                }
            }
        }

        fun sendComment(comment: String) {
            if (closed || socket.isClosed) return
            val payload = ": $comment\r\n\r\n".toByteArray(Charsets.UTF_8)
            synchronized(lock) {
                runCatching {
                    out.write(payload)
                    out.flush()
                }.onFailure {
                    closed = true
                }
            }
        }

        fun close() {
            closed = true
            runCatching { socket.close() }
        }
    }

    fun start(): Int {
        if (isRunning) return actualPort
        val bindAddr = InetAddress.getByName(host)
        val ss = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(bindAddr, port), 50)
        }
        serverSocket = ss
        onLog("MCP HTTP server listening on $host:${ss.localPort}")
        acceptJob = scope.launch {
            while (isActive && !ss.isClosed) {
                val client = try {
                    ss.accept()
                } catch (_: Throwable) {
                    break
                }
                launch { handleConnection(client) }
            }
        }
        return ss.localPort
    }

    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        sseSessions.values.forEach { it.close() }
        sseSessions.clear()
        runCatching { serverSocket?.close() }
        serverSocket = null
        scope.cancel()
        onLog("MCP HTTP server stopped")
    }

    private suspend fun handleConnection(socket: Socket) {
        var keepOpen = false
        try {
            socket.soTimeout = 30_000
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream())
            val out = socket.getOutputStream()

            val request = readHttpRequest(input, out) ?: return
            val pathOnly = request.target.substringBefore('?')
            val query = parseQuery(request.target.substringAfter('?', ""))

            if (request.method.equals("OPTIONS", ignoreCase = true)) {
                writeHttp(out, 204, "No Content", emptyMap(), ByteArray(0))
                return
            }

            if ((pathOnly == "/" || pathOnly == "/health") && request.method.equals("GET", ignoreCase = true)) {
                val body = """{"ok":true,"server":"kaorios-patcher-mcp","version":"${handler.serverVersion}","protocol":"${McpHandler.LATEST_PROTOCOL_VERSION}","endpoints":["/mcp","/sse","/skill","/health"]}"""
                writeHttp(out, 200, "OK", mapOf("Content-Type" to "application/json; charset=utf-8"), body.toByteArray(Charsets.UTF_8))
                return
            }

            if (authToken.isNotBlank()) {
                val auth = request.headers["authorization"] ?: ""
                val expected = "Bearer $authToken"
                if (auth != expected) {
                    writeHttp(
                        out, 401, "Unauthorized",
                        mapOf("Content-Type" to "application/json; charset=utf-8"),
                        """{"error":"Unauthorized"}""".toByteArray(Charsets.UTF_8)
                    )
                    return
                }
            }

            if (pathOnly == "/skill" && request.method.equals("GET", ignoreCase = true)) {
                val outcome = handler.handlePayload("""{"jsonrpc":"2.0","id":1,"method":"resources/read","params":{"uri":"kaorios://skill/patch-workflow"}}""")
                val rawJson = outcome.responseJson.orEmpty()
                writeHttp(out, 200, "OK", mapOf("Content-Type" to "application/json; charset=utf-8"), rawJson.toByteArray(Charsets.UTF_8))
                return
            }

            when {
                pathOnly == "/mcp" && request.method.equals("POST", ignoreCase = true) -> {
                    val sessionId = request.headers["mcp-session-id"] ?: UUID.randomUUID().toString()
                    val outcome = handler.handlePayload(request.body.toString(Charsets.UTF_8))
                    if (outcome.isNotification || outcome.responseJson == null) {
                        writeHttp(
                            out, 202, "Accepted",
                            mapOf("Mcp-Session-Id" to sessionId),
                            ByteArray(0)
                        )
                    } else {
                        writeHttp(
                            out, 200, "OK",
                            mapOf(
                                "Content-Type" to "application/json; charset=utf-8",
                                "Mcp-Session-Id" to sessionId
                            ),
                            outcome.responseJson.toByteArray(Charsets.UTF_8)
                        )
                    }
                }

                pathOnly == "/mcp" && request.method.equals("DELETE", ignoreCase = true) -> {
                    val sid = request.headers["mcp-session-id"]
                    if (sid != null) sseSessions.remove(sid)?.close()
                    writeHttp(out, 200, "OK", emptyMap(), ByteArray(0))
                }

                (pathOnly == "/mcp" || pathOnly == "/sse") && request.method.equals("GET", ignoreCase = true) -> {
                    keepOpen = true
                    socket.soTimeout = 0
                    val sessionId = UUID.randomUUID().toString()
                    val header = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: text/event-stream; charset=utf-8\r\n")
                        append("Cache-Control: no-cache\r\n")
                        append("Connection: keep-alive\r\n")
                        append("Mcp-Session-Id: ").append(sessionId).append("\r\n")
                        appendCorsHeaders(this)
                        append("\r\n")
                    }.toByteArray(Charsets.UTF_8)
                    out.write(header)
                    out.flush()

                    val session = SseSession(sessionId, out, socket)
                    sseSessions[sessionId] = session
                    if (pathOnly == "/sse") {
                        session.sendEvent("endpoint", "/messages?sessionId=$sessionId")
                    } else {
                        session.sendComment("streamable-http sse ready")
                    }
                    try {
                        while (!session.closed && !socket.isClosed && scope.isActive) {
                            delay(15_000)
                            session.sendComment("keepalive")
                        }
                    } finally {
                        sseSessions.remove(sessionId)
                        session.close()
                    }
                }

                pathOnly == "/messages" && request.method.equals("POST", ignoreCase = true) -> {
                    val sid = query["sessionId"] ?: request.headers["mcp-session-id"]
                    val session = sid?.let { sseSessions[it] }
                    if (session == null) {
                        writeHttp(
                            out, 404, "Not Found",
                            mapOf("Content-Type" to "application/json; charset=utf-8"),
                            """{"error":"Unknown or closed sessionId"}""".toByteArray(Charsets.UTF_8)
                        )
                        return
                    }
                    val outcome = handler.handlePayload(request.body.toString(Charsets.UTF_8))
                    if (!outcome.isNotification && outcome.responseJson != null) {
                        session.sendEvent("message", outcome.responseJson)
                    }
                    writeHttp(out, 202, "Accepted", emptyMap(), ByteArray(0))
                }

                else -> {
                    writeHttp(
                        out, 404, "Not Found",
                        mapOf("Content-Type" to "application/json; charset=utf-8"),
                        """{"error":"Not found"}""".toByteArray(Charsets.UTF_8)
                    )
                }
            }
        } catch (_: Throwable) {
            // Connection dropped or malformed client read
        } finally {
            if (!keepOpen) {
                runCatching { socket.close() }
            }
        }
    }

    private data class HttpRequest(
        val method: String,
        val target: String,
        val headers: Map<String, String>,
        val body: ByteArray
    )

    private fun readHttpRequest(input: BufferedInputStream, out: OutputStream): HttpRequest? {
        val requestLine = readLineCrlf(input) ?: return null
        if (requestLine.isBlank()) return null
        val parts = requestLine.split(' ', limit = 3)
        if (parts.size < 2) return null
        val method = parts[0].trim()
        val target = parts[1].trim()

        val headers = linkedMapOf<String, String>()
        while (true) {
            val line = readLineCrlf(input) ?: break
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) {
                val k = line.substring(0, idx).trim().lowercase()
                val v = line.substring(idx + 1).trim()
                headers[k] = v
            }
        }

        if (headers["expect"]?.contains("100-continue", ignoreCase = true) == true) {
            out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.UTF_8))
            out.flush()
        }

        val te = headers["transfer-encoding"]?.lowercase()
        val body = if (te != null && "chunked" in te) {
            readChunkedBody(input)
        } else {
            val len = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 16 * 1024 * 1024) ?: 0
            if (len > 0) readExact(input, len) else ByteArray(0)
        }
        return HttpRequest(method, target, headers, body)
    }

    private fun readLineCrlf(input: BufferedInputStream): String? {
        val buf = ByteArrayOutputStream()
        var prevCr = false
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (buf.size() == 0) null else buf.toString(Charsets.UTF_8.name())
            }
            if (b == '\n'.code) {
                val bytes = buf.toByteArray()
                val len = if (prevCr && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, Charsets.UTF_8)
            }
            prevCr = (b == '\r'.code)
            buf.write(b)
            if (buf.size() > 64 * 1024) error("HTTP header line too large")
        }
    }

    private fun readExact(input: BufferedInputStream, length: Int): ByteArray {
        val out = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(out, read, length - read)
            if (n == -1) throw EOFException("Unexpected EOF reading HTTP body")
            read += n
        }
        return out
    }

    private fun readChunkedBody(input: BufferedInputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readLineCrlf(input) ?: break
            val sizeHex = sizeLine.substringBefore(';').trim()
            val size = sizeHex.toIntOrNull(16) ?: break
            if (size == 0) {
                // Consume trailer lines until blank line
                while (true) {
                    val trailer = readLineCrlf(input) ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }
            out.write(readExact(input, size))
            readLineCrlf(input) // trailing CRLF after chunk
            if (out.size() > 16 * 1024 * 1024) error("Chunked body too large")
        }
        return out.toByteArray()
    }

    private fun writeHttp(
        out: OutputStream,
        code: Int,
        reason: String,
        headers: Map<String, String>,
        body: ByteArray
    ) {
        val head = buildString {
            append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Connection: close\r\n")
            appendCorsHeaders(this)
            headers.forEach { (k, v) -> append(k).append(": ").append(v).append("\r\n") }
            append("\r\n")
        }.toByteArray(Charsets.UTF_8)
        out.write(head)
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    private fun appendCorsHeaders(sb: StringBuilder) {
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Access-Control-Allow-Methods: GET, POST, DELETE, OPTIONS\r\n")
        sb.append("Access-Control-Allow-Headers: Content-Type, Authorization, Mcp-Session-Id, Accept\r\n")
        sb.append("Access-Control-Expose-Headers: Mcp-Session-Id\r\n")
    }

    private fun parseQuery(qs: String): Map<String, String> {
        if (qs.isBlank()) return emptyMap()
        return qs.split('&').mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) null
            else runCatching {
                URLDecoder.decode(pair.substring(0, idx), "UTF-8") to
                    URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
            }.getOrNull()
        }.toMap()
    }
}
