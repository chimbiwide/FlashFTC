package com.flashftc.runtime

import com.flashftc.protocol.DeployResult
import com.flashftc.protocol.DeployStatus
import com.flashftc.protocol.FlashConstants
import com.flashftc.protocol.FlashManifest
import com.flashftc.protocol.RuntimeStatus
import com.qualcomm.robotcore.util.RobotLog
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream

internal interface HotReloadRequestHandler {
    fun getStatus(): RuntimeStatus
    fun handleIncomingDeploy(
        manifest: FlashManifest,
        dexBytes: ByteArray,
        forceStop: Boolean = false,
        forceReload: Boolean = false,
    ): DeployResult

    fun handleIncomingDeploy(
        manifest: FlashManifest,
        dexBytes: ByteArray,
        forceStop: Boolean,
        forceReload: Boolean,
        showToast: Boolean,
    ): DeployResult = handleIncomingDeploy(
        manifest = manifest,
        dexBytes = dexBytes,
        forceStop = forceStop,
        forceReload = forceReload,
    )

    fun clearHotLoad(): DeployResult

    fun clearHotLoad(showToast: Boolean): DeployResult = clearHotLoad()

    fun onDeployError(message: String) {}

    fun inspectRegisteredOpModeJson(opModeName: String?): String
}

/**
 * Lightweight zero-dependency HTTP/1.1 control server bound to `127.0.0.1:<port>` inside the
 * FTC Robot Controller process.
 *
 * Binding to loopback (`127.0.0.1`) guarantees that ONLY authorized ADB connections (both wired
 * USB ADB and Wi-Fi ADB via `adbd` tunneling) can push hot-loaded bytecode, while exposing zero
 * unauthenticated network surface on the robot's Wi-Fi access point.
 *
 * Supports:
 * - Persistent HTTP/1.1 `Connection: keep-alive` request loops (default for HTTP/1.1 unless client
 *   requests `Connection: close`), with clean idle timeout (60s default) and exact `Content-Length`
 *   framing on every response so `flashd` and `FlashTransportClient` reuse ONE open ADB TCP tunnel
 *   with 0 ms handshake overhead.
 * - Full backward compatibility with `Connection: close` and HTTP/1.0 clients.
 * - Both raw uncompressed and `Content-Encoding: gzip` framed `POST /flash/deploy` payloads
 *   (`[4-byte BE manifestLen][manifestJson UTF-8][dexBytes]`) via zero-copy streaming reads.
 */
