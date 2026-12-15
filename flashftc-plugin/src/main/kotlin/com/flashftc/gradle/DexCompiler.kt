package com.flashftc.gradle

import com.flashftc.protocol.FlashConstants
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal data class DexCompileStats(
    val strategy: String,
    val totalClasses: Int,
    val compiledClasses: Int,
    val cachedClasses: Int,
    val removedClasses: Int,
    val compileMs: Long,
    val mergeMs: Long,
)

internal data class DexCompileResult(
    val dexBytes: ByteArray,
    val stats: DexCompileStats,
)

internal data class CachedDexInput(
    val binaryName: String,
    val diskFile: File,
    val bytesProvider: () -> ByteArray,
)

internal interface DexBackend {
    val name: String
    val supportsIncrementalPerClass: Boolean

    /**
     * Compiles [classFiles] into intermediate per-class-file DEX blobs (with synthetics combined
     * into each originating class's DEX), keyed by JVM class descriptor (e.g. `Lorg/example/Foo;`).
     * Returns `null` if per-class compilation is unsupported by this backend.
     */
    fun compilePerClass(
        classFiles: List<File>,
        minApi: Int,
        androidJar: File?,
        classpathFiles: List<File>,
        workDir: File,
    ): Map<String, ByteArray>?

    /**
     * Merges already-desugared intermediate per-class DEX files into a final `classes.dex`
     * (or multi-dex ZIP if >64K methods) without running desugaring or scanning classpath jars.
     */
    fun mergeDexes(
        dexInputs: List<CachedDexInput>,
        minApi: Int,
        workDir: File,
    ): ByteArray

    /** Full single-shot compilation fallback directly from `.class` files to final DEX payload. */
    fun compileFull(
        classes: List<ScannedClassInfo>,
        minApi: Int,
        androidJar: File?,
        classpathFiles: List<File>,
        workDir: File,
    ): ByteArray
}

/**
 * Compiles filtered `.class` files into an Android `.dex` (or multi-dex `.jar`) payload using D8.
 *
 * Uses a persistent per-class intermediate DEX cache (`build/intermediates/flashftc/dex-cache/`)
 * paired with an in-memory warm-daemon mirror:
 * 1. **0-change fast path (~1 ms)**: if the exact set of `(binaryName, contentSha256)` + `minApi`
 *    matches the cached merged payload, skips D8 completely.
 * 2. **Incremental per-class D8 + fast merge (~35–55 ms for 1-file edit vs ~200–300 ms full)**:
 *    - Only compiles the 1–5 actually modified `.class` files using in-process D8
 *      (`DexFilePerClassFileConsumer` + `setIntermediate(true)` + direct `Path` inputs, zero temp JAR).
 *    - Deletes stale cached `.dex` files for removed or newly-`@Pinned` classes.
 *    - Runs a fast desugar-free D8 merge (`setDisableDesugaring(true)` + in-memory `DexIndexedConsumer`)
 *      across all cached per-class DEXs with zero classpath/android.jar scanning.
 * 3. **SDK `d8` CLI fallback**: automatically used if `com.android.tools.r8.D8` is absent from the
 *    plugin classpath.
 */
internal object DexCompiler {
    private const val CACHE_HEADER = "#flashftc-dex-cache-v1"
    private const val INDEX_FILE_NAME = "index.tsv"
    private const val MERGED_FILE_NAME = "merged.dex"
    private const val MAX_MEMORY_CACHE_BYTES = 16L * 1024L * 1024L

    private data class DiskIndexEntry(
        val binaryName: String,
        val classSha256: String,
        val dexFileName: String,
    )

    private data class DiskCacheIndex(
        val minApi: Int,
        val mergedKey: String?,
        val entries: MutableMap<String, DiskIndexEntry>,
    )

    private data class MemoryDexEntry(
        val classSha256: String,
        val dexBytes: ByteArray,
    )

    private class MemoryDirCache(
        @Volatile var minApi: Int,
        val entries: ConcurrentHashMap<String, MemoryDexEntry> = ConcurrentHashMap(),
    )

    private val memoryCaches = ConcurrentHashMap<String, MemoryDirCache>()
    private val approxMemoryBytes = java.util.concurrent.atomic.AtomicLong(0L)

    fun compile(
        classes: List<ScannedClassInfo>,
        minApi: Int,
        androidJar: File?,
        classDirectories: Collection<File> = emptyList(),
        classpathFiles: Collection<File>,
        cacheDir: File,
        workDir: File,
        androidSdkDir: File?,
        incremental: Boolean = true,
        backendOverride: DexBackend? = null,
    ): DexCompileResult {
        require(classes.isNotEmpty()) {
            "No hot-reloadable .class files found to dex. Check flashFtc.hotReloadPackages."
        }

        val backend = backendOverride
            ?: InProcessR8DexBackend.createIfAvailable()
            ?: CliD8DexBackend(androidSdkDir)

        val validClasspath = buildValidClasspath(classDirectories, classpathFiles)

        if (!incremental || !backend.supportsIncrementalPerClass) {
            val t0 = System.nanoTime()
            val dexBytes = backend.compileFull(
                classes = classes,
                minApi = minApi,
                androidJar = androidJar,
                classpathFiles = validClasspath,
                workDir = workDir,
            )
            val compileMs = (System.nanoTime() - t0) / 1_000_000L
            return DexCompileResult(
                dexBytes = dexBytes,
                stats = DexCompileStats(
                    strategy = "full-${backend.name}",
                    totalClasses = classes.size,
                    compiledClasses = classes.size,
                    cachedClasses = 0,
                    removedClasses = 0,
                    compileMs = compileMs,
                    mergeMs = 0L,
                ),
            )
        }

        return compileIncremental(
            classes = classes,
            minApi = minApi,
            androidJar = androidJar,
            validClasspath = validClasspath,
            cacheDir = cacheDir,
            workDir = workDir,
            backend = backend,
        )
    }

