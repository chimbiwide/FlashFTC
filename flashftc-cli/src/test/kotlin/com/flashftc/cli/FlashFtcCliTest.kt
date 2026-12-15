package com.flashftc.cli

import com.flashftc.protocol.DeployResult
import com.flashftc.protocol.DeployStatus
import com.flashftc.protocol.RuntimeStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FlashFtcCliTest {
    @Test
    fun `parseFlags does not swallow positional argument after boolean flag`() {
        val parsed = parseFlags(listOf("--force", "--compress", "--no-toast", "--iterations", "20", "build/payload.dex"))
        assertEquals("true", parsed.flags["force"])
        assertEquals("true", parsed.flags["compress"])
        assertEquals("true", parsed.flags["no-toast"])
        assertEquals("20", parsed.flags["iterations"])
        assertEquals(listOf("build/payload.dex"), parsed.positionals)
    }

    @Test
    fun `computeLatencyStats computes accurate min p50 p95 max and avg`() {
        val stats = computeLatencyStats(doubleArrayOf(10.0, 2.0, 8.0, 4.0, 6.0, 12.0, 14.0, 16.0, 18.0, 20.0))
        assertEquals(2.0, stats.minMs, 1e-6)
        assertEquals(11.0, stats.p50Ms, 1e-6)
        assertEquals(20.0, stats.p95Ms, 1e-6)
        assertEquals(20.0, stats.maxMs, 1e-6)
        assertEquals(11.0, stats.avgMs, 1e-6)
    }

    @Test
    fun `formatOnHubTimingLine formats granular breakdown when present`() {
        val res = DeployResult(
            status = DeployStatus.APPLIED,
            message = "Applied",
            reloadTimeMs = 45L,
            dexWriteMs = 6L,
            classLoaderMs = 12L,
            scanMs = 15L,
            swapMs = 9L,
            notifyMs = 3L,
        )
        val line = formatOnHubTimingLine(res, roundTripMs = 60L)
        assertNotNull(line)
        assertTrue(line!!.contains("on-hub 45ms"))
        assertTrue(line.contains("dexWrite=6ms"))
        assertTrue(line.contains("classLoader=12ms"))
        assertTrue(line.contains("scan=15ms"))
        assertTrue(line.contains("swap=9ms"))
        assertTrue(line.contains("notify=3ms"))
        assertTrue(line.contains("transport 15ms"))
    }

    @Test
    fun `formatOnHubTimingLine returns null when all timings are zero`() {
        val res = DeployResult(status = DeployStatus.UNCHANGED, message = "Unchanged")
        assertNull(formatOnHubTimingLine(res, roundTripMs = 12L))
        assertNull(formatDashboardRefreshSummary(res))
    }

    @Test
    fun `formatOnHubTimingLine and formatDashboardRefreshSummary include dashboard telemetry when present`() {
        val res = DeployResult(
            status = DeployStatus.APPLIED,
            message = "Applied",
            reloadTimeMs = 45L,
            dexWriteMs = 6L,
            classLoaderMs = 12L,
            scanMs = 15L,
            swapMs = 5L,
            notifyMs = 3L,
            dashboardRefreshMs = 4L,
            refreshedDashboards = listOf("Panels(3)", "Pedro(4)", "FtcDashboard(2)"),
        )
        assertEquals(
            "dash 4ms [Panels(3), Pedro(4), FtcDashboard(2)]",
            formatDashboardRefreshSummary(res),
        )
        val line = formatOnHubTimingLine(res, roundTripMs = 60L)
        assertNotNull(line)
        assertTrue(line!!.contains("dash=4ms"))
        assertTrue(line.contains("dash 4ms [Panels(3), Pedro(4), FtcDashboard(2)]"))
    }

    @Test
    fun `formatStatusWarningLine formats activeWarning in plain ASCII and omits when clear`() {
        val withWarning = RuntimeStatus(
            hotLoaded = true,
            activeWarning = "FlashFTC hot-load error: Unsupported Content-Encoding: br",
        )
        val formatted = formatStatusWarningLine(withWarning)
        assertEquals("Warning:      FlashFTC hot-load error: Unsupported Content-Encoding: br", formatted)
        assertTrue(formatted!!.all { it.code in 0x20..0x7E }, "Expected plain ASCII output, got: $formatted")

        assertNull(formatStatusWarningLine(RuntimeStatus(hotLoaded = false, activeWarning = null)))
        assertNull(formatStatusWarningLine(RuntimeStatus(hotLoaded = false, activeWarning = "   ")))
    }
}