internal class HotReloadServer(
    private val port: Int = FlashConstants.DEFAULT_SERVER_PORT,
    private val handler: HotReloadRequestHandler,
    private val idleTimeoutMs: Int = DEFAULT_IDLE_TIMEOUT_MS,
    private val requestTimeoutMs: Int = DEFAULT_REQUEST_TIMEOUT_MS,
    private val logInfo: (String) -> Unit = { msg -> RobotLog.ii(TAG, "%s", msg) },
    private val logWarn: (String, Throwable?) -> Unit = { msg, err ->
        if (err != null) RobotLog.ww(TAG, err, "%s", msg) else RobotLog.ww(TAG, "%s", msg)
    },
    private val logError: (String, Throwable?) -> Unit = { msg, err ->
        if (err != null) RobotLog.ee(TAG, err, "%s", msg) else RobotLog.ee(TAG, "%s", msg)
    },
) {
    private val running = AtomicBoolean(false)
    private val activeClients: MutableSet<Socket> =
        Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())

    @Volatile
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    @Volatile
    private var workers: ExecutorService? = null

    internal val boundPort: Int
        get() = serverSocket?.localPort ?: port

    fun start() {
        if (!running.compareAndSet(false, true)) return

        try {
            val pool = Executors.newCachedThreadPool { r ->
                Thread(r, "FlashFTC-HTTP").apply { isDaemon = true }
            }
            workers = pool
            val socket = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 8)
            }
            serverSocket = socket
            acceptThread = Thread({ acceptLoop(socket, pool) }, "FlashFTC-Server").apply {
                isDaemon = true
                start()
            }
            logInfo("FlashFTC HotReloadServer listening on 127.0.0.1:${socket.localPort}")
        } catch (t: Throwable) {
            running.set(false)
            runCatching { serverSocket?.close() }
            serverSocket = null
            workers?.shutdownNow()
            workers = null
            logError("Failed to start FlashFTC HotReloadServer on port $port", t)
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        val thread = acceptThread
        acceptThread = null
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(500) }
        }
        // Close any parked Keep-Alive client sockets immediately so worker threads exit promptly
        for (client in activeClients) {
            runCatching { client.close() }
        }
        activeClients.clear()
        workers?.shutdownNow()
        workers = null
        logInfo("FlashFTC HotReloadServer stopped")
    }

    private fun acceptLoop(server: ServerSocket, pool: ExecutorService) {
        while (running.get()) {
            try {
                val client = server.accept()
                pool.execute { handleClient(client) }
            } catch (_: SocketException) {
                if (!running.get()) break
            } catch (t: Throwable) {
                if (running.get()) {
                    logWarn("Error accepting FlashFTC connection", t)
                }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        activeClients.add(socket)
        try {
            socket.use { client ->
                client.tcpNoDelay = true
                runCatching { client.receiveBufferSize = 262_144 }
                runCatching { client.sendBufferSize = 65_536 }

                val input = BufferedInputStream(client.getInputStream(), 65_536)
                val output = BufferedOutputStream(client.getOutputStream(), 16_384)
                val lineBuf = LineBuffer()
                var requestCount = 0
                var emptyLineSkips = 0

                try {
                    while (running.get() && !client.isClosed) {
                        client.soTimeout = if (requestCount == 0) requestTimeoutMs else idleTimeoutMs
                        val requestLine = try {
                            lineBuf.readLine(input)
                        } catch (_: SocketTimeoutException) {
                            // Clean idle timeout on persistent connection (or unused socket)
                            return
                        } catch (_: SocketException) {
                            // Client closed keep-alive socket cleanly between requests
                            return
                        } catch (_: EOFException) {
                            return
                        } ?: return

                        if (requestLine.isEmpty()) {
                            emptyLineSkips++
                            if (emptyLineSkips > MAX_EMPTY_PREAMBLE_LINES) return
                            continue
                        }
                        emptyLineSkips = 0
                        requestCount++
                        client.soTimeout = requestTimeoutMs

                        val parts = requestLine.split(' ')
                        if (parts.size < 2) {
                            writeJson(output, 400, """{"error":"Bad request line"}""", keepAlive = false)
                            return
                        }
                        val method = parts[0].uppercase()
                        val rawTarget = parts[1]
                        val httpVersion = if (parts.size >= 3) parts[2].uppercase() else "HTTP/1.0"
                        val qIdx = rawTarget.indexOf('?')
                        val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
                        val query = if (qIdx >= 0) parseQuery(rawTarget.substring(qIdx + 1)) else emptyMap()

                        var contentLength = -1
                        var invalidContentLength = false
                        var contentEncoding: String? = null
                        var unsupportedTransferEncoding = false
                        var connectionClose = false
                        var connectionKeepAlive = false
                        var headersComplete = false

                        while (true) {
                            val header = lineBuf.readLine(input) ?: break
                            if (header.isEmpty()) {
                                headersComplete = true
                                break
                            }
                            val colon = header.indexOf(':')
                            if (colon > 0) {
                                val key = header.substring(0, colon).trim().lowercase()
                                val value = header.substring(colon + 1).trim()
                                when (key) {
                                    "content-length" -> {
                                        val parsedLen = value.toIntOrNull()
                                        if (parsedLen == null || parsedLen < 0 ||
                                            (contentLength >= 0 && contentLength != parsedLen)
                                        ) {
                                            invalidContentLength = true
                                        } else {
                                            contentLength = parsedLen
                                        }
                                    }
                                    "content-encoding" -> contentEncoding = value
                                    "transfer-encoding" -> {
                                        if (!value.equals("identity", ignoreCase = true)) {
                                            unsupportedTransferEncoding = true
                                        }
                                    }
                                    "connection" -> {
                                        for (token in value.split(',')) {
                                            when (token.trim().lowercase()) {
                                                "close" -> connectionClose = true
                                                "keep-alive" -> connectionKeepAlive = true
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if (!headersComplete) {
                            return
                        }

                        val isHttp10 = httpVersion == "HTTP/1.0"
                        val keepAliveRequested = when {
                            connectionClose -> false
                            connectionKeepAlive -> true
                            else -> !isHttp10
                        }
                        var keepAlive = keepAliveRequested && running.get() &&
                            !invalidContentLength && !unsupportedTransferEncoding

                        if (unsupportedTransferEncoding) {
                            writeJson(
                                output,
                                400,
                                """{"error":"Unsupported Transfer-Encoding"}""",
                                keepAlive = false,
                            )
                            return
                        }
                        if (invalidContentLength) {
                            writeJson(
                                output,
                                400,
                                """{"error":"Invalid Content-Length header"}""",
                                keepAlive = false,
                            )
                            return
                        }

                        when {
                            method == "GET" && path == "/flash/ping" -> {
                                keepAlive = keepAlive && drainSmallBodyIfPresent(input, contentLength)
                                writeJson(
                                    output,
                                    200,
                                    """{"ok":true,"protocolVersion":${FlashConstants.PROTOCOL_VERSION}}""",
                                    keepAlive = keepAlive,
                                )
                            }
                            method == "GET" && path == "/flash/status" -> {
                                keepAlive = keepAlive && drainSmallBodyIfPresent(input, contentLength)
                                writeJson(output, 200, handler.getStatus().toJson(), keepAlive = keepAlive)
                            }
                            method == "POST" && path == "/flash/deploy" -> {
                                val outcome = handleDeployRequest(
                                    input = input,
                                    contentLength = contentLength,
                                    contentEncoding = contentEncoding,
                                    forceStop = query["forceStop"].equals("true", ignoreCase = true),
                                    forceReload = query["force"].equals("true", ignoreCase = true),
                                    showToast = parseToastQueryParam(query),
                                )
                                keepAlive = keepAlive && outcome.streamCleanForKeepAlive
                                val code = if (outcome.result.status == DeployStatus.ERROR) 500 else 200
                                writeJson(output, code, outcome.result.toJson(), keepAlive = keepAlive)
                            }
                            method == "POST" && path == "/flash/clear" -> {
                                keepAlive = keepAlive && drainSmallBodyIfPresent(input, contentLength)
                                val result = handler.clearHotLoad(showToast = parseToastQueryParam(query))
                                val code = if (result.status == DeployStatus.ERROR) 500 else 200
                                writeJson(output, code, result.toJson(), keepAlive = keepAlive)
                            }
                            method == "GET" && path == "/flash/inspect" -> {
                                keepAlive = keepAlive && drainSmallBodyIfPresent(input, contentLength)
                                val opModeName = query["opMode"]?.let { java.net.URLDecoder.decode(it, "UTF-8") }
                                val json = handler.inspectRegisteredOpModeJson(opModeName)
                                writeJson(output, 200, json, keepAlive = keepAlive)
                            }
                            else -> {
                                keepAlive = keepAlive && drainSmallBodyIfPresent(input, contentLength)
                                writeJson(output, 404, """{"error":"Not found: $method $path"}""", keepAlive = keepAlive)
                            }
                        }

                        if (!keepAlive) return
                    }
                } catch (t: Throwable) {
                    if (running.get()) {
                        logWarn("Error handling FlashFTC HTTP request", t)
                    }
                    runCatching {
                        val err = DeployResult(
                            status = DeployStatus.ERROR,
                            message = t.message ?: t.javaClass.simpleName,
                            errorDetails = t.stackTraceToString(),
                        )
                        writeJson(output, 500, err.toJson(), keepAlive = false)
                    }
                }
            }
        } finally {
            activeClients.remove(socket)
        }
    }

    private fun drainSmallBodyIfPresent(input: InputStream, contentLength: Int): Boolean {
        if (contentLength <= 0) return true
        if (contentLength > MAX_DRAIN_BYTES) return false
        val scratch = ByteArray(minOf(contentLength, 4_096))
        var remaining = contentLength
        while (remaining > 0) {
            val n = input.read(scratch, 0, minOf(remaining, scratch.size))
            if (n < 0) return false
            remaining -= n
        }
        return true
    }

    private data class DeployHandlingOutcome(
        val result: DeployResult,
        val streamCleanForKeepAlive: Boolean,
    )

    private fun handleDeployRequest(
        input: InputStream,
        contentLength: Int,
        contentEncoding: String?,
        forceStop: Boolean,
        forceReload: Boolean,
        showToast: Boolean = true,
    ): DeployHandlingOutcome {
        if (contentLength < 0) {
            val message = "Missing or invalid Content-Length header"
            runCatching { handler.onDeployError(message) }
            return DeployHandlingOutcome(
                result = DeployResult(
                    status = DeployStatus.ERROR,
                    message = message,
                ),
                streamCleanForKeepAlive = false,
            )
        }
        val isGzip = when {
            contentEncoding.isNullOrBlank() || contentEncoding.equals("identity", ignoreCase = true) -> false
            contentEncoding.equals("gzip", ignoreCase = true) -> true
            else -> {
                val message = "Unsupported Content-Encoding: $contentEncoding"
                runCatching { handler.onDeployError(message) }
                return DeployHandlingOutcome(
                    result = DeployResult(
                        status = DeployStatus.ERROR,
                        message = message,
                    ),
                    streamCleanForKeepAlive = false,
                )
            }
        }

        val parsed = try {
            if (isGzip) {
                readGzippedDeployPayload(input, contentLength)
            } else {
                readRawDeployPayload(input, contentLength)
            }
        } catch (t: Throwable) {
            val message = t.message ?: t.javaClass.simpleName
            runCatching { handler.onDeployError(message) }
            return DeployHandlingOutcome(
                result = DeployResult(
                    status = DeployStatus.ERROR,
                    message = message,
                    errorDetails = t.stackTraceToString(),
                ),
                streamCleanForKeepAlive = false,
            )
        }

        val error = parsed.errorResult
        if (error != null) {
            runCatching { handler.onDeployError(error.message) }
            return DeployHandlingOutcome(
                result = error,
                streamCleanForKeepAlive = parsed.streamCleanForKeepAlive,
            )
        }

        val result = handler.handleIncomingDeploy(
            manifest = parsed.manifest!!,
            dexBytes = parsed.dexBytes!!,
            forceStop = forceStop,
            forceReload = forceReload,
            showToast = showToast,
        )
        return DeployHandlingOutcome(
            result = result,
            streamCleanForKeepAlive = parsed.streamCleanForKeepAlive,
        )
    }

    private data class ParsedDeploy(
        val manifest: FlashManifest? = null,
        val dexBytes: ByteArray? = null,
        val errorResult: DeployResult? = null,
        val streamCleanForKeepAlive: Boolean = false,
    )

    private fun readRawDeployPayload(input: InputStream, contentLength: Int): ParsedDeploy {
        if (contentLength < 4) {
            return ParsedDeploy(
                errorResult = DeployResult(
                    status = DeployStatus.ERROR,
                    message = "Deploy payload too short ($contentLength bytes)",
                ),
                streamCleanForKeepAlive = false,
            )
        }

        val lenBuf = ByteArray(4)
        if (readFully(input, lenBuf, 0, 4) != 4) {
            return ParsedDeploy(
                errorResult = DeployResult(
                    status = DeployStatus.ERROR,
                    message = "Truncated deploy payload header",
                ),
                streamCleanForKeepAlive = false,
            )
        }
        val manifestLen = readBigEndianInt(lenBuf)
        if (manifestLen <= 0 || manifestLen > MAX_MANIFEST_BYTES || 4 + manifestLen > contentLength) {
            return ParsedDeploy(
                errorResult = DeployResult(
                    status = DeployStatus.ERROR,
                    message = "Invalid manifest length ($manifestLen) for body size $contentLength",
                ),
                streamCleanForKeepAlive = false,
            )
        }

        val manifestBytes = ByteArray(manifestLen)
        if (readFully(input, manifestBytes, 0, manifestLen) != manifestLen) {
            return ParsedDeploy(
                errorResult = DeployResult(
                    status = DeployStatus.ERROR,
                    message = "Truncated manifest payload",
                ),
                streamCleanForKeepAlive = false,
            )
        }
        val manifest = FlashManifest.fromJson(String(manifestBytes, StandardCharsets.UTF_8))

        val dexLen = contentLength - 4 - manifestLen
        if (dexLen > MAX_DEX_BYTES) {
            return ParsedDeploy(
                errorResult = DeployResult(
                    status = DeployStatus.ERROR,
                    message = "DEX payload exceeds maximum allowed size ($dexLen > $MAX_DEX_BYTES)",
                ),
                streamCleanForKeepAlive = false,
            )
        }
        val dexBytes = ByteArray(dexLen)
        val dexRead = readFully(input, dexBytes, 0, dexLen)
        if (dexRead != dexLen) {
            return ParsedDeploy(
                errorResult = DeployResult(
                    status = DeployStatus.ERROR,
                    message = "Truncated DEX payload: expected $dexLen bytes, received $dexRead",
                ),
                streamCleanForKeepAlive = false,
            )
        }

        return ParsedDeploy(
            manifest = manifest,
            dexBytes = dexBytes,
            streamCleanForKeepAlive = true,
        )
    }

    private fun readGzippedDeployPayload(input: InputStream, compressedLength: Int): ParsedDeploy {
        if (compressedLength == 0) {
            return ParsedDeploy(
                errorResult = DeployResult(
                    status = DeployStatus.ERROR,
                    message = "Empty gzip deploy payload",
                ),
                streamCleanForKeepAlive = true,
            )
        }
        val bounded = BoundedInputStream(input, compressedLength.toLong())
        val parsed = GZIPInputStream(bounded, 16_384).use { gzipIn ->
            val lenBuf = ByteArray(4)
            if (readFully(gzipIn, lenBuf, 0, 4) != 4) {
                return@use ParsedDeploy(
                    errorResult = DeployResult(
                        status = DeployStatus.ERROR,
                        message = "Deploy payload too short after gzip decompression",
                    ),
                    streamCleanForKeepAlive = false,
                )
            }
            val manifestLen = readBigEndianInt(lenBuf)
            if (manifestLen <= 0 || manifestLen > MAX_MANIFEST_BYTES) {
                return@use ParsedDeploy(
                    errorResult = DeployResult(
                        status = DeployStatus.ERROR,
                        message = "Invalid manifest length ($manifestLen) in gzipped payload",
                    ),
                    streamCleanForKeepAlive = false,
                )
            }
            val manifestBytes = ByteArray(manifestLen)
            if (readFully(gzipIn, manifestBytes, 0, manifestLen) != manifestLen) {
                return@use ParsedDeploy(
                    errorResult = DeployResult(
                        status = DeployStatus.ERROR,
                        message = "Truncated manifest in gzipped payload",
                    ),
                    streamCleanForKeepAlive = false,
                )
            }
            val manifest = FlashManifest.fromJson(String(manifestBytes, StandardCharsets.UTF_8))

            val dexBytes = readRemainingDecompressedDex(
                gzipIn = gzipIn,
                expectedSize = manifest.dexSizeBytes,
                compressedLength = compressedLength,
            )
            ParsedDeploy(
                manifest = manifest,
                dexBytes = dexBytes,
                streamCleanForKeepAlive = true,
            )
        }
        if (!parsed.streamCleanForKeepAlive) {
            return parsed
        }
        // Consume any trailing bytes within Content-Length so the next Keep-Alive request stays aligned
        val fullyDrained = bounded.drainRemaining()
        return parsed.copy(streamCleanForKeepAlive = fullyDrained)
    }

    private fun readRemainingDecompressedDex(
        gzipIn: InputStream,
        expectedSize: Long,
        compressedLength: Int,
    ): ByteArray {
        // Fast zero-copy path when manifest declares exact DEX byte size
        if (expectedSize in 1L..MAX_DEX_BYTES.toLong()) {
            val expectedInt = expectedSize.toInt()
            val buf = ByteArray(expectedInt)
            val n = readFully(gzipIn, buf, 0, expectedInt)
            if (n < expectedInt) {
                return buf.copyOf(n)
            }
            val extra = gzipIn.read()
            if (extra < 0) {
                return buf
            }
            val out = ByteArrayOutputStream(expectedInt + 16_384)
            out.write(buf)
            out.write(extra)
            copyStream(gzipIn, out)
            return out.toByteArray()
        }

        val initialCap = (compressedLength * 2).coerceIn(16_384, 4 * 1024 * 1024)
        val out = ByteArrayOutputStream(initialCap)
        copyStream(gzipIn, out)
        return out.toByteArray()
    }

    private fun copyStream(src: InputStream, dst: ByteArrayOutputStream) {
        val chunk = ByteArray(16_384)
        while (true) {
            val n = src.read(chunk)
            if (n < 0) break
            if (n > 0) dst.write(chunk, 0, n)
        }
    }

    private fun writeJson(
        output: BufferedOutputStream,
        statusCode: Int,
        json: String,
        keepAlive: Boolean,
    ) {
        val bodyBytes = json.toByteArray(StandardCharsets.UTF_8)
        val reason = when (statusCode) {
            200 -> "OK"
            400 -> "Bad Request"
            404 -> "Not Found"
            else -> "Internal Server Error"
        }
        val header = buildString(160) {
            append("HTTP/1.1 $statusCode $reason\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n")
            if (keepAlive) {
                append("Connection: keep-alive\r\n")
                append("Keep-Alive: timeout=${(idleTimeoutMs / 1000).coerceAtLeast(1)}\r\n")
            } else {
                append("Connection: close\r\n")
            }
            append("\r\n")
        }
        output.write(header.toByteArray(StandardCharsets.US_ASCII))
        output.write(bodyBytes)
        output.flush()
    }

    private fun readBigEndianInt(b: ByteArray): Int {
        return ((b[0].toInt() and 0xFF) shl 24) or
            ((b[1].toInt() and 0xFF) shl 16) or
            ((b[2].toInt() and 0xFF) shl 8) or
            (b[3].toInt() and 0xFF)
    }

    private fun readFully(input: InputStream, buf: ByteArray, offset: Int, length: Int): Int {
        var total = 0
        while (total < length) {
            val n = input.read(buf, offset + total, length - total)
            if (n < 0) break
            total += n
        }
        return total
    }

    private fun parseQuery(query: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                map[pair.substring(0, eq)] = pair.substring(eq + 1)
            } else if (pair.isNotBlank()) {
                map[pair] = "true"
            }
        }
        return map
    }

    private fun parseToastQueryParam(query: Map<String, String>): Boolean {
        val raw = query["toast"] ?: return true
        return !raw.equals("false", ignoreCase = true) && raw != "0"
    }

    /**
     * Reusable byte buffer for reading HTTP/1.1 CRLF lines without per-header allocations.
     */
    private class LineBuffer(initialCapacity: Int = 256) {
        private var buf = ByteArray(initialCapacity)

        fun readLine(input: InputStream): String? {
            var count = 0
            var any = false
            while (true) {
                val b = input.read()
                if (b < 0) {
                    return if (any) String(buf, 0, count, StandardCharsets.US_ASCII) else null
                }
                any = true
                if (b == '\n'.code) {
                    val len = if (count > 0 && buf[count - 1] == '\r'.code.toByte()) count - 1 else count
                    return String(buf, 0, len, StandardCharsets.US_ASCII)
                }
                if (count == buf.size) {
                    buf = buf.copyOf(buf.size * 2)
                }
                buf[count++] = b.toByte()
            }
        }
    }

    /**
     * Limits reads to [remaining] bytes without closing the underlying socket stream when
     * `GZIPInputStream.close()` runs.
     */
    private class BoundedInputStream(
        private val delegate: InputStream,
        private var remaining: Long,
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0L) return -1
            val b = delegate.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0L) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val n = delegate.read(b, off, toRead)
            if (n > 0) remaining -= n
            return n
        }

        fun drainRemaining(): Boolean {
            if (remaining <= 0L) return true
            val scratch = ByteArray(minOf(remaining, 4_096L).toInt())
            while (remaining > 0L) {
                val toRead = minOf(remaining, scratch.size.toLong()).toInt()
                val n = delegate.read(scratch, 0, toRead)
                if (n < 0) return false
                remaining -= n
            }
            return true
        }

        override fun close() {
            // Intentionally do NOT close the underlying socket stream so the HTTP response and
            // subsequent Keep-Alive requests can continue over the same socket.
        }
    }

    companion object {
        private const val TAG = "FlashFTC:HTTP"
        private const val DEFAULT_IDLE_TIMEOUT_MS = 60_000
        private const val DEFAULT_REQUEST_TIMEOUT_MS = 30_000
        private const val MAX_EMPTY_PREAMBLE_LINES = 4
        private const val MAX_DRAIN_BYTES = 65_536
        private const val MAX_MANIFEST_BYTES = 4 * 1024 * 1024
        private const val MAX_DEX_BYTES = 64 * 1024 * 1024
    }
}
