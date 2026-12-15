package com.flashftc.adb

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin implementation of the Android Debug Bridge (ADB) Smart Socket protocol
 * (TCP 127.0.0.1:5037) supporting:
 * - Wired USB and Wi-Fi TCP device enumeration (`host:devices-l`)
 * - Wi-Fi ADB connect/disconnect (`host:connect`, `host:disconnect`) and USB-to-Wi-Fi `tcpip` switch
 * - Direct device TCP socket tunneling (`host:transport` + `tcp:<port>`) over BOTH USB and Wi-Fi
 * - Port forwarding (`forward` / `killforward`)
 * - Fast remote shell execution (`shell:<cmd>`)
 * - Direct binary file transfer via ADB Sync protocol (`sync:SEND`)
 */
class AdbProtocol(
    val host: String = "127.0.0.1",
    val port: Int = 5037,
    private val connectTimeoutMs: Int = 5_000,
    private val readTimeoutMs: Int = 30_000,
    private val explicitAdbPath: String? = null,
) {
    /** Testable hook invoked lazily only when connecting to the ADB server fails with [ConnectException]. */
    internal var serverStarter: (host: String, port: Int, explicitPath: String?) -> Unit =
        AdbExecutable::ensureServerRunning

    fun ensureServer() {
        serverStarter(host, port, explicitAdbPath)
    }

    /** Returns the ADB server protocol version (e.g., 41 for ADB 1.0.41). */
    fun serverVersion(): Int {
        return openSocket().use { socket ->
            sendRequest(socket.getOutputStream(), "host:version")
            readStatus(socket.getInputStream(), "host:version")
            val hex = readLengthPrefixedString(socket.getInputStream())
            hex.toInt(16)
        }
    }

    /** Lists all attached devices (wired USB and Wi-Fi TCP) with full transport metadata. */
    fun listDevices(): List<AdbDevice> {
        val raw = openSocket().use { socket ->
            sendRequest(socket.getOutputStream(), "host:devices-l")
            readStatus(socket.getInputStream(), "host:devices-l")
            readLengthPrefixedString(socket.getInputStream())
        }
        return parseDeviceList(raw)
    }

    /** Connects the ADB server to a Wi-Fi ADB target (e.g., `192.168.43.1:5555`). */
    fun connectWifi(address: String): String {
        val response = openSocket(readTimeout = connectTimeoutMs.coerceAtLeast(5_000)).use { socket ->
            val cmd = "host:connect:$address"
            sendRequest(socket.getOutputStream(), cmd)
            readStatus(socket.getInputStream(), cmd)
            readLengthPrefixedString(socket.getInputStream()).trim()
        }
        val lower = response.lowercase()
        if (lower.startsWith("cannot ") ||
            lower.startsWith("unable ") ||
            lower.startsWith("failed ") ||
            lower.contains("refused") ||
            lower.contains("timed out")
        ) {
            throw AdbConnectionException("Wi-Fi ADB connect to $address failed: $response")
        }
        return response
    }

    /** Disconnects a Wi-Fi ADB target (or all TCP targets if `address` is null). */
    fun disconnectWifi(address: String? = null): String {
        val cmd = if (address.isNullOrBlank()) "host:disconnect:" else "host:disconnect:$address"
        return openSocket().use { socket ->
            sendRequest(socket.getOutputStream(), cmd)
            readStatus(socket.getInputStream(), cmd)
            readLengthPrefixedString(socket.getInputStream()).trim()
        }
    }

    /** Switches a USB-connected device's adbd into TCP/IP mode on [tcpPort] (default 5555). */
    fun enableTcpIp(serial: String, tcpPort: Int = 5555): String {
        return openTransportSocket(serial).use { socket ->
            val cmd = "tcpip:$tcpPort"
            sendRequest(socket.getOutputStream(), cmd)
            readStatus(socket.getInputStream(), cmd)
            socket.getInputStream().readBytes().toString(StandardCharsets.UTF_8).trim()
        }
    }

    /**
     * Creates a local TCP forward `tcp:<localPort> -> tcp:<remotePort>` for [serial].
     * When [localPort] is 0, ADB automatically picks an ephemeral free local port and returns it.
     */
    fun forwardTcp(serial: String, remotePort: Int, localPort: Int = 0): Int {
        return openSocket().use { socket ->
            val cmd = "host-serial:$serial:forward:tcp:$localPort;tcp:$remotePort"
            sendRequest(socket.getOutputStream(), cmd)
            val input = socket.getInputStream()
            readStatus(input, cmd)
            readStatus(input, cmd)
            if (localPort == 0) {
                readLengthPrefixedString(input).trim().toInt()
            } else {
                localPort
            }
        }
    }

    /** Removes a previously created local TCP forward on [serial]. */
    fun killForwardTcp(serial: String, localPort: Int) {
        openSocket().use { socket ->
            val cmd = "host-serial:$serial:killforward:tcp:$localPort"
            sendRequest(socket.getOutputStream(), cmd)
            val input = socket.getInputStream()
            readStatus(input, cmd)
            readStatus(input, cmd)
        }
    }

    /**
     * Opens a raw bidirectional TCP socket directly tunneled through ADB to `127.0.0.1:<remotePort>`
     * on the target device [serial]. Works identically over BOTH wired USB and Wi-Fi ADB without
     * needing temporary local port forwards!
     *
     * Throws [AdbDeviceTcpException] specifically if `host:transport:<serial>` succeeded (device is
     * online) but `tcp:<remotePort>` was refused or immediately closed by `adbd`.
     */
    fun openDeviceTcp(serial: String, remotePort: Int, socketReadTimeoutMs: Int = readTimeoutMs): Socket {
        val socket = openTransportSocket(serial, socketReadTimeoutMs)
        return try {
            val cmd = "tcp:$remotePort"
            sendRequest(socket.getOutputStream(), cmd)
            readStatus(socket.getInputStream(), cmd)
            socket
        } catch (e: AdbProtocolException) {
            runCatching { socket.close() }
            throw AdbDeviceTcpException(
                serial = serial,
                remotePort = remotePort,
                message = e.message ?: "ADB command 'tcp:$remotePort' failed on $serial",
                cause = e,
            )
        } catch (e: EOFException) {
            runCatching { socket.close() }
            throw AdbDeviceTcpException(
                serial = serial,
                remotePort = remotePort,
                message = "ADB tcp:$remotePort closed immediately on $serial",
                cause = e,
            )
        } catch (e: SocketException) {
            runCatching { socket.close() }
            throw AdbDeviceTcpException(
                serial = serial,
                remotePort = remotePort,
                message = "ADB tcp:$remotePort connection reset on $serial: ${e.message}",
                cause = e,
            )
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }

    /** Executes a shell command on [serial] and returns combined stdout/stderr text. */
    fun shell(serial: String, command: String, timeoutMs: Int = readTimeoutMs): String {
        return openTransportSocket(serial, timeoutMs).use { socket ->
            val cmd = "shell:$command"
            sendRequest(socket.getOutputStream(), cmd)
            readStatus(socket.getInputStream(), cmd)
            socket.getInputStream().readBytes().toString(StandardCharsets.UTF_8)
        }
    }

    /**
     * Streams a raw logcat feed from [serial] until [onLine] returns `false` or the stream ends.
     */
    fun streamLogcat(serial: String, filterArgs: String = "-v time", onLine: (String) -> Boolean) {
        openTransportSocket(serial, timeout = 0).use { socket ->
            val cmd = "shell:logcat $filterArgs"
            sendRequest(socket.getOutputStream(), cmd)
            readStatus(socket.getInputStream(), cmd)
            socket.getInputStream().bufferedReader(StandardCharsets.UTF_8).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (!onLine(line)) break
                }
            }
        }
    }

    /**
     * Pushes [bytes] directly to [remotePath] on [serial] using ADB's native binary `sync:` protocol.
     */
    fun pushBytes(serial: String, remotePath: String, bytes: ByteArray, modeOctal: Int = 0b110_100_100) {
        openTransportSocket(serial).use { socket ->
            sendRequest(socket.getOutputStream(), "sync:")
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream(), SYNC_BUFFER_BYTES)
            readStatus(input, "sync:")

            val pathAndMode = "$remotePath,${modeOctal.toString(10)}".toByteArray(StandardCharsets.UTF_8)
            writeSyncCommand(output, "SEND", pathAndMode.size)
            output.write(pathAndMode)

            val maxChunk = 64 * 1024
            var offset = 0
            while (offset < bytes.size) {
                val len = minOf(maxChunk, bytes.size - offset)
                writeSyncCommand(output, "DATA", len)
                output.write(bytes, offset, len)
                offset += len
            }

            val mtimeSeconds = (System.currentTimeMillis() / 1000L).toInt()
            writeSyncCommand(output, "DONE", mtimeSeconds)
            output.flush()

            val respId = readExactString(input, 4)
            val respArg = readLittleEndianInt(input)
            when (respId) {
                "OKAY" -> {
                    // Gracefully close sync session
                    runCatching {
                        writeSyncCommand(output, "QUIT", 0)
                        output.flush()
                    }
                }
                "FAIL" -> {
                    val msg = if (respArg > 0) readExactString(input, respArg) else "Unknown sync error"
                    throw AdbProtocolException("ADB sync push to '$remotePath' failed: $msg")
                }
                else -> throw AdbProtocolException("Unexpected ADB sync response '$respId'")
            }
        }
    }

    private fun openTransportSocket(serial: String, timeout: Int = readTimeoutMs): Socket {
        val socket = openSocket(readTimeout = timeout)
        return try {
            val cmd = "host:transport:$serial"
            sendRequest(socket.getOutputStream(), cmd)
            readStatus(socket.getInputStream(), cmd)
            socket
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }

    /**
     * Opens a TCP connection directly to the ADB server with tuned socket options (`tcpNoDelay`,
     * 256 KB send/receive buffers). Only falls back to lazy `adb start-server` + single retry
     * if the direct connect fails with [ConnectException] — eliminating throwaway probe sockets
     * on every ADB command.
     */
    private fun openSocket(readTimeout: Int = readTimeoutMs): Socket {
        return try {
            connectSocketOnce(readTimeout)
        } catch (_: ConnectException) {
            ensureServer()
            try {
                connectSocketOnce(readTimeout)
            } catch (retryErr: Exception) {
                throw AdbConnectionException(
                    "Could not connect to ADB server at $host:$port after starting ADB server",
                    retryErr,
                )
            }
        } catch (e: Exception) {
            throw AdbConnectionException("Could not connect to ADB server at $host:$port", e)
        }
    }

    private fun connectSocketOnce(readTimeout: Int): Socket {
        val socket = Socket()
        try {
            socket.tcpNoDelay = true
            runCatching { socket.keepAlive = true }
            runCatching { socket.sendBufferSize = SOCKET_BUFFER_BYTES }
            runCatching { socket.receiveBufferSize = SOCKET_BUFFER_BYTES }
            socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
            socket.soTimeout = readTimeout
            return socket
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }

    companion object {
        const val SOCKET_BUFFER_BYTES: Int = 256 * 1024
        private const val SYNC_BUFFER_BYTES: Int = 64 * 1024
        private val HEX_DIGITS = "0123456789abcdef".toByteArray(StandardCharsets.US_ASCII)
        private val HOST_PORT_REGEX = Regex("^(\\[[0-9a-fA-F:]+]|[0-9a-zA-Z._-]+):(\\d+)$")

        internal fun parseDeviceList(raw: String): List<AdbDevice> {
            val devices = ArrayList<AdbDevice>()
            for (rawLine in raw.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                val tokens = line.split(Regex("\\s+"))
                if (tokens.size < 2) continue
                val serial = tokens[0]
                val state = tokens[1]

                var model: String? = null
                var product: String? = null
                var device: String? = null
                var usbPort: String? = null
                var transportId: String? = null

                for (i in 2 until tokens.size) {
                    val token = tokens[i]
                    val sep = token.indexOf(':')
                    if (sep <= 0) continue
                    val key = token.substring(0, sep)
                    val value = token.substring(sep + 1)
                    when (key) {
                        "model" -> model = value
                        "product" -> product = value
                        "device" -> device = value
                        "usb" -> usbPort = value
                        "transport_id" -> transportId = value
                    }
                }

                val transport = when {
                    usbPort != null -> TransportType.USB
                    HOST_PORT_REGEX.matches(serial) -> TransportType.WIFI
                    serial.contains("_adb-tls-connect") -> TransportType.WIFI
                    else -> TransportType.USB
                }

                devices.add(
                    AdbDevice(
                        serial = serial,
                        state = state,
                        transport = transport,
                        model = model,
                        product = product,
                        device = device,
                        usbPort = usbPort,
                        transportId = transportId,
                    )
                )
            }
            return devices
        }

        private fun sendRequest(output: OutputStream, command: String) {
            val payload = command.toByteArray(StandardCharsets.UTF_8)
            val len = payload.size
            require(len <= 0xFFFF) { "ADB command exceeds 65535 bytes: $len" }
            val frame = ByteArray(4 + len)
            frame[0] = HEX_DIGITS[(len ushr 12) and 0xF]
            frame[1] = HEX_DIGITS[(len ushr 8) and 0xF]
            frame[2] = HEX_DIGITS[(len ushr 4) and 0xF]
            frame[3] = HEX_DIGITS[len and 0xF]
            System.arraycopy(payload, 0, frame, 4, len)
            output.write(frame)
            output.flush()
        }

        private fun readStatus(input: InputStream, context: String) {
            val status = readExactString(input, 4)
            when (status) {
                "OKAY" -> return
                "FAIL" -> {
                    val errorMsg = readLengthPrefixedString(input)
                    throw AdbProtocolException("ADB command '$context' failed: $errorMsg")
                }
                else -> throw AdbProtocolException(
                    "Unexpected ADB status '$status' for command '$context'"
                )
            }
        }

        private fun readLengthPrefixedString(input: InputStream): String {
            val lenHex = readExactString(input, 4)
            val len = lenHex.toInt(16)
            if (len == 0) return ""
            return readExactString(input, len)
        }

        private fun readExactString(input: InputStream, length: Int): String {
            val buf = ByteArray(length)
            var read = 0
            while (read < length) {
                val n = input.read(buf, read, length - read)
                if (n < 0) {
                    throw EOFException("Unexpected EOF while reading $length bytes from ADB (got $read)")
                }
                read += n
            }
            return String(buf, StandardCharsets.UTF_8)
        }

        private fun writeSyncCommand(output: OutputStream, id: String, arg: Int) {
            require(id.length == 4)
            output.write(id.toByteArray(StandardCharsets.US_ASCII))
            val bb = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(arg)
            output.write(bb.array())
        }

        private fun readLittleEndianInt(input: InputStream): Int {
            val buf = ByteArray(4)
            var read = 0
            while (read < 4) {
                val n = input.read(buf, read, 4 - read)
                if (n < 0) throw EOFException("Unexpected EOF reading sync int")
                read += n
            }
            return ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN).int
        }
    }
}
