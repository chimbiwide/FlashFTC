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
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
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

    fun clearHotLoad(): DeployResult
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
 * Supports both raw uncompressed and `Content-Encoding: gzip` framed `POST /flash/deploy` payloads
 * (`[4-byte BE manifestLen][manifestJson UTF-8][dexBytes]`) via zero-copy streaming reads.
 */
internal class HotReloadServer(
    private val port: Int = FlashConstants.DEFAULT_SERVER_PORT,
    private val handler: HotReloadRequestHandler,
    private val logInfo: (String) -> Unit = { msg -> RobotLog.ii(TAG, "%s", msg) },
    private val logWarn: (String, Throwable?) -> Unit = { msg, err ->
        if (err != null) RobotLog.ww(TAG, err, "%s", msg) else RobotLog.ww(TAG, "%s", msg)
    },
    private val logError: (String, Throwable?) -> Unit = { msg, err ->
        if (err != null) RobotLog.ee(TAG, err, "%s", msg) else RobotLog.ee(TAG, "%s", msg)
    },
) {
    private val running = AtomicBoolean(false)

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
        socket.use { client ->
            try {
                client.soTimeout = 30_000
                client.tcpNoDelay = true
                runCatching { client.receiveBufferSize = 262_144 }
                runCatching { client.sendBufferSize = 65_536 }

                val input = BufferedInputStream(client.getInputStream(), 65_536)
                val output = BufferedOutputStream(client.getOutputStream(), 16_384)
                val lineBuf = LineBuffer()

                val requestLine = lineBuf.readLine(input) ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) {
                    writeJson(output, 400, """{"error":"Bad request line"}""")
                    return
                }
                val method = parts[0].uppercase()
                val rawTarget = parts[1]
                val qIdx = rawTarget.indexOf('?')
                val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
                val query = if (qIdx >= 0) parseQuery(rawTarget.substring(qIdx + 1)) else emptyMap()

                var contentLength = -1
                var contentEncoding: String? = null
                while (true) {
                    val header = lineBuf.readLine(input) ?: break
                    if (header.isEmpty()) break
                    val colon = header.indexOf(':')
                    if (colon > 0) {
                        val key = header.substring(0, colon).trim().lowercase()
                        val value = header.substring(colon + 1).trim()
                        when (key) {
                            "content-length" -> contentLength = value.toIntOrNull() ?: -1
                            "content-encoding" -> contentEncoding = value
                        }
                    }
                }

                when {
                    method == "GET" && path == "/flash/ping" -> {
                        writeJson(output, 200, """{"ok":true,"protocolVersion":${FlashConstants.PROTOCOL_VERSION}}""")
                    }
                    method == "GET" && path == "/flash/status" -> {
                        writeJson(output, 200, handler.getStatus().toJson())
                    }
                    method == "POST" && path == "/flash/deploy" -> {
                        val result = handleDeployRequest(
                            input = input,
                            contentLength = contentLength,
                            contentEncoding = contentEncoding,
                            forceStop = query["forceStop"].equals("true", ignoreCase = true),
                            forceReload = query["force"].equals("true", ignoreCase = true),
                        )
                        val code = if (result.status == DeployStatus.ERROR) 500 else 200
                        writeJson(output, code, result.toJson())
                    }
                    method == "POST" && path == "/flash/clear" -> {
                        val result = handler.clearHotLoad()
                        val code = if (result.status == DeployStatus.ERROR) 500 else 200
                        writeJson(output, code, result.toJson())
                    }
                    method == "GET" && path == "/flash/inspect" -> {
                        val opModeName = query["opMode"]?.let { java.net.URLDecoder.decode(it, "UTF-8") }
                        val json = handler.inspectRegisteredOpModeJson(opModeName)
                        writeJson(output, 200, json)
                    }
                    else -> {
                        writeJson(output, 404, """{"error":"Not found: $method $path"}""")
                    }
                }
            } catch (t: Throwable) {
                logWarn("Error handling FlashFTC HTTP request", t)
                runCatching {
                    val out = BufferedOutputStream(client.getOutputStream())
                    val err = DeployResult(
                        status = DeployStatus.ERROR,
                        message = t.message ?: t.javaClass.simpleName,
                        errorDetails = t.stackTraceToString(),
                    )
                    writeJson(out, 500, err.toJson())
                }
            }
        }
    }

    private fun handleDeployRequest(
        input: InputStream,
        contentLength: Int,
        contentEncoding: String?,
        forceStop: Boolean,
        forceReload: Boolean,
    ): DeployResult {
        if (contentLength < 0) {
            return DeployResult(
                status = DeployStatus.ERROR,
                message = "Missing or invalid Content-Length header",
            )
        }
        val isGzip = when {
            contentEncoding.isNullOrBlank() || contentEncoding.equals("identity", ignoreCase = true) -> false
            contentEncoding.equals("gzip", ignoreCase = true) -> true
            else -> {
                return DeployResult(
                    status = DeployStatus.ERROR,
                    message = "Unsupported Content-Encoding: $contentEncoding",
                )
            }
        }

        val parsed = if (isGzip) {
            readGzippedDeployPayload(input, contentLength)
        } else {
            readRawDeployPayload(input, contentLength)
        }

        val error = parsed.errorResult
        if (error != null) return error

        return handler.handleIncomingDeploy(
            manifest = parsed.manifest!!,
            dexBytes = parsed.dexBytes!!,
            forceStop = forceStop,
            forceReload = forceReload,
        )
    }

    private data class ParsedDeploy(
        val manifest: FlashManifest? = null,
        val dexBytes: ByteArray? = null,
        val errorResult: DeployResult? = null,
    )

    private fun readRawDeployPayload(input: InputStream, contentLength: Int): ParsedDeploy {
        if (contentLength < 4) {
            return ParsedDeploy(
                errorResult = DeployResult(
                    status = DeployStatus.ERROR,
                    message = "Deploy payload too short ($contentLength bytes)",
                )
            )
        }

        val lenBuf = ByteArray(4)
        if (readFully(input, lenBuf, 0, 4) != 4) {
            return ParsedDeploy(
                errorResult = DeployResult(
                    status = DeployStatus.ERROR,
                    message = "Truncated deploy payload header",
                )
            )
        }
        val manifestLen = readBigEndianInt(lenBuf)
        if (manifestLen <= 0 || manifestLen > MAX_MANIFEST_BYTES || 4 + manifestLen > contentLength) {
            return ParsedDeploy(
                errorResult = DeployResult(
                    status = DeployStatus.ERROR,
                    message = "Invalid manifest length ($manifestLen) for body size $contentLength",
                )
            )
        }

        val manifestBytes = ByteArray(manifestLen)
        if (readFully(input, manifestBytes, 0, manifestLen) != manifestLen) {
            return ParsedDeploy(
                errorResult = DeployResult(
                    status = DeployStatus.ERROR,
                    message = "Truncated manifest payload",
                )
            )
        }
        val manifest = FlashManifest.fromJson(String(manifestBytes, StandardCharsets.UTF_8))

        val dexLen = contentLength - 4 - manifestLen
        val dexBytes = ByteArray(dexLen)
        val dexRead = readFully(input, dexBytes, 0, dexLen)
        if (dexRead != dexLen) {
            return ParsedDeploy(
                errorResult = DeployResult(
                    status = DeployStatus.ERROR,
                    message = "Truncated DEX payload: expected $dexLen bytes, received $dexRead",
                )
            )
        }

        return ParsedDeploy(manifest = manifest, dexBytes = dexBytes)
    }

    private fun readGzippedDeployPayload(input: InputStream, compressedLength: Int): ParsedDeploy {
        if (compressedLength == 0) {
            return ParsedDeploy(
                errorResult = DeployResult(
                    status = DeployStatus.ERROR,
                    message = "Empty gzip deploy payload",
                )
            )
        }
        val bounded = BoundedInputStream(input, compressedLength.toLong())
        return GZIPInputStream(bounded, 16_384).use { gzipIn ->
            val lenBuf = ByteArray(4)
            if (readFully(gzipIn, lenBuf, 0, 4) != 4) {
                return@use ParsedDeploy(
                    errorResult = DeployResult(
                        status = DeployStatus.ERROR,
                        message = "Deploy payload too short after gzip decompression",
                    )
                )
            }
            val manifestLen = readBigEndianInt(lenBuf)
            if (manifestLen <= 0 || manifestLen > MAX_MANIFEST_BYTES) {
                return@use ParsedDeploy(
                    errorResult = DeployResult(
                        status = DeployStatus.ERROR,
                        message = "Invalid manifest length ($manifestLen) in gzipped payload",
                    )
                )
            }
            val manifestBytes = ByteArray(manifestLen)
            if (readFully(gzipIn, manifestBytes, 0, manifestLen) != manifestLen) {
                return@use ParsedDeploy(
                    errorResult = DeployResult(
                        status = DeployStatus.ERROR,
                        message = "Truncated manifest in gzipped payload",
                    )
                )
            }
            val manifest = FlashManifest.fromJson(String(manifestBytes, StandardCharsets.UTF_8))

            val dexBytes = readRemainingDecompressedDex(
                gzipIn = gzipIn,
                expectedSize = manifest.dexSizeBytes,
                compressedLength = compressedLength,
            )
            ParsedDeploy(manifest = manifest, dexBytes = dexBytes)
        }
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

    private fun writeJson(output: BufferedOutputStream, statusCode: Int, json: String) {
        val bodyBytes = json.toByteArray(StandardCharsets.UTF_8)
        val reason = when (statusCode) {
            200 -> "OK"
            400 -> "Bad Request"
            404 -> "Not Found"
            else -> "Internal Server Error"
        }
        val header = buildString(128) {
            append("HTTP/1.1 $statusCode $reason\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n")
            append("Connection: close\r\n")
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

        override fun close() {
            // Intentionally do NOT close the underlying socket stream so the HTTP response can be written.
        }
    }

    companion object {
        private const val TAG = "FlashFTC:HTTP"
        private const val MAX_MANIFEST_BYTES = 4 * 1024 * 1024
        private const val MAX_DEX_BYTES = 64 * 1024 * 1024
    }
}
