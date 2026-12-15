package com.flashftc.runtime

import com.flashftc.protocol.DeployResult
import com.flashftc.protocol.DeployStatus
import com.flashftc.protocol.FlashConstants
import com.flashftc.protocol.FlashManifest
import com.flashftc.protocol.RuntimeStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class DriverStationFeedbackTest {

    private class FakeWarningRegistrar : WarningSourceRegistrar {
        val registered = CopyOnWriteArrayList<DriverStationFeedback>()
        val unregisterCount = AtomicInteger(0)

        override fun register(feedback: DriverStationFeedback) {
            registered.add(feedback)
        }

        override fun unregister() {
            unregisterCount.incrementAndGet()
        }
    }

    @Test
    fun `formats applied queued and cleared toasts crisply including refreshed dashboards`() {
        assertEquals(
            "FlashFTC: loaded in 228ms (14 OpModes)",
            DriverStationFeedback.formatAppliedToast(228L, 14),
        )
        assertEquals(
            "FlashFTC: loaded in 190ms (1 OpMode)",
            DriverStationFeedback.formatAppliedToast(190L, 1),
        )
        assertEquals(
            "FlashFTC: loaded in 0ms (0 OpModes)",
            DriverStationFeedback.formatAppliedToast(-5L, -2),
        )
        assertEquals(
            "FlashFTC: loaded in 235ms (14 OpModes) [Panels, Pedro]",
            DriverStationFeedback.formatAppliedToast(235L, 14, listOf("Panels", "Pedro")),
        )
        assertEquals(
            "FlashFTC: loaded in 240ms (14 OpModes) [Panels, Pedro]",
            DriverStationFeedback.formatAppliedToast(240L, 14, listOf("Panels(3)", "Pedro(1)")),
        )
        assertEquals(
            "FlashFTC: loaded in 215ms (14 OpModes) [FtcDashboard]",
            DriverStationFeedback.formatAppliedToast(
                215L,
                14,
                listOf("Panels(0)", "Pedro(0)", "FtcDashboard(2)", "FtcDashboard(1)", "  "),
            ),
        )
        assertEquals(
            "FlashFTC: loaded in 215ms (14 OpModes)",
            DriverStationFeedback.formatAppliedToast(215L, 14, listOf("Panels(0)", "Pedro(0)")),
        )
        assertEquals(
            "FlashFTC: update queued - stop OpMode to apply",
            DriverStationFeedback.formatQueuedToast(),
        )
        assertEquals(
            "FlashFTC: cleared - restored base APK",
            DriverStationFeedback.formatClearedToast(),
        )

        // Enforce strict plain ASCII (no emojis or non-ASCII symbols) in all outputs
        listOf(
            DriverStationFeedback.formatAppliedToast(48L, 12, listOf("Panels", "Pedro")),
            DriverStationFeedback.formatQueuedToast(),
            DriverStationFeedback.formatClearedToast(),
            DriverStationFeedback.formatErrorWarning("Bad DEX magic"),
        ).forEach { output ->
            assertTrue(output.all { it.code in 0x20..0x7E }, "Expected pure ASCII output, got: $output")
        }
    }

    @Test
    fun `formats concise single-line error warning banners without double prefix`() {
        assertEquals(
            "FlashFTC hot-load error: Hot-load failed: NoSuchMethodError",
            DriverStationFeedback.formatErrorWarning(
                "\n  Hot-load failed: NoSuchMethodError  \n\tat org.firstinspires.ftc.teamcode.BadOpMode.run(BadOpMode.kt:12)",
            ),
        )
        assertEquals(
            "FlashFTC hot-load error: Unknown error",
            DriverStationFeedback.formatErrorWarning("   \n  "),
        )
        assertEquals(
            "FlashFTC hot-load error: Unknown error",
            DriverStationFeedback.formatErrorWarning(null),
        )
        assertEquals(
            "FlashFTC hot-load error: Invalid manifest JSON",
            DriverStationFeedback.formatErrorWarning("FlashFTC hot-load error: Invalid manifest JSON"),
        )

        val longError = "X".repeat(250)
        val formatted = DriverStationFeedback.formatErrorWarning(longError)
        assertTrue(formatted.startsWith("FlashFTC hot-load error: "))
        assertTrue(formatted.endsWith("..."))
        assertTrue(formatted.length <= "FlashFTC hot-load error: ".length + 160)
    }

    @Test
    fun `global warning registers on startup sets on error auto-clears on recovery and unregisters on shutdown`() {
        val registrar = FakeWarningRegistrar()
        val deliveredToasts = CopyOnWriteArrayList<String>()
        val appliedLatch = CountDownLatch(1)
        val clearedLatch = CountDownLatch(1)

        val feedback = DriverStationFeedback(
            manifestToastEnabled = true,
            toastDispatcher = { msg ->
                deliveredToasts.add(msg)
                if (msg.contains("loaded in")) appliedLatch.countDown()
                if (msg.contains("cleared")) clearedLatch.countDown()
            },
            warningRegistrar = registrar,
            logInfo = {},
            logWarn = { _, _ -> },
        )

        try {
            assertEquals(1, registrar.registered.size)
            assertSame(feedback, registrar.registered.single())
            assertNull(feedback.currentWarning())
            assertNull(feedback.currentGlobalWarning())
            assertFalse(feedback.shouldTriggerWarningSound())

            // Error sets Driver Station global warning banner
            feedback.notifyError("DEX SHA-256 mismatch\ndetails")
            assertEquals("FlashFTC hot-load error: DEX SHA-256 mismatch", feedback.currentWarning())
            assertEquals("FlashFTC hot-load error: DEX SHA-256 mismatch", feedback.currentGlobalWarning())

            // Suppression nesting hides & restores warning cleanly while currentWarning() remains readable
            feedback.suppressGlobalWarning(true)
            feedback.suppressGlobalWarning(true)
            assertNull(feedback.currentGlobalWarning())
            assertEquals("FlashFTC hot-load error: DEX SHA-256 mismatch", feedback.currentWarning())
            feedback.suppressGlobalWarning(false)
            assertNull(feedback.currentGlobalWarning())
            feedback.suppressGlobalWarning(false)
            assertEquals("FlashFTC hot-load error: DEX SHA-256 mismatch", feedback.currentGlobalWarning())
            feedback.suppressGlobalWarning(false) // floor at 0
            assertEquals("FlashFTC hot-load error: DEX SHA-256 mismatch", feedback.currentGlobalWarning())

            // Applied auto-clears warning & sends toast
            feedback.notifyApplied(reloadMs = 210L, opModeCount = 12, refreshedDashboards = listOf("Panels(2)"))
            assertNull(feedback.currentWarning())
            assertNull(feedback.currentGlobalWarning())
            assertTrue(appliedLatch.await(3, TimeUnit.SECONDS))
            assertEquals("FlashFTC: loaded in 210ms (12 OpModes) [Panels]", deliveredToasts.last())

            // Unchanged also auto-clears warning without sending another toast
            feedback.notifyError("Transient dex load error")
            assertEquals("FlashFTC hot-load error: Transient dex load error", feedback.currentWarning())
            assertEquals("FlashFTC hot-load error: Transient dex load error", feedback.currentGlobalWarning())
            val toastCountBeforeUnchanged = deliveredToasts.size
            feedback.notifyUnchanged()
            assertNull(feedback.currentWarning())
            assertNull(feedback.currentGlobalWarning())

            // Clear also auto-clears warning & sends cleared toast
            feedback.notifyError("Another error")
            assertEquals("FlashFTC hot-load error: Another error", feedback.currentWarning())
            assertEquals("FlashFTC hot-load error: Another error", feedback.currentGlobalWarning())
            feedback.notifyCleared()
            assertNull(feedback.currentWarning())
            assertNull(feedback.currentGlobalWarning())
            assertTrue(clearedLatch.await(3, TimeUnit.SECONDS))
            assertEquals(toastCountBeforeUnchanged + 1, deliveredToasts.size)
            assertEquals("FlashFTC: cleared - restored base APK", deliveredToasts.last())

            // Direct GlobalWarningSource set/clear contract
            feedback.setGlobalWarning("Custom warning")
            assertEquals("Custom warning", feedback.currentWarning())
            assertEquals("Custom warning", feedback.currentGlobalWarning())
            feedback.clearGlobalWarning()
            assertNull(feedback.currentWarning())
            assertNull(feedback.currentGlobalWarning())

            // Shutdown clears warning and unregisters cleanly (idempotent)
            feedback.notifyError("Pending error before shutdown")
            assertEquals("FlashFTC hot-load error: Pending error before shutdown", feedback.currentWarning())
            assertEquals("FlashFTC hot-load error: Pending error before shutdown", feedback.currentGlobalWarning())
            feedback.shutdown()
            feedback.shutdown()
            assertNull(feedback.currentWarning())
            assertNull(feedback.currentGlobalWarning())
            assertEquals(1, registrar.unregisterCount.get())

            // Post-shutdown calls are safely ignored
            feedback.notifyError("Late error")
            assertNull(feedback.currentWarning())
            assertNull(feedback.currentGlobalWarning())
        } finally {
            feedback.shutdown()
        }
    }

    @Test
    fun `toast dispatch is strictly async on daemon thread coalesces bursts and survives dispatcher exceptions`() {
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val finalDelivered = CountDownLatch(1)
        val threadNameRef = AtomicReference<String?>(null)
        val isDaemonRef = AtomicReference<Boolean?>(null)
        val delivered = CopyOnWriteArrayList<String>()
        val callCount = AtomicInteger(0)

        val feedback = DriverStationFeedback(
            manifestToastEnabled = true,
            toastDispatcher = { msg ->
                val n = callCount.incrementAndGet()
                threadNameRef.set(Thread.currentThread().name)
                isDaemonRef.set(Thread.currentThread().isDaemon)
                if (n == 1) {
                    firstEntered.countDown()
                    assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                    // Simulate an exception (e.g., no DS connected / SDK error) on first dispatch
                    throw IllegalStateException("No Driver Station connected")
                }
                delivered.add(msg)
                if (msg.contains("500ms")) {
                    finalDelivered.countDown()
                }
            },
            warningRegistrar = FakeWarningRegistrar(),
            logInfo = {},
            logWarn = { _, _ -> },
        )

        try {
            val t0 = System.nanoTime()
            feedback.notifyApplied(reloadMs = 100L, opModeCount = 10)
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            assertTrue(elapsedMs < 100L, "notifyApplied must return immediately without blocking (took ${elapsedMs}ms)")

            assertTrue(firstEntered.await(3, TimeUnit.SECONDS), "First async toast should start on background thread")

            // Enqueue a burst of 4 rapid updates while the first toast is blocked
            feedback.notifyApplied(reloadMs = 200L, opModeCount = 10)
            feedback.notifyQueued()
            feedback.notifyApplied(reloadMs = 400L, opModeCount = 11)
            feedback.notifyApplied(reloadMs = 500L, opModeCount = 12, refreshedDashboards = listOf("Pedro(1)"))

            // Release the blocked first toast (which throws); coalesced final toast must still run!
            releaseFirst.countDown()
            assertTrue(finalDelivered.await(3, TimeUnit.SECONDS), "Latest coalesced toast should still dispatch")

            assertEquals(DriverStationFeedback.EXECUTOR_THREAD_NAME, threadNameRef.get())
            assertEquals(true, isDaemonRef.get())
            assertEquals(
                listOf("FlashFTC: loaded in 500ms (12 OpModes) [Pedro]"),
                delivered.toList(),
                "Intermediate burst toasts should coalesce to only the latest toast",
            )
        } finally {
            releaseFirst.countDown()
            feedback.shutdown()
        }
    }

    @Test
    fun `manifest and per-request toast suppression mute toasts while preserving error banner`() {
        val manifestDisabledToasts = CopyOnWriteArrayList<String>()
        val manifestDisabledFeedback = DriverStationFeedback(
            manifestToastEnabled = false,
            toastDispatcher = { manifestDisabledToasts.add(it) },
            warningRegistrar = FakeWarningRegistrar(),
            logInfo = {},
            logWarn = { _, _ -> },
        )
        try {
            manifestDisabledFeedback.notifyError("Boom")
            assertEquals("FlashFTC hot-load error: Boom", manifestDisabledFeedback.currentGlobalWarning())
            manifestDisabledFeedback.notifyApplied(reloadMs = 120L, opModeCount = 5, showToast = true)
            assertNull(manifestDisabledFeedback.currentGlobalWarning())
            manifestDisabledFeedback.notifyQueued(showToast = true)
            manifestDisabledFeedback.notifyCleared(showToast = true)
            // Wait briefly to confirm nothing dispatches asynchronously
            Thread.sleep(100)
            assertTrue(manifestDisabledToasts.isEmpty())
        } finally {
            manifestDisabledFeedback.shutdown()
        }

        val perRequestToasts = CopyOnWriteArrayList<String>()
        val sentinelLatch = CountDownLatch(1)
        val enabledFeedback = DriverStationFeedback(
            manifestToastEnabled = true,
            toastDispatcher = {
                perRequestToasts.add(it)
                if (it.contains("333ms")) sentinelLatch.countDown()
            },
            warningRegistrar = FakeWarningRegistrar(),
            logInfo = {},
            logWarn = { _, _ -> },
        )
        try {
            enabledFeedback.notifyError("Broken dex")
            assertEquals("FlashFTC hot-load error: Broken dex", enabledFeedback.currentGlobalWarning())
            enabledFeedback.notifyApplied(reloadMs = 111L, opModeCount = 4, showToast = false)
            assertNull(enabledFeedback.currentGlobalWarning())
            enabledFeedback.notifyQueued(showToast = false)
            enabledFeedback.notifyCleared(showToast = false)
            // Send one enabled sentinel toast to flush the single-thread queue deterministically
            enabledFeedback.notifyApplied(reloadMs = 333L, opModeCount = 6, showToast = true)
            assertTrue(sentinelLatch.await(3, TimeUnit.SECONDS))
            assertEquals(listOf("FlashFTC: loaded in 333ms (6 OpModes)"), perRequestToasts.toList())
        } finally {
            enabledFeedback.shutdown()
        }
    }

    @Test
    fun `HotReloadServer parses toast query parameter and reports malformed deploy errors to feedback`() {
        val deployShowToastFlags = CopyOnWriteArrayList<Boolean>()
        val clearShowToastFlags = CopyOnWriteArrayList<Boolean>()
        val deliveredToasts = CopyOnWriteArrayList<String>()
        val clearedToastLatch = CountDownLatch(1)

        val feedback = DriverStationFeedback(
            manifestToastEnabled = true,
            toastDispatcher = { msg ->
                deliveredToasts.add(msg)
                if (msg.contains("cleared")) clearedToastLatch.countDown()
            },
            warningRegistrar = FakeWarningRegistrar(),
            logInfo = {},
            logWarn = { _, _ -> },
        )

        val handler = object : HotReloadRequestHandler {
            override fun getStatus(): RuntimeStatus = RuntimeStatus(
                hotLoaded = false,
                generationId = null,
                sha256 = null,
                pendingGenerationId = null,
                activeOpMode = null,
                opModeRunning = false,
                eventLoopBound = true,
                uptimeMs = 10L,
                baseApkUpdateTimeMs = 10L,
                loadedOpModes = emptyList(),
                activeWarning = feedback.currentWarning(),
            )

            override fun handleIncomingDeploy(
                manifest: FlashManifest,
                dexBytes: ByteArray,
                forceStop: Boolean,
                forceReload: Boolean,
            ): DeployResult = handleIncomingDeploy(manifest, dexBytes, forceStop, forceReload, showToast = true)

            override fun handleIncomingDeploy(
                manifest: FlashManifest,
                dexBytes: ByteArray,
                forceStop: Boolean,
                forceReload: Boolean,
                showToast: Boolean,
            ): DeployResult {
                deployShowToastFlags.add(showToast)
                feedback.notifyApplied(reloadMs = 99L, opModeCount = 3, showToast = showToast)
                return DeployResult(
                    status = DeployStatus.APPLIED,
                    message = "ok",
                    generationId = manifest.generationId,
                    sha256 = manifest.sha256,
                )
            }

            override fun clearHotLoad(): DeployResult = clearHotLoad(showToast = true)

            override fun clearHotLoad(showToast: Boolean): DeployResult {
                clearShowToastFlags.add(showToast)
                feedback.notifyCleared(showToast = showToast)
                return DeployResult(status = DeployStatus.CLEARED, message = "cleared")
            }

            override fun onDeployError(message: String) {
                feedback.notifyError(message)
            }

            override fun inspectRegisteredOpModeJson(opModeName: String?): String = """{"found":false}"""
        }

        val server = HotReloadServer(
            port = 0,
            handler = handler,
            logInfo = {},
            logWarn = { _, _ -> },
            logError = { _, _ -> },
        )
        server.start()
        try {
            val port = server.boundPort
            val dexBytes = "fake-dex-bytes".toByteArray(StandardCharsets.UTF_8)
            val manifest = FlashManifest(
                generationId = "gen-toast-1",
                sha256 = FlashConstants.sha256Hex(dexBytes),
                dexSizeBytes = dexBytes.size.toLong(),
                classCount = 1,
                buildTimestampMs = 1L,
                hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
            )
            val validBody = frameDeployPayload(manifest.toJson(), dexBytes)

            // 1. Default deploy (no ?toast param) -> showToast = true
            val r1 = sendHttpPost(port, "/flash/deploy", validBody)
            assertEquals(200, r1.statusCode)

            // 2. ?toast=false -> showToast = false
            val r2 = sendHttpPost(port, "/flash/deploy?toast=false&force=true", validBody)
            assertEquals(200, r2.statusCode)

            // 3. ?toast=FALSE -> showToast = false
            val r3 = sendHttpPost(port, "/flash/deploy?toast=FALSE", validBody)
            assertEquals(200, r3.statusCode)

            // 4. ?toast=0 -> showToast = false
            val r4 = sendHttpPost(port, "/flash/deploy?toast=0", validBody)
            assertEquals(200, r4.statusCode)

            // 5. ?toast=true -> showToast = true
            val r5 = sendHttpPost(port, "/flash/deploy?toast=true", validBody)
            assertEquals(200, r5.statusCode)

            assertEquals(listOf(true, false, false, false, true), deployShowToastFlags.toList())

            // 6. Malformed manifest deploy -> HTTP 500 + Driver Station warning banner set & exposed on /flash/status!
            val badBody = frameDeployPayload("{not-valid-json", dexBytes)
            val badResp = sendHttpPost(port, "/flash/deploy", badBody)
            assertEquals(500, badResp.statusCode)
            assertTrue(
                feedback.currentWarning()?.startsWith("FlashFTC hot-load error:") == true,
                "Bad manifest deploy should set Driver Station warning, got: ${feedback.currentWarning()}",
            )
            val statusWithWarn = RuntimeStatus.fromJson(sendHttpGet(port, "/flash/status").body)
            assertEquals(feedback.currentWarning(), statusWithWarn.activeWarning)

            // 7. POST /flash/clear?toast=false -> clears warning banner with showToast = false & clears /flash/status
            val c1 = sendHttpPost(port, "/flash/clear?toast=false", ByteArray(0))
            assertEquals(200, c1.statusCode)
            assertNull(feedback.currentWarning())
            assertNull(feedback.currentGlobalWarning())
            val statusAfterClear = RuntimeStatus.fromJson(sendHttpGet(port, "/flash/status").body)
            assertNull(statusAfterClear.activeWarning)

            // 8. POST /flash/clear (default) -> showToast = true
            val c2 = sendHttpPost(port, "/flash/clear", ByteArray(0))
            assertEquals(200, c2.statusCode)
            assertEquals(listOf(false, true), clearShowToastFlags.toList())

            assertTrue(clearedToastLatch.await(3, TimeUnit.SECONDS))
            assertTrue(deliveredToasts.any { it == "FlashFTC: cleared - restored base APK" })
        } finally {
            server.stop()
            feedback.shutdown()
        }
    }

    private data class SimpleHttpResponse(val statusCode: Int, val body: String)

    private fun frameDeployPayload(manifestJson: String, dexBytes: ByteArray): ByteArray {
        val manifestBytes = manifestJson.toByteArray(StandardCharsets.UTF_8)
        val out = ByteArrayOutputStream(4 + manifestBytes.size + dexBytes.size)
        val len = manifestBytes.size
        out.write((len ushr 24) and 0xFF)
        out.write((len ushr 16) and 0xFF)
        out.write((len ushr 8) and 0xFF)
        out.write(len and 0xFF)
        out.write(manifestBytes)
        out.write(dexBytes)
        return out.toByteArray()
    }

    private fun sendHttpGet(port: Int, target: String): SimpleHttpResponse {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5_000
            val out = BufferedOutputStream(socket.getOutputStream())
            val req = buildString {
                append("GET $target HTTP/1.1\r\n")
                append("Host: 127.0.0.1:$port\r\n")
                append("Connection: close\r\n")
                append("\r\n")
            }
            out.write(req.toByteArray(StandardCharsets.US_ASCII))
            out.flush()

            val input = BufferedInputStream(socket.getInputStream())
            val raw = input.readBytes().toString(StandardCharsets.UTF_8)
            val headerEnd = raw.indexOf("\r\n\r\n")
            val headers = if (headerEnd >= 0) raw.substring(0, headerEnd) else raw
            val responseBody = if (headerEnd >= 0) raw.substring(headerEnd + 4) else ""
            val statusCode = headers.lineSequence().first().split(' ')[1].toInt()
            return SimpleHttpResponse(statusCode, responseBody)
        }
    }

    private fun sendHttpPost(port: Int, target: String, body: ByteArray): SimpleHttpResponse {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5_000
            val out = BufferedOutputStream(socket.getOutputStream())
            val req = buildString {
                append("POST $target HTTP/1.1\r\n")
                append("Host: 127.0.0.1:$port\r\n")
                append("Content-Length: ${body.size}\r\n")
                append("Connection: close\r\n")
                append("\r\n")
            }
            out.write(req.toByteArray(StandardCharsets.US_ASCII))
            if (body.isNotEmpty()) out.write(body)
            out.flush()

            val input = BufferedInputStream(socket.getInputStream())
            val raw = input.readBytes().toString(StandardCharsets.UTF_8)
            val headerEnd = raw.indexOf("\r\n\r\n")
            val headers = if (headerEnd >= 0) raw.substring(0, headerEnd) else raw
            val responseBody = if (headerEnd >= 0) raw.substring(headerEnd + 4) else ""
            val statusCode = headers.lineSequence().first().split(' ')[1].toInt()
            return SimpleHttpResponse(statusCode, responseBody)
        }
    }
}
