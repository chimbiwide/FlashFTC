package com.flashftc.runtime

import android.content.Context
import com.flashftc.protocol.DexClassNameReader
import com.flashftc.protocol.FlashConstants
import com.flashftc.protocol.FlashManifest
import java.io.File
import java.nio.ByteBuffer

internal data class DeltaBaseState(
    val generationId: String,
    val sha256: String,
    val deltaDepth: Int,
    val dexFiles: List<File>,
    val hasInMemoryStack: Boolean = false,
)

internal sealed class DeltaValidationResult {
    data class Valid(val nextDepth: Int) : DeltaValidationResult()
    data class Mismatch(val reason: String) : DeltaValidationResult()
}

/**
 * Pure-Kotlin validator for delta overlay compatibility so every `DELTA_BASE_MISMATCH` rule
 * (missing base, generationId/SHA-256 hash-chain mismatch, deleted stack file, depth limit)
 * is exhaustively unit-testable on the JVM without Android framework dependencies.
 */
internal object DeltaOverlayValidator {
    const val MAX_RUNTIME_DELTA_DEPTH = 16

    fun validate(
        manifest: FlashManifest,
        base: DeltaBaseState?,
        maxDeltaDepth: Int = MAX_RUNTIME_DELTA_DEPTH,
    ): DeltaValidationResult {
        val expectedGenId = manifest.deltaBaseGenerationId
        if (expectedGenId.isNullOrBlank()) {
            return DeltaValidationResult.Mismatch("Manifest is not a delta payload")
        }
        if (base == null) {
            return DeltaValidationResult.Mismatch(
                "No active base generation on hub for delta base '$expectedGenId'; full DEX required"
            )
        }
        if (base.generationId != expectedGenId) {
            return DeltaValidationResult.Mismatch(
                "Delta base generation mismatch: expected='$expectedGenId', active='${base.generationId}'"
            )
        }
        val expectedSha = manifest.deltaBaseSha256
        if (expectedSha.isNullOrBlank()) {
            return DeltaValidationResult.Mismatch(
                "Delta manifest missing deltaBaseSha256 for base '$expectedGenId'; full DEX required"
            )
        }
        if (!base.sha256.equals(expectedSha, ignoreCase = true)) {
            return DeltaValidationResult.Mismatch(
                "Delta base SHA-256 mismatch: expected=${expectedSha.take(12)}, active=${base.sha256.take(12)}"
            )
        }
        val nextDepth = base.deltaDepth + 1
        if (nextDepth > maxDeltaDepth) {
            return DeltaValidationResult.Mismatch(
                "Delta stack depth $nextDepth exceeds runtime limit $maxDeltaDepth; full DEX compaction required"
            )
        }
        if (base.dexFiles.isNotEmpty()) {
            val missing = base.dexFiles.firstOrNull { !it.isFile || it.length() <= 0L }
            if (missing != null) {
                return DeltaValidationResult.Mismatch(
                    "Prior DEX stack layer '${missing.name}' missing on hub; full DEX required"
                )
            }
        } else if (!base.hasInMemoryStack) {
            return DeltaValidationResult.Mismatch(
                "Active generation '${base.generationId}' has no reusable DEX stack; full DEX required"
            )
        }
        return DeltaValidationResult.Valid(nextDepth = nextDepth)
    }
}

internal data class LoadedGeneration(
    val manifest: FlashManifest,
    val classLoader: ClassLoader,
    val classNames: List<String>,
    val dexFiles: List<File>,
    val inMemoryDexBuffers: List<ByteArray> = emptyList(),
    val definedClassNames: Set<String> = emptySet(),
    val keepArtifactNames: Set<String> = emptySet(),
    val dexWriteMs: Long,
    val classLoaderMs: Long,
    val deltaDepth: Int = 0,
) {
    fun toDeltaBaseState(): DeltaBaseState = DeltaBaseState(
        generationId = manifest.generationId,
        sha256 = manifest.sha256,
        deltaDepth = deltaDepth,
        dexFiles = dexFiles,
        hasInMemoryStack = inMemoryDexBuffers.isNotEmpty(),
    )
}

