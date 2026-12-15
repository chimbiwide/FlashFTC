package com.flashftc.daemon

import com.flashftc.adb.AdbDevice
import com.flashftc.adb.ConnectionConfig
import com.flashftc.adb.TransportType
import com.flashftc.protocol.DeployResult
import com.flashftc.protocol.DeployStatus
import com.flashftc.protocol.FlashManifest
import com.flashftc.protocol.MiniJson
import com.flashftc.protocol.RuntimeStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class DaemonServerIpcTest {
    private class StubTransport : DeployTransport {
        val device = AdbDevice("ipc-usb-1", "device", TransportType.USB, model = "Control_Hub")
        var activeGen: String? = null
        var activeSha: String? = null
        var activeDepth: Int = 0
        var clearCalls: Int = 0
        var lastForceStop: Boolean = false
        var lastToast: Boolean = true
        var baseApkFingerprint: String? = null

        override fun resolveDevice(config: ConnectionConfig): AdbDevice = device

        override fun getStatus(device: AdbDevice, config: ConnectionConfig): RuntimeStatus =
            RuntimeStatus(
                hotLoaded = activeGen != null,
                generationId = activeGen,
                sha256 = activeSha,
                baseApkFingerprint = baseApkFingerprint,
                deltaDepth = activeDepth,
            )

        override fun deploy(
            device: AdbDevice,
            config: ConnectionConfig,
            manifest: FlashManifest,
            dexBytes: ByteArray,
            fullPayloadProvider: () -> Pair<FlashManifest, ByteArray>,
            forceStop: Boolean,
            forceReload: Boolean,
            compress: Boolean?,
            autoLaunchRobotController: Boolean,
            toast: Boolean,
        ): TransportDeployOutcome {
            lastForceStop = forceStop
            lastToast = toast
            activeGen = manifest.generationId
            activeSha = manifest.sha256
            activeDepth = manifest.deltaDepth
            val res = DeployResult(
                status = DeployStatus.APPLIED,
                message = "Applied via IPC stub",
                generationId = manifest.generationId,
                sha256 = manifest.sha256,
                reloadTimeMs = 15L,
                deltaDepth = manifest.deltaDepth,
                dashboardRefreshMs = 3L,
                refreshedDashboards = listOf("Panels(2)", "Pedro(4)"),
            )
            return TransportDeployOutcome(
                result = res,
                appliedManifest = manifest,
                wireDexBytes = dexBytes.size,
                usedDelta = manifest.isDelta,
                deltaFallback = false,
                usedGzip = false,
            )
        }

        override fun clear(device: AdbDevice, config: ConnectionConfig, toast: Boolean): DeployResult {
            clearCalls++
            lastToast = toast
            activeGen = null
            activeSha = null
            activeDepth = 0
            return DeployResult(status = DeployStatus.CLEARED, message = "Cleared via IPC stub")
        }
    }

    private fun sendUnix(socketPath: Path, vararg requests: String): List<Map<String, Any?>> {
        SocketChannel.open(StandardProtocolFamily.UNIX).use { ch ->
            ch.connect(UnixDomainSocketAddress.of(socketPath))
            val out = Channels.newOutputStream(ch)
            val reader = BufferedReader(InputStreamReader(Channels.newInputStream(ch), StandardCharsets.UTF_8))
            val responses = ArrayList<Map<String, Any?>>(requests.size)
            for (req in requests) {
                out.write((req + "\n").toByteArray(StandardCharsets.UTF_8))
                out.flush()
                val line = reader.readLine()
                    ?: throw AssertionError("Unexpected EOF from flashd for request: $req")
                responses.add(MiniJson.parseObject(line))
            }
            return responses
        }
    }

    @Test
    fun `unix domain socket IPC handles ping, status, deploy, delta, clear, invalidate, duplicate check, and stop`(
        @TempDir tmp: File,
    ) {
        val homeDir = File(tmp, "flash-home")
        val sockPath = homeDir.toPath().resolve("flashd.sock")
        val stateFile = File(homeDir, "flashd.json")
        val transport = StubTransport()

        val server = DaemonServer(
            config = DaemonConfig(
                homeDir = homeDir,
                socketPath = sockPath,
                stateFile = stateFile,
                tcpPort = 0,
                enableUnixSocket = true,
                idleTimeoutMs = 60_000L,
            ),
            transport = transport,
        )
        server.start()

        try {
            assertTrue(Files.exists(sockPath), "Unix socket file must exist")
            assertTrue(stateFile.isFile, "flashd.json state file must exist")

            val stateJson = MiniJson.parseObject(stateFile.readText(Charsets.UTF_8))
            assertEquals(ProcessHandle.current().pid(), (stateJson["pid"] as Number).toLong())
            assertEquals(sockPath.toAbsolutePath().toString(), stateJson["socketPath"])
            assertEquals(DaemonConfig.DAEMON_VERSION, stateJson["version"])

            // Duplicate start on same live socket must fail cleanly with DaemonAlreadyRunningException
            val duplicate = DaemonServer(
                config = DaemonConfig(homeDir = homeDir, socketPath = sockPath, stateFile = stateFile),
                transport = transport,
            )
            assertThrows(DaemonAlreadyRunningException::class.java) { duplicate.start() }

            // Multiple sequential requests over ONE persistent Unix socket connection
            val multi = sendUnix(
                sockPath,
                """{"cmd":"ping"}""",
                """{"cmd":"status","projectDir":""}""",
                """{"cmd":"deploy","projectDir":"/nonexistent/ftc/project"}""",
                """{"cmd":"unknown_cmd"}""",
            )
            assertEquals(true, multi[0]["ok"])
            assertEquals("ping", multi[0]["cmd"])
            assertEquals(ProcessHandle.current().pid(), (multi[0]["pid"] as Number).toLong())

            assertEquals(true, multi[1]["ok"])
            assertEquals("status", multi[1]["cmd"])

            assertEquals(false, multi[2]["ok"])
            assertEquals("SPEC_MISSING", multi[2]["errorCode"])

            assertEquals(false, multi[3]["ok"])
            assertEquals("BAD_REQUEST", multi[3]["errorCode"])

            // Create minimal FTC project + project-spec.json and deploy full -> edit -> delta over Unix socket!
            val repoRoot = File(tmp, "MyFtcRepo")
            val teamCode = File(repoRoot, "TeamCode")
            val srcRoot = File(teamCode, "src/main/java")
            val pkgDir = File(srcRoot, "org/firstinspires/ftc/teamcode").apply { mkdirs() }
            val ktFile = File(pkgDir, "AutoDrive.kt").apply {
                writeText(
                    """
                    package org.firstinspires.ftc.teamcode
                    class AutoDrive { fun power(): Int = 1 }
                    """.trimIndent()
                )
            }
            File(pkgDir, "Other.kt").apply {
                writeText(
                    """
                    package org.firstinspires.ftc.teamcode
                    class Other { fun tag(): String = "ok" }
                    """.trimIndent()
                )
            }
            val payloadDir = File(teamCode, "build/intermediates/flashftc").apply { mkdirs() }
            val spec = ProjectSpec(
                rootProjectDir = repoRoot.absolutePath,
                projectDir = teamCode.absolutePath,
                kotlinSourceDirs = listOf(srcRoot.absolutePath),
                javaSourceDirs = listOf(srcRoot.absolutePath),
                kotlinClassesDir = File(teamCode, "build/tmp/kotlin-classes/debug").absolutePath,
                javaClassesDir = File(teamCode, "build/intermediates/javac/debug/classes").absolutePath,
                dexCacheDir = File(payloadDir, "dex-cache").absolutePath,
                payloadDir = payloadDir.absolutePath,
                hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
                forceStopActiveOpMode = true,
            )
            File(payloadDir, "project-spec.json").writeText(spec.toJson(), Charsets.UTF_8)

            // Pass repoRoot (parent of TeamCode/) to verify automatic TeamCode/ spec discovery!
            // Also send `"forceStop": false` (matching native CLI default when --force-stop is omitted)
            // and verify project-spec.json's `forceStopActiveOpMode = true` is preserved!
            val deployReq = MiniJson.encodeObject(
                linkedMapOf(
                    "cmd" to "deploy",
                    "projectDir" to repoRoot.absolutePath,
                    "specPath" to "",
                    "mode" to "AUTO",
                    "serial" to "",
                    "wifiHost" to "",
                    "wifiPort" to 0,
                    "serverPort" to 0,
                    "forceFull" to false,
                    "forceStop" to false,
                    "forceReload" to false,
                    "compress" to "AUTO",
                )
            )
            val d1 = sendUnix(sockPath, deployReq).first()
            assertEquals(true, d1["ok"], "IPC full deploy failed: $d1")
            assertEquals("APPLIED", d1["status"])
            assertEquals(false, d1["isDelta"])
            assertTrue(transport.lastForceStop, "forceStop=false in request must preserve spec forceStopActiveOpMode=true")
            assertTrue(transport.lastToast, "toast omitted in request must preserve spec notifyDriverStation=true")
            assertEquals(emptyList<String>(), d1["warnings"])
            assertTrue((d1["dexBytes"] as Number).toInt() > 0)
            assertTrue(d1["deployResult"] is Map<*, *>)
            assertEquals(3L, (d1["dashboardRefreshMs"] as Number).toLong())
            assertEquals(listOf("Panels(2)", "Pedro(4)"), d1["refreshedDashboards"])
            @Suppress("UNCHECKED_CAST")
            val dr1 = d1["deployResult"] as Map<String, Any?>
            assertEquals(3L, (dr1["dashboardRefreshMs"] as Number).toLong())
            assertEquals(listOf("Panels(2)", "Pedro(4)"), dr1["refreshedDashboards"])

            // Edit AutoDrive.kt body with explicit toast=false + base-APK manifest drift over IPC!
            transport.baseApkFingerprint = "ipc-base-fp-1"
            val manifestFile = File(teamCode, "src/main/AndroidManifest.xml").apply {
                parentFile.mkdirs()
                writeText("""<manifest package="org.firstinspires.ftc.teamcode"/>""")
            }
            ktFile.writeText(
                """
                package org.firstinspires.ftc.teamcode
                class AutoDrive { fun power(): Int = 99 }
                """.trimIndent()
            )
            val silentDeployReq = MiniJson.encodeObject(
                linkedMapOf(
                    "cmd" to "deploy",
                    "projectDir" to repoRoot.absolutePath,
                    "specPath" to "",
                    "mode" to "AUTO",
                    "serial" to "",
                    "wifiHost" to "",
                    "wifiPort" to 0,
                    "serverPort" to 0,
                    "forceFull" to false,
                    "forceStop" to false,
                    "forceReload" to false,
                    "compress" to "AUTO",
                    "toast" to false,
                )
            )
            val d2 = sendUnix(sockPath, silentDeployReq).first()
            assertEquals(true, d2["ok"], "IPC delta deploy failed: $d2")
            assertEquals("APPLIED", d2["status"])
            assertEquals(true, d2["isDelta"])
            assertEquals(1L, (d2["deltaDepth"] as Number).toLong())
            assertEquals("incremental-kt", d2["compileStrategy"])
            assertFalse(transport.lastToast, "toast=false over IPC must propagate to transport")
            assertEquals(emptyList<String>(), d2["warnings"])

            // Mutate AndroidManifest.xml -> next IPC deploy returns populated warnings list!
            manifestFile.writeText("""<manifest package="org.firstinspires.ftc.teamcode"><application/></manifest>""")
            val d3 = sendUnix(sockPath, deployReq).first()
            assertEquals(true, d3["ok"], "IPC drift deploy failed: $d3")
            @Suppress("UNCHECKED_CAST")
            val warnings = d3["warnings"] as List<String>
            assertTrue(
                warnings.any { it.contains("AndroidManifest.xml") },
                "IPC response must include drift warning, got: $warnings",
            )

            // Status now reports 1 active session with deltaDepth = 1
            val st = sendUnix(sockPath, """{"cmd":"status","projectDir":""}""").first()
            @Suppress("UNCHECKED_CAST")
            val sessList = st["sessions"] as List<Map<String, Any?>>
            assertEquals(1, sessList.size)
            assertEquals(1L, (sessList[0]["deltaDepth"] as Number).toLong())
            assertTrue((sessList[0]["activeGenerationId"] as String).isNotBlank())

            // Invalidate + clear commands
            val inv = sendUnix(sockPath, """{"cmd":"invalidate","projectDir":""}""").first()
            assertEquals(true, inv["ok"])

            val clr = sendUnix(sockPath, """{"cmd":"clear","projectDir":""}""").first()
            assertEquals(true, clr["ok"])
            assertEquals("CLEARED", clr["status"])
            assertEquals(1, transport.clearCalls)

            // Stop command gracefully shuts down daemon and cleans up socket + state file
            val stopResp = sendUnix(sockPath, """{"cmd":"stop"}""").first()
            assertEquals(true, stopResp["ok"])
            assertEquals("stop", stopResp["cmd"])

            server.awaitTermination()
            assertFalse(server.isRunning)
            assertFalse(Files.exists(sockPath), "Socket file must be cleaned up on shutdown")
            assertFalse(stateFile.exists(), "State file must be cleaned up on shutdown")
        } finally {
            server.stop()
        }
    }

    @Test
    fun `stale unix socket file is replaced cleanly and loopback TCP fallback + idle auto-shutdown work`(
        @TempDir tmp: File,
    ) {
        val homeDir = File(tmp, "stale-home").apply { mkdirs() }
        val sockPath = homeDir.toPath().resolve("flashd.sock")
        // Create a stale dead file at flashd.sock (simulating crashed prior daemon)
        Files.writeString(sockPath, "stale")

        val unixServer = DaemonServer(
            config = DaemonConfig(
                homeDir = homeDir,
                socketPath = sockPath,
                stateFile = File(homeDir, "flashd.json"),
                tcpPort = 0,
                enableUnixSocket = true,
                idleTimeoutMs = 60_000L,
            ),
            transport = StubTransport(),
        )
        unixServer.start()
        try {
            val pong = sendUnix(sockPath, """{"cmd":"ping"}""").first()
            assertEquals(true, pong["ok"], "Daemon must replace stale Unix socket and respond to ping")
        } finally {
            unixServer.stop()
        }

        // Now verify loopback TCP fallback + idle auto-shutdown
        val tcpHome = File(tmp, "tcp-home").apply { mkdirs() }
        val tcpServer = DaemonServer(
            config = DaemonConfig(
                homeDir = tcpHome,
                socketPath = tcpHome.toPath().resolve("flashd.sock"),
                stateFile = File(tcpHome, "flashd.json"),
                tcpPort = 0,
                enableUnixSocket = false, // forces loopback TCP listener on ephemeral port
                idleTimeoutMs = 300L,
            ),
            transport = StubTransport(),
        )
        tcpServer.start()
        try {
            assertTrue(tcpServer.actualTcpPort > 0)
            SocketChannel.open(InetSocketAddress("127.0.0.1", tcpServer.actualTcpPort)).use { ch ->
                val out = Channels.newOutputStream(ch)
                val reader = BufferedReader(InputStreamReader(Channels.newInputStream(ch), StandardCharsets.UTF_8))
                out.write("{\"cmd\":\"ping\"}\n".toByteArray(StandardCharsets.UTF_8))
                out.flush()
                val pong = MiniJson.parseObject(reader.readLine())
                assertEquals(true, pong["ok"])
            }
            // Wait for idle auto-shutdown (300 ms timeout)
            tcpServer.awaitTermination()
            assertFalse(tcpServer.isRunning)
        } finally {
            tcpServer.stop()
        }
    }
}
