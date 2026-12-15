package com.flashftc.adb

import com.flashftc.protocol.DeployResult
import com.flashftc.protocol.DeployStatus
import com.flashftc.protocol.FlashConstants
import com.flashftc.protocol.FlashManifest
import com.flashftc.protocol.OpModeInfo
import com.flashftc.protocol.RuntimeStatus
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread

class AdbProtocolTest {
    @Test
    fun `parseDeviceList distinguishes wired USB and Wi-Fi Control Hubs`() {
        val raw = """
            de55d91bca8a7af5       device usb:1-5.3 product:ch_v1_box model:Control_Hub_v1_0 device:rk3328_box transport_id:1
            192.168.43.1:5555      device product:ch_v1_box model:Control_Hub_v1_0 device:rk3328_box transport_id:2
            emulator-5554          offline product:sdk_gphone64 model:Pixel_6 device:emu64x transport_id:3
        """.trimIndent()

        val devices = AdbProtocol.parseDeviceList(raw)
        assertEquals(3, devices.size)

        val usb = devices[0]
        assertEquals("de55d91bca8a7af5", usb.serial)
        assertEquals(TransportType.USB, usb.transport)
        assertTrue(usb.isOnline)
        assertTrue(usb.isControlHub)
        assertFalse(usb.isEmulator)

        val wifi = devices[1]
        assertEquals("192.168.43.1:5555", wifi.serial)
        assertEquals(TransportType.WIFI, wifi.transport)
        assertTrue(wifi.isOnline)
        assertTrue(wifi.isControlHub)

        val emu = devices[2]
        assertEquals(false, emu.isOnline)
        assertTrue(emu.isEmulator)
    }

    @Test
    fun `mock ADB server supports USB preference, Wi-Fi auto-connect, shell, sync push, and TCP tunnel deploy`() {
        val pushedFiles = CopyOnWriteArrayList<Pair<String, ByteArray>>()
        var wifiConnected = false
        val acceptedConnections = AtomicInteger(0)

        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val adbPort = server.localPort
        val serverThread = thread(isDaemon = true) {
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                acceptedConnections.incrementAndGet()
                thread(isDaemon = true) {
                    client.use { sock ->
                        val input = BufferedInputStream(sock.getInputStream())
                        val output = BufferedOutputStream(sock.getOutputStream())
                        var transportSerial: String? = null

                        while (true) {
                            val lenBuf = ByteArray(4)
                            if (readFull(input, lenBuf) < 4) break
                            val len = String(lenBuf, StandardCharsets.US_ASCII).toInt(16)
                            val cmdBytes = ByteArray(len)
                            if (readFull(input, cmdBytes) < len) break
                            val cmd = String(cmdBytes, StandardCharsets.UTF_8)

                            when {
                                cmd == "host:version" -> {
                                    writeOkay(output)
                                    writeLenString(output, "0029")
                                    break
                                }
                                cmd == "host:devices-l" -> {
                                    writeOkay(output)
                                    val body = buildString {
                                        append("de55d91bca8a7af5       device usb:1-5.3 product:ch_v1_box model:Control_Hub_v1_0 device:rk3328_box transport_id:1\n")
                                        if (wifiConnected) {
                                            append("192.168.43.1:5555      device product:ch_v1_box model:Control_Hub_v1_0 device:rk3328_box transport_id:2\n")
                                        }
                                    }
                                    writeLenString(output, body)
                                    break
                                }
                                cmd.startsWith("host:connect:") -> {
                                    wifiConnected = true
                                    val addr = cmd.removePrefix("host:connect:")
                                    writeOkay(output)
                                    writeLenString(output, "connected to $addr")
                                    break
                                }
                                cmd.startsWith("host:transport:") -> {
                                    transportSerial = cmd.removePrefix("host:transport:")
                                    writeOkay(output)
                                }
                                cmd.startsWith("shell:") -> {
                                    writeOkay(output)
                                    val reply = "shell-ok:${transportSerial}:${cmd.removePrefix("shell:")}"
                                    output.write(reply.toByteArray(StandardCharsets.UTF_8))
                                    output.flush()
                                    break
                                }
                                cmd == "sync:" -> {
                                    writeOkay(output)
                                    handleSync(input, output, pushedFiles)
                                    break
                                }
                                cmd == "tcp:18345" -> {
                                    writeOkay(output)
                                    handleMockFlashHttp(input, output)
                                    break
                                }
                                cmd.startsWith("host-serial:") && cmd.contains(":forward:") -> {
                                    writeOkay(output)
                                    writeOkay(output)
                                    writeLenString(output, "49152")
                                    break
                                }
                                cmd.startsWith("host-serial:") && cmd.contains(":killforward:") -> {
                                    writeOkay(output)
                                    writeOkay(output)
                                    break
                                }
                                else -> {
                                    output.write("FAIL".toByteArray(StandardCharsets.US_ASCII))
                                    writeLenString(output, "unknown cmd $cmd")
                                    break
                                }
                            }
                        }
                    }
                }
            }
        }

