package com.flashftc.gradle

import com.flashftc.protocol.FlashConstants
import com.flashftc.protocol.FlashManifest
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File

/**
 * Incrementally packages compiled TeamCode `.class` files (minus `@Pinned` / `@HotReloadExclude` /
 * `R` / `BuildConfig`) into a compact `payload.dex` + pre-indexed `manifest.json` (and, when a
 * prior deployed base exists in `delta-state.json`, a tiny `delta.dex` + `delta-manifest.json`
 * overlay containing only changed classes) ready for sub-second hot-loading.
 *
 * Uses `@OutputFile` for `payload.dex` and `manifest.json` while storing the persistent per-class
 * intermediate DEX cache in `@Internal dexCacheDirectory` (`build/intermediates/flashftc/dex-cache/`)
 * so Gradle does not waste time snapshotting or wiping cached per-class `.dex` files.
 */
abstract class FlashDexTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val classDirectories: ConfigurableFileCollection

    @get:Classpath
    abstract val compileClasspath: ConfigurableFileCollection

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val androidJar: RegularFileProperty

    @get:Input
    @get:Optional
    abstract val androidSdkPath: Property<String>

    @get:Input
    abstract val hotReloadPackages: ListProperty<String>

    @get:Input
    abstract val pinnedPackages: ListProperty<String>

    @get:Input
    abstract val pinnedClasses: ListProperty<String>

    @get:Input
    abstract val minApi: Property<Int>

    @get:Input
    abstract val sourceModulePath: Property<String>

    @get:Input
    @get:Optional
    abstract val projectDirPath: Property<String>

    @get:Input
    @get:Optional
    abstract val buildDirPath: Property<String>

    @get:Input
    abstract val incrementalDex: Property<Boolean>

    @get:Input
    abstract val deltaDex: Property<Boolean>

    @get:Input
    abstract val lazyFullMerge: Property<Boolean>

    @get:Internal
    abstract val outputDirectory: DirectoryProperty

    @get:Internal
    abstract val dexCacheDirectory: DirectoryProperty

    @get:OutputFile
    abstract val payloadDexFile: RegularFileProperty

    @get:OutputFile
    abstract val manifestFile: RegularFileProperty

    @TaskAction
    fun buildDexPayload() {
        val t0 = System.nanoTime()

        val classDirFiles = classDirectories.files
        val allClassFiles = ArrayList<File>()
        for (dir in classDirFiles) {
            if (!dir.exists()) continue
            if (dir.isFile && dir.name.endsWith(".class")) {
                allClassFiles.add(dir)
            } else if (dir.isDirectory) {
                dir.walkTopDown()
                    .filter { it.isFile && it.name.endsWith(".class") }
                    .forEach { allClassFiles.add(it) }
            }
        }

        val hotPkgs = hotReloadPackages.get()
        val scanStart = System.nanoTime()
        val outcome = ClassfileAnnotationScanner.scanAndFilter(
            classFiles = allClassFiles,
            hotReloadPackages = hotPkgs,
            configuredPinnedClasses = pinnedClasses.get().toSet(),
            configuredPinnedPackages = pinnedPackages.get(),
        )
        val scanMs = (System.nanoTime() - scanStart) / 1_000_000L

        if (outcome.includedClasses.isEmpty()) {
            throw IllegalStateException(
                "FlashFTC found 0 hot-reloadable classes in $hotPkgs (scanned ${allClassFiles.size} .class files). " +
                    "Verify flashFtc.hotReloadPackages matches your TeamCode package."
            )
        }

        val outDexFile = payloadDexFile.get().asFile
        val outManifestFile = manifestFile.get().asFile
        val outDir = outDexFile.parentFile.apply { mkdirs() }
        val cacheDir = dexCacheDirectory.orNull?.asFile ?: File(outDir, "dex-cache")
        val workDir = File(outDir, "work")
        val sdkDir = androidSdkPath.orNull?.takeIf { it.isNotBlank() }?.let(::File)

        val minApiVal = minApi.get()
        val pinnedSorted = outcome.pinnedClassNames.sorted()
        val pinnedPkgsSorted = pinnedPackages.get().sorted()
        val sourceModule = sourceModulePath.get()
        val configHash = DeltaStateStore.computeConfigHash(
            minApi = minApiVal,
            sourceModule = sourceModule,
            hotReloadPackages = hotPkgs,
            pinnedClasses = pinnedSorted,
            pinnedPackages = pinnedPkgsSorted,
        )

        val deltaState = if (deltaDex.get()) DeltaStateStore.loadDeltaState(outDir) else null
        val eligibleDeltaState = deltaState?.takeIf { state ->
            state.minApi == minApiVal &&
                state.configHash == configHash &&
                state.deltaDepth < DeltaStateStore.MAX_DELTA_DEPTH
        }
        val canSkipFullMerge = lazyFullMerge.get() && outDexFile.isFile && outManifestFile.isFile

        val compileResult = DexCompiler.compileWithOptionalDelta(
            classes = outcome.includedClasses,
            minApi = minApiVal,
            androidJar = androidJar.orNull?.asFile,
            classDirectories = classDirFiles,
            classpathFiles = compileClasspath.files,
            cacheDir = cacheDir,
            workDir = workDir,
            androidSdkDir = sdkDir,
            incremental = incrementalDex.get(),
            deltaBaseSnapshots = eligibleDeltaState?.baseClassSnapshots,
            lazyFullMerge = canSkipFullMerge,
        )
        val stats = compileResult.stats
        val nowMs = System.currentTimeMillis()

        val deltaOutput = compileResult.deltaOutput
        var deltaSummary = ""
        if (deltaOutput != null && eligibleDeltaState != null) {
            val deltaSha = FlashConstants.sha256Hex(deltaOutput.dexBytes)
            val deltaDepth = eligibleDeltaState.deltaDepth + 1
            val deltaManifest = FlashManifest(
                generationId = "delta-${nowMs}-${deltaSha.take(8)}",
                sha256 = deltaSha,
                dexSizeBytes = deltaOutput.dexBytes.size.toLong(),
                classCount = outcome.includedClasses.size,
                buildTimestampMs = nowMs,
                hotReloadPackages = hotPkgs,
                pinnedClasses = pinnedSorted,
                pinnedPackages = pinnedPkgsSorted,
                sourceModule = sourceModule,
                opModeClasses = outcome.opModeClasses,
                registrarClasses = outcome.registrarClasses,
                beforeReloadClasses = outcome.beforeReloadClasses,
                afterReloadClasses = outcome.afterReloadClasses,
                hardwareClasses = outcome.hardwareClasses,
                preIndexed = true,
                deltaBaseGenerationId = eligibleDeltaState.baseGenId,
                deltaBaseSha256 = eligibleDeltaState.baseSha256,
                deltaDepth = deltaDepth,
                deltaClassCount = deltaOutput.changedClassNames.size,
                panelsConfigClasses = outcome.panelsConfigClasses,
                pedroTunerClasses = outcome.pedroTunerClasses,
                ftcDashboardConfigClasses = outcome.ftcDashboardConfigClasses,
            )
            DeltaStateStore.writeAtomically(
                File(outDir, DeltaStateStore.DELTA_DEX_FILE_NAME),
                deltaOutput.dexBytes,
            )
            DeltaStateStore.writeAtomically(
                File(outDir, DeltaStateStore.DELTA_MANIFEST_FILE_NAME),
                deltaManifest.toJson().toByteArray(Charsets.UTF_8),
            )
            deltaSummary = ", delta=${deltaOutput.changedClassNames.size} cls (${"%.1f".format(deltaOutput.dexBytes.size / 1024.0)} KB, depth=$deltaDepth)"
        } else {
            DeltaStateStore.deleteDeltaPayload(outDir)
        }

        val fullDexBytes = compileResult.fullDexBytes
        var displaySizeKb: Double
        var displayShaPrefix: String
        if (fullDexBytes != null) {
            val sha256 = FlashConstants.sha256Hex(fullDexBytes)
            displaySizeKb = fullDexBytes.size / 1024.0
            displayShaPrefix = sha256.take(12)

            // Reuse existing output files when cache-hit matches all manifest metadata (avoids churning generationId)
            val existingManifest = if (stats.strategy == "cache-hit" && outDexFile.isFile && outManifestFile.isFile) {
                runCatching { FlashManifest.fromJson(outManifestFile.readText(Charsets.UTF_8)) }.getOrNull()
            } else {
                null
            }
            val manifestUnchanged = existingManifest != null &&
                outDexFile.length() == fullDexBytes.size.toLong() &&
                existingManifest.sha256 == sha256 &&
                existingManifest.preIndexed &&
                !existingManifest.isDelta &&
                existingManifest.classCount == outcome.includedClasses.size &&
                existingManifest.hotReloadPackages == hotPkgs &&
                existingManifest.pinnedClasses == pinnedSorted &&
                existingManifest.pinnedPackages == pinnedPkgsSorted &&
                existingManifest.sourceModule == sourceModule &&
                existingManifest.opModeClasses == outcome.opModeClasses &&
                existingManifest.registrarClasses == outcome.registrarClasses &&
                existingManifest.beforeReloadClasses == outcome.beforeReloadClasses &&
                existingManifest.afterReloadClasses == outcome.afterReloadClasses &&
                existingManifest.hardwareClasses == outcome.hardwareClasses &&
                existingManifest.panelsConfigClasses == outcome.panelsConfigClasses &&
                existingManifest.pedroTunerClasses == outcome.pedroTunerClasses &&
                existingManifest.ftcDashboardConfigClasses == outcome.ftcDashboardConfigClasses

            if (!manifestUnchanged) {
                val generationId = "gen-${nowMs}-${sha256.take(8)}"
                val manifest = FlashManifest(
                    generationId = generationId,
                    sha256 = sha256,
                    dexSizeBytes = fullDexBytes.size.toLong(),
                    classCount = outcome.includedClasses.size,
                    buildTimestampMs = nowMs,
                    hotReloadPackages = hotPkgs,
                    pinnedClasses = pinnedSorted,
                    pinnedPackages = pinnedPkgsSorted,
                    sourceModule = sourceModule,
                    opModeClasses = outcome.opModeClasses,
                    registrarClasses = outcome.registrarClasses,
                    beforeReloadClasses = outcome.beforeReloadClasses,
                    afterReloadClasses = outcome.afterReloadClasses,
                    hardwareClasses = outcome.hardwareClasses,
                    preIndexed = true,
                    panelsConfigClasses = outcome.panelsConfigClasses,
                    pedroTunerClasses = outcome.pedroTunerClasses,
                    ftcDashboardConfigClasses = outcome.ftcDashboardConfigClasses,
                )
                DeltaStateStore.writeAtomically(outDexFile, fullDexBytes)
                DeltaStateStore.writeAtomically(outManifestFile, manifest.toJson().toByteArray(Charsets.UTF_8))
            }
        } else {
            val deltaBytes = requireNotNull(deltaOutput).dexBytes
            displaySizeKb = deltaBytes.size / 1024.0
            displayShaPrefix = FlashConstants.sha256Hex(deltaBytes).take(12)
        }

        val classMap = LinkedHashMap<String, String>(outcome.includedClasses.size)
        for (cls in outcome.includedClasses) {
            classMap[cls.binaryName] = cls.contentSha256
        }
        val excludedDeps = ArrayList<File>(classDirFiles.size + 1).apply {
            addAll(classDirFiles)
            androidJar.orNull?.asFile?.let(::add)
        }
        val excludedBuildDirs = BaseApkDriftDetector.resolveModuleBuildDirs(
            projectDir = projectDirPath.orNull?.takeIf { it.isNotBlank() }?.let(::File),
            buildDir = buildDirPath.orNull?.takeIf { it.isNotBlank() }?.let(::File),
            payloadDir = outDir,
        )
        val dependenciesHash = BaseApkDriftDetector.computeDependenciesHash(
            classpathFiles = compileClasspath.files,
            excludedEntries = excludedDeps,
            excludedParentDirs = excludedBuildDirs,
        )
        DeltaStateStore.saveBuildSnapshots(
            outDir,
            BuildClassSnapshots(
                minApi = minApiVal,
                configHash = configHash,
                mergedKey = compileResult.mergedKey,
                fullPayloadFresh = (fullDexBytes != null),
                sourceModule = sourceModule,
                hotReloadPackages = hotPkgs,
                pinnedClasses = pinnedSorted,
                pinnedPackages = pinnedPkgsSorted,
                opModeClasses = outcome.opModeClasses,
                registrarClasses = outcome.registrarClasses,
                beforeReloadClasses = outcome.beforeReloadClasses,
                afterReloadClasses = outcome.afterReloadClasses,
                hardwareClasses = outcome.hardwareClasses,
                panelsConfigClasses = outcome.panelsConfigClasses,
                pedroTunerClasses = outcome.pedroTunerClasses,
                ftcDashboardConfigClasses = outcome.ftcDashboardConfigClasses,
                pinnedClassHashes = outcome.pinnedClassHashes,
                dependenciesHash = dependenciesHash,
                classes = classMap,
            ),
        )

        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        logger.lifecycle(
            "FlashFTC DEX built: {} classes ({} KB, {} OpModes, {} pinned) in {}ms [mode={}, compiled={}/{}, merge={}ms, scan={}ms{}, sha256={}]",
            outcome.includedClasses.size,
            "%.1f".format(displaySizeKb),
            outcome.opModeClasses.size,
            outcome.pinnedClassNames.size,
            elapsedMs,
            stats.strategy,
            stats.compiledClasses,
            stats.totalClasses,
            stats.mergeMs,
            scanMs,
            deltaSummary,
            displayShaPrefix,
        )
    }
}