/**
 * Loads full DEX payloads and multi-DEX delta overlays into ONE single child-first ClassLoader
 * with minimal latency and 100% JVM class-identity soundness:
 *
 * - **Never chains ClassLoaders** over a previous hot-load ClassLoader (which breaks unchanged
 *   class B referencing changed class A). Instead, all delta layers and the base DEX are loaded
 *   together inside ONE `ChildFirstDexClassLoader(dexPath = "deltaN:...:base", null, appParent)`
 *   (or ONE `InMemoryDexClassLoader(Array<ByteBuffer>, filterParent)` on API 27+).
 * - On Android 7.1.2 (API 25, REV Control Hub): writes ONLY the incoming DEX (~6 KB for deltas)
 *   as a flat read-only file and passes `optimizedDirectory = null` so `dex2oat` is skipped (0 ms).
 * - On Android 8.0+ (API 26+) for single-DEX and Android 8.1+ (API 27+) for multi-DEX delta
 *   stacks: loads directly from RAM via [InMemoryDexLoaderFactory] (zero disk writes on hot path).
 * - When `manifest.preIndexed == true` on API 24-25, skips parsing DEX `class_defs` entirely.
 * - Defers pruning of old generation files to [cleanupOldGenerations], preserving EVERY file in
 *   the active/pending delta stack.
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
        verifyShaIfNeeded(manifest, dexBytes, skipShaVerification)
        return loadStack(
            manifest = manifest,
            dexLayers = listOf(dexBytes),
            parentClassLoader = parentClassLoader,
            baseDexFiles = emptyList(),
            deltaDepth = 0,
            skipShaVerification = true,
        )
    }

    /**
     * Loads a tiny delta DEX layered directly on top of [baseGeneration]'s DEX stack in ONE
     * unified child-first ClassLoader (`parent = parentClassLoader`, the base APK classloader).
     */
    fun loadDeltaOverlay(
        manifest: FlashManifest,
        deltaDexBytes: ByteArray,
        baseGeneration: LoadedGeneration,
        parentClassLoader: ClassLoader,
        skipShaVerification: Boolean = false,
    ): LoadedGeneration {
        verifyShaIfNeeded(manifest, deltaDexBytes, skipShaVerification)
        val nextDepth = baseGeneration.deltaDepth + 1
        val isDeltaZip = isZipPayload(deltaDexBytes)

        // API 27+ pure RAM multi-DEX delta overlay fast path (zero disk writes!)
        if (baseGeneration.dexFiles.isEmpty() &&
            baseGeneration.inMemoryDexBuffers.isNotEmpty() &&
            InMemoryDexLoaderFactory.canLoadInMemory(
                layerCount = baseGeneration.inMemoryDexBuffers.size + 1,
                anyZip = isDeltaZip || baseGeneration.inMemoryDexBuffers.any(::isZipPayload),
            )
        ) {
            val tCl0 = System.nanoTime()
            val allBuffers = ArrayList<ByteArray>(baseGeneration.inMemoryDexBuffers.size + 1).apply {
                add(deltaDexBytes)
                addAll(baseGeneration.inMemoryDexBuffers)
            }
            val deltaDefined = DexClassNameReader.readClassNames(deltaDexBytes)
            val combinedDefined = HashSet<String>(
                baseGeneration.definedClassNames.size + deltaDefined.size
            ).apply {
                addAll(baseGeneration.definedClassNames)
                addAll(deltaDefined)
            }
            val classNames = if (manifest.preIndexed) {
                emptyList()
            } else {
                mergeClassNames(deltaDefined, baseGeneration)
            }
            val byteBuffers = Array(allBuffers.size) { idx -> ByteBuffer.wrap(allBuffers[idx]) }
            val classLoader = InMemoryDexLoaderFactory.createMulti(
                dexBuffers = byteBuffers,
                parent = parentClassLoader,
                hotReloadPackages = manifest.hotReloadPackages,
                pinnedClasses = manifest.pinnedClasses,
                pinnedPackages = manifest.pinnedPackages,
                childDefinedClasses = combinedDefined,
            )
            val classLoaderMs = (System.nanoTime() - tCl0) / 1_000_000L
            return LoadedGeneration(
                manifest = manifest.copy(deltaDepth = nextDepth),
                classLoader = classLoader,
                classNames = classNames,
                dexFiles = emptyList(),
                inMemoryDexBuffers = allBuffers,
                definedClassNames = combinedDefined,
                keepArtifactNames = emptySet(),
                dexWriteMs = 0L,
                classLoaderMs = classLoaderMs,
                deltaDepth = nextDepth,
            )
        }

        // File-backed path (API 24-25 REV Control Hub, API 26 multi-DEX, or ZIP layers):
        // Write ONLY the tiny delta DEX (plus materialize base buffers only on API 26 transition)
        val tWrite0 = System.nanoTime()
        val newlyWritten = ArrayList<File>(2)
        try {
            val baseFiles = if (baseGeneration.dexFiles.isNotEmpty()) {
                baseGeneration.dexFiles
            } else {
                // API 26 transition from single in-memory base -> multi-DEX file overlay
                val materialized = ArrayList<File>(baseGeneration.inMemoryDexBuffers.size)
                for (i in baseGeneration.inMemoryDexBuffers.indices) {
                    val f = writeReadOnlyDexArtifact(
                        generationId = "${baseGeneration.manifest.generationId}_base$i",
                        dexBytes = baseGeneration.inMemoryDexBuffers[i],
                    )
                    newlyWritten.add(f)
                    materialized.add(f)
                }
                materialized
            }

            val deltaFile = writeReadOnlyDexArtifact(
                generationId = manifest.generationId,
                dexBytes = deltaDexBytes,
            )
            newlyWritten.add(deltaFile)

            val orderedFiles = ArrayList<File>(baseFiles.size + 1).apply {
                add(deltaFile)
                addAll(baseFiles)
            }
            val dexWriteMs = (System.nanoTime() - tWrite0) / 1_000_000L

            val classNames = if (manifest.preIndexed) {
                emptyList()
            } else {
                val deltaNames = DexClassNameReader.readClassNames(deltaDexBytes)
                mergeClassNames(deltaNames, baseGeneration)
            }

            val tCl0 = System.nanoTime()
            val classLoader = ChildFirstDexClassLoader(
                dexPath = joinDexPaths(orderedFiles),
                optimizedDirectory = null,
                parent = parentClassLoader,
                hotReloadPackages = manifest.hotReloadPackages,
                pinnedClasses = manifest.pinnedClasses,
                pinnedPackages = manifest.pinnedPackages,
            )
            val classLoaderMs = (System.nanoTime() - tCl0) / 1_000_000L

            return LoadedGeneration(
                manifest = manifest.copy(deltaDepth = nextDepth),
                classLoader = classLoader,
                classNames = classNames,
                dexFiles = orderedFiles,
                keepArtifactNames = orderedFiles.mapTo(HashSet(orderedFiles.size * 2)) { it.name },
                dexWriteMs = dexWriteMs,
                classLoaderMs = classLoaderMs,
                deltaDepth = nextDepth,
            )
        } catch (t: Throwable) {
            for (f in newlyWritten) {
                runCatching { f.delete() }
            }
            throw t
        }
    }

    /**
     * Loads an ordered stack of DEX byte arrays (`[deltaN, ..., delta1, base]`), optionally layered
     * on top of existing read-only [baseDexFiles] on disk (used for boot restore of persisted
     * delta stacks and queued pending swaps).
     */
    fun loadStack(
        manifest: FlashManifest,
        dexLayers: List<ByteArray>,
        parentClassLoader: ClassLoader,
        baseDexFiles: List<File> = emptyList(),
        deltaDepth: Int = (dexLayers.size + baseDexFiles.size - 1).coerceAtLeast(0),
        skipShaVerification: Boolean = false,
    ): LoadedGeneration {
        require(dexLayers.isNotEmpty()) { "DEX layer stack must not be empty" }
        if (!skipShaVerification) {
            verifyShaIfNeeded(manifest, dexLayers.first(), skipShaVerification = false)
        }

        val anyZip = dexLayers.any(::isZipPayload) || baseDexFiles.any { it.name.endsWith(".jar", ignoreCase = true) }

        // API 26+ (1 layer) / API 27+ (N layers) pure in-memory fast path
        if (baseDexFiles.isEmpty() && InMemoryDexLoaderFactory.canLoadInMemory(dexLayers.size, anyZip)) {
            val tCl0 = System.nanoTime()
            val orderedNames = LinkedHashSet<String>()
            for (layer in dexLayers) {
                orderedNames.addAll(DexClassNameReader.readClassNames(layer))
            }
            val classNames = if (manifest.preIndexed) emptyList() else ArrayList(orderedNames)
            val byteBuffers = Array(dexLayers.size) { idx -> ByteBuffer.wrap(dexLayers[idx]) }
            val classLoader = InMemoryDexLoaderFactory.createMulti(
                dexBuffers = byteBuffers,
                parent = parentClassLoader,
                hotReloadPackages = manifest.hotReloadPackages,
                pinnedClasses = manifest.pinnedClasses,
                pinnedPackages = manifest.pinnedPackages,
                childDefinedClasses = orderedNames,
            )
            val classLoaderMs = (System.nanoTime() - tCl0) / 1_000_000L
            return LoadedGeneration(
                manifest = manifest.copy(deltaDepth = deltaDepth),
                classLoader = classLoader,
                classNames = classNames,
                dexFiles = emptyList(),
                inMemoryDexBuffers = ArrayList(dexLayers),
                definedClassNames = orderedNames,
                keepArtifactNames = emptySet(),
                dexWriteMs = 0L,
                classLoaderMs = classLoaderMs,
                deltaDepth = deltaDepth,
            )
        }

        // File-backed path (API 24-25 REV Control Hub, API 26 multi-DEX, or ZIP layers)
        val tWrite0 = System.nanoTime()
        val newlyWritten = ArrayList<File>(dexLayers.size)
        try {
            for (i in dexLayers.indices) {
                val suffix = if (dexLayers.size == 1) manifest.generationId else "${manifest.generationId}_L$i"
                val file = writeReadOnlyDexArtifact(suffix, dexLayers[i])
                newlyWritten.add(file)
            }
            val orderedFiles = ArrayList<File>(newlyWritten.size + baseDexFiles.size).apply {
                addAll(newlyWritten)
                addAll(baseDexFiles)
            }
            val dexWriteMs = (System.nanoTime() - tWrite0) / 1_000_000L

            val classNames = if (manifest.preIndexed) {
                emptyList()
            } else {
                val allNames = LinkedHashSet<String>()
                for (layer in dexLayers) {
                    allNames.addAll(DexClassNameReader.readClassNames(layer))
                }
                for (baseFile in baseDexFiles) {
                    allNames.addAll(DexClassNameReader.readClassNames(baseFile.readBytes()))
                }
                ArrayList(allNames)
            }

            val tCl0 = System.nanoTime()
            val classLoader = ChildFirstDexClassLoader(
                dexPath = joinDexPaths(orderedFiles),
                optimizedDirectory = null,
                parent = parentClassLoader,
                hotReloadPackages = manifest.hotReloadPackages,
                pinnedClasses = manifest.pinnedClasses,
                pinnedPackages = manifest.pinnedPackages,
            )
            val classLoaderMs = (System.nanoTime() - tCl0) / 1_000_000L

            return LoadedGeneration(
                manifest = manifest.copy(deltaDepth = deltaDepth),
                classLoader = classLoader,
                classNames = classNames,
                dexFiles = orderedFiles,
                keepArtifactNames = orderedFiles.mapTo(HashSet(orderedFiles.size * 2)) { it.name },
                dexWriteMs = dexWriteMs,
                classLoaderMs = classLoaderMs,
                deltaDepth = deltaDepth,
            )
        } catch (t: Throwable) {
            for (f in newlyWritten) {
                runCatching { f.delete() }
            }
            throw t
        }
    }

    private fun writeReadOnlyDexArtifact(generationId: String, dexBytes: ByteArray): File {
        if (!generationsRoot.isDirectory) {
            generationsRoot.mkdirs()
        }
        val safeGenId = sanitizeGenerationId(generationId)
        val ext = if (isZipPayload(dexBytes)) "jar" else "dex"
        val artifactName = "${safeGenId}_${System.nanoTime()}.$ext"
        val dexFile = File(generationsRoot, artifactName)
        dexFile.writeBytes(dexBytes)
        // Android 14+ enforces read-only dynamically loaded DEX files; harmless & good hygiene on API 25
        dexFile.setReadOnly()
        return dexFile
    }

    private fun verifyShaIfNeeded(
        manifest: FlashManifest,
        dexBytes: ByteArray,
        skipShaVerification: Boolean,
    ) {
        if (!skipShaVerification) {
            val actualSha = FlashConstants.sha256Hex(dexBytes)
            if (manifest.sha256.isNotBlank() && !manifest.sha256.equals(actualSha, ignoreCase = true)) {
                throw IllegalArgumentException(
                    "DEX SHA-256 mismatch: manifest=${manifest.sha256}, actual=$actualSha"
                )
            }
        }
    }

    private fun mergeClassNames(
        deltaNames: List<String>,
        baseGeneration: LoadedGeneration,
    ): List<String> {
        val merged = LinkedHashSet<String>(deltaNames.size + baseGeneration.classNames.size + 16)
        merged.addAll(deltaNames)
        if (baseGeneration.classNames.isNotEmpty()) {
            merged.addAll(baseGeneration.classNames)
        } else if (baseGeneration.definedClassNames.isNotEmpty()) {
            merged.addAll(baseGeneration.definedClassNames)
        } else {
            // Base was pre-indexed so classNames wasn't populated; read from backing files/buffers
            for (f in baseGeneration.dexFiles) {
                if (f.isFile) merged.addAll(DexClassNameReader.readClassNames(f.readBytes()))
            }
            for (buf in baseGeneration.inMemoryDexBuffers) {
                merged.addAll(DexClassNameReader.readClassNames(buf))
            }
        }
        return ArrayList(merged)
    }

    fun clearAllGeneratedFiles() {
        runCatching { generationsRoot.deleteRecursively() }
        runCatching { legacyOptRoot.deleteRecursively() }
    }

    /**
     * Prunes old generation artifacts asynchronously after a reload succeeds while preserving
     * EVERY file in [keepArtifactNames] (i.e. all layers in active and queued delta stacks).
     * Also clears any legacy `code_cache/flashftc/opt` directory left behind by older versions.
     */
    fun cleanupOldGenerations(keepArtifactNames: Set<String>) {
        if (keepArtifactNames.isNotEmpty()) {
            pruneDirectory(generationsRoot, keepArtifactNames, extraKeepCount = 1)
        }
        if (legacyOptRoot.exists()) {
            runCatching { legacyOptRoot.deleteRecursively() }
        }
    }

    companion object {
        internal fun isZipPayload(bytes: ByteArray): Boolean =
            bytes.size >= 4 &&
                bytes[0] == 'P'.code.toByte() &&
                bytes[1] == 'K'.code.toByte()

        internal fun joinDexPaths(dexFiles: List<File>): String =
            dexFiles.joinToString(File.pathSeparator) { it.absolutePath }

        internal fun pruneDirectory(root: File, keepNames: Set<String>, extraKeepCount: Int = 1) {
            val children = root.listFiles()?.sortedByDescending { it.lastModified() } ?: return
            var extraKept = 0
            for (child in children) {
                if (child.name in keepNames) {
                    continue
                }
                if (extraKept < extraKeepCount) {
                    extraKept++
                    continue
                }
                runCatching {
                    if (child.isDirectory) child.deleteRecursively() else child.delete()
                }
            }
        }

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
