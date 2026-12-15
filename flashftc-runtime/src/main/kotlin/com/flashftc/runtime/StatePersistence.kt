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

internal sealed class DexLayerSource {
    data class FromBytes(val bytes: ByteArray) : DexLayerSource()
    data class FromFile(val file: File) : DexLayerSource()

    fun readBytes(): ByteArray = when (this) {
        is FromBytes -> bytes
        is FromFile -> file.readBytes()
    }
}

internal data class PersistedBundle(
    val manifest: FlashManifest,
    val dexBytes: ByteArray,
    val baseApkFingerprint: String?,
    val baseApkUpdateTimeMs: Long,
    val dexStackBytes: List<ByteArray> = listOf(dexBytes),
)

/**
 * Pure-filesystem, clock-independent persistence engine for FlashFTC hot-loaded bundles
 * (both single-DEX full payloads and ordered multi-DEX delta overlay stacks).
 *
 * Competition-safety guarantees:
 * 1. **Clock-proof base-APK invalidation:** Identifies the installed base APK by hashing the ZIP
 *    central-directory CRCs of `classes*.dex` and `AndroidManifest.xml` ([ApkFingerprint]). Even if
 *    a Control Hub loses power and its clock resets to 1970 before a new competition APK is flashed,
 *    the fingerprint changes and ALL cached, stacked, and staged hot-load bundles are immediately
 *    wiped on boot.
 * 2. **Equality check (`!=`, never `>`):** Fallback `lastUpdateTime` comparison also rejects ANY
 *    mismatch (earlier OR later).
 * 3. **Atomic writes & full-stack SHA-256 verification:** Writes temporary files/directories before
 *    swapping and verifies every single layer in `active/stack/` against `stack.json` and
 *    `manifest.json` on boot, clearing cleanly to base APK on any corruption.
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
    private val stackDir = File(activeDir, "stack")
    private val stackFile = File(activeDir, "stack.json")
    private val metaFile = File(activeDir, "meta.json")
    private val lastKnownApkFile = File(storageRoot, "last_known_apk.txt")

    fun currentIdentity(): BaseApkIdentity = identityProvider()

    /**
     * Checks whether the installed base APK changed since the last boot. If it changed, immediately
     * wipes ALL persisted (single & delta stack), generated, optimized, and staged hot-load
     * artifacts so a freshly installed competition APK can NEVER be shadowed by an older hot-load
     * bundle.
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
        tmpMeta.writeText(encodeMetaJson(identity), Charsets.UTF_8)

        atomicReplace(tmpDex, dexFile)
        atomicReplace(tmpManifest, manifestFile)
        atomicReplace(tmpMeta, metaFile)

        // Remove any prior delta stack so single-DEX full deploys never mix with old stack files
        runCatching { stackFile.delete() }
        runCatching { stackDir.deleteRecursively() }
        runCatching { File(activeDir, "stack.new").deleteRecursively() }
        runCatching { File(activeDir, "stack.old").deleteRecursively() }

        runCatching { lastKnownApkFile.writeText(identity.markerToken, Charsets.UTF_8) }
    }

    /**
     * Persists an ordered multi-DEX delta overlay stack (`[deltaN, ..., delta1, base]`).
     * Falls back cleanly to single-file [save] when only one non-delta layer is provided.
     */
    fun saveStack(manifest: FlashManifest, layers: List<DexLayerSource>) {
        require(layers.isNotEmpty()) { "Cannot persist empty DEX stack" }
        if (layers.size == 1 && !manifest.isDelta) {
            save(manifest, layers[0].readBytes())
            return
        }

        storageRoot.mkdirs()
        activeDir.mkdirs()
        val identity = currentIdentity()

        val stagingStackDir = File(activeDir, "stack.new")
        val oldStackDir = File(activeDir, "stack.old")
        runCatching { stagingStackDir.deleteRecursively() }
        if (!stagingStackDir.mkdirs() && !stagingStackDir.isDirectory) {
            throw IllegalStateException("Failed to create stack staging dir: $stagingStackDir")
        }

        val entryMaps = ArrayList<Map<String, Any?>>(layers.size)
        var tipSha = manifest.sha256
        try {
            for (i in layers.indices) {
                val bytes = layers[i].readBytes()
                val sha = FlashConstants.sha256Hex(bytes)
                if (i == 0) {
                    if (manifest.sha256.isNotBlank() && !manifest.sha256.equals(sha, ignoreCase = true)) {
                        throw IllegalArgumentException(
                            "Tip DEX SHA-256 mismatch while persisting stack: manifest=${manifest.sha256}, actual=$sha"
                        )
                    }
                    tipSha = sha
                }
                val isZip = DexPayloadLoader.isZipPayload(bytes)
                val ext = if (isZip) "jar" else "dex"
                val fileName = "dex_$i.$ext"
                File(stagingStackDir, fileName).writeBytes(bytes)
                entryMaps.add(
                    linkedMapOf(
                        "file" to fileName,
                        "sha256" to sha,
                        "sizeBytes" to bytes.size.toLong(),
                        "isZip" to isZip,
                    )
                )
            }

            val normalizedManifest = manifest.copy(
                sha256 = tipSha,
                deltaDepth = (layers.size - 1).coerceAtLeast(0),
            )

            val tmpStackJson = File(activeDir, "stack.json.tmp")
            val tmpManifest = File(activeDir, "manifest.json.tmp")
            val tmpMeta = File(activeDir, "meta.json.tmp")

            tmpStackJson.writeText(
                MiniJson.encodeObject(
                    linkedMapOf(
                        "version" to STACK_SCHEMA_VERSION,
                        "generationId" to normalizedManifest.generationId,
                        "tipSha256" to tipSha,
                        "entries" to entryMaps,
                    )
                ),
                Charsets.UTF_8,
            )
            tmpManifest.writeText(normalizedManifest.toJson(), Charsets.UTF_8)
            tmpMeta.writeText(encodeMetaJson(identity), Charsets.UTF_8)

            runCatching { oldStackDir.deleteRecursively() }
            if (stackDir.exists() && !stackDir.renameTo(oldStackDir)) {
                stackDir.deleteRecursively()
            }
            if (!stagingStackDir.renameTo(stackDir)) {
                throw IllegalStateException("Failed to swap staged DEX stack into $stackDir")
            }

            atomicReplace(tmpStackJson, stackFile)
            atomicReplace(tmpManifest, manifestFile)
            atomicReplace(tmpMeta, metaFile)

            runCatching { dexFile.delete() }
            runCatching { oldStackDir.deleteRecursively() }
            runCatching { lastKnownApkFile.writeText(identity.markerToken, Charsets.UTF_8) }
        } catch (t: Throwable) {
            runCatching { stagingStackDir.deleteRecursively() }
            throw t
        }
    }

    private fun encodeMetaJson(identity: BaseApkIdentity): String =
        MiniJson.encodeObject(
            linkedMapOf(
                "baseApkFingerprint" to identity.fingerprint,
                "baseApkUpdateTimeMs" to identity.updateTimeMs,
                "baseApkSourceDir" to identity.sourceDir,
                "savedAtMs" to System.currentTimeMillis(),
            )
        )

    private fun atomicReplace(tmpFile: File, targetFile: File) {
        if (!tmpFile.renameTo(targetFile)) {
            if (targetFile.exists()) targetFile.delete()
            if (!tmpFile.renameTo(targetFile)) {
                throw IllegalStateException("Failed to atomically replace ${targetFile.name}")
            }
        }
    }

    fun loadIfValid(): PersistedBundle? {
        // First reconcile against the current base APK: if the user flashed a new APK, everything
        // (including any delta stacks and older staged sdcard files) is wiped BEFORE promotion.
        if (reconcileWithBaseApk()) {
            return null
        }

        promoteStagedBundleIfPresent()

        if (!manifestFile.isFile) return null
        val hasStack = stackFile.isFile
        val hasSingleDex = dexFile.isFile
        if (!hasStack && !hasSingleDex) return null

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
            if (hasStack) {
                loadValidatedStack(manifest, savedMeta)
            } else {
                loadValidatedSingleDex(manifest, savedMeta)
            }
        } catch (t: Throwable) {
            logWarn("Failed to read persisted FlashFTC bundle; clearing.", t)
            clearAll()
            return null
        }
    }

    private fun loadValidatedSingleDex(
        manifest: FlashManifest,
        savedMeta: BaseApkIdentity,
    ): PersistedBundle? {
        if (manifest.isDelta) {
            logInfo("Persisted delta manifest missing stack descriptor; clearing for safety.")
            clearAll()
            return null
        }
        val dexBytes = dexFile.readBytes()
        val actualSha = FlashConstants.sha256Hex(dexBytes)
        if (manifest.sha256.isNotBlank() && !manifest.sha256.equals(actualSha, ignoreCase = true)) {
            logInfo("Persisted FlashFTC DEX failed SHA-256 verification; clearing.")
            clearAll()
            return null
        }
        return PersistedBundle(
            manifest = manifest.copy(deltaDepth = 0),
            dexBytes = dexBytes,
            baseApkFingerprint = savedMeta.fingerprint,
            baseApkUpdateTimeMs = savedMeta.updateTimeMs,
            dexStackBytes = listOf(dexBytes),
        )
    }

    private fun loadValidatedStack(
        manifest: FlashManifest,
        savedMeta: BaseApkIdentity,
    ): PersistedBundle? {
        val stackMap = MiniJson.parseObject(stackFile.readText(Charsets.UTF_8))
        val version = (stackMap["version"] as? Number)?.toInt() ?: 0
        val stackGenId = stackMap["generationId"] as? String
        val stackTipSha = stackMap["tipSha256"] as? String

        if (version != STACK_SCHEMA_VERSION ||
            stackGenId != manifest.generationId ||
            stackTipSha.isNullOrBlank() ||
            (manifest.sha256.isNotBlank() && !manifest.sha256.equals(stackTipSha, ignoreCase = true))
        ) {
            logInfo("Persisted FlashFTC delta stack metadata inconsistent with manifest; clearing.")
            clearAll()
            return null
        }

        @Suppress("UNCHECKED_CAST")
        val rawEntries = (stackMap["entries"] as? List<Any?>)
            ?.mapNotNull { it as? Map<String, Any?> }
            .orEmpty()
        if (rawEntries.isEmpty()) {
            logInfo("Persisted FlashFTC delta stack has 0 entries; clearing.")
            clearAll()
            return null
        }

        val layers = ArrayList<ByteArray>(rawEntries.size)
        for (i in rawEntries.indices) {
            val entry = rawEntries[i]
            val fileName = entry["file"] as? String
            val expectedSha = entry["sha256"] as? String
            val expectedSize = (entry["sizeBytes"] as? Number)?.toLong() ?: -1L

            if (fileName.isNullOrBlank() ||
                expectedSha.isNullOrBlank() ||
                expectedSize <= 0L ||
                !isSafePlainFileName(fileName)
            ) {
                logInfo("Persisted FlashFTC delta stack entry #$i invalid; clearing.")
                clearAll()
                return null
            }

            val layerFile = File(stackDir, fileName)
            if (!layerFile.isFile) {
                logInfo("Persisted FlashFTC delta stack layer '$fileName' missing; clearing.")
                clearAll()
                return null
            }
            val bytes = layerFile.readBytes()
            if (bytes.size.toLong() != expectedSize) {
                logInfo("Persisted FlashFTC delta stack layer '$fileName' size mismatch; clearing.")
                clearAll()
                return null
            }
            val actualSha = FlashConstants.sha256Hex(bytes)
            if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                logInfo("Persisted FlashFTC delta stack layer '$fileName' failed SHA-256 verification; clearing.")
                clearAll()
                return null
            }
            if (i == 0 && !actualSha.equals(stackTipSha, ignoreCase = true)) {
                logInfo("Persisted FlashFTC delta stack tip SHA-256 mismatch; clearing.")
                clearAll()
                return null
            }
            layers.add(bytes)
        }

        return PersistedBundle(
            manifest = manifest.copy(deltaDepth = (layers.size - 1).coerceAtLeast(0)),
            dexBytes = layers.first(),
            baseApkFingerprint = savedMeta.fingerprint,
            baseApkUpdateTimeMs = savedMeta.updateTimeMs,
            dexStackBytes = layers,
        )
    }

    private fun isSafePlainFileName(name: String): Boolean {
        return !name.contains('/') &&
            !name.contains('\\') &&
            !name.contains("..") &&
            name != "."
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
            if (manifest.isDelta) {
                logInfo("Ignoring staged delta payload without base stack; deleting.")
                stagedDir.deleteRecursively()
                return
            }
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

    companion object {
        private const val STACK_SCHEMA_VERSION = 1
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

    fun saveStack(manifest: FlashManifest, layers: List<DexLayerSource>) = store.saveStack(manifest, layers)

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
