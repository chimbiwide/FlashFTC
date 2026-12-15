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
}
