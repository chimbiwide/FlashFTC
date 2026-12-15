package com.flashftc.runtime

import android.content.Context
import com.flashftc.protocol.ApkFingerprint
import com.flashftc.protocol.FlashConstants
import com.flashftc.protocol.FlashManifest
import com.flashftc.protocol.MiniJson
import com.qualcomm.robotcore.util.RobotLog
import java.io.File

internal data class BaseApkIdentity(
    val fingerprint: String?,
    val updateTimeMs: Long,
    val sourceDir: String?,
) {
    /** Canonical token persisted in `last_known_apk.txt` to detect ANY APK reinstall. */
    val markerToken: String
        get() = fingerprint ?: "fallback:${sourceDir.orEmpty()}:$updateTimeMs"
}

internal data class PersistedBundle(
    val manifest: FlashManifest,
    val dexBytes: ByteArray,
    val baseApkFingerprint: String?,
    val baseApkUpdateTimeMs: Long,
)

/**
 * Pure-filesystem, clock-independent persistence engine for FlashFTC hot-loaded bundles.
 *
 * Competition-safety guarantees:
 * 1. **Clock-proof base-APK invalidation:** Identifies the installed base APK by hashing the ZIP
 *    central-directory CRCs of `classes*.dex` and `AndroidManifest.xml` ([ApkFingerprint]). Even if
 *    a Control Hub loses power and its clock resets to 1970 before a new competition APK is flashed,
 *    the fingerprint changes and ALL cached/staged hot-load bundles are immediately wiped on boot.
 * 2. **Equality check (`!=`, never `>`):** Fallback `lastUpdateTime` comparison also rejects ANY
 *    mismatch (earlier OR later).
 * 3. **Atomic writes:** Writes temporary files before renaming so mid-power-loss writes never leave
 *    a half-written DEX bundle.
 */
