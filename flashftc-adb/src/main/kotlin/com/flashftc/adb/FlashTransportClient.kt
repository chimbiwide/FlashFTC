package com.flashftc.adb

import com.flashftc.protocol.DeployResult
import com.flashftc.protocol.DeployStatus
import com.flashftc.protocol.FlashConstants
import com.flashftc.protocol.FlashManifest
import com.flashftc.protocol.RuntimeStatus
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream

/**
 * High-level transport client that communicates with FlashFTC's embedded `HotReloadServer`
 * running inside the FTC Robot Controller over BOTH wired USB and Wi-Fi ADB tunnels.
 *
 * Uses direct ADB `host:transport` + `tcp:<port>` tunneling (no port forwarding collisions,
 * no Wi-Fi network requirement when plugged in via USB), single-shot zero-copy 64 KB buffered
 * streaming (eliminating preceding `ping()` round-trips and intermediate payload copies),
 * automatic gzip compression for Wi-Fi deploys, and an ADB `sync:` staged fallback when the
 * Robot Controller process is offline.
 */
class FlashTransportClient(
    private val protocol: AdbProtocol = AdbProtocol(),
    private val serverPort: Int = FlashConstants.DEFAULT_SERVER_PORT,
) {
    /** Queries live runtime status from the Robot Controller. */
    fun getStatus(serial: String): RuntimeStatus {
        val response = httpRequest(serial, method = "GET", path = "/flash/status")
        if (response.statusCode !in 200..299) {
            throw AdbProtocolException(
                "GET /flash/status returned HTTP ${response.statusCode}: ${response.body}"
            )
        }
        return RuntimeStatus.fromJson(response.body)
    }

    /** Fast health check returning true if FlashFTC runtime server is reachable on [serial]. */
    fun ping(serial: String): Boolean {
        return try {
            val response = httpRequest(serial, method = "GET", path = "/flash/ping", timeoutMs = 2_000)
            response.statusCode == 200
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Single-shot zero-copy deploy directly to [device] without a preceding `ping()` round-trip.
     *
     * When [compress] is `null` (default), gzip compression is automatically enabled for
     * [TransportType.WIFI] when [dexBytes] exceeds [GZIP_AUTO_THRESHOLD_BYTES] (4 KB) and
     * disabled for [TransportType.USB] (where raw USB 2.0 transfer beats CPU gzip latency).
     *
     * @throws FlashServerUnreachableException if the Control Hub's FlashFTC server is not listening
     *         (callers can launch the Robot Controller or fall back to [pushStaged]).
     */
    fun deployDirect(
        device: AdbDevice,
        manifest: FlashManifest,
        dexBytes: ByteArray,
        forceStop: Boolean = false,
        forceReload: Boolean = false,
        compress: Boolean? = null,
    ): DeployResult {
        val useGzip = compress ?: shouldAutoCompress(device.transport, dexBytes.size)
        return deploy(
            serial = device.serial,
            manifest = manifest,
            dexBytes = dexBytes,
            forceStop = forceStop,
            forceReload = forceReload,
            compress = useGzip,
        )
    }

    /**
     * Streams [manifest] + [dexBytes] directly into the running Robot Controller over a single
     * ADB TCP tunnel with zero intermediate combined payload buffer copy on the raw fast-path.
     *
     * Binary framed body layout (gzip-encoded in full when [compress] is `true`):
     *   [4-byte big-endian int: manifestJsonBytes.size]
     *   [manifestJsonBytes (UTF-8)]
     *   [dexBytes]
     *
     * @throws FlashServerUnreachableException if the Control Hub's FlashFTC server is not listening.
     */
    fun deploy(
        serial: String,
        manifest: FlashManifest,
        dexBytes: ByteArray,
        forceStop: Boolean = false,
        forceReload: Boolean = false,
        compress: Boolean = false,
    ): DeployResult {
        val manifestBytes = manifest.toJson().toByteArray(StandardCharsets.UTF_8)

        val query = buildList(2) {
            if (forceStop) add("forceStop=true")
            if (forceReload) add("force=true")
        }.joinToString("&")
        val path = if (query.isEmpty()) "/flash/deploy" else "/flash/deploy?$query"

        val response = streamDeployRequest(
            serial = serial,
            path = path,
            manifestBytes = manifestBytes,
            dexBytes = dexBytes,
            compress = compress,
        )
        return try {
            DeployResult.fromJson(response.body)
        } catch (e: Exception) {
            DeployResult(
                status = DeployStatus.ERROR,
                message = "Invalid JSON response from FlashFTC server (HTTP ${response.statusCode})",
                errorDetails = "${e.message}\nRaw body: ${response.body}",
            )
        }
    }

    /** Clears persisted hot-loaded code on the Control Hub and restores base-APK OpModes live. */
    fun clear(serial: String): DeployResult {
        val response = httpRequest(serial, method = "POST", path = "/flash/clear")
        return try {
            DeployResult.fromJson(response.body)
        } catch (e: Exception) {
            DeployResult(
                status = DeployStatus.ERROR,
                message = "Clear request failed (HTTP ${response.statusCode})",
                errorDetails = response.body,
            )
        }
    }

    /** Inspects live OpMode registration & ClassLoader identity on the Control Hub. */
    fun inspectOpMode(serial: String, opModeName: String? = null): String {
        val path = if (opModeName.isNullOrBlank()) {
            "/flash/inspect"
        } else {
            "/flash/inspect?opMode=${java.net.URLEncoder.encode(opModeName, "UTF-8")}"
        }
        return httpRequest(serial, method = "GET", path = path).body
    }

    /**
     * Offline/staged fallback: pushes `manifest.json` and `payload.dex` to `/sdcard/FIRST/flashftc/staged/`
     * via ADB's binary `sync:` protocol so `FlashRuntime` picks it up automatically on next startup.
     */
    fun pushStaged(serial: String, manifest: FlashManifest, dexBytes: ByteArray) {
        protocol.shell(serial, "mkdir -p ${FlashConstants.STAGED_SDCARD_DIR}")
        protocol.pushBytes(
            serial = serial,
            remotePath = "${FlashConstants.STAGED_SDCARD_DIR}/payload.dex",
            bytes = dexBytes,
        )
        protocol.pushBytes(
            serial = serial,
            remotePath = "${FlashConstants.STAGED_SDCARD_DIR}/manifest.json",
            bytes = manifest.toJson().toByteArray(StandardCharsets.UTF_8),
        )
    }

    /** Removes any staged files on `/sdcard/FIRST/flashftc/staged/`. */
    fun clearStaged(serial: String) {
        protocol.shell(serial, "rm -rf ${FlashConstants.STAGED_SDCARD_DIR}")
    }

    private data class HttpResponse(val statusCode: Int, val body: String)

    private fun openServerSocket(serial: String, timeoutMs: Int): Socket {
        return try {
            protocol.openDeviceTcp(serial, serverPort, socketReadTimeoutMs = timeoutMs)
        } catch (e: AdbDeviceTcpException) {
            throw FlashServerUnreachableException(
                serial = serial,
                serverPort = serverPort,
                message = "FlashFTC runtime server (127.0.0.1:$serverPort) is not reachable on $serial: ${e.message}",
                cause = e,
            )
        }
    }

    private fun streamDeployRequest(
        serial: String,
        path: String,
        manifestBytes: ByteArray,
        dexBytes: ByteArray,
        compress: Boolean,
        timeoutMs: Int = 30_000,
    ): HttpResponse {
        val uncompressedLen = 4L + manifestBytes.size.toLong() + dexBytes.size.toLong()
        val compressedBody: ByteArray? = if (compress) {
            gzipDeployBody(manifestBytes, dexBytes)
        } else {
            null
        }
        val contentLength = compressedBody?.size?.toLong() ?: uncompressedLen

        return openServerSocket(serial, timeoutMs).use { socket ->
            try {
                val out = BufferedOutputStream(socket.getOutputStream(), STREAM_BUFFER_BYTES)
                val headers = buildString(256) {
                    append("POST ").append(path).append(" HTTP/1.1\r\n")
                    append("Host: 127.0.0.1:").append(serverPort).append("\r\n")
                    append("Connection: close\r\n")
                    append("Content-Type: application/octet-stream\r\n")
                    if (compressedBody != null) {
                        append("Content-Encoding: gzip\r\n")
                    }
                    append("Content-Length: ").append(contentLength).append("\r\n")
                    append("\r\n")
                }
                out.write(headers.toByteArray(StandardCharsets.US_ASCII))
                if (compressedBody != null) {
                    out.write(compressedBody)
                } else {
                    // Zero-copy streaming: write 4-byte BE manifest length + manifest + DEX directly
                    val len = manifestBytes.size
                    out.write((len ushr 24) and 0xFF)
                    out.write((len ushr 16) and 0xFF)
                    out.write((len ushr 8) and 0xFF)
                    out.write(len and 0xFF)
                    out.write(manifestBytes)
                    out.write(dexBytes)
                }
                out.flush()
            } catch (e: SocketException) {
                throw FlashServerUnreachableException(
                    serial = serial,
                    serverPort = serverPort,
                    message = "FlashFTC runtime server (127.0.0.1:$serverPort) closed connection on $serial: ${e.message}",
                    cause = e,
                )
            }

            readHttpResponse(serial, BufferedInputStream(socket.getInputStream(), RESPONSE_BUFFER_BYTES))
        }
    }

    private fun gzipDeployBody(manifestBytes: ByteArray, dexBytes: ByteArray): ByteArray {
        val estimated = ((4 + manifestBytes.size + dexBytes.size) / 2).coerceAtLeast(256)
        val baos = ByteArrayOutputStream(estimated)
        FastGzipOutputStream(baos).use { gzip ->
            val len = manifestBytes.size
            val lenBytes = byteArrayOf(
                ((len ushr 24) and 0xFF).toByte(),
                ((len ushr 16) and 0xFF).toByte(),
                ((len ushr 8) and 0xFF).toByte(),
                (len and 0xFF).toByte(),
            )
            gzip.write(lenBytes)
            gzip.write(manifestBytes)
            gzip.write(dexBytes)
        }
        return baos.toByteArray()
    }

    private fun httpRequest(
        serial: String,
        method: String,
        path: String,
        contentType: String = "application/json",
        body: ByteArray = ByteArray(0),
        timeoutMs: Int = 30_000,
    ): HttpResponse {
        return openServerSocket(serial, timeoutMs).use { socket ->
            try {
                val out = BufferedOutputStream(socket.getOutputStream(), CONTROL_BUFFER_BYTES)
                val headers = buildString(192) {
                    append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
                    append("Host: 127.0.0.1:").append(serverPort).append("\r\n")
                    append("Connection: close\r\n")
                    if (body.isNotEmpty()) {
                        append("Content-Type: ").append(contentType).append("\r\n")
                        append("Content-Length: ").append(body.size).append("\r\n")
                    }
                    append("\r\n")
                }
                out.write(headers.toByteArray(StandardCharsets.US_ASCII))
                if (body.isNotEmpty()) {
                    out.write(body)
                }
                out.flush()
            } catch (e: SocketException) {
                throw FlashServerUnreachableException(
                    serial = serial,
                    serverPort = serverPort,
                    message = "FlashFTC runtime server (127.0.0.1:$serverPort) closed connection on $serial: ${e.message}",
                    cause = e,
                )
            }

            readHttpResponse(serial, BufferedInputStream(socket.getInputStream(), RESPONSE_BUFFER_BYTES))
        }
    }

    private fun readHttpResponse(serial: String, input: InputStream): HttpResponse {
        val statusLine = try {
            readHeaderLine(input)
        } catch (e: SocketException) {
            throw FlashServerUnreachableException(
                serial = serial,
                serverPort = serverPort,
                message = "FlashFTC runtime server (127.0.0.1:$serverPort) reset connection on $serial: ${e.message}",
                cause = e,
            )
        } ?: throw FlashServerUnreachableException(
            serial = serial,
            serverPort = serverPort,
            message = "Empty HTTP response from FlashFTC server (127.0.0.1:$serverPort) on $serial",
        )

        val parts = statusLine.split(' ', limit = 3)
        val statusCode = parts.getOrNull(1)?.toIntOrNull()
            ?: throw AdbProtocolException("Malformed HTTP status line: '$statusLine'")

        var contentLength = -1
        while (true) {
            val line = readHeaderLine(input) ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                val key = line.substring(0, colon).trim().lowercase()
                val value = line.substring(colon + 1).trim()
                if (key == "content-length") {
                    contentLength = value.toIntOrNull() ?: -1
                }
            }
        }

        val bodyBytes = if (contentLength >= 0) {
            readExactBytes(input, contentLength)
        } else {
            input.readBytes()
        }
        return HttpResponse(statusCode, String(bodyBytes, StandardCharsets.UTF_8))
    }

    private fun readHeaderLine(input: InputStream): String? {
        val out = ByteArrayOutputStream(128)
        var sawAny = false
        while (true) {
            val b = input.read()
            if (b < 0) return if (sawAny) out.toString(StandardCharsets.US_ASCII) else null
            sawAny = true
            if (b == '\n'.code) {
                val bytes = out.toByteArray()
                val len = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) {
                    bytes.size - 1
                } else {
                    bytes.size
                }
                return String(bytes, 0, len, StandardCharsets.US_ASCII)
            }
            out.write(b)
        }
    }

    private fun readExactBytes(input: InputStream, length: Int): ByteArray {
        val buf = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(buf, read, length - read)
            if (n < 0) break
            read += n
        }
        return if (read == length) buf else buf.copyOf(read)
    }

    private class FastGzipOutputStream(out: OutputStream) : GZIPOutputStream(out, 16 * 1024) {
        init {
            def.setLevel(Deflater.BEST_SPEED)
        }
    }

    companion object {
        const val STREAM_BUFFER_BYTES: Int = 64 * 1024
        const val GZIP_AUTO_THRESHOLD_BYTES: Int = 4 * 1024
        private const val CONTROL_BUFFER_BYTES: Int = 8 * 1024
        private const val RESPONSE_BUFFER_BYTES: Int = 16 * 1024

        /**
         * Returns `true` when automatic gzip compression should be enabled:
         * enabled for [TransportType.WIFI] payloads larger than [GZIP_AUTO_THRESHOLD_BYTES] (4 KB),
         * disabled for [TransportType.USB] where raw USB 2.0 throughput beats CPU compression time.
         */
        fun shouldAutoCompress(transport: TransportType, payloadSizeBytes: Int): Boolean =
            transport == TransportType.WIFI && payloadSizeBytes > GZIP_AUTO_THRESHOLD_BYTES
    }
}
