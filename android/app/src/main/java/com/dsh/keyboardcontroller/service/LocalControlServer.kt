package com.dsh.keyboardcontroller.service

import com.dsh.keyboardcontroller.engine.AuthTokenHelper
import com.dsh.keyboardcontroller.engine.ErrorCodes
import com.dsh.keyboardcontroller.engine.ProtocolCodec
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class HttpResponseData(
    val statusCode: Int,
    val statusText: String,
    val body: JSONObject
)

interface ControlApiHandler {
    fun handleHealth(): HttpResponseData
    fun handleStatus(): HttpResponseData
    fun handleType(body: JSONObject): HttpResponseData
    fun handlePress(body: JSONObject): HttpResponseData
    fun handleEnter(body: JSONObject): HttpResponseData
    fun handleBackspace(body: JSONObject): HttpResponseData
    fun handlePause(): HttpResponseData
    fun handleResume(): HttpResponseData
    fun handleStop(): HttpResponseData
}

/**
 * Lightweight, zero-dependency HTTP/1.1 control server with strict header/body caps,
 * loopback binding by default, and constant-time Bearer token authentication.
 */
class LocalControlServer(
    private val host: String,
    private val port: Int,
    private val tokenProvider: () -> String,
    private val handler: ControlApiHandler,
    private val allowLan: Boolean = false
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workerPool: ExecutorService? = null

    val boundPort: Int
        get() = serverSocket?.localPort ?: port

    val isRunning: Boolean
        get() = running.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val bindAddress = if (allowLan) {
            InetAddress.getByName(host.ifBlank { "0.0.0.0" })
        } else {
            InetAddress.getByName("127.0.0.1")
        }
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(bindAddress, port), 16)
        serverSocket = socket
        workerPool = Executors.newCachedThreadPool()

        acceptThread = Thread({
            while (running.get()) {
                try {
                    val client = socket.accept()
                    workerPool?.execute { handleClient(client) }
                } catch (_: IOException) {
                    if (!running.get()) break
                }
            }
        }, "dsh-kbd-http-accept").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        workerPool?.shutdownNow()
        workerPool = null
        acceptThread = null
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            try {
                client.soTimeout = READ_TIMEOUT_MS
                if (!allowLan && !client.inetAddress.isLoopbackAddress) {
                    writeResponse(
                        client,
                        HttpResponseData(
                            403,
                            "Forbidden",
                            ProtocolCodec.errorJson("FORBIDDEN", "Only loopback clients are allowed when LAN mode is disabled")
                        )
                    )
                    return
                }

                val input = BufferedInputStream(client.getInputStream())
                val request = readRequest(input) ?: run {
                    writeResponse(
                        client,
                        HttpResponseData(400, "Bad Request", ProtocolCodec.errorJson(ErrorCodes.INVALID_ARGS, "Malformed HTTP request"))
                    )
                    return
                }

                val pathOnly = request.path.substringBefore('?')
                if (request.method == "GET" && pathOnly == "/health") {
                    writeResponse(client, handler.handleHealth())
                    return
                }

                val expectedToken = tokenProvider()
                val authHeader = request.headers["authorization"]
                if (!AuthTokenHelper.verifyBearerHeader(authHeader, expectedToken)) {
                    writeResponse(
                        client,
                        HttpResponseData(
                            401,
                            "Unauthorized",
                            ProtocolCodec.errorJson(ErrorCodes.AUTH_FAILED, "Invalid or missing Bearer token")
                        )
                    )
                    return
                }

                val response = dispatch(request.method, pathOnly, request.body)
                writeResponse(client, response)
            } catch (e: RequestTooLargeException) {
                runCatching {
                    writeResponse(
                        client,
                        HttpResponseData(413, "Payload Too Large", ProtocolCodec.errorJson("TOO_LARGE", e.message ?: "Request too large"))
                    )
                }
            } catch (e: Exception) {
                runCatching {
                    writeResponse(
                        client,
                        HttpResponseData(
                            500,
                            "Internal Server Error",
                            ProtocolCodec.errorJson(ErrorCodes.INTERNAL_ERROR, e.message ?: "Unexpected server error")
                        )
                    )
                }
            }
        }
    }

    private fun dispatch(method: String, path: String, bodyText: String): HttpResponseData {
        if (method == "GET" && path == "/v1/status") {
            return handler.handleStatus()
        }
        if (method != "POST") {
            return HttpResponseData(
                405,
                "Method Not Allowed",
                ProtocolCodec.errorJson("METHOD_NOT_ALLOWED", "Unsupported HTTP method/route: $method $path")
            )
        }

        val json = if (bodyText.isBlank()) {
            JSONObject()
        } else {
            try {
                JSONObject(bodyText)
            } catch (_: Exception) {
                return HttpResponseData(
                    400,
                    "Bad Request",
                    ProtocolCodec.errorJson(ErrorCodes.INVALID_ARGS, "Invalid JSON body")
                )
            }
        }

        return when (path) {
            "/v1/type" -> handler.handleType(json)
            "/v1/press" -> handler.handlePress(json)
            "/v1/enter" -> handler.handleEnter(json)
            "/v1/backspace" -> handler.handleBackspace(json)
            "/v1/pause" -> handler.handlePause()
            "/v1/resume" -> handler.handleResume()
            "/v1/stop" -> handler.handleStop()
            else -> HttpResponseData(
                404,
                "Not Found",
                ProtocolCodec.errorJson("NOT_FOUND", "Unknown route: $path")
            )
        }
    }

    private data class ParsedRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String
    )

    private class RequestTooLargeException(message: String) : IOException(message)

    private fun readRequest(input: BufferedInputStream): ParsedRequest? {
        val headerBytes = ByteArrayOutputStream()
        var matched = 0
        while (true) {
            val b = input.read()
            if (b == -1) return null
            headerBytes.write(b)
            if (headerBytes.size() > MAX_HEADER_BYTES) {
                throw RequestTooLargeException("HTTP headers exceed $MAX_HEADER_BYTES bytes")
            }
            matched = when {
                (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                matched == 1 && b == '\n'.code -> 2
                matched == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
            if (matched == 4) break
        }

        val headerStr = headerBytes.toString(StandardCharsets.ISO_8859_1.name())
        val lines = headerStr.split("\r\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null
        val requestParts = lines[0].split(' ')
        if (requestParts.size < 2) return null
        val method = requestParts[0].trim().uppercase()
        val path = requestParts[1].trim()

        val headers = HashMap<String, String>()
        for (i in 1 until lines.size) {
            if (i > MAX_HEADERS) throw RequestTooLargeException("Too many HTTP headers")
            val idx = lines[i].indexOf(':')
            if (idx <= 0) continue
            val name = lines[i].substring(0, idx).trim().lowercase()
            val value = lines[i].substring(idx + 1).trim()
            headers[name] = value
        }

        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
        if (contentLength < 0 || contentLength > MAX_BODY_BYTES) {
            throw RequestTooLargeException("Body length $contentLength exceeds limit $MAX_BODY_BYTES")
        }

        val bodyBuf = ByteArray(contentLength)
        var offset = 0
        while (offset < contentLength) {
            val read = input.read(bodyBuf, offset, contentLength - offset)
            if (read == -1) return null
            offset += read
        }

        return ParsedRequest(
            method = method,
            path = path,
            headers = headers,
            body = String(bodyBuf, StandardCharsets.UTF_8)
        )
    }

    private fun writeResponse(socket: Socket, response: HttpResponseData) {
        val bodyBytes = response.body.toString().toByteArray(StandardCharsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 ").append(response.statusCode).append(' ').append(response.statusText).append("\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(StandardCharsets.ISO_8859_1)

        val out = socket.getOutputStream()
        out.write(header)
        out.write(bodyBytes)
        out.flush()
    }

    companion object {
        private const val READ_TIMEOUT_MS = 10_000
        private const val MAX_HEADER_BYTES = 32 * 1024
        private const val MAX_HEADERS = 64
        private const val MAX_BODY_BYTES = 512 * 1024
    }
}