internal class PersistenceStore(
    private val storageRoot: File,
    private val stagedDir: File,
    private val extraCleanupDirs: List<File> = emptyList(),
    private val identityProvider: () -> BaseApkIdentity,
    private val logInfo: (String) -> Unit = {},
    private val logWarn: (String, Throwable?) -> Unit = { _, _ -> },
) {
    private val activeDir = File(storageRoot, "active")
    private val manifestFile = File(activeDir, "manifest.json")
    private val dexFile = File(activeDir, "payload.dex")
    private val metaFile = File(activeDir, "meta.json")
    private val lastKnownApkFile = File(storageRoot, "last_known_apk.txt")

    fun currentIdentity(): BaseApkIdentity = identityProvider()

    /**
     * Checks whether the installed base APK changed since the last boot. If it changed, immediately
     * wipes ALL persisted, generated, optimized, and staged hot-load artifacts so a freshly
     * installed competition APK can NEVER be shadowed by an older hot-load bundle.
     *
     * @return `true` if a base APK change was detected and stale caches were wiped.
     */
    fun reconcileWithBaseApk(): Boolean {
        storageRoot.mkdirs()
        val current = currentIdentity()
        val previousToken = if (lastKnownApkFile.isFile) {
            runCatching { lastKnownApkFile.readText(Charsets.UTF_8).trim() }.getOrNull()
        } else {
            null
        }

        val apkChanged = previousToken != null && previousToken != current.markerToken
        if (apkChanged) {
            logInfo(
                "Base APK changed (prev=${previousToken.take(16)}, curr=${current.markerToken.take(16)}); " +
                    "wiping all cached and staged FlashFTC bundles."
            )
            clearAll()
        }

        runCatching { lastKnownApkFile.writeText(current.markerToken, Charsets.UTF_8) }
        return apkChanged
    }

    fun save(manifest: FlashManifest, dexBytes: ByteArray) {
        storageRoot.mkdirs()
        activeDir.mkdirs()
        val identity = currentIdentity()

        val tmpDex = File(activeDir, "payload.dex.tmp")
        val tmpManifest = File(activeDir, "manifest.json.tmp")
        val tmpMeta = File(activeDir, "meta.json.tmp")

        tmpDex.writeBytes(dexBytes)
        tmpManifest.writeText(manifest.toJson(), Charsets.UTF_8)
        tmpMeta.writeText(
            MiniJson.encodeObject(
                linkedMapOf(
                    "baseApkFingerprint" to identity.fingerprint,
                    "baseApkUpdateTimeMs" to identity.updateTimeMs,
                    "baseApkSourceDir" to identity.sourceDir,
                    "savedAtMs" to System.currentTimeMillis(),
                )
            ),
            Charsets.UTF_8,
        )

        atomicReplace(tmpDex, dexFile)
        atomicReplace(tmpManifest, manifestFile)
        atomicReplace(tmpMeta, metaFile)
        runCatching { lastKnownApkFile.writeText(identity.markerToken, Charsets.UTF_8) }
    }

    private fun atomicReplace(tmpFile: File, targetFile: File) {
        if (!tmpFile.renameTo(targetFile)) {
            if (targetFile.exists()) targetFile.delete()
            tmpFile.renameTo(targetFile)
        }
    }

    fun loadIfValid(): PersistedBundle? {
        // First reconcile against the current base APK: if the user flashed a new APK, everything
        // (including any older staged sdcard files) is wiped BEFORE anything can be promoted.
        if (reconcileWithBaseApk()) {
            return null
        }

        promoteStagedBundleIfPresent()

        if (!manifestFile.isFile || !dexFile.isFile) return null

        val current = currentIdentity()
        val savedMeta = readSavedMeta()
        if (savedMeta == null) {
            logInfo("Persisted FlashFTC bundle missing metadata; clearing for safety.")
            clearAll()
            return null
        }

        if (!matchesCurrentApk(savedMeta, current)) {
            logInfo(
                "Persisted FlashFTC bundle does not match current base APK " +
                    "(savedFp=${savedMeta.fingerprint?.take(12)}, currFp=${current.fingerprint?.take(12)}, " +
                    "savedTime=${savedMeta.updateTimeMs}, currTime=${current.updateTimeMs}); clearing."
            )
            clearAll()
            return null
        }

        return try {
            val manifest = FlashManifest.fromJson(manifestFile.readText(Charsets.UTF_8))
            val dexBytes = dexFile.readBytes()
            val actualSha = FlashConstants.sha256Hex(dexBytes)
            if (manifest.sha256.isNotBlank() && !manifest.sha256.equals(actualSha, ignoreCase = true)) {
                logInfo("Persisted FlashFTC DEX failed SHA-256 verification; clearing.")
                clearAll()
                return null
            }
            PersistedBundle(
                manifest = manifest,
                dexBytes = dexBytes,
                baseApkFingerprint = savedMeta.fingerprint,
                baseApkUpdateTimeMs = savedMeta.updateTimeMs,
            )
        } catch (t: Throwable) {
            logWarn("Failed to read persisted FlashFTC bundle; clearing.", t)
            clearAll()
            return null
        }
    }

    fun clearAll() {
        runCatching { activeDir.deleteRecursively() }
        runCatching { stagedDir.deleteRecursively() }
        for (dir in extraCleanupDirs) {
            runCatching { dir.deleteRecursively() }
        }
    }

    private fun matchesCurrentApk(saved: BaseApkIdentity, current: BaseApkIdentity): Boolean {
        // Primary check: clock-independent content fingerprint of base APK's classes*.dex + AndroidManifest.xml
        if (current.fingerprint != null) {
            if (saved.fingerprint == null) return false
            return saved.fingerprint == current.fingerprint
        }
        // Fallback if APK path is unavailable: strict equality (never `>`!) on sourceDir + lastUpdateTime
        if (saved.sourceDir != null && current.sourceDir != null && saved.sourceDir != current.sourceDir) {
            return false
        }
        return saved.updateTimeMs > 0L && saved.updateTimeMs == current.updateTimeMs
    }

    private fun readSavedMeta(): BaseApkIdentity? {
        if (!metaFile.isFile) return null
        return try {
            val map = MiniJson.parseObject(metaFile.readText(Charsets.UTF_8))
            BaseApkIdentity(
                fingerprint = (map["baseApkFingerprint"] as? String)?.takeIf { it.isNotBlank() },
                updateTimeMs = (map["baseApkUpdateTimeMs"] as? Number)?.toLong() ?: 0L,
                sourceDir = (map["baseApkSourceDir"] as? String)?.takeIf { it.isNotBlank() },
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun promoteStagedBundleIfPresent() {
        try {
            val stagedManifest = File(stagedDir, "manifest.json")
            val stagedDex = File(stagedDir, "payload.dex")
            if (!stagedManifest.isFile || !stagedDex.isFile) return

            val manifest = FlashManifest.fromJson(stagedManifest.readText(Charsets.UTF_8))
            val dexBytes = stagedDex.readBytes()
            val actualSha = FlashConstants.sha256Hex(dexBytes)
            if (manifest.sha256.isNotBlank() && !manifest.sha256.equals(actualSha, ignoreCase = true)) {
                logInfo("Ignoring corrupt staged FlashFTC payload (SHA-256 mismatch); deleting.")
                stagedDir.deleteRecursively()
                return
            }
            save(manifest, dexBytes)
            stagedDir.deleteRecursively()
            logInfo("Promoted staged ADB payload ${manifest.generationId} from $stagedDir")
        } catch (t: Throwable) {
            logWarn("Failed to promote staged FlashFTC payload", t)
            runCatching { stagedDir.deleteRecursively() }
        }
    }
}

/** Android Context wrapper around [PersistenceStore]. */
internal class StatePersistence(private val context: Context) {
    private val cachedIdentity: BaseApkIdentity by lazy {
        readAndroidApkIdentity()
    }

    private val store = PersistenceStore(
        storageRoot = File(context.filesDir, "flashftc"),
        stagedDir = File(FlashConstants.STAGED_SDCARD_DIR),
        extraCleanupDirs = listOf(
            File(context.filesDir, "flashftc/generations"),
            File(context.codeCacheDir, "flashftc/opt"),
        ),
        identityProvider = { cachedIdentity },
        logInfo = { msg -> RobotLog.ii(TAG, "%s", msg) },
        logWarn = { msg, err ->
            if (err != null) RobotLog.ww(TAG, err, "%s", msg) else RobotLog.ww(TAG, "%s", msg)
        },
    )

    fun currentBaseApkUpdateTimeMs(): Long = store.currentIdentity().updateTimeMs

    fun currentBaseApkFingerprint(): String? = store.currentIdentity().fingerprint

    fun reconcileWithBaseApk(): Boolean = store.reconcileWithBaseApk()

    fun save(manifest: FlashManifest, dexBytes: ByteArray) = store.save(manifest, dexBytes)

    fun loadIfValid(): PersistedBundle? = store.loadIfValid()

    fun clear() = store.clearAll()

    private fun readAndroidApkIdentity(): BaseApkIdentity {
        val updateTime = try {
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        } catch (_: Throwable) {
            0L
        }
        val sourceDir = runCatching { context.applicationInfo.sourceDir }.getOrNull()
        val fingerprint = if (!sourceDir.isNullOrBlank()) ApkFingerprint.compute(File(sourceDir)) else null
        return BaseApkIdentity(
            fingerprint = fingerprint,
            updateTimeMs = updateTime,
            sourceDir = sourceDir,
        )
    }

    companion object {
        private const val TAG = "FlashFTC:Persist"

        /**
         * Wipes all persisted/cached/staged FlashFTC data without starting the runtime (used when
         * running a non-debuggable competition release APK).
         */
        fun clearAllCaches(context: Context) {
            runCatching { File(context.filesDir, "flashftc").deleteRecursively() }
            runCatching { File(context.codeCacheDir, "flashftc").deleteRecursively() }
            runCatching { File(FlashConstants.STAGED_SDCARD_DIR).deleteRecursively() }
        }
    }
}
