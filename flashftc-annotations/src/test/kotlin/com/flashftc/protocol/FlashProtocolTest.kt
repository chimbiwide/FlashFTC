package com.flashftc.protocol

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class FlashProtocolTest {
    @Test
    fun `manifest json round-trip preserves all fields`() {
        val original = FlashManifest(
            generationId = "gen-1234-abcdef12",
            sha256 = FlashConstants.sha256Hex("hello dex".toByteArray()),
            dexSizeBytes = 142_500L,
            classCount = 87,
            buildTimestampMs = 1_765_000_000_000L,
            hotReloadPackages = listOf("org.firstinspires.ftc.teamcode", "com.example.extra"),
            pinnedClasses = listOf("org.firstinspires.ftc.teamcode.game.PoseStorage"),
            pinnedPackages = listOf("org.firstinspires.ftc.teamcode.pinned"),
            sourceModule = ":TeamCode",
        )

        val json = original.toJson()
        val parsed = FlashManifest.fromJson(json)
        assertEquals(original, parsed)
        assertFalse(parsed.isDelta)
        assertNull(parsed.deltaBaseGenerationId)
        assertNull(parsed.deltaBaseSha256)
        assertEquals(0, parsed.deltaDepth)
        assertEquals(0, parsed.deltaClassCount)
    }

    @Test
    fun `delta manifest and DELTA_BASE_MISMATCH round-trip and preserve legacy backward compatibility`() {
        val deltaManifest = FlashManifest(
            generationId = "gen-delta-2",
            sha256 = FlashConstants.sha256Hex("delta dex bytes".toByteArray()),
            dexSizeBytes = 6_412L,
            classCount = 154,
            buildTimestampMs = 1_765_000_005_000L,
            hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
            pinnedClasses = listOf("org.firstinspires.ftc.teamcode.game.PoseStorage"),
            opModeClasses = listOf("org.firstinspires.ftc.teamcode.teleOp.QualTeleRed"),
            preIndexed = true,
            deltaBaseGenerationId = "gen-delta-1",
            deltaBaseSha256 = "0123456789abcdef",
            deltaDepth = 2,
            deltaClassCount = 3,
        )

        val json = deltaManifest.toJson()
        val parsed = FlashManifest.fromJson(json)
        assertEquals(deltaManifest, parsed)
        assertTrue(parsed.isDelta)
        assertEquals("gen-delta-1", parsed.deltaBaseGenerationId)
        assertEquals("0123456789abcdef", parsed.deltaBaseSha256)
        assertEquals(2, parsed.deltaDepth)
        assertEquals(3, parsed.deltaClassCount)

        // Legacy manifest JSON without any delta fields must parse cleanly with safe defaults
        val legacyJson = """{"protocolVersion":1,"generationId":"legacy","sha256":"abcd","dexSizeBytes":128,"classCount":4,"buildTimestampMs":1,"hotReloadPackages":["org.firstinspires.ftc.teamcode"]}"""
        val parsedLegacy = FlashManifest.fromJson(legacyJson)
        assertFalse(parsedLegacy.isDelta)
        assertNull(parsedLegacy.deltaBaseGenerationId)
        assertNull(parsedLegacy.deltaBaseSha256)
        assertEquals(0, parsedLegacy.deltaDepth)
        assertEquals(0, parsedLegacy.deltaClassCount)

        // Blank deltaBaseGenerationId / deltaBaseSha256 normalize cleanly to null
        val blankDeltaJson = """{"protocolVersion":1,"generationId":"g1","sha256":"abcd","dexSizeBytes":128,"classCount":4,"buildTimestampMs":1,"hotReloadPackages":["org.firstinspires.ftc.teamcode"],"deltaBaseGenerationId":"","deltaBaseSha256":"   ","deltaDepth":0,"deltaClassCount":0}"""
        val parsedBlank = FlashManifest.fromJson(blankDeltaJson)
        assertFalse(parsedBlank.isDelta)
        assertNull(parsedBlank.deltaBaseGenerationId)
        assertNull(parsedBlank.deltaBaseSha256)

        // DELTA_BASE_MISMATCH DeployResult round-trip
        val mismatch = DeployResult(
            status = DeployStatus.DELTA_BASE_MISMATCH,
            message = "Active generation gen-0 does not match deltaBaseGenerationId gen-9",
            generationId = "gen-0",
            sha256 = "base0sha",
            deltaDepth = 0,
        )
        val parsedMismatch = DeployResult.fromJson(mismatch.toJson())
        assertEquals(mismatch, parsedMismatch)
        assertEquals(DeployStatus.DELTA_BASE_MISMATCH, parsedMismatch.status)

        // RuntimeStatus deltaDepth round-trip + legacy omission
        val status = RuntimeStatus(
            hotLoaded = true,
            generationId = "gen-delta-2",
            sha256 = deltaManifest.sha256,
            deltaDepth = 2,
        )
        assertEquals(status, RuntimeStatus.fromJson(status.toJson()))
        val legacyStatus = RuntimeStatus.fromJson("""{"hotLoaded":false}""")
        assertEquals(0, legacyStatus.deltaDepth)
    }

    @Test
    fun `deploy result round-trip handles special characters and opmodes`() {
        val original = DeployResult(
            status = DeployStatus.APPLIED,
            message = "Applied \"gen-1\"\nwith\t2 OpModes\\ok",
            generationId = "gen-1",
            sha256 = "deadbeef",
            reloadTimeMs = 84L,
            opModes = listOf(
                OpModeInfo("Qual TeleOp Red", "BioBuzz", "TELEOP", "org.firstinspires.ftc.teamcode.teleOp.QualTeleRed", null),
                OpModeInfo("Qual Auto Red", "BioBuzz", "AUTONOMOUS", "org.firstinspires.ftc.teamcode.auto.QualAutoRed", "Qual TeleOp Red"),
            ),
            activeOpMode = "\$Stop\$Robot\$",
            errorDetails = null,
        )

        val parsed = DeployResult.fromJson(original.toJson())
        assertEquals(original, parsed)
    }

    @Test
    fun `runtime status round-trip preserves opmode list`() {
        val status = RuntimeStatus(
            hotLoaded = true,
            generationId = "gen-99",
            sha256 = "0123456789abcdef",
            pendingGenerationId = null,
            activeOpMode = "Qual TeleOp Red",
            opModeRunning = true,
            eventLoopBound = true,
            uptimeMs = 12345L,
            baseApkUpdateTimeMs = 999999L,
            loadedOpModes = listOf(
                OpModeInfo("Test TeleOp", "default", "TELEOP", "org.firstinspires.ftc.teamcode.teleOp.TestTele")
            ),
            lastError = null,
        )

        assertEquals(status, RuntimeStatus.fromJson(status.toJson()))
    }

    @Test
    fun `ecosystem dashboard fields round-trip cleanly and stay 100 percent backward-compatible`() {
        val manifest = FlashManifest(
            generationId = "gen-eco-1",
            sha256 = FlashConstants.sha256Hex("eco dex".toByteArray()),
            dexSizeBytes = 12_345L,
            classCount = 154,
            buildTimestampMs = 1_765_000_010_000L,
            hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
            opModeClasses = listOf("org.firstinspires.ftc.teamcode.teleOp.QualTeleRed"),
            preIndexed = true,
            panelsConfigClasses = listOf(
                "org.firstinspires.ftc.teamcode.RobotConstants",
                "org.firstinspires.ftc.teamcode.ShooterConfig",
            ),
            pedroTunerClasses = listOf(
                "org.firstinspires.ftc.teamcode.pedro.Tuning",
            ),
            ftcDashboardConfigClasses = listOf(
                "org.firstinspires.ftc.teamcode.DriveConstants",
                "org.firstinspires.ftc.teamcode.teleOp.QualTeleRed",
            ),
        )
        val parsedManifest = FlashManifest.fromJson(manifest.toJson())
        assertEquals(manifest, parsedManifest)
        assertEquals(
            listOf("org.firstinspires.ftc.teamcode.RobotConstants", "org.firstinspires.ftc.teamcode.ShooterConfig"),
            parsedManifest.panelsConfigClasses,
        )
        assertEquals(listOf("org.firstinspires.ftc.teamcode.pedro.Tuning"), parsedManifest.pedroTunerClasses)
        assertEquals(
            listOf("org.firstinspires.ftc.teamcode.DriveConstants", "org.firstinspires.ftc.teamcode.teleOp.QualTeleRed"),
            parsedManifest.ftcDashboardConfigClasses,
        )

        // Legacy manifest JSON without ecosystem dashboard fields parses with emptyList defaults
        val legacyManifest = FlashManifest.fromJson(
            """{"protocolVersion":1,"generationId":"legacy","sha256":"abcd","dexSizeBytes":128,"classCount":4,"buildTimestampMs":1,"hotReloadPackages":["org.firstinspires.ftc.teamcode"]}"""
        )
        assertTrue(legacyManifest.panelsConfigClasses.isEmpty())
        assertTrue(legacyManifest.pedroTunerClasses.isEmpty())
        assertTrue(legacyManifest.ftcDashboardConfigClasses.isEmpty())

        val result = DeployResult(
            status = DeployStatus.APPLIED,
            message = "Applied with dashboards",
            generationId = "gen-eco-1",
            sha256 = manifest.sha256,
            reloadTimeMs = 42L,
            dashboardRefreshMs = 4L,
            refreshedDashboards = listOf("Panels(2)", "Pedro(1)", "FtcDashboard(2)"),
        )
        val parsedResult = DeployResult.fromJson(result.toJson())
        assertEquals(result, parsedResult)
        assertEquals(4L, parsedResult.dashboardRefreshMs)
        assertEquals(listOf("Panels(2)", "Pedro(1)", "FtcDashboard(2)"), parsedResult.refreshedDashboards)

        // Legacy DeployResult JSON without dashboard fields parses cleanly with 0L / emptyList defaults
        val legacyResult = DeployResult.fromJson("""{"status":"APPLIED","message":"ok","reloadTimeMs":30,"opModes":[]}""")
        assertEquals(0L, legacyResult.dashboardRefreshMs)
        assertTrue(legacyResult.refreshedDashboards.isEmpty())

        val status = RuntimeStatus(
            hotLoaded = true,
            generationId = "gen-eco-1",
            sha256 = manifest.sha256,
            detectedDashboards = listOf("Panels", "Pedro", "FtcDashboard"),
        )
        val parsedStatus = RuntimeStatus.fromJson(status.toJson())
        assertEquals(status, parsedStatus)
        assertEquals(listOf("Panels", "Pedro", "FtcDashboard"), parsedStatus.detectedDashboards)

        // Legacy RuntimeStatus JSON without detectedDashboards parses cleanly with emptyList default
        val legacyStatus = RuntimeStatus.fromJson("""{"hotLoaded":false}""")
        assertTrue(legacyStatus.detectedDashboards.isEmpty())
    }

    @Test
    fun `activeWarning and pedroTunerUnchanged round-trip cleanly and stay backward compatible`() {
        val statusWithWarning = RuntimeStatus(
            hotLoaded = true,
            generationId = "gen-warn-1",
            sha256 = "abcdef012345",
            lastError = "Unsupported Content-Encoding: br",
            activeWarning = "FlashFTC hot-load error: Unsupported Content-Encoding: br",
            detectedDashboards = listOf("Panels", "Pedro"),
        )
        val statusJson = statusWithWarning.toJson()
        assertTrue(statusJson.contains("\"activeWarning\":\"FlashFTC hot-load error: Unsupported Content-Encoding: br\""))
        val parsedWarning = RuntimeStatus.fromJson(statusJson)
        assertEquals(statusWithWarning, parsedWarning)
        assertEquals("FlashFTC hot-load error: Unsupported Content-Encoding: br", parsedWarning.activeWarning)

        val statusClear = RuntimeStatus(hotLoaded = false, activeWarning = null)
        val clearJson = statusClear.toJson()
        assertTrue(clearJson.contains("\"activeWarning\":null"))
        assertNull(RuntimeStatus.fromJson(clearJson).activeWarning)

        // Legacy hub status JSON omitting activeWarning or sending blank string normalizes cleanly to null
        assertNull(RuntimeStatus.fromJson("""{"hotLoaded":true,"generationId":"old-hub"}""").activeWarning)
        assertNull(RuntimeStatus.fromJson("""{"hotLoaded":true,"activeWarning":""}""").activeWarning)
        assertNull(RuntimeStatus.fromJson("""{"hotLoaded":true,"activeWarning":"   "}""").activeWarning)

        // FlashManifest pedroTunerUnchanged round-trip and legacy default (false)
        val deltaManifest = FlashManifest(
            generationId = "gen-delta-pedro-skip",
            sha256 = "deadbeef",
            dexSizeBytes = 2048L,
            classCount = 20,
            buildTimestampMs = 1_765_000_020_000L,
            hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
            deltaBaseGenerationId = "gen-base-0",
            deltaBaseSha256 = "01234567",
            deltaDepth = 1,
            deltaClassCount = 1,
            pedroTunerClasses = listOf("org.firstinspires.ftc.teamcode.pedro.Tuning"),
            pedroTunerUnchanged = true,
        )
        val parsedDelta = FlashManifest.fromJson(deltaManifest.toJson())
        assertEquals(deltaManifest, parsedDelta)
        assertTrue(parsedDelta.pedroTunerUnchanged)

        val legacyManifest = FlashManifest.fromJson(
            """{"protocolVersion":1,"generationId":"legacy","sha256":"abcd","dexSizeBytes":128,"classCount":4,"buildTimestampMs":1,"hotReloadPackages":["org.firstinspires.ftc.teamcode"]}"""
        )
        assertFalse(legacyManifest.pedroTunerUnchanged)
    }

    @Test
    fun `dex class name reader parses single dex and multi-dex zip`() {
        val dex1 = buildMinimalDex(
            listOf(
                "Lorg/firstinspires/ftc/teamcode/teleOp/QualTeleRed;",
                "Lorg/firstinspires/ftc/teamcode/RobotConstants;",
            )
        )
        assertEquals(
            listOf(
                "org.firstinspires.ftc.teamcode.teleOp.QualTeleRed",
                "org.firstinspires.ftc.teamcode.RobotConstants",
            ),
            DexClassNameReader.readClassNames(dex1),
        )

        val dex2 = buildMinimalDex(listOf("Lorg/firstinspires/ftc/teamcode/auto/QualAutoRed;"))
        val zipBytes = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("classes.dex"))
                zos.write(dex1)
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("classes2.dex"))
                zos.write(dex2)
                zos.closeEntry()
            }
            baos.toByteArray()
        }

        val all = DexClassNameReader.readClassNames(zipBytes)
        assertEquals(3, all.size)
        assertTrue("org.firstinspires.ftc.teamcode.auto.QualAutoRed" in all)
    }

    @Test
    fun `dex reader rejects invalid magic`() {
        assertThrows(IllegalArgumentException::class.java) {
            DexClassNameReader.readClassNames(ByteArray(128))
        }
    }

    private fun buildMinimalDex(descriptors: List<String>): ByteArray {
        val count = descriptors.size
        val headerSize = 112
        val stringIdsOff = headerSize
        val typeIdsOff = stringIdsOff + count * 4
        val classDefsOff = typeIdsOff + count * 4
        val stringDataStart = classDefsOff + count * 32

        val stringData = ByteArrayOutputStream()
        val stringOffsets = IntArray(count)
        for (i in 0 until count) {
            stringOffsets[i] = stringDataStart + stringData.size()
            val utf8 = descriptors[i].toByteArray(StandardCharsets.UTF_8)
            // Write ULEB128 length
            var len = descriptors[i].length
            while (len >= 0x80) {
                stringData.write((len and 0x7F) or 0x80)
                len = len ushr 7
            }
            stringData.write(len)
            stringData.write(utf8)
            stringData.write(0)
        }

        val totalSize = stringDataStart + stringData.size()
        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("dex\n035\u0000".toByteArray(StandardCharsets.US_ASCII))
        buf.putInt(32, totalSize)
        buf.putInt(36, headerSize)
        buf.putInt(40, 0x12345678)
        buf.putInt(56, count)
        buf.putInt(60, stringIdsOff)
        buf.putInt(64, count)
        buf.putInt(68, typeIdsOff)
        buf.putInt(96, count)
        buf.putInt(100, classDefsOff)

        for (i in 0 until count) {
            buf.putInt(stringIdsOff + i * 4, stringOffsets[i])
            buf.putInt(typeIdsOff + i * 4, i)
            buf.putInt(classDefsOff + i * 32, i)
        }
        buf.position(stringDataStart)
        buf.put(stringData.toByteArray())
        return buf.array()
    }
}