        try {
            val starterCalls = AtomicInteger(0)
            val proto = AdbProtocol(host = "127.0.0.1", port = adbPort).apply {
                serverStarter = { _, _, _ -> starterCalls.incrementAndGet() }
            }
            assertEquals(41, proto.serverVersion()) // conn 1

            val mgr = ConnectionManager(proto)
            // AUTO mode prefers USB
            val usbTarget = mgr.resolveTarget(ConnectionConfig(mode = ConnectionMode.AUTO, adbPort = adbPort)) // conn 2
            assertEquals(TransportType.USB, usbTarget.transport)
            assertEquals("de55d91bca8a7af5", usbTarget.serial)

            // WIFI mode auto-connects 192.168.43.1:5555 (listDevices + connectWifi + listDevices = 3 conns)
            val wifiTarget = mgr.resolveTarget(ConnectionConfig(mode = ConnectionMode.WIFI, adbPort = adbPort)) // conns 3,4,5
            assertEquals(TransportType.WIFI, wifiTarget.transport)
            assertEquals("192.168.43.1:5555", wifiTarget.serial)

            // Shell over transport
            assertEquals("shell-ok:de55d91bca8a7af5:echo hi", proto.shell(usbTarget.serial, "echo hi")) // conn 6

            // Forward / killforward over host-serial
            val forwardedPort = proto.forwardTcp(usbTarget.serial, 18345, 0) // conn 7
            assertEquals(49152, forwardedPort)
            proto.killForwardTcp(usbTarget.serial, forwardedPort) // conn 8

            // Sync file push
            val sampleBytes = "hello-dex-bytes".toByteArray()
            proto.pushBytes(usbTarget.serial, "/sdcard/FIRST/flashftc/staged/payload.dex", sampleBytes) // conn 9
            assertEquals(1, pushedFiles.size)
            assertEquals("/sdcard/FIRST/flashftc/staged/payload.dex", pushedFiles[0].first)
            assertEquals("hello-dex-bytes", String(pushedFiles[0].second))

            // High-level HTTP-over-ADB tunnel client
            val client = FlashTransportClient(proto, serverPort = 18345)
            assertTrue(client.ping(usbTarget.serial)) // conn 10
            val status = client.getStatus(wifiTarget.serial) // conn 11
            assertTrue(status.hotLoaded)
            assertEquals("gen-test", status.generationId)

            val manifest = FlashManifest(
                generationId = "gen-live-1",
                sha256 = FlashConstants.sha256Hex(sampleBytes),
                dexSizeBytes = sampleBytes.size.toLong(),
                classCount = 12,
                buildTimestampMs = 1000L,
                hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
            )
            val deployRes = client.deploy(usbTarget.serial, manifest, sampleBytes) // conn 12
            assertEquals(DeployStatus.APPLIED, deployRes.status)
            assertEquals("gen-live-1", deployRes.generationId)
            assertEquals(1, deployRes.opModes.size)

            // Zero throwaway reachability probes & zero server auto-start invocations!
            assertEquals(0, starterCalls.get())
            assertEquals(12, acceptedConnections.get())
        } finally {
            server.close()
            serverThread.interrupt()
        }
    }

    @Test
    fun `lazy ADB server auto-start triggers only once on ConnectException and retries transparently`() {
        // Reserve a free ephemeral port and immediately close it so initial connect gets ConnectException
        val freePort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

        val startedServer = AtomicReference<ServerSocket?>(null)
        val serverThread = AtomicReference<Thread?>(null)
        val starterCalls = AtomicInteger(0)
        val acceptedConnections = AtomicInteger(0)

        try {
            val proto = AdbProtocol(host = "127.0.0.1", port = freePort).apply {
                serverStarter = { _, port, _ ->
                    starterCalls.incrementAndGet()
                    val srv = ServerSocket(port, 8, InetAddress.getByName("127.0.0.1"))
                    startedServer.set(srv)
                    val t = thread(isDaemon = true) {
                        while (!srv.isClosed) {
                            val client = runCatching { srv.accept() }.getOrNull() ?: break
                            acceptedConnections.incrementAndGet()
                            thread(isDaemon = true) {
                                client.use { sock ->
                                    val input = BufferedInputStream(sock.getInputStream())
                                    val output = BufferedOutputStream(sock.getOutputStream())
                                    val lenBuf = ByteArray(4)
                                    if (readFull(input, lenBuf) < 4) return@use
                                    val len = String(lenBuf, StandardCharsets.US_ASCII).toInt(16)
                                    val cmdBytes = ByteArray(len)
                                    if (readFull(input, cmdBytes) < len) return@use
                                    when (String(cmdBytes, StandardCharsets.UTF_8)) {
                                        "host:version" -> {
                                            writeOkay(output)
                                            writeLenString(output, "0029")
                                        }
                                        "host:devices-l" -> {
                                            writeOkay(output)
                                            writeLenString(output, "")
                                        }
                                    }
                                }
                            }
                        }
                    }
                    serverThread.set(t)
                }
            }

            // First command hits ConnectException -> lazily triggers serverStarter -> retries once -> succeeds
            assertEquals(41, proto.serverVersion())
            assertEquals(1, starterCalls.get())
            assertEquals(1, acceptedConnections.get())

            // Subsequent commands connect directly without calling serverStarter or opening probe sockets
            assertTrue(proto.listDevices().isEmpty())
            assertEquals(1, starterCalls.get())
            assertEquals(2, acceptedConnections.get())
        } finally {
            startedServer.get()?.close()
            serverThread.get()?.interrupt()
        }
    }

    @Test
    fun `deployDirect streams raw uncompressed over USB and auto-gzips large payloads over Wi-Fi`() {
        data class CapturedDeploy(
            val contentEncoding: String?,
            val contentLength: Int,
            val manifest: FlashManifest,
            val dexBytes: ByteArray,
        )

        val captured = CopyOnWriteArrayList<CapturedDeploy>()
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val adbPort = server.localPort
        val serverThread = thread(isDaemon = true) {
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    client.use { sock ->
                        val input = BufferedInputStream(sock.getInputStream())
                        val output = BufferedOutputStream(sock.getOutputStream())
                        while (true) {
                            val lenBuf = ByteArray(4)
                            if (readFull(input, lenBuf) < 4) break
                            val len = String(lenBuf, StandardCharsets.US_ASCII).toInt(16)
                            val cmdBytes = ByteArray(len)
                            if (readFull(input, cmdBytes) < len) break
                            val cmd = String(cmdBytes, StandardCharsets.UTF_8)
                            when {
                                cmd.startsWith("host:transport:") -> writeOkay(output)
                                cmd == "tcp:18345" -> {
                                    writeOkay(output)
                                    val reqLine = readLine(input) ?: break
                                    var contentLength = 0
                                    var contentEncoding: String? = null
                                    while (true) {
                                        val h = readLine(input) ?: break
                                        if (h.isEmpty()) break
                                        val colon = h.indexOf(':')
                                        if (colon > 0) {
                                            val k = h.substring(0, colon).trim().lowercase()
                                            val v = h.substring(colon + 1).trim()
                                            when (k) {
                                                "content-length" -> contentLength = v.toInt()
                                                "content-encoding" -> contentEncoding = v
                                            }
                                        }
                                    }
                                    val wireBody = ByteArray(contentLength)
                                    readFull(input, wireBody)
                                    val rawBody = if (contentEncoding.equals("gzip", ignoreCase = true)) {
                                        GZIPInputStream(ByteArrayInputStream(wireBody)).use { it.readBytes() }
                                    } else {
                                        wireBody
                                    }
                                    val mLen = ByteBuffer.wrap(rawBody, 0, 4).order(ByteOrder.BIG_ENDIAN).int
                                    val manifest = FlashManifest.fromJson(String(rawBody, 4, mLen, StandardCharsets.UTF_8))
                                    val dex = rawBody.copyOfRange(4 + mLen, rawBody.size)
                                    captured.add(CapturedDeploy(contentEncoding, contentLength, manifest, dex))

                                    val respJson = DeployResult(
                                        status = DeployStatus.APPLIED,
                                        message = "OK ${reqLine.substringAfter(' ').substringBefore(' ')}",
                                        generationId = manifest.generationId,
                                        sha256 = manifest.sha256,
                                        reloadTimeMs = 45L,
                                        dexWriteMs = 6L,
                                        classLoaderMs = 12L,
                                        scanMs = 15L,
                                        swapMs = 9L,
                                        notifyMs = 3L,
                                    ).toJson()
                                    val respBytes = respJson.toByteArray(StandardCharsets.UTF_8)
                                    val headers = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${respBytes.size}\r\nConnection: close\r\n\r\n"
                                    output.write(headers.toByteArray(StandardCharsets.US_ASCII))
                                    output.write(respBytes)
                                    output.flush()
                                    break
                                }
                                else -> {
                                    output.write("FAIL".toByteArray(StandardCharsets.US_ASCII))
                                    writeLenString(output, "unexpected $cmd")
                                    break
                                }
                            }
                        }
                    }
                }
            }
        }

        try {
            val proto = AdbProtocol(host = "127.0.0.1", port = adbPort)
            val client = FlashTransportClient(proto, serverPort = 18345)

            // 180 KB realistic compressible payload (> 64 KB stream buffer & > 4 KB gzip threshold)
            val largeDex = ByteArray(180 * 1024) { i -> ((i / 17) and 0x7F).toByte() }
            val smallDex = ByteArray(512) { i -> (i and 0xFF).toByte() }

            val largeManifest = FlashManifest(
                generationId = "gen-large",
                sha256 = FlashConstants.sha256Hex(largeDex),
                dexSizeBytes = largeDex.size.toLong(),
                classCount = 154,
                buildTimestampMs = 1234L,
                hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
            )
            val smallManifest = FlashManifest(
                generationId = "gen-small",
                sha256 = FlashConstants.sha256Hex(smallDex),
                dexSizeBytes = smallDex.size.toLong(),
                classCount = 2,
                buildTimestampMs = 1235L,
                hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
            )

            val usbDevice = AdbDevice("de55d91bca8a7af5", "device", TransportType.USB, model = "Control_Hub_v1_0")
            val wifiDevice = AdbDevice("192.168.43.1:5555", "device", TransportType.WIFI, model = "Control_Hub_v1_0")

            // 1. USB + large payload -> raw zero-copy streaming (NO gzip)
            val usbRes = client.deployDirect(usbDevice, largeManifest, largeDex)
            assertEquals(DeployStatus.APPLIED, usbRes.status)
            assertEquals(45L, usbRes.reloadTimeMs)
            assertEquals(6L, usbRes.dexWriteMs)
            assertEquals(12L, usbRes.classLoaderMs)
            assertEquals(15L, usbRes.scanMs)
            assertEquals(9L, usbRes.swapMs)
            assertEquals(3L, usbRes.notifyMs)

            val capUsb = captured[0]
            assertNull(capUsb.contentEncoding)
            assertArrayEquals(largeDex, capUsb.dexBytes)
            assertEquals(largeManifest.sha256, capUsb.manifest.sha256)
            assertEquals(
                4 + largeManifest.toJson().toByteArray(StandardCharsets.UTF_8).size + largeDex.size,
                capUsb.contentLength,
            )

            // 2. Wi-Fi + large payload -> auto gzip enabled, wire bytes dramatically smaller
            val wifiRes = client.deployDirect(wifiDevice, largeManifest, largeDex)
            assertEquals(DeployStatus.APPLIED, wifiRes.status)
            val capWifi = captured[1]
            assertEquals("gzip", capWifi.contentEncoding)
            assertTrue(
                capWifi.contentLength < largeDex.size / 4,
                "Expected gzip wire payload (${capWifi.contentLength}) to be much smaller than raw (${largeDex.size})",
            )
            assertArrayEquals(largeDex, capWifi.dexBytes)
            assertEquals(largeManifest.sha256, capWifi.manifest.sha256)

            // 3. Wi-Fi + small payload (<= 4KB) -> auto gzip NOT enabled
            client.deployDirect(wifiDevice, smallManifest, smallDex)
            val capWifiSmall = captured[2]
            assertNull(capWifiSmall.contentEncoding)
            assertArrayEquals(smallDex, capWifiSmall.dexBytes)

            // 4. Explicit compress = true on USB -> gzip forced
            client.deployDirect(usbDevice, smallManifest, smallDex, compress = true)
            val capUsbForced = captured[3]
            assertEquals("gzip", capUsbForced.contentEncoding)
            assertArrayEquals(smallDex, capUsbForced.dexBytes)

            // 5. Explicit compress = false on Wi-Fi large payload -> raw forced
            client.deployDirect(wifiDevice, largeManifest, largeDex, compress = false)
            val capWifiForcedRaw = captured[4]
            assertNull(capWifiForcedRaw.contentEncoding)
            assertArrayEquals(largeDex, capWifiForcedRaw.dexBytes)
        } finally {
            server.close()
            serverThread.interrupt()
        }
    }

    @Test
    fun `FlashServerUnreachableException distinguishes unreachable hub server from offline device and runtime HTTP errors`() {
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val adbPort = server.localPort
        val serverThread = thread(isDaemon = true) {
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    client.use { sock ->
                        val input = BufferedInputStream(sock.getInputStream())
                        val output = BufferedOutputStream(sock.getOutputStream())
                        var transportSerial: String? = null
                        while (true) {
                            val lenBuf = ByteArray(4)
                            if (readFull(input, lenBuf) < 4) break
                            val len = String(lenBuf, StandardCharsets.US_ASCII).toInt(16)
                            val cmdBytes = ByteArray(len)
                            if (readFull(input, cmdBytes) < len) break
                            val cmd = String(cmdBytes, StandardCharsets.UTF_8)

                            when {
                                cmd == "host:transport:offline-hub" -> {
                                    output.write("FAIL".toByteArray(StandardCharsets.US_ASCII))
                                    writeLenString(output, "device offline")
                                    break
                                }
                                cmd.startsWith("host:transport:") -> {
                                    transportSerial = cmd.removePrefix("host:transport:")
                                    writeOkay(output)
                                }
                                cmd == "tcp:18345" && transportSerial == "hub-rc-stopped" -> {
                                    // Simulates adbd returning FAIL closed when HotReloadServer is not listening
                                    output.write("FAIL".toByteArray(StandardCharsets.US_ASCII))
                                    writeLenString(output, "closed")
                                    break
                                }
                                cmd == "tcp:18345" && transportSerial == "hub-immediate-eof" -> {
                                    // Simulates adbd accepting tcp:port and immediately closing stream
                                    writeOkay(output)
                                    break
                                }
                                cmd == "tcp:18345" && transportSerial == "hub-runtime-error" -> {
                                    writeOkay(output)
                                    val reqLine = readLine(input) ?: break
                                    var cl = 0
                                    while (true) {
                                        val h = readLine(input) ?: break
                                        if (h.isEmpty()) break
                                        if (h.lowercase().startsWith("content-length:")) {
                                            cl = h.substringAfter(':').trim().toInt()
                                        }
                                    }
                                    if (cl > 0) readFull(input, ByteArray(cl))
                                    val errJson = DeployResult(
                                        status = DeployStatus.ERROR,
                                        message = "Dex verify failed on $reqLine",
                                    ).toJson()
                                    val errBytes = errJson.toByteArray(StandardCharsets.UTF_8)
                                    val hdr = "HTTP/1.1 500 Internal Server Error\r\nContent-Type: application/json\r\nContent-Length: ${errBytes.size}\r\nConnection: close\r\n\r\n"
                                    output.write(hdr.toByteArray(StandardCharsets.US_ASCII))
                                    output.write(errBytes)
                                    output.flush()
                                    break
                                }
                                else -> {
                                    output.write("FAIL".toByteArray(StandardCharsets.US_ASCII))
                                    writeLenString(output, "unknown $cmd")
                                    break
                                }
                            }
                        }
                    }
                }
            }
        }

        try {
            val proto = AdbProtocol(host = "127.0.0.1", port = adbPort)
            val client = FlashTransportClient(proto, serverPort = 18345)
            val payload = "dex-bytes".toByteArray()
            val manifest = FlashManifest(
                generationId = "gen-err-test",
                sha256 = FlashConstants.sha256Hex(payload),
                dexSizeBytes = payload.size.toLong(),
                classCount = 1,
                buildTimestampMs = 1L,
                hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
            )

            // 1. adbd returns FAIL closed on tcp:18345 -> FlashServerUnreachableException
            val ex1 = assertThrows(FlashServerUnreachableException::class.java) {
                client.deployDirect(AdbDevice("hub-rc-stopped", "device", TransportType.USB), manifest, payload)
            }
            assertEquals("hub-rc-stopped", ex1.serial)
            assertEquals(18345, ex1.serverPort)
            assertThrows(FlashServerUnreachableException::class.java) {
                client.getStatus("hub-rc-stopped")
            }
            assertThrows(FlashServerUnreachableException::class.java) {
                client.clear("hub-rc-stopped")
            }
            assertFalse(client.ping("hub-rc-stopped"))

            // 2. adbd returns OKAY then immediately EOFs -> FlashServerUnreachableException
            val ex2 = assertThrows(FlashServerUnreachableException::class.java) {
                client.deployDirect(AdbDevice("hub-immediate-eof", "device", TransportType.USB), manifest, payload)
            }
            assertEquals("hub-immediate-eof", ex2.serial)

            // 3. Offline device (host:transport fails) -> AdbProtocolException, NOT FlashServerUnreachableException
            val ex3 = assertThrows(AdbProtocolException::class.java) {
                client.deployDirect(AdbDevice("offline-hub", "device", TransportType.USB), manifest, payload)
            }
            assertNotEquals(FlashServerUnreachableException::class.java, ex3.javaClass)

            // 4. Server reachable but returns HTTP 500 DeployResult(ERROR) -> returns ERROR without throwing
            val errRes = client.deployDirect(AdbDevice("hub-runtime-error", "device", TransportType.USB), manifest, payload)
            assertEquals(DeployStatus.ERROR, errRes.status)
            assertTrue(errRes.message.contains("Dex verify failed"))
        } finally {
            server.close()
            serverThread.interrupt()
        }
    }

    @Test
    fun `ConnectionManager resolves uniquely identified Control Hub without any pm path shell calls`() {
        val shellCommands = CopyOnWriteArrayList<String>()
        val deviceListBody = AtomicReference(
            """
            emulator-5554          device product:sdk_gphone64 model:Pixel_6 device:emu64x transport_id:1
            phone-usb-123          device usb:1-2 product:flame model:Pixel_4 device:flame transport_id:2
            de55d91bca8a7af5       device usb:1-5.3 product:ch_v1_box model:Control_Hub_v1_0 device:rk3328_box transport_id:3
            """.trimIndent() + "\n"
        )

        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val adbPort = server.localPort
        val serverThread = thread(isDaemon = true) {
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    client.use { sock ->
                        val input = BufferedInputStream(sock.getInputStream())
                        val output = BufferedOutputStream(sock.getOutputStream())
                        while (true) {
                            val lenBuf = ByteArray(4)
                            if (readFull(input, lenBuf) < 4) break
                            val len = String(lenBuf, StandardCharsets.US_ASCII).toInt(16)
                            val cmdBytes = ByteArray(len)
                            if (readFull(input, cmdBytes) < len) break
                            val cmd = String(cmdBytes, StandardCharsets.UTF_8)
                            when {
                                cmd == "host:devices-l" -> {
                                    writeOkay(output)
                                    writeLenString(output, deviceListBody.get())
                                    break
                                }
                                cmd.startsWith("host:transport:") -> writeOkay(output)
                                cmd.startsWith("shell:") -> {
                                    val shellCmd = cmd.removePrefix("shell:")
                                    shellCommands.add(shellCmd)
                                    writeOkay(output)
                                    val reply = when {
                                        shellCmd.contains("pidof") -> "Starting: Intent { cmp=com.qualcomm.ftcrobotcontroller/... }\n"
                                        else -> ""
                                    }
                                    output.write(reply.toByteArray(StandardCharsets.UTF_8))
                                    output.flush()
                                    break
                                }
                                else -> {
                                    output.write("FAIL".toByteArray(StandardCharsets.US_ASCII))
                                    writeLenString(output, "unknown $cmd")
                                    break
                                }
                            }
                        }
                    }
                }
            }
        }

        try {
            val proto = AdbProtocol(host = "127.0.0.1", port = adbPort)
            val mgr = ConnectionManager(proto)

            // 1. Multiple USB devices + Control Hub -> selects Control Hub with 0 shell calls
            val hub = mgr.resolveTarget(ConnectionConfig(mode = ConnectionMode.AUTO, adbPort = adbPort))
            assertEquals("de55d91bca8a7af5", hub.serial)
            assertTrue(shellCommands.isEmpty(), "Expected 0 shell calls, got: $shellCommands")

            // 2. USB emulator + Wi-Fi Control Hub -> prefers Wi-Fi Control Hub with 0 shell calls
            deviceListBody.set(
                """
                emulator-5554          device product:sdk_gphone64 model:Pixel_6 device:emu64x transport_id:1
                192.168.43.1:5555      device product:ch_v1_box model:Control_Hub_v1_0 device:rk3328_box transport_id:2
                """.trimIndent() + "\n"
            )
            val wifiHub = mgr.resolveTarget(ConnectionConfig(mode = ConnectionMode.AUTO, adbPort = adbPort))
            assertEquals("192.168.43.1:5555", wifiHub.serial)
            assertEquals(TransportType.WIFI, wifiHub.transport)
            assertTrue(shellCommands.isEmpty(), "Expected 0 shell calls, got: $shellCommands")

            // 3. USB emulator + single physical RC phone -> selects physical phone with 0 shell calls
            deviceListBody.set(
                """
                emulator-5554          device product:sdk_gphone64 model:Pixel_6 device:emu64x transport_id:1
                moto-g-rc-001          device usb:1-3 product:cedric model:Moto_G5 device:cedric transport_id:2
                """.trimIndent() + "\n"
            )
            val phone = mgr.resolveTarget(ConnectionConfig(mode = ConnectionMode.AUTO, adbPort = adbPort))
            assertEquals("moto-g-rc-001", phone.serial)
            assertTrue(shellCommands.isEmpty(), "Expected 0 shell calls, got: $shellCommands")

            // 4. ensureRobotControllerRunning performs a single fast shell call without pm path,
            //    launching PermissionValidatorWrapper first with fallback to FtcRobotControllerActivity
            val launched = mgr.ensureRobotControllerRunning(hub)
            assertTrue(launched)
            assertEquals(1, shellCommands.size)
            val launchScript = shellCommands[0]
            assertFalse(launchScript.contains("pm path"))
            val wrapperIdx = launchScript.indexOf(ConnectionManager.ROBOT_CONTROLLER_LAUNCHER_ACTIVITY)
            val fallbackIdx = launchScript.indexOf(FlashConstants.ROBOT_CONTROLLER_ACTIVITY)
            assertTrue(wrapperIdx >= 0, "Expected PermissionValidatorWrapper in launch script: $launchScript")
            assertTrue(fallbackIdx > wrapperIdx, "Expected FtcRobotControllerActivity fallback after PermissionValidatorWrapper: $launchScript")
        } finally {
            server.close()
            serverThread.interrupt()
        }
    }

    private fun handleSync(
        input: BufferedInputStream,
        output: BufferedOutputStream,
        pushedOut: MutableList<Pair<String, ByteArray>>,
    ) {
        val dataBuf = ByteArrayOutputStream()
        var remotePath = ""
        while (true) {
            val idBuf = ByteArray(4)
            if (readFull(input, idBuf) < 4) return
            val id = String(idBuf, StandardCharsets.US_ASCII)
            val argBuf = ByteArray(4)
            if (readFull(input, argBuf) < 4) return
            val arg = ByteBuffer.wrap(argBuf).order(ByteOrder.LITTLE_ENDIAN).int
            when (id) {
                "SEND" -> {
                    val pathBytes = ByteArray(arg)
                    readFull(input, pathBytes)
                    remotePath = String(pathBytes, StandardCharsets.UTF_8).substringBefore(',')
                }
                "DATA" -> {
                    val chunk = ByteArray(arg)
                    readFull(input, chunk)
                    dataBuf.write(chunk)
                }
                "DONE" -> {
                    pushedOut.add(remotePath to dataBuf.toByteArray())
                    output.write("OKAY".toByteArray(StandardCharsets.US_ASCII))
                    output.write(ByteArray(4))
                    output.flush()
                }
                "QUIT" -> return
            }
        }
    }

    private fun handleMockFlashHttp(input: BufferedInputStream, output: BufferedOutputStream) {
        val reqLine = readLine(input) ?: return
        var contentLength = 0
        while (true) {
            val h = readLine(input) ?: break
            if (h.isEmpty()) break
            if (h.lowercase().startsWith("content-length:")) {
                contentLength = h.substringAfter(':').trim().toInt()
            }
        }
        val body = ByteArray(contentLength)
        if (contentLength > 0) readFull(input, body)

        val responseJson = when {
            reqLine.startsWith("GET /flash/ping") -> """{"ok":true}"""
            reqLine.startsWith("GET /flash/status") -> RuntimeStatus(
                hotLoaded = true,
                generationId = "gen-test",
                sha256 = "abc123",
            ).toJson()
            reqLine.startsWith("POST /flash/deploy") -> {
                val mLen = ByteBuffer.wrap(body, 0, 4).order(ByteOrder.BIG_ENDIAN).int
                val manifest = FlashManifest.fromJson(String(body, 4, mLen, StandardCharsets.UTF_8))
                DeployResult(
                    status = DeployStatus.APPLIED,
                    message = "Applied ${manifest.generationId}",
                    generationId = manifest.generationId,
                    sha256 = manifest.sha256,
                    reloadTimeMs = 42L,
                    opModes = listOf(OpModeInfo("MockTele", "Test", "TELEOP", "org.firstinspires.ftc.teamcode.MockTele")),
                ).toJson()
            }
            else -> """{"status":"ERROR","message":"unknown"}"""
        }

        val respBytes = responseJson.toByteArray(StandardCharsets.UTF_8)
        val headers = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${respBytes.size}\r\nConnection: close\r\n\r\n"
        output.write(headers.toByteArray(StandardCharsets.US_ASCII))
        output.write(respBytes)
        output.flush()
    }

    private fun writeOkay(output: BufferedOutputStream) {
        output.write("OKAY".toByteArray(StandardCharsets.US_ASCII))
        output.flush()
    }

    private fun writeLenString(output: BufferedOutputStream, value: String) {
        val b = value.toByteArray(StandardCharsets.UTF_8)
        output.write(String.format("%04x", b.size).toByteArray(StandardCharsets.US_ASCII))
        output.write(b)
        output.flush()
    }

    private fun readFull(input: BufferedInputStream, target: ByteArray): Int {
        var read = 0
        while (read < target.size) {
            val n = input.read(target, read, target.size - read)
            if (n < 0) break
            read += n
        }
        return read
    }

    private fun readLine(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream()
        var any = false
        while (true) {
            val b = input.read()
            if (b < 0) return if (any) baos.toString(StandardCharsets.US_ASCII) else null
            any = true
            if (b == '\n'.code) {
                val arr = baos.toByteArray()
                val len = if (arr.isNotEmpty() && arr.last() == '\r'.code.toByte()) arr.size - 1 else arr.size
                return String(arr, 0, len, StandardCharsets.US_ASCII)
            }
            baos.write(b)
        }
    }
}