    fun compileToDexBytes(
        classes: List<ScannedClassInfo>,
        minApi: Int,
        androidJar: File?,
        classpathFiles: Collection<File>,
        workDir: File,
        androidSdkDir: File?,
        cacheDir: File = File(workDir.parentFile ?: workDir, "dex-cache"),
        classDirectories: Collection<File> = emptyList(),
        incremental: Boolean = true,
    ): ByteArray = compile(
        classes = classes,
        minApi = minApi,
        androidJar = androidJar,
        classDirectories = classDirectories,
        classpathFiles = classpathFiles,
        cacheDir = cacheDir,
        workDir = workDir,
        androidSdkDir = androidSdkDir,
        incremental = incremental,
    ).dexBytes

    private fun compileIncremental(
        classes: List<ScannedClassInfo>,
        minApi: Int,
        androidJar: File?,
        validClasspath: List<File>,
        cacheDir: File,
        workDir: File,
        backend: DexBackend,
    ): DexCompileResult {
        cacheDir.mkdirs()
        val cacheKeyPath = runCatching { cacheDir.canonicalPath }.getOrElse { cacheDir.absolutePath }
        val mergedKey = computeMergedKey(classes, minApi)
        val mergedFile = File(cacheDir, MERGED_FILE_NAME)

        var index = loadDiskIndex(cacheDir, minApi)
        if (index == null) {
            // Fresh cache, version mismatch, or minApi changed -> wipe cleanly
            clearCacheDirectory(cacheDir, cacheKeyPath)
            index = DiskCacheIndex(minApi = minApi, mergedKey = null, entries = LinkedHashMap())
        }

        val memCache = getOrResetMemoryCache(cacheKeyPath, minApi)

        // 0-change instant fast path: exact same class set, hashes, and minApi
        if (index.mergedKey == mergedKey && mergedFile.isFile && mergedFile.length() > 0L) {
            val existingMerged = mergedFile.readBytes()
            return DexCompileResult(
                dexBytes = existingMerged,
                stats = DexCompileStats(
                    strategy = "cache-hit",
                    totalClasses = classes.size,
                    compiledClasses = 0,
                    cachedClasses = classes.size,
                    removedClasses = 0,
                    compileMs = 0L,
                    mergeMs = 0L,
                ),
            )
        }

        val currentByName = LinkedHashMap<String, ScannedClassInfo>(classes.size)
        for (cls in classes) {
            currentByName[cls.binaryName] = cls
        }

        // Remove stale .dex files for deleted or newly-pinned/excluded classes
        val removedNames = index.entries.keys.filter { it !in currentByName }
        for (removed in removedNames) {
            val oldEntry = index.entries.remove(removed)
            if (oldEntry != null) {
                File(cacheDir, oldEntry.dexFileName).delete()
            }
            removeMemoryEntry(memCache, removed)
        }

        // Identify changed or missing classes
        var changedClasses = ArrayList<ScannedClassInfo>()
        for (cls in classes) {
            val cached = index.entries[cls.binaryName]
            val dexFile = cached?.let { File(cacheDir, it.dexFileName) }
            if (cached == null || cached.classSha256 != cls.contentSha256 || dexFile == null || !dexFile.isFile) {
                changedClasses.add(cls)
            }
        }

        // For minApi < 24, Java 8 default/static interface methods require cross-class desugaring.
        // If an interface changed or was removed at minApi < 24, invalidate all cached entries
        // so implementing/calling classes re-desugar cleanly. At minApi >= 24 (FTC default),
        // default/static interface methods are native on ART and need no cross-class invalidation.
        if (minApi < 24 && (changedClasses.any { it.isInterface } || removedNames.isNotEmpty())) {
            clearCacheDirectory(cacheDir, cacheKeyPath)
            index = DiskCacheIndex(minApi = minApi, mergedKey = null, entries = LinkedHashMap())
            changedClasses = ArrayList(classes)
        }

        var compileMs = 0L
        if (changedClasses.isNotEmpty()) {
            val tCompile = System.nanoTime()
            val expectedByDescriptor = HashMap<String, ScannedClassInfo>(changedClasses.size)
            for (cls in changedClasses) {
                expectedByDescriptor[toDescriptor(cls.binaryName)] = cls
            }

            val produced = backend.compilePerClass(
                classFiles = changedClasses.map { it.file },
                minApi = minApi,
                androidJar = androidJar,
                classpathFiles = validClasspath,
                workDir = workDir,
            )
            compileMs = (System.nanoTime() - tCompile) / 1_000_000L

            // Strict correctness guard: every changed class must have a matching per-class DEX
            // and no unexpected extra top-level synthetic primary descriptors should be missed.
            if (produced == null || produced.keys != expectedByDescriptor.keys) {
                val tFull = System.nanoTime()
                val fullBytes = backend.compileFull(
                    classes = classes,
                    minApi = minApi,
                    androidJar = androidJar,
                    classpathFiles = validClasspath,
                    workDir = workDir,
                )
                val fullMs = (System.nanoTime() - tFull) / 1_000_000L
                clearCacheDirectory(cacheDir, cacheKeyPath)
                return DexCompileResult(
                    dexBytes = fullBytes,
                    stats = DexCompileStats(
                        strategy = "fallback-full-${backend.name}",
                        totalClasses = classes.size,
                        compiledClasses = classes.size,
                        cachedClasses = 0,
                        removedClasses = removedNames.size,
                        compileMs = compileMs + fullMs,
                        mergeMs = 0L,
                    ),
                )
            }

            for ((descriptor, dexBytes) in produced) {
                val cls = expectedByDescriptor.getValue(descriptor)
                val dexFileName = dexFileNameFor(cls.binaryName)
                val dexFile = File(cacheDir, dexFileName)
                dexFile.writeBytes(dexBytes)
                index.entries[cls.binaryName] = DiskIndexEntry(
                    binaryName = cls.binaryName,
                    classSha256 = cls.contentSha256,
                    dexFileName = dexFileName,
                )
                putMemoryEntry(memCache, cls.binaryName, cls.contentSha256, dexBytes)
            }
        }

        // Assemble inputs in deterministic sorted order for fast desugar-free D8 merge
        val mergeInputs = ArrayList<CachedDexInput>(classes.size)
        for (cls in classes) {
            val entry = index.entries.getValue(cls.binaryName)
            val diskFile = File(cacheDir, entry.dexFileName)
            mergeInputs.add(
                CachedDexInput(
                    binaryName = cls.binaryName,
                    diskFile = diskFile,
                    bytesProvider = {
                        val mem = memCache.entries[cls.binaryName]
                        if (mem != null && mem.classSha256 == entry.classSha256 && diskFile.isFile) {
                            mem.dexBytes
                        } else {
                            val loaded = diskFile.readBytes()
                            putMemoryEntry(memCache, cls.binaryName, entry.classSha256, loaded)
                            loaded
                        }
                    },
                )
            )
        }

        val tMerge = System.nanoTime()
        val finalDexBytes = backend.mergeDexes(
            dexInputs = mergeInputs,
            minApi = minApi,
            workDir = workDir,
        )
        val mergeMs = (System.nanoTime() - tMerge) / 1_000_000L

        // Persist merged artifact & updated index atomically
        writeFileAtomically(mergedFile, finalDexBytes)
        saveDiskIndex(cacheDir, minApi, mergedKey, index.entries.values)

        return DexCompileResult(
            dexBytes = finalDexBytes,
            stats = DexCompileStats(
                strategy = "incremental-${backend.name}",
                totalClasses = classes.size,
                compiledClasses = changedClasses.size,
                cachedClasses = classes.size - changedClasses.size,
                removedClasses = removedNames.size,
                compileMs = compileMs,
                mergeMs = mergeMs,
            ),
        )
    }

