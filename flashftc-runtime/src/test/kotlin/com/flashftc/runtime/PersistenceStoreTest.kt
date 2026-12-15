package com.flashftc.runtime

import com.flashftc.protocol.FlashConstants
import com.flashftc.protocol.FlashManifest
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class PersistenceStoreTest {
    private fun sampleManifest(dexBytes: ByteArray, genId: String = "gen-1"): FlashManifest =
        FlashManifest(
            generationId = genId,
            sha256 = FlashConstants.sha256Hex(dexBytes),
            dexSizeBytes = dexBytes.size.toLong(),
            classCount = 12,
            buildTimestampMs = 1_797_285_000_000L,
            hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
        )

    @Test
    fun `persists and reloads bundle across reboots when base APK fingerprint is unchanged`(@TempDir tmp: File) {
        val storageRoot = File(tmp, "flashftc")
        val stagedDir = File(tmp, "staged")
        val identity = BaseApkIdentity(
            fingerprint = "aaaa1111bbbb2222",
            updateTimeMs = 1_797_285_000_000L,
            sourceDir = "/data/app/rc-1/base.apk",
        )
        val store = PersistenceStore(storageRoot, stagedDir, identityProvider = { identity })

        val dexBytes = "valid-hotload-dex-v1".toByteArray()
        val manifest = sampleManifest(dexBytes)
        store.save(manifest, dexBytes)

        val restored = store.loadIfValid()
        assertNotNull(restored)
        assertEquals("gen-1", restored!!.manifest.generationId)
        assertArrayEquals(dexBytes, restored.dexBytes)
        assertEquals("aaaa1111bbbb2222", restored.baseApkFingerprint)
    }

    @Test
    fun `wipes cached and staged bundles when new competition APK is installed even if hub clock resets to 1970`(@TempDir tmp: File) {
        val storageRoot = File(tmp, "flashftc")
        val stagedDir = File(tmp, "staged")
        val optDir = File(tmp, "opt").apply {
            mkdirs()
            File(this, "stale.odex").writeText("old")
        }

        // Practice session: clock is 2026-12-14
        var currentIdentity = BaseApkIdentity(
            fingerprint = "practice-apk-fp-1111",
            updateTimeMs = 1_797_285_000_000L,
            sourceDir = "/data/app/rc-1/base.apk",
        )
        val store = PersistenceStore(
            storageRoot = storageRoot,
            stagedDir = stagedDir,
            extraCleanupDirs = listOf(optDir),
            identityProvider = { currentIdentity },
        )

        val practiceDex = "practice-hotload-dex".toByteArray()
        store.save(sampleManifest(practiceDex, "gen-practice"), practiceDex)

        // Also leave a stale staged payload on sdcard
        stagedDir.mkdirs()
        File(stagedDir, "payload.dex").writeBytes(practiceDex)
        File(stagedDir, "manifest.json").writeText(sampleManifest(practiceDex, "gen-staged").toJson())

        // Competition day: Control Hub loses battery power, clock resets to 1970 (timestamp = 5000ms < 2026!),
        // and team flashes a brand-new competition APK via USB.
        currentIdentity = BaseApkIdentity(
            fingerprint = "competition-apk-fp-2222",
            updateTimeMs = 5_000L,
            sourceDir = "/data/app/rc-2/base.apk",
        )

        val restored = store.loadIfValid()
        assertNull(restored, "New competition APK MUST invalidate old hot-load even when clock jumps backward to 1970")
        assertFalse(File(storageRoot, "active").exists(), "Active cache directory must be wiped")
        assertFalse(stagedDir.exists(), "Staged sdcard directory must be wiped")
        assertFalse(optDir.exists(), "Optimized DEX cache directory must be wiped")
    }

    @Test
    fun `rejects and clears corrupt persisted DEX failing SHA-256 verification`(@TempDir tmp: File) {
        val storageRoot = File(tmp, "flashftc")
        val stagedDir = File(tmp, "staged")
        val identity = BaseApkIdentity(
            fingerprint = "same-fp-9999",
            updateTimeMs = 100_000L,
            sourceDir = "/data/app/rc-1/base.apk",
        )
        val store = PersistenceStore(storageRoot, stagedDir, identityProvider = { identity })

        val dexBytes = "original-bytes".toByteArray()
        store.save(sampleManifest(dexBytes), dexBytes)

        // Corrupt the DEX file on disk
        File(storageRoot, "active/payload.dex").writeBytes("corrupted-bytes".toByteArray())

        assertNull(store.loadIfValid())
        assertFalse(File(storageRoot, "active").exists())
    }

    @Test
    fun `fallback timestamp comparison uses strict inequality when fingerprint is unavailable`(@TempDir tmp: File) {
        val storageRoot = File(tmp, "flashftc")
        val stagedDir = File(tmp, "staged")
        var currentIdentity = BaseApkIdentity(
            fingerprint = null,
            updateTimeMs = 1_797_285_000_000L,
            sourceDir = "/data/app/rc-1/base.apk",
        )
        val store = PersistenceStore(storageRoot, stagedDir, identityProvider = { currentIdentity })

        val dexBytes = "dex-bytes".toByteArray()
        store.save(sampleManifest(dexBytes), dexBytes)

        // Clock jumped backward on reinstall
        currentIdentity = BaseApkIdentity(
            fingerprint = null,
            updateTimeMs = 12_345L,
            sourceDir = "/data/app/rc-1/base.apk",
        )
        assertTrue(store.reconcileWithBaseApk())
        assertNull(store.loadIfValid())
    }

    @Test
    fun `persists and restores ordered multi-DEX delta stack across reboots`(@TempDir tmp: File) {
        val storageRoot = File(tmp, "flashftc")
        val stagedDir = File(tmp, "staged")
        val identity = BaseApkIdentity("fp-delta-1", 1_797_285_000_000L, "/data/app/rc-1/base.apk")
        val store = PersistenceStore(storageRoot, stagedDir, identityProvider = { identity })

        val baseBytes = "base-full-dex-payload-v0".toByteArray()
        val delta1Bytes = "delta-1-hood-edit".toByteArray()
        val delta2Bytes = "delta-2-shooter-edit".toByteArray()

        // First save full base, then save a 3-layer delta stack [delta2, delta1, base]
        store.save(sampleManifest(baseBytes, "gen-0"), baseBytes)

        val delta2Manifest = FlashManifest(
            generationId = "gen-2",
            sha256 = FlashConstants.sha256Hex(delta2Bytes),
            dexSizeBytes = delta2Bytes.size.toLong(),
            classCount = 154,
            buildTimestampMs = 1_797_285_005_000L,
            hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
            opModeClasses = listOf("org.firstinspires.ftc.teamcode.HoodTest"),
            preIndexed = true,
            deltaBaseGenerationId = "gen-1",
            deltaBaseSha256 = FlashConstants.sha256Hex(delta1Bytes),
            deltaDepth = 2,
            deltaClassCount = 2,
        )
        val baseFile = File(tmp, "gen0_base.dex").apply {
            writeBytes(baseBytes)
            setReadOnly()
        }
        store.saveStack(
            delta2Manifest,
            listOf(
                DexLayerSource.FromBytes(delta2Bytes),
                DexLayerSource.FromBytes(delta1Bytes),
                DexLayerSource.FromFile(baseFile),
            ),
        )

        // Single-file payload.dex must be cleaned up when a delta stack is saved
        assertFalse(File(storageRoot, "active/payload.dex").exists())
        assertTrue(File(storageRoot, "active/stack.json").isFile)
        assertTrue(File(storageRoot, "active/stack/dex_0.dex").isFile)
        assertTrue(File(storageRoot, "active/stack/dex_1.dex").isFile)
        assertTrue(File(storageRoot, "active/stack/dex_2.dex").isFile)
        assertFalse(File(storageRoot, "active/stack.new").exists())
        assertFalse(File(storageRoot, "active/stack.old").exists())

        val restored = store.loadIfValid()
        assertNotNull(restored)
        assertEquals("gen-2", restored!!.manifest.generationId)
        assertEquals(2, restored.manifest.deltaDepth)
        assertEquals(3, restored.dexStackBytes.size)
        assertArrayEquals(delta2Bytes, restored.dexBytes)
        assertArrayEquals(delta2Bytes, restored.dexStackBytes[0])
        assertArrayEquals(delta1Bytes, restored.dexStackBytes[1])
        assertArrayEquals(baseBytes, restored.dexStackBytes[2])

        // Compaction back to a single full DEX removes stack/ and stack.json cleanly
        val fullBytes = "compacted-full-dex-v3".toByteArray()
        store.save(sampleManifest(fullBytes, "gen-3"), fullBytes)
        assertFalse(File(storageRoot, "active/stack.json").exists())
        assertFalse(File(storageRoot, "active/stack").exists())
        val restoredFull = store.loadIfValid()
        assertNotNull(restoredFull)
        assertEquals("gen-3", restoredFull!!.manifest.generationId)
        assertEquals(0, restoredFull.manifest.deltaDepth)
        assertEquals(1, restoredFull.dexStackBytes.size)
        assertArrayEquals(fullBytes, restoredFull.dexBytes)
    }

    @Test
    fun `ApkFingerprint change wipes delta stacks even when clock jumps backward to 1970`(@TempDir tmp: File) {
        val storageRoot = File(tmp, "flashftc")
        val stagedDir = File(tmp, "staged")
        val genDir = File(tmp, "generations").apply {
            mkdirs()
            File(this, "delta0.dex").writeText("d0")
        }
        var identity = BaseApkIdentity("practice-fp", 1_797_285_000_000L, "/data/app/rc-1/base.apk")
        val store = PersistenceStore(
            storageRoot = storageRoot,
            stagedDir = stagedDir,
            extraCleanupDirs = listOf(genDir),
            identityProvider = { identity },
        )

        val baseBytes = "base-dex".toByteArray()
        val deltaBytes = "delta-dex".toByteArray()
        val deltaManifest = sampleManifest(deltaBytes, "gen-delta-1").copy(
            deltaBaseGenerationId = "gen-0",
            deltaBaseSha256 = FlashConstants.sha256Hex(baseBytes),
            deltaDepth = 1,
            deltaClassCount = 1,
        )
        store.saveStack(
            deltaManifest,
            listOf(DexLayerSource.FromBytes(deltaBytes), DexLayerSource.FromBytes(baseBytes)),
        )
        assertTrue(File(storageRoot, "active/stack/dex_0.dex").isFile)

        // New competition APK installed with clock reset to 1970
        identity = BaseApkIdentity("competition-fp", 4_000L, "/data/app/rc-2/base.apk")
        assertNull(store.loadIfValid())
        assertFalse(File(storageRoot, "active").exists())
        assertFalse(genDir.exists())
    }

    @Test
    fun `rejects and clears delta stack when any layer is corrupted, missing, or has unsafe path`(@TempDir tmp: File) {
        val storageRoot = File(tmp, "flashftc")
        val stagedDir = File(tmp, "staged")
        val identity = BaseApkIdentity("fp-integrity", 500_000L, "/data/app/rc-1/base.apk")
        val store = PersistenceStore(storageRoot, stagedDir, identityProvider = { identity })

        val baseBytes = "base-dex-bytes".toByteArray()
        val deltaBytes = "delta-dex-bytes".toByteArray()
        val manifest = sampleManifest(deltaBytes, "gen-d1").copy(
            deltaBaseGenerationId = "gen-0",
            deltaBaseSha256 = FlashConstants.sha256Hex(baseBytes),
            deltaDepth = 1,
        )

        // 1. Corrupt base layer (dex_1.dex)
        store.saveStack(manifest, listOf(DexLayerSource.FromBytes(deltaBytes), DexLayerSource.FromBytes(baseBytes)))
        File(storageRoot, "active/stack/dex_1.dex").writeBytes("BASE-DEX-TAMPR".toByteArray())
        assertNull(store.loadIfValid())
        assertFalse(File(storageRoot, "active").exists())

        // 2. Delete tip layer (dex_0.dex)
        store.saveStack(manifest, listOf(DexLayerSource.FromBytes(deltaBytes), DexLayerSource.FromBytes(baseBytes)))
        assertTrue(File(storageRoot, "active/stack/dex_0.dex").delete())
        assertNull(store.loadIfValid())
        assertFalse(File(storageRoot, "active").exists())

        // 3. Path traversal inside stack.json
        store.saveStack(manifest, listOf(DexLayerSource.FromBytes(deltaBytes), DexLayerSource.FromBytes(baseBytes)))
        val stackJsonFile = File(storageRoot, "active/stack.json")
        stackJsonFile.writeText(stackJsonFile.readText().replace("dex_0.dex", "../manifest.json"))
        assertNull(store.loadIfValid())
        assertFalse(File(storageRoot, "active").exists())
    }
}
