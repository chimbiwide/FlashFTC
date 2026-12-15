package com.flashftc.runtime

import android.content.Context
import android.os.Build
import com.flashftc.protocol.DexClassNameReader
import com.flashftc.protocol.FlashConstants
import com.flashftc.protocol.FlashManifest
import java.io.File
import java.nio.ByteBuffer

internal data class LoadedGeneration(
    val manifest: FlashManifest,
    val classLoader: ClassLoader,
    val classNames: List<String>,
    val dexFile: File?,
    val keepArtifactName: String?,
    val dexWriteMs: Long,
    val classLoaderMs: Long,
)

/**
 * Loads DEX payloads into a fresh child-first ClassLoader with minimal latency:
 * - On Android 8.0+ (API 26+) for single-DEX payloads: loads directly from RAM via
 *   [ChildFirstInMemoryDexClassLoader] (zero disk writes on the hot path).
 * - On Android 7.1.2 (API 25, REV Control Hub) or multi-DEX ZIP payloads: writes a single flat
 *   read-only `.dex`/`.jar` file into app-private storage and instantiates
 *   [ChildFirstDexClassLoader] with `optimizedDirectory = null`, skipping `dex2oat` completely.
 * - When `manifest.preIndexed == true`, skips parsing the DEX `class_defs` table via
 *   [DexClassNameReader] entirely.
 * - Defers pruning of old generation files to [cleanupOldGenerations], invoked asynchronously
 *   after the hot-swap completes.
 */
internal class DexPayloadLoader(private val context: Context) {
    private val generationsRoot = File(context.filesDir, "flashftc/generations")
    private val legacyOptRoot = File(context.codeCacheDir, "flashftc/opt")

    fun load(
        manifest: FlashManifest,
        dexBytes: ByteArray,
        parentClassLoader: ClassLoader,
        skipShaVerification: Boolean = false,
    ): LoadedGeneration {
        if (!skipShaVerification) {
            val actualSha = FlashConstants.sha256Hex(dexBytes)
            if (manifest.sha256.isNotBlank() && !manifest.sha256.equals(actualSha, ignoreCase = true)) {
                throw IllegalArgumentException(
                    "DEX SHA-256 mismatch: manifest=${manifest.sha256}, actual=$actualSha"
                )
            }
        }

        // Detect ZIP/multi-dex container vs raw single .dex so the loader picks the right path/ext
        val isZip = dexBytes.size >= 4 &&
            dexBytes[0] == 'P'.code.toByte() &&
            dexBytes[1] == 'K'.code.toByte()

        // Skip parsing DEX headers when the manifest already carries ASM pre-indexed class lists
        val classNames = if (manifest.preIndexed) {
            emptyList()
        } else {
            DexClassNameReader.readClassNames(dexBytes)
        }

        // API 26+ single-DEX fast path: zero disk writes via InMemoryDexClassLoader + ChildFirstFilterClassLoader
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !isZip) {
            val tCl0 = System.nanoTime()
            val definedNames = if (classNames.isNotEmpty()) {
                classNames
            } else {
                DexClassNameReader.readClassNames(dexBytes)
            }
            val classLoader = InMemoryDexLoaderFactory.create(
                dexBuffer = ByteBuffer.wrap(dexBytes),
                parent = parentClassLoader,
                hotReloadPackages = manifest.hotReloadPackages,
                pinnedClasses = manifest.pinnedClasses,
                pinnedPackages = manifest.pinnedPackages,
                childDefinedClasses = definedNames.toHashSet(),
            )
            val classLoaderMs = (System.nanoTime() - tCl0) / 1_000_000L
            return LoadedGeneration(
                manifest = manifest,
                classLoader = classLoader,
                classNames = classNames,
                dexFile = null,
                keepArtifactName = null,
                dexWriteMs = 0L,
                classLoaderMs = classLoaderMs,
            )
        }

        // API 24-25 (REV Control Hub) & multi-DEX ZIP path: single flat read-only file, optDir=null
        val tWrite0 = System.nanoTime()
        if (!generationsRoot.isDirectory) {
            generationsRoot.mkdirs()
        }
        val safeGenId = sanitizeGenerationId(manifest.generationId)
        val ext = if (isZip) "jar" else "dex"
        val artifactName = "${safeGenId}_${System.nanoTime()}.$ext"
        val dexFile = File(generationsRoot, artifactName)
        dexFile.writeBytes(dexBytes)
        // Android 14+ enforces read-only dynamically loaded DEX files; harmless & good hygiene on API 25
        dexFile.setReadOnly()
        val dexWriteMs = (System.nanoTime() - tWrite0) / 1_000_000L

        val tCl0 = System.nanoTime()
        val classLoader = ChildFirstDexClassLoader(
            dexPath = dexFile.absolutePath,
            optimizedDirectory = null,
            parent = parentClassLoader,
            hotReloadPackages = manifest.hotReloadPackages,
            pinnedClasses = manifest.pinnedClasses,
            pinnedPackages = manifest.pinnedPackages,
        )
        val classLoaderMs = (System.nanoTime() - tCl0) / 1_000_000L

        return LoadedGeneration(
            manifest = manifest,
            classLoader = classLoader,
            classNames = classNames,
            dexFile = dexFile,
            keepArtifactName = artifactName,
            dexWriteMs = dexWriteMs,
            classLoaderMs = classLoaderMs,
        )
    }

    fun clearAllGeneratedFiles() {
        runCatching { generationsRoot.deleteRecursively() }
        runCatching { legacyOptRoot.deleteRecursively() }
    }

    /**
     * Prunes old generation artifacts asynchronously after a reload succeeds.
     * Also clears any legacy `code_cache/flashftc/opt` directory left behind by older versions.
     */
    fun cleanupOldGenerations(keepArtifactName: String?) {
        if (keepArtifactName != null) {
            pruneDirectory(generationsRoot, keepArtifactName, keepCount = 2)
        }
        if (legacyOptRoot.exists()) {
            runCatching { legacyOptRoot.deleteRecursively() }
        }
    }

    private fun pruneDirectory(root: File, keepName: String, keepCount: Int) {
        val children = root.listFiles()?.sortedByDescending { it.lastModified() } ?: return
        var kept = 0
        for (child in children) {
            if (child.name == keepName) {
                kept++
                continue
            }
            if (kept < keepCount) {
                kept++
                continue
            }
            runCatching {
                if (child.isDirectory) child.deleteRecursively() else child.delete()
            }
        }
    }

    companion object {
        internal fun sanitizeGenerationId(raw: String): String {
            if (raw.isBlank()) return "gen_${System.currentTimeMillis()}"
            val sb = StringBuilder(raw.length)
            for (i in 0 until raw.length) {
                val ch = raw[i]
                val ok = (ch in 'a'..'z') ||
                    (ch in 'A'..'Z') ||
                    (ch in '0'..'9') ||
                    ch == '.' || ch == '_' || ch == '-'
                sb.append(if (ok) ch else '_')
            }
            return sb.toString()
        }
    }
}