    private fun buildValidClasspath(
        classDirectories: Collection<File>,
        classpathFiles: Collection<File>,
    ): List<File> {
        val seen = LinkedHashSet<String>()
        val result = ArrayList<File>(classDirectories.size + classpathFiles.size)
        fun consider(file: File) {
            if (!file.exists()) return
            val valid = file.isDirectory ||
                file.name.endsWith(".jar", ignoreCase = true) ||
                file.name.endsWith(".zip", ignoreCase = true) ||
                file.name.endsWith(".class", ignoreCase = true)
            if (!valid) return
            val key = file.absolutePath
            if (seen.add(key)) {
                result.add(file)
            }
        }
        classDirectories.forEach(::consider)
        classpathFiles.forEach(::consider)
        return result
    }

    private fun computeMergedKey(classes: List<ScannedClassInfo>, minApi: Int): String {
        val sb = StringBuilder(classes.size * 96 + 32)
        sb.append("minApi=").append(minApi).append('\n')
        for (cls in classes) {
            sb.append(cls.binaryName).append('=').append(cls.contentSha256).append('\n')
        }
        return FlashConstants.sha256Hex(sb.toString().toByteArray(Charsets.UTF_8))
    }

    private fun loadDiskIndex(cacheDir: File, expectedMinApi: Int): DiskCacheIndex? {
        val indexFile = File(cacheDir, INDEX_FILE_NAME)
        if (!indexFile.isFile) return null
        return try {
            val lines = indexFile.readLines(Charsets.UTF_8)
            if (lines.isEmpty() || lines[0] != CACHE_HEADER) return null
            var minApi = -1
            var mergedKey: String? = null
            val entries = LinkedHashMap<String, DiskIndexEntry>(lines.size)
            for (i in 1 until lines.size) {
                val line = lines[i]
                if (line.isEmpty()) continue
                if (line.startsWith("minApi=")) {
                    minApi = line.substringAfter("minApi=").toIntOrNull() ?: return null
                } else if (line.startsWith("mergedKey=")) {
                    mergedKey = line.substringAfter("mergedKey=").takeIf { it.isNotEmpty() }
                } else {
                    val parts = line.split('\t')
                    if (parts.size != 3) return null
                    entries[parts[0]] = DiskIndexEntry(
                        binaryName = parts[0],
                        classSha256 = parts[1],
                        dexFileName = parts[2],
                    )
                }
            }
            if (minApi != expectedMinApi) return null
            DiskCacheIndex(minApi = minApi, mergedKey = mergedKey, entries = entries)
        } catch (_: Exception) {
            null
        }
    }

