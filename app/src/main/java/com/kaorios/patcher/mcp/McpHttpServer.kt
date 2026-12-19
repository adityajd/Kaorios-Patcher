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
import java.security.MessageDigest
import java.security.SecureRandom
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
    authToken: String,
    private val onLog: (String) -> Unit = {}
) {
    private val trimmedToken: String = authToken.trim()

    init {
        require(trimmedToken.isNotEmpty()) {
            "MCP bearer token must not be empty"
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sseSessions = ConcurrentHashMap<String, SseSession>()
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    companion object {
        const val MAX_BODY_BYTES = 16 * 1024 * 1024
        const val MAX_HEADERS = 100
        const val MAX_HEADER_LINE_BYTES = 64 * 1024
        private const val HEX_CHARS = "0123456789abcdef"
        private val LOOPBACK_ORIGIN_RE = Regex("""^http://(127\.0\.0\.1|localhost)(:([0-9]{1,5}))?$""")

        fun generateToken(): String {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            return buildString(bytes.size * 2) {
                for (b in bytes) {
                    val v = b.toInt() and 0xFF
                    append(HEX_CHARS[v ushr 4])
                    append(HEX_CHARS[v and 0x0F])
                }
            }
        }

        internal fun isAuthorized(authHeader: String?, expectedToken: String): Boolean {
            if (expectedToken.isEmpty() || authHeader.isNullOrEmpty()) return false
            val expected = "Bearer $expectedToken".toByteArray(Charsets.UTF_8)
            val actual = authHeader.toByteArray(Charsets.UTF_8)
            return MessageDigest.isEqual(actual, expected)
        }

        internal fun isAllowedLoopbackOrigin(origin: String?): Boolean {
            if (origin.isNullOrBlank()) return false
            val match = LOOPBACK_ORIGIN_RE.matchEntire(origin) ?: return false
            val portStr = match.groupValues[3]
            if (portStr.isEmpty()) return true
            val port = portStr.toIntOrNull() ?: return false
            return port in 1..65535
        }

        internal fun readLineCrlf(input: BufferedInputStream): String? {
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
                if (buf.size() >= MAX_HEADER_LINE_BYTES) {
                    error("HTTP header line too large")
                }
                prevCr = (b == '\r'.code)
                buf.write(b)
            }
        }

        private fun readExact(input: BufferedInputStream, length: Int, maxBytes: Int = MAX_BODY_BYTES): ByteArray {
            require(length in 0..maxBytes) { "Body read length out of range: $length" }
            val out = ByteArray(length)
            var read = 0
            while (read < length) {
                val n = input.read(out, read, length - read)
                if (n == -1) throw EOFException("Unexpected EOF reading HTTP body")
                read += n
            }
            return out
        }

        internal fun readChunkedBody(
            input: BufferedInputStream,
            maxBytes: Int = MAX_BODY_BYTES
        ): ByteArray {
            val out = ByteArrayOutputStream()
            var total = 0L
            var trailerCount = 0
            while (true) {
                val sizeLine = readLineCrlf(input) ?: error("Unexpected EOF reading chunk size")
                val sizeHex = sizeLine.substringBefore(';').trim()
                require(sizeHex.isNotEmpty() && !sizeHex.startsWith('+')) {
                    "Invalid chunk size: $sizeHex"
                }
                val size = sizeHex.toLongOrNull(16)
                    ?: throw IllegalArgumentException("Invalid chunk size: $sizeHex")
                require(size >= 0L) { "Negative chunk size: $size" }
                if (size == 0L) {
                    // Consume trailer lines until blank line
                    while (true) {
                        val trailer = readLineCrlf(input) ?: break
                        if (trailer.isEmpty()) break
                        trailerCount++
                        require(trailerCount <= MAX_HEADERS) { "Too many chunk trailer headers" }
                    }
                    break
                }
                require(size <= maxBytes.toLong() && total + size <= maxBytes.toLong()) {
                    "Chunked body exceeds max size ($maxBytes bytes)"
                }
                val chunkSize = size.toInt()
                out.write(readExact(input, chunkSize, maxBytes))
                total += chunkSize
                val trailing = readLineCrlf(input)
                require(trailing != null && trailing.isEmpty()) { "Missing CRLF after chunk" }
            }
            return out.toByteArray()
        }
    }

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
                if (!isActive) {
                    runCatching { client.close() }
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
        try {
            socket.soTimeout = 30_000
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream())
            val out = socket.getOutputStream()

            val request = readHttpRequest(input, out) ?: return
            val pathOnly = request.target.substringBefore('?')
            val query = parseQuery(request.target.substringAfter('?', ""))
            val requestOrigin = request.headers["origin"]

            if (request.method.equals("OPTIONS", ignoreCase = true)) {
                writeHttp(out, 204, "No Content", emptyMap(), ByteArray(0), requestOrigin)
                return
            }

            if ((pathOnly == "/" || pathOnly == "/health") && request.method.equals("GET", ignoreCase = true)) {
                val body = """{"ok":true,"server":"kaorios-patcher-mcp","version":"${handler.serverVersion}","protocol":"${McpHandler.LATEST_PROTOCOL_VERSION}","endpoints":["/mcp","/sse","/skill","/health"]}"""
                writeHttp(out, 200, "OK", mapOf("Content-Type" to "application/json; charset=utf-8"), body.toByteArray(Charsets.UTF_8), requestOrigin)
                return
            }

            if (!isAuthorized(request.headers["authorization"], trimmedToken)) {
                writeHttp(
                    out, 401, "Unauthorized",
                    mapOf("Content-Type" to "application/json; charset=utf-8"),
                    """{"error":"Unauthorized"}""".toByteArray(Charsets.UTF_8),
                    requestOrigin
                )
                return
            }

            if (pathOnly == "/skill" && request.method.equals("GET", ignoreCase = true)) {
                val outcome = handler.handlePayload("""{"jsonrpc":"2.0","id":1,"method":"resources/read","params":{"uri":"kaorios://skill/patch-workflow"}}""")
                val rawJson = outcome.responseJson.orEmpty()
                writeHttp(out, 200, "OK", mapOf("Content-Type" to "application/json; charset=utf-8"), rawJson.toByteArray(Charsets.UTF_8), requestOrigin)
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
                            ByteArray(0),
                            requestOrigin
                        )
                    } else {
                        writeHttp(
                            out, 200, "OK",
                            mapOf(
                                "Content-Type" to "application/json; charset=utf-8",
                                "Mcp-Session-Id" to sessionId
                            ),
                            outcome.responseJson.toByteArray(Charsets.UTF_8),
                            requestOrigin
                        )
                    }
                }

                pathOnly == "/mcp" && request.method.equals("DELETE", ignoreCase = true) -> {
                    val sid = request.headers["mcp-session-id"]
                    if (sid != null) sseSessions.remove(sid)?.close()
                    writeHttp(out, 200, "OK", emptyMap(), ByteArray(0), requestOrigin)
                }

                (pathOnly == "/mcp" || pathOnly == "/sse") && request.method.equals("GET", ignoreCase = true) -> {
                    socket.soTimeout = 0
                    val sessionId = UUID.randomUUID().toString()
                    val header = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: text/event-stream; charset=utf-8\r\n")
                        append("Cache-Control: no-cache\r\n")
                        append("Connection: keep-alive\r\n")
                        append("Mcp-Session-Id: ").append(sessionId).append("\r\n")
                        appendCorsHeaders(this, requestOrigin)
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
                            """{"error":"Unknown or closed sessionId"}""".toByteArray(Charsets.UTF_8),
                            requestOrigin
                        )
                        return
                    }
                    val outcome = handler.handlePayload(request.body.toString(Charsets.UTF_8))
                    if (!outcome.isNotification && outcome.responseJson != null) {
                        session.sendEvent("message", outcome.responseJson)
                    }
                    writeHttp(out, 202, "Accepted", emptyMap(), ByteArray(0), requestOrigin)
                }

                else -> {
                    writeHttp(
                        out, 404, "Not Found",
                        mapOf("Content-Type" to "application/json; charset=utf-8"),
                        """{"error":"Not found"}""".toByteArray(Charsets.UTF_8),
                        requestOrigin
                    )
                }
            }
        } catch (_: Throwable) {
            // Connection dropped or malformed client read
        } finally {
            runCatching { socket.close() }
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
        var headerCount = 0
        while (true) {
            val line = readLineCrlf(input) ?: break
            if (line.isEmpty()) break
            headerCount++
            require(headerCount <= MAX_HEADERS) { "Too many HTTP headers" }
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
            val clRaw = headers["content-length"]
            if (clRaw == null) {
                ByteArray(0)
            } else {
                val lenLong = clRaw.toLongOrNull()
                    ?: throw IllegalArgumentException("Invalid Content-Length: $clRaw")
                require(lenLong in 0L..MAX_BODY_BYTES.toLong()) {
                    "Content-Length out of range: $lenLong"
                }
                if (lenLong > 0L) readExact(input, lenLong.toInt()) else ByteArray(0)
            }
        }
        return HttpRequest(method, target, headers, body)
    }

    private fun writeHttp(
        out: OutputStream,
        code: Int,
        reason: String,
        headers: Map<String, String>,
        body: ByteArray,
        requestOrigin: String?
    ) {
        val head = buildString {
            append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Connection: close\r\n")
            appendCorsHeaders(this, requestOrigin)
            headers.forEach { (k, v) -> append(k).append(": ").append(v).append("\r\n") }
            append("\r\n")
        }.toByteArray(Charsets.UTF_8)
        out.write(head)
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    private fun appendCorsHeaders(sb: StringBuilder, origin: String?) {
        if (!isAllowedLoopbackOrigin(origin)) return
        sb.append("Access-Control-Allow-Origin: ").append(origin).append("\r\n")
        sb.append("Vary: Origin\r\n")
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
