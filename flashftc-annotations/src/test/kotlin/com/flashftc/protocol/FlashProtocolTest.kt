package com.flashftc.protocol

import org.junit.jupiter.api.Assertions.assertEquals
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