    private fun saveDiskIndex(
        cacheDir: File,
        minApi: Int,
        mergedKey: String,
        entries: Collection<DiskIndexEntry>,
    ) {
        val sb = StringBuilder(entries.size * 128 + 128)
        sb.append(CACHE_HEADER).append('\n')
        sb.append("minApi=").append(minApi).append('\n')
        sb.append("mergedKey=").append(mergedKey).append('\n')
        for (entry in entries.sortedBy { it.binaryName }) {
            sb.append(entry.binaryName)
                .append('\t')
                .append(entry.classSha256)
                .append('\t')
                .append(entry.dexFileName)
                .append('\n')
        }
        writeFileAtomically(File(cacheDir, INDEX_FILE_NAME), sb.toString().toByteArray(Charsets.UTF_8))
    }

    private fun writeFileAtomically(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeBytes(bytes)
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Exception) {
                target.writeBytes(bytes)
                tmp.delete()
            }
        }
    }

    private fun clearCacheDirectory(cacheDir: File, cacheKeyPath: String) {
        if (cacheDir.exists()) {
            cacheDir.listFiles()?.forEach { it.deleteRecursively() }
        }
        cacheDir.mkdirs()
        val old = memoryCaches.remove(cacheKeyPath)
        if (old != null) {
            var freed = 0L
            for (v in old.entries.values) freed += v.dexBytes.size
            approxMemoryBytes.addAndGet(-freed)
        }
    }

    private fun getOrResetMemoryCache(cacheKeyPath: String, minApi: Int): MemoryDirCache {
        val existing = memoryCaches[cacheKeyPath]
        if (existing != null && existing.minApi == minApi) {
            return existing
        }
        val fresh = MemoryDirCache(minApi = minApi)
        val prev = memoryCaches.put(cacheKeyPath, fresh)
        if (prev != null) {
            var freed = 0L
            for (v in prev.entries.values) freed += v.dexBytes.size
            approxMemoryBytes.addAndGet(-freed)
        }
        return fresh
    }

    private fun putMemoryEntry(cache: MemoryDirCache, binaryName: String, sha256: String, dexBytes: ByteArray) {
        if (approxMemoryBytes.get() + dexBytes.size > MAX_MEMORY_CACHE_BYTES) {
            memoryCaches.clear()
            approxMemoryBytes.set(0L)
        }
        val prev = cache.entries.put(binaryName, MemoryDexEntry(sha256, dexBytes))
        val delta = dexBytes.size.toLong() - (prev?.dexBytes?.size?.toLong() ?: 0L)
        approxMemoryBytes.addAndGet(delta)
    }

    private fun removeMemoryEntry(cache: MemoryDirCache, binaryName: String) {
        val prev = cache.entries.remove(binaryName)
        if (prev != null) {
            approxMemoryBytes.addAndGet(-prev.dexBytes.size.toLong())
        }
    }

    internal fun clearMemoryCachesForTesting() {
        memoryCaches.clear()
        approxMemoryBytes.set(0L)
    }

    internal fun toDescriptor(binaryName: String): String =
        "L${binaryName.replace('.', '/')};"

    private fun dexFileNameFor(binaryName: String): String {
        val hashPrefix = FlashConstants.sha256Hex(binaryName.toByteArray(Charsets.UTF_8)).take(16)
        val shortHint = binaryName.substringAfterLast('.')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .take(40)
        return "${hashPrefix}_${shortHint}.dex"
    }

    internal fun packDexOutputs(dexByIndex: Map<Int, ByteArray>): ByteArray {
        if (dexByIndex.isEmpty()) {
            throw IllegalStateException("D8 completed without emitting any .dex output")
        }
        val sorted = dexByIndex.entries.sortedBy { it.key }
        if (sorted.size == 1) {
            return sorted.first().value
        }
        val baos = ByteArrayOutputStream(sorted.sumOf { it.value.size } + 512)
        ZipOutputStream(baos).use { zos ->
            for ((idx, bytes) in sorted) {
                val name = if (idx == 0) "classes.dex" else "classes${idx + 1}.dex"
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    internal fun findD8Binary(androidSdkDir: File?): File? {
        val isWin = System.getProperty("os.name", "").lowercase().contains("win")
        val exeName = if (isWin) "d8.bat" else "d8"

        val sdkDirs = listOfNotNull(
            androidSdkDir,
            System.getenv("ANDROID_HOME")?.let(::File),
            System.getenv("ANDROID_SDK_ROOT")?.let(::File),
            File(System.getProperty("user.home", ""), "Android/Sdk"),
            File(System.getProperty("user.home", ""), "Library/Android/sdk"),
        ).distinct()

        for (sdk in sdkDirs) {
            val buildTools = File(sdk, "build-tools")
            if (!buildTools.isDirectory) continue
            val versions = buildTools.listFiles { f -> f.isDirectory }
                ?.sortedWith(compareByDescending<File> { versionKey(it.name) })
                .orEmpty()
            for (ver in versions) {
                val candidate = File(ver, exeName)
                if (candidate.isFile && candidate.canExecute()) {
                    return candidate
                }
            }
        }
        return null
    }

    private fun versionKey(name: String): String {
        return name.split('.', '-').joinToString(".") { part ->
            part.toIntOrNull()?.let { "%05d".format(it) } ?: part
        }
    }
}

/**
 * In-process R8/D8 reflection backend running inside the warm Gradle daemon JVM with:
 * - Zero JVM startup overhead
 * - Reusable daemon thread pool via `D8.run(D8Command, ExecutorService)`
 * - In-memory `DexFilePerClassFileConsumer` + `DexIndexedConsumer` (zero temp JARs or dex dirs)
 * - Direct `addProgramFiles(List<Path>)` and `addDexProgramData(byte[], Origin)`
 */
internal class InProcessR8DexBackend private constructor(
    private val loader: ClassLoader,
    private val d8Class: Class<*>,
    private val d8CommandClass: Class<*>,
    private val diagHandlerClass: Class<*>?,
    private val programConsumerClass: Class<*>,
    private val dexIndexedConsumerClass: Class<*>,
    private val dexPerClassFileConsumerClass: Class<*>,
    private val originClass: Class<*>,
    private val originUnknown: Any,
    private val runWithExecutorMethod: Method?,
    private val runMethod: Method,
    private val builderWithDiagMethod: Method?,
    private val builderNoArgMethod: Method,
) : DexBackend {
    override val name: String = "in-process"
    override val supportsIncrementalPerClass: Boolean = true

    override fun compilePerClass(
        classFiles: List<File>,
        minApi: Int,
        androidJar: File?,
        classpathFiles: List<File>,
        workDir: File,
    ): Map<String, ByteArray>? {
        val produced = ConcurrentHashMap<String, ByteArray>()
        val errors = ArrayList<String>()

        val consumerProxy = Proxy.newProxyInstance(
            loader,
            arrayOf(dexPerClassFileConsumerClass),
        ) { proxy, method, args ->
            when (method.name) {
                "accept" -> {
                    val primaryDesc = args?.getOrNull(0) as? String
                    val rawData = args?.getOrNull(1)
                    if (primaryDesc != null && rawData != null) {
                        val bytes = extractByteData(rawData)
                        if (bytes != null) {
                            produced[primaryDesc] = bytes
                        }
                    }
                    null
                }
                "combineSyntheticClassesWithPrimaryClass" -> java.lang.Boolean.TRUE
                "acquireByteBuffer" -> ByteBuffer.allocate((args?.getOrNull(0) as? Int) ?: 0)
                "releaseByteBuffer", "finished", "getDataResourceConsumer" -> null
                "toString" -> "FlashFTC-DexFilePerClassFileConsumer"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.getOrNull(0)
                else -> null
            }
        }

        return try {
            val builder = createBuilder(errors)
            val builderClass = builder.javaClass
            builderClass.getMethod("setMinApiLevel", Int::class.javaPrimitiveType).invoke(builder, minApi)
            builderClass.getMethod("setIntermediate", Boolean::class.javaPrimitiveType).invoke(builder, true)
            builderClass.getMethod("setProgramConsumer", programConsumerClass).invoke(builder, consumerProxy)
            builderClass.getMethod("addProgramFiles", Collection::class.java)
                .invoke(builder, classFiles.map { it.toPath() })

            if (androidJar != null && androidJar.isFile) {
                builderClass.getMethod("addLibraryFiles", Collection::class.java)
                    .invoke(builder, listOf(androidJar.toPath()))
            }
            if (classpathFiles.isNotEmpty()) {
                runCatching {
                    builderClass.getMethod("addClasspathFiles", Collection::class.java)
                        .invoke(builder, classpathFiles.map { it.toPath() })
                }
            }

            val command = builderClass.getMethod("build").invoke(builder)
            invokeD8Run(command)
            produced
        } catch (_: NoSuchMethodException) {
            null
        } catch (e: InvocationTargetException) {
            val cause = e.targetException ?: e
            val extra = if (errors.isNotEmpty()) " (${errors.joinToString("; ")})" else ""
            throw IllegalStateException("In-process D8 per-class dexing failed: ${cause.message}$extra", cause)
        }
    }

    override fun mergeDexes(
        dexInputs: List<CachedDexInput>,
        minApi: Int,
        workDir: File,
    ): ByteArray {
        val dexByIndex = ConcurrentHashMap<Int, ByteArray>()
        val errors = ArrayList<String>()
        val consumerProxy = createDexIndexedConsumer(dexByIndex)

        try {
            val builder = createBuilder(errors)
            val builderClass = builder.javaClass
            builderClass.getMethod("setMinApiLevel", Int::class.javaPrimitiveType).invoke(builder, minApi)
            runCatching {
                builderClass.getMethod("setDisableDesugaring", Boolean::class.javaPrimitiveType)
                    .invoke(builder, true)
            }
            builderClass.getMethod("setProgramConsumer", programConsumerClass).invoke(builder, consumerProxy)

            val addDexProgramData = runCatching {
                builderClass.getMethod("addDexProgramData", ByteArray::class.java, originClass)
            }.getOrNull()

            if (addDexProgramData != null) {
                for (input in dexInputs) {
                    addDexProgramData.invoke(builder, input.bytesProvider(), originUnknown)
                }
            } else {
                builderClass.getMethod("addProgramFiles", Collection::class.java)
                    .invoke(builder, dexInputs.map { it.diskFile.toPath() })
            }

            val command = builderClass.getMethod("build").invoke(builder)
            invokeD8Run(command)
            return DexCompiler.packDexOutputs(dexByIndex)
        } catch (e: InvocationTargetException) {
            val cause = e.targetException ?: e
            val extra = if (errors.isNotEmpty()) " (${errors.joinToString("; ")})" else ""
            throw IllegalStateException("In-process D8 merge failed: ${cause.message}$extra", cause)
        }
    }

    override fun compileFull(
        classes: List<ScannedClassInfo>,
        minApi: Int,
        androidJar: File?,
        classpathFiles: List<File>,
        workDir: File,
    ): ByteArray {
        val dexByIndex = ConcurrentHashMap<Int, ByteArray>()
        val errors = ArrayList<String>()
        val consumerProxy = createDexIndexedConsumer(dexByIndex)

        try {
            val builder = createBuilder(errors)
            val builderClass = builder.javaClass
            builderClass.getMethod("setMinApiLevel", Int::class.javaPrimitiveType).invoke(builder, minApi)
            builderClass.getMethod("setProgramConsumer", programConsumerClass).invoke(builder, consumerProxy)
            builderClass.getMethod("addProgramFiles", Collection::class.java)
                .invoke(builder, classes.map { it.file.toPath() })

            if (androidJar != null && androidJar.isFile) {
                builderClass.getMethod("addLibraryFiles", Collection::class.java)
                    .invoke(builder, listOf(androidJar.toPath()))
            }
            if (classpathFiles.isNotEmpty()) {
                runCatching {
                    builderClass.getMethod("addClasspathFiles", Collection::class.java)
                        .invoke(builder, classpathFiles.map { it.toPath() })
                }
            }

            val command = builderClass.getMethod("build").invoke(builder)
            invokeD8Run(command)
            return DexCompiler.packDexOutputs(dexByIndex)
        } catch (e: InvocationTargetException) {
            val cause = e.targetException ?: e
            val extra = if (errors.isNotEmpty()) " (${errors.joinToString("; ")})" else ""
            throw IllegalStateException("In-process D8 full dexing failed: ${cause.message}$extra", cause)
        }
    }

    private fun createBuilder(errors: MutableList<String>): Any {
        if (diagHandlerClass != null && diagHandlerClass.isInterface && builderWithDiagMethod != null) {
            val handlerProxy = Proxy.newProxyInstance(
                loader,
                arrayOf(diagHandlerClass),
            ) { proxy, method, args ->
                when (method.name) {
                    "error" -> {
                        val diag = args?.getOrNull(0)
                        if (diag != null) {
                            val msg = runCatching {
                                diag.javaClass.getMethod("getDiagnosticMessage").invoke(diag)?.toString()
                            }.getOrNull() ?: diag.toString()
                            synchronized(errors) { errors.add(msg) }
                            System.err.println("FlashFTC D8 error: $msg")
                        }
                        null
                    }
                    "toString" -> "FlashFTC-DiagnosticsHandler"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.getOrNull(0)
                    else -> null
                }
            }
            return builderWithDiagMethod.invoke(null, handlerProxy)
        }
        return builderNoArgMethod.invoke(null)
    }

    private fun createDexIndexedConsumer(dexByIndex: ConcurrentHashMap<Int, ByteArray>): Any {
        return Proxy.newProxyInstance(
            loader,
            arrayOf(dexIndexedConsumerClass),
        ) { proxy, method, args ->
            when (method.name) {
                "accept" -> {
                    val fileIndex = args?.getOrNull(0) as? Int
                    val rawData = args?.getOrNull(1)
                    if (fileIndex != null && rawData != null) {
                        val bytes = extractByteData(rawData)
                        if (bytes != null) {
                            dexByIndex[fileIndex] = bytes
                        }
                    }
                    null
                }
                "acquireByteBuffer" -> ByteBuffer.allocate((args?.getOrNull(0) as? Int) ?: 0)
                "releaseByteBuffer", "finished", "getDataResourceConsumer" -> null
                "toString" -> "FlashFTC-DexIndexedConsumer"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.getOrNull(0)
                else -> null
            }
        }
    }

    private fun extractByteData(rawData: Any): ByteArray? {
        if (rawData is ByteArray) return rawData.copyOf()
        return runCatching {
            rawData.javaClass.getMethod("copyByteData").invoke(rawData) as? ByteArray
        }.getOrNull()
    }

    private fun invokeD8Run(command: Any) {
        if (runWithExecutorMethod != null) {
            runWithExecutorMethod.invoke(null, command, sharedExecutor)
        } else {
            runMethod.invoke(null, command)
        }
    }

    companion object {
        private val sharedExecutor: ExecutorService by lazy {
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
            val counter = AtomicInteger(1)
            Executors.newFixedThreadPool(threads) { runnable ->
                Thread(runnable, "flashftc-d8-${counter.getAndIncrement()}").apply {
                    isDaemon = true
                }
            }
        }

        fun createIfAvailable(explicitLoader: ClassLoader? = null): InProcessR8DexBackend? {
            val loaders = listOfNotNull(
                explicitLoader,
                Thread.currentThread().contextClassLoader,
                DexCompiler::class.java.classLoader,
            ).distinct()

            for (loader in loaders) {
                val backend = tryLoadFrom(loader)
                if (backend != null) return backend
            }
            return null
        }

        private fun tryLoadFrom(loader: ClassLoader): InProcessR8DexBackend? {
            return try {
                val d8Class = Class.forName("com.android.tools.r8.D8", true, loader)
                val d8CommandClass = Class.forName("com.android.tools.r8.D8Command", true, loader)
                val programConsumerClass = Class.forName("com.android.tools.r8.ProgramConsumer", true, loader)
                val dexIndexedConsumerClass = Class.forName("com.android.tools.r8.DexIndexedConsumer", true, loader)
                val dexPerClassFileConsumerClass =
                    Class.forName("com.android.tools.r8.DexFilePerClassFileConsumer", true, loader)
                val originClass = Class.forName("com.android.tools.r8.origin.Origin", true, loader)
                val diagHandlerClass = runCatching {
                    Class.forName("com.android.tools.r8.DiagnosticsHandler", true, loader)
                }.getOrNull()

                if (!dexIndexedConsumerClass.isInterface || !dexPerClassFileConsumerClass.isInterface) {
                    return null
                }

                val originUnknown = originClass.getMethod("unknown").invoke(null) ?: return null
                val runMethod = d8Class.getMethod("run", d8CommandClass)
                val runWithExecutorMethod = runCatching {
                    d8Class.getMethod("run", d8CommandClass, ExecutorService::class.java)
                }.getOrNull()
                val builderNoArgMethod = d8CommandClass.getMethod("builder")
                val builderWithDiagMethod = diagHandlerClass?.let { dh ->
                    runCatching { d8CommandClass.getMethod("builder", dh) }.getOrNull()
                }

                InProcessR8DexBackend(
                    loader = loader,
                    d8Class = d8Class,
                    d8CommandClass = d8CommandClass,
                    diagHandlerClass = diagHandlerClass,
                    programConsumerClass = programConsumerClass,
                    dexIndexedConsumerClass = dexIndexedConsumerClass,
                    dexPerClassFileConsumerClass = dexPerClassFileConsumerClass,
                    originClass = originClass,
                    originUnknown = originUnknown,
                    runWithExecutorMethod = runWithExecutorMethod,
                    runMethod = runMethod,
                    builderWithDiagMethod = builderWithDiagMethod,
                    builderNoArgMethod = builderNoArgMethod,
                )
            } catch (_: Throwable) {
                null
            }
        }
    }
}

/**
 * Fallback backend invoking the Android SDK `d8` CLI binary (`$ANDROID_HOME/build-tools/<latest>/d8`).
 * Uses `@argfile` to avoid temporary input JARs and Windows CLI length limits, and propagates
 * the current JVM's `java.home` onto `PATH` so `d8` can always spawn `java`.
 */
internal class CliD8DexBackend(
    private val androidSdkDir: File?,
) : DexBackend {
    override val name: String = "cli"
    override val supportsIncrementalPerClass: Boolean = true

    override fun compilePerClass(
        classFiles: List<File>,
        minApi: Int,
        androidJar: File?,
        classpathFiles: List<File>,
        workDir: File,
    ): Map<String, ByteArray>? {
        val outDir = File(workDir, "cli-per-class").apply {
            deleteRecursively()
            mkdirs()
        }
        val args = ArrayList<String>()
        args.add("--intermediate")
        args.add("--file-per-class-file")
        args.add("--min-api")
        args.add(minApi.toString())
        args.add("--output")
        args.add(outDir.absolutePath)
        if (androidJar != null && androidJar.isFile) {
            args.add("--lib")
            args.add(androidJar.absolutePath)
        }
        for (cp in classpathFiles) {
            args.add("--classpath")
            args.add(cp.absolutePath)
        }
        for (cf in classFiles) {
            args.add(cf.absolutePath)
        }

        runD8Process(args, workDir)

        val produced = LinkedHashMap<String, ByteArray>()
        val rootPath = outDir.toPath()
        outDir.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".dex") }
            .forEach { dexFile ->
                val rel = rootPath.relativize(dexFile.toPath()).toString().replace(File.separatorChar, '/')
                val descriptor = "L${rel.removeSuffix(".dex")};"
                produced[descriptor] = dexFile.readBytes()
            }
        return produced
    }

    override fun mergeDexes(
        dexInputs: List<CachedDexInput>,
        minApi: Int,
        workDir: File,
    ): ByteArray {
        val outDir = File(workDir, "cli-merge-out").apply {
            deleteRecursively()
            mkdirs()
        }
        val args = ArrayList<String>(dexInputs.size + 6)
        args.add("--min-api")
        args.add(minApi.toString())
        args.add("--no-desugaring")
        args.add("--output")
        args.add(outDir.absolutePath)
        for (input in dexInputs) {
            args.add(input.diskFile.absolutePath)
        }

        runD8Process(args, workDir)
        return readOutputDir(outDir)
    }

    override fun compileFull(
        classes: List<ScannedClassInfo>,
        minApi: Int,
        androidJar: File?,
        classpathFiles: List<File>,
        workDir: File,
    ): ByteArray {
        val outDir = File(workDir, "cli-full-out").apply {
            deleteRecursively()
            mkdirs()
        }
        val args = ArrayList<String>(classes.size + classpathFiles.size * 2 + 8)
        args.add("--min-api")
        args.add(minApi.toString())
        args.add("--output")
        args.add(outDir.absolutePath)
        if (androidJar != null && androidJar.isFile) {
            args.add("--lib")
            args.add(androidJar.absolutePath)
        }
        for (cp in classpathFiles) {
            args.add("--classpath")
            args.add(cp.absolutePath)
        }
        for (cls in classes) {
            args.add(cls.file.absolutePath)
        }

        runD8Process(args, workDir)
        return readOutputDir(outDir)
    }

    private fun readOutputDir(outDir: File): ByteArray {
        val dexFiles = outDir.listFiles { f -> f.isFile && f.name.endsWith(".dex") }
            ?.sortedWith(compareBy<File> { dexFileIndex(it.name) }.thenBy { it.name })
            .orEmpty()
        if (dexFiles.isEmpty()) {
            throw IllegalStateException("D8 CLI completed without emitting any .dex files in ${outDir.absolutePath}")
        }
        val map = LinkedHashMap<Int, ByteArray>(dexFiles.size)
        dexFiles.forEachIndexed { idx, file -> map[idx] = file.readBytes() }
        return DexCompiler.packDexOutputs(map)
    }

    private fun dexFileIndex(fileName: String): Int {
        if (fileName == "classes.dex") return 0
        val num = fileName.removePrefix("classes").removeSuffix(".dex").toIntOrNull()
        return if (num != null && num >= 2) num - 1 else Int.MAX_VALUE
    }

    private fun runD8Process(d8Args: List<String>, workDir: File) {
        val d8Binary = DexCompiler.findD8Binary(androidSdkDir)
            ?: throw IllegalStateException(
                "Could not locate Android SDK 'd8' binary. Install Android build-tools or set ANDROID_HOME."
            )

        workDir.mkdirs()
        // Use @argfile to keep command line short across all OSes without building a temporary JAR
        val argFile = File(workDir, "d8-args.txt")
        argFile.writeText(
            d8Args.joinToString("\n") { arg ->
                if (arg.any { it.isWhitespace() || it == '"' || it == '\\' }) {
                    "\"" + arg.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
                } else {
                    arg
                }
            },
            Charsets.UTF_8,
        )

        val pb = ProcessBuilder(d8Binary.absolutePath, "@${argFile.absolutePath}")
            .redirectErrorStream(true)
        val javaHome = System.getProperty("java.home")
        if (!javaHome.isNullOrBlank()) {
            val javaBin = File(javaHome, "bin").absolutePath
            val env = pb.environment()
            val curPath = env["PATH"].orEmpty()
            if (!curPath.split(File.pathSeparatorChar).contains(javaBin)) {
                env["PATH"] = if (curPath.isEmpty()) javaBin else "$javaBin${File.pathSeparator}$curPath"
            }
            if (env["JAVA_HOME"].isNullOrBlank()) {
                env["JAVA_HOME"] = javaHome
            }
        }

        val proc = pb.start()
        val output = proc.inputStream.bufferedReader().readText()
        val finished = proc.waitFor(120, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            throw IllegalStateException("D8 CLI timed out after 120s")
        }
        if (proc.exitValue() != 0) {
            throw IllegalStateException("D8 CLI failed (exit=${proc.exitValue()}):\n$output")
        }
    }
}
