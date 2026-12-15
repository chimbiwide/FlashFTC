package com.flashftc.daemon

import com.flashftc.adb.AdbDevice
import com.flashftc.adb.ConnectionConfig
import com.flashftc.adb.ConnectionMode
import com.flashftc.protocol.DeployResult
import com.flashftc.protocol.DeployStatus
import com.flashftc.protocol.FlashConstants
import com.flashftc.protocol.FlashManifest
import com.flashftc.protocol.RuntimeStatus
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class DeployRequestOptions(
    val mode: String = "",
    val serial: String = "",
    val wifiHost: String = "",
    val wifiPort: Int = 0,
    val serverPort: Int = 0,
    val forceFull: Boolean = false,
    val forceStop: Boolean? = null,
    val forceReload: Boolean = false,
    val compress: String = "",
    val toast: Boolean? = null,
)

data class SessionDeployReport(
    val ok: Boolean,
    val status: String,
    val message: String,
    val device: String = "",
    val serial: String = "",
    val transport: String = "",
    val isDelta: Boolean = false,
    val deltaDepth: Int = 0,
    val deltaFallback: Boolean = false,
    val compileStrategy: String = "",
    val compiledFiles: List<String> = emptyList(),
    val changedClasses: Int = 0,
    val totalClasses: Int = 0,
    val dexBytes: Int = 0,
    val wireMode: String = "raw",
    val generationId: String? = null,
    val sha256: String? = null,
    val opModeCount: Int = 0,
    val teleOpCount: Int = 0,
    val autoCount: Int = 0,
    val scanSrcMs: Long = 0L,
    val compileMs: Long = 0L,
    val abiCheckMs: Long = 0L,
    val dexMs: Long = 0L,
    val transferMs: Long = 0L,
    val hubReloadMs: Long = 0L,
    val dashboardRefreshMs: Long = 0L,
    val refreshedDashboards: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
    val totalMs: Long = 0L,
    val error: String? = null,
    val errorCode: String? = null,
    val errorDetails: String? = null,
    val deployResult: DeployResult? = null,
) {
    fun toResponseMap(): Map<String, Any?> = linkedMapOf(
        "ok" to ok,
        "cmd" to "deploy",
        "status" to status,
        "message" to message,
        "device" to device,
        "serial" to serial,
        "transport" to transport,
        "isDelta" to isDelta,
        "deltaDepth" to deltaDepth,
        "deltaFallback" to deltaFallback,
        "compileStrategy" to compileStrategy,
        "compiledFiles" to compiledFiles,
        "changedClasses" to changedClasses,
        "totalClasses" to totalClasses,
        "dexBytes" to dexBytes,
        "wireMode" to wireMode,
        "generationId" to generationId,
        "sha256" to sha256,
        "opModeCount" to opModeCount,
        "teleOpCount" to teleOpCount,
        "autoCount" to autoCount,
        "scanSrcMs" to scanSrcMs,
        "compileMs" to compileMs,
        "abiCheckMs" to abiCheckMs,
        "dexMs" to dexMs,
        "transferMs" to transferMs,
        "hubReloadMs" to hubReloadMs,
        "dashboardRefreshMs" to dashboardRefreshMs,
        "refreshedDashboards" to refreshedDashboards,
        "warnings" to warnings,
        "totalMs" to totalMs,
        "error" to error,
        "errorCode" to errorCode,
        "errorDetails" to errorDetails,
        "deployResult" to deployResult?.let { deployResultToMap(it) },
    )

    companion object {
        internal fun deployResultToMap(r: DeployResult): Map<String, Any?> = linkedMapOf(
            "status" to r.status.name,
            "message" to r.message,
            "generationId" to r.generationId,
            "sha256" to r.sha256,
            "reloadTimeMs" to r.reloadTimeMs,
            "opModes" to r.opModes.map { it.toMap() },
            "activeOpMode" to r.activeOpMode,
            "errorDetails" to r.errorDetails,
            "dexWriteMs" to r.dexWriteMs,
            "classLoaderMs" to r.classLoaderMs,
            "scanMs" to r.scanMs,
            "swapMs" to r.swapMs,
            "notifyMs" to r.notifyMs,
            "deltaDepth" to r.deltaDepth,
            "dashboardRefreshMs" to r.dashboardRefreshMs,
            "refreshedDashboards" to r.refreshedDashboards,
        )
    }
}

data class SessionStatusSnapshot(
    val projectDir: String,
    val specPath: String,
    val sourceFiles: Int,
    val cachedClasses: Int,
    val activeHubGenId: String?,
    val deltaDepth: Int,
    val deploys: Int,
) {
    fun toMap(): Map<String, Any?> = linkedMapOf(
        "projectDir" to projectDir,
        "specPath" to specPath,
        "sourceFiles" to sourceFiles,
        "cachedClasses" to cachedClasses,
        "activeGenerationId" to activeHubGenId,
        "activeHubGenId" to activeHubGenId,
        "deltaDepth" to deltaDepth,
        "deploys" to deploys,
    )
}

/**
 * Stateful warm compilation & incremental delta-deploy session for a single FTC module.
 *
 * Maintains:
 * - Auto-reloading [ProjectSpec] (watches `project-spec.json` mtime/size).
 * - Fast source fingerprinting (`.kt` + `.java` with nanosecond `FileTime` + hot-window SHA-256).
 * - Isolated daemon class outputs (`daemon-work/kotlin-classes` & `java-classes`), seeded from
 *   Gradle's outputs without ever corrupting Gradle's incremental caches.
 * - Strict ASM + Kotlin-metadata ABI soundness guard: any public/internal signature change,
 *   `const val` / `static final` constant value change, non-private `inline fun` body edit,
 *   deleted source/class, package move, new `*Kt.class` facade, or incremental compile error
 *   automatically widens to a clean full in-process Kotlin+Java recompile.
 * - Confirmed per-serial Control Hub delta tips ([HubTipState]) driving ~6 KB delta DEX deploys
 *   with transparent `DELTA_BASE_MISMATCH` auto-fallback.
 */
class WarmProjectSession(
    val specFile: File,
    private val kotlinCompiler: WarmKotlinCompiler,
    private val javaCompiler: WarmJavaCompiler,
    private val dexEngine: WarmDexEngine,
    private val transport: DeployTransport,
) {
    private data class SourceFingerprint(
        val pathKey: String,
        val file: File,
        val isKotlin: Boolean,
        val packageHint: String,
        val mtimeNanos: Long,
        val sizeBytes: Long,
        val sha256: String,
    ) {
        val sourceKey: String get() = "$packageHint/${file.name}"
    }

    private data class SourceDiff(
        val allSources: Map<String, SourceFingerprint>,
        val added: List<SourceFingerprint>,
        val modified: List<SourceFingerprint>,
        val deleted: List<SourceFingerprint>,
        val packageChanged: Boolean,
        val forceFullReason: String? = null,
    ) {
        val changedOrAdded: List<SourceFingerprint> get() = added + modified
        val hasAnyChange: Boolean
            get() = added.isNotEmpty() || modified.isNotEmpty() || deleted.isNotEmpty() || forceFullReason != null
    }

    private data class CompileStepOutcome(
        val success: Boolean,
        val strategy: String,
        val compiledFileNames: List<String>,
        val compileMs: Long,
        val abiCheckMs: Long,
        val errorSummary: String? = null,
        val errorDetails: String? = null,
    )

    private val lock = ReentrantLock()
    private val sha256Digest = MessageDigest.getInstance("SHA-256")

    private var spec: ProjectSpec = ProjectSpec.fromFile(specFile)
    private var specMtimeMs: Long = specFile.lastModified()
    private var specSizeBytes: Long = specFile.length()

    private var initialized: Boolean = false
    private var deployCount: Int = 0

    private val sourceFingerprints = LinkedHashMap<String, SourceFingerprint>()
    private val kotlinClassMap = LinkedHashMap<String, AnalyzedClass>()
    private val javaClassMap = LinkedHashMap<String, AnalyzedClass>()
    private val sourceToKotlinClasses = LinkedHashMap<String, MutableSet<String>>()
    private val sourceToJavaClasses = LinkedHashMap<String, MutableSet<String>>()
    private val hubTipsBySerial = LinkedHashMap<String, HubTipState>()
    private val baseApkFingerprintsBySerial = LinkedHashMap<String, String>()
    private val failedHubDeploySerials = HashSet<String>()
    private val pedroReachabilityAnalyzer = PedroReachabilityAnalyzer()

    private var resolvedKotlinModuleName: String = "flashftc_module"

    private val daemonWorkDir: File get() = File(spec.payloadDir, "daemon-work")
    private val daemonKotlinClassesDir: File get() = File(daemonWorkDir, "kotlin-classes")
    private val daemonJavaClassesDir: File get() = File(daemonWorkDir, "java-classes")
    private val preservedGeneratedClassesDir: File get() = File(daemonWorkDir, "generated-classes")
    private val stagingDir: File get() = File(daemonWorkDir, "staging")

    fun statusSnapshot(): SessionStatusSnapshot = lock.withLock {
        val latestTip = hubTipsBySerial.values.lastOrNull()
        SessionStatusSnapshot(
            projectDir = spec.projectDir,
            specPath = specFile.absolutePath,
            sourceFiles = sourceFingerprints.size,
            cachedClasses = kotlinClassMap.size + javaClassMap.size,
            activeHubGenId = latestTip?.generationId,
            deltaDepth = latestTip?.deltaDepth ?: 0,
            deploys = deployCount,
        )
    }

    fun invalidateHubState(serial: String? = null) = lock.withLock {
        if (serial.isNullOrBlank()) {
            hubTipsBySerial.clear()
            baseApkFingerprintsBySerial.clear()
            failedHubDeploySerials.clear()
        } else {
            hubTipsBySerial.remove(serial)
            baseApkFingerprintsBySerial.remove(serial)
            failedHubDeploySerials.remove(serial)
        }
    }

    fun clearHub(options: DeployRequestOptions): Map<String, Any?> = lock.withLock {
        reloadSpecIfChangedLocked()
        val config = buildConnectionConfig(options)
        val device = transport.resolveDevice(config)
        hubTipsBySerial.remove(device.serial)
        baseApkFingerprintsBySerial.remove(device.serial)
        val toast = options.toast ?: spec.notifyDriverStation
        val result = transport.clear(device, config, toast = toast)
        if (result.status != DeployStatus.ERROR) {
            failedHubDeploySerials.remove(device.serial)
        } else {
            failedHubDeploySerials.add(device.serial)
        }
        linkedMapOf(
            "ok" to (result.status != DeployStatus.ERROR),
            "cmd" to "clear",
            "status" to result.status.name,
            "message" to result.message,
            "device" to device.displayName,
            "serial" to device.serial,
            "deployResult" to SessionDeployReport.deployResultToMap(result),
        )
    }

    fun deploy(options: DeployRequestOptions): SessionDeployReport = lock.withLock {
        val totalStart = System.nanoTime()

        try {
            reloadSpecIfChangedLocked()

            // 1. Scan source files (and seed daemon classes on first invocation)
            val tScan = System.nanoTime()
            val seedNeededCompile = if (!initialized) {
                seedFromGradleClassesLocked()
            } else {
                false
            }
            val diff = scanSourcesLocked(forceAllDirty = seedNeededCompile)
            val scanSrcMs = (System.nanoTime() - tScan) / 1_000_000L

            // 2. Warm incremental (or widened full) Kotlin/Java compilation + ABI check
            val compileOutcome = compileDiffLocked(diff, forceFullCompile = seedNeededCompile)
            if (!compileOutcome.success) {
                val totalMs = (System.nanoTime() - totalStart) / 1_000_000L
                return SessionDeployReport(
                    ok = false,
                    status = DeployStatus.ERROR.name,
                    message = compileOutcome.errorSummary ?: "Compilation failed",
                    compileStrategy = compileOutcome.strategy,
                    compiledFiles = compileOutcome.compiledFileNames,
                    scanSrcMs = scanSrcMs,
                    compileMs = compileOutcome.compileMs,
                    abiCheckMs = compileOutcome.abiCheckMs,
                    totalMs = totalMs,
                    error = compileOutcome.errorSummary ?: "Compilation failed",
                    errorCode = "COMPILE_ERROR",
                    errorDetails = compileOutcome.errorDetails,
                )
            }

            // Update source fingerprints ONLY after compilation succeeds
            sourceFingerprints.clear()
            sourceFingerprints.putAll(diff.allSources)
            initialized = true

            // 3. Filter & pre-index FTC classes from warm in-memory AnalyzedClass maps (~0.2 ms)
            val tFilter = System.nanoTime()
            val allAnalyzed = ArrayList<AnalyzedClass>(kotlinClassMap.size + javaClassMap.size)
            allAnalyzed.addAll(kotlinClassMap.values)
            allAnalyzed.addAll(javaClassMap.values)

            val filterResult = BytecodeAbiAnalyzer.filterAndIndex(
                allClasses = allAnalyzed,
                hotReloadPackages = spec.hotReloadPackages,
                configuredPinnedClasses = spec.pinnedClasses.toSet(),
                configuredPinnedPackages = spec.pinnedPackages,
            )
            val abiCheckMs = compileOutcome.abiCheckMs + (System.nanoTime() - tFilter) / 1_000_000L

            if (filterResult.includedClasses.isEmpty()) {
                val totalMs = (System.nanoTime() - totalStart) / 1_000_000L
                return SessionDeployReport(
                    ok = false,
                    status = DeployStatus.ERROR.name,
                    message = "Found 0 hot-reloadable classes in ${spec.hotReloadPackages}",
                    compileStrategy = compileOutcome.strategy,
                    compiledFiles = compileOutcome.compiledFileNames,
                    scanSrcMs = scanSrcMs,
                    compileMs = compileOutcome.compileMs,
                    abiCheckMs = abiCheckMs,
                    totalMs = totalMs,
                    error = "No hot-reloadable classes found in ${spec.hotReloadPackages}",
                    errorCode = "DEX_ERROR",
                )
            }

            // 4. Resolve target ADB device
            val config = buildConnectionConfig(options)
            val device: AdbDevice = try {
                transport.resolveDevice(config)
            } catch (e: Exception) {
                val totalMs = (System.nanoTime() - totalStart) / 1_000_000L
                return SessionDeployReport(
                    ok = false,
                    status = DeployStatus.ERROR.name,
                    message = e.message ?: "Failed to resolve ADB device",
                    compileStrategy = compileOutcome.strategy,
                    compiledFiles = compileOutcome.compiledFileNames,
                    totalClasses = filterResult.includedClasses.size,
                    scanSrcMs = scanSrcMs,
                    compileMs = compileOutcome.compileMs,
                    abiCheckMs = abiCheckMs,
                    totalMs = totalMs,
                    error = e.message ?: "ADB device resolution failed",
                    errorCode = "ADB_ERROR",
                )
            }

            val currentClassHashes = LinkedHashMap<String, String>(filterResult.includedClasses.size)
            for (cls in filterResult.includedClasses) {
                currentClassHashes[cls.binaryName] = cls.contentSha256
            }
            val pinnedSorted = filterResult.pinnedClassNames.sorted()
            val pinnedPkgsSorted = spec.pinnedPackages.sorted()
            val existingTip = hubTipsBySerial[device.serial]
            val lastHubDeployFailed = device.serial in failedHubDeploySerials
            val classesMatchTip = existingTip != null &&
                existingTip.classHashes == currentClassHashes &&
                existingTip.pinnedClasses == pinnedSorted &&
                existingTip.pinnedPackages == pinnedPkgsSorted &&
                existingTip.hotReloadPackages == spec.hotReloadPackages

            // 5. Fast 0-change verified shortcut: if classes & config exactly match active hub tip,
            //    the previous hub deploy succeeded, and neither forceFull nor forceReload is requested,
            //    verify live hub status (~3-4 ms) so we skip DEX & wire transfer completely while
            //    still recovering after `flash clear` or clearing any active Driver Station warning!
            if (!options.forceFull && !options.forceReload && !lastHubDeployFailed && classesMatchTip) {
                val tCheck = System.nanoTime()
                val liveStatus = runCatching { transport.getStatus(device, config) }.getOrNull()
                val checkMs = (System.nanoTime() - tCheck) / 1_000_000L
                val hasActiveWarning = !liveStatus?.activeWarning.isNullOrBlank()
                if (liveStatus != null && liveStatus.hotLoaded &&
                    !hasActiveWarning &&
                    liveStatus.generationId == existingTip.generationId &&
                    liveStatus.sha256 == existingTip.sha256
                ) {
                    val driftWarnings = evaluateBaseApkDriftLocked(
                        device = device,
                        config = config,
                        allAnalyzed = allAnalyzed,
                        pinnedClassNames = filterResult.pinnedClassNames,
                        liveStatusHint = liveStatus,
                    )
                    val totalMs = (System.nanoTime() - totalStart) / 1_000_000L
                    val unchangedResult = DeployResult(
                        status = DeployStatus.UNCHANGED,
                        message = "No changes since active generation ${existingTip.generationId}",
                        generationId = existingTip.generationId,
                        sha256 = existingTip.sha256,
                        opModes = liveStatus.loadedOpModes,
                        deltaDepth = existingTip.deltaDepth,
                    )
                    val teleCount = liveStatus.loadedOpModes.count { it.flavor.equals("TELEOP", ignoreCase = true) }
                    val autoCount = liveStatus.loadedOpModes.count { it.flavor.equals("AUTONOMOUS", ignoreCase = true) }
                    return SessionDeployReport(
                        ok = true,
                        status = DeployStatus.UNCHANGED.name,
                        message = unchangedResult.message,
                        device = device.displayName,
                        serial = device.serial,
                        transport = device.transport.name,
                        isDelta = false,
                        deltaDepth = existingTip.deltaDepth,
                        compileStrategy = compileOutcome.strategy,
                        compiledFiles = emptyList(),
                        changedClasses = 0,
                        totalClasses = filterResult.includedClasses.size,
                        dexBytes = 0,
                        wireMode = "none",
                        generationId = existingTip.generationId,
                        sha256 = existingTip.sha256,
                        opModeCount = liveStatus.loadedOpModes.size,
                        teleOpCount = teleCount,
                        autoCount = autoCount,
                        scanSrcMs = scanSrcMs,
                        compileMs = compileOutcome.compileMs,
                        abiCheckMs = abiCheckMs,
                        dexMs = 0L,
                        transferMs = checkMs,
                        hubReloadMs = 0L,
                        warnings = driftWarnings,
                        totalMs = totalMs,
                        deployResult = unchangedResult,
                    )
                } else {
                    // Hub was cleared, rebooted, updated externally, or has an active DS warning banner ->
                    // drop stale tip & send full DEX so the hub clears the warning / re-syncs cleanly!
                    hubTipsBySerial.remove(device.serial)
                    baseApkFingerprintsBySerial.remove(device.serial)
                }
            } else if (lastHubDeployFailed && classesMatchTip) {
                // Previous deploy failed on the hub and local classes match the old tip (e.g. reverted edit):
                // never silently short-circuit UNCHANGED; re-send a clean full deploy to clear hub error state.
                hubTipsBySerial.remove(device.serial)
                baseApkFingerprintsBySerial.remove(device.serial)
            }

            // 6. Warm in-process D8 + Delta DEX plan
            val tDex = System.nanoTime()
            val dexClasspath = buildDexClasspathLocked()
            val androidJarFile = spec.androidJar.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile }
            val d8JarFile = spec.d8Jar.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile }
            val sdkDirFile = spec.androidSdkDir.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isDirectory }
            val activeTip = hubTipsBySerial[device.serial]

            val dexPlan = try {
                dexEngine.buildDexPlan(
                    classes = filterResult.includedClasses,
                    minApi = spec.minApi,
                    androidJar = androidJarFile,
                    classpathFiles = dexClasspath,
                    cacheDir = File(spec.dexCacheDir),
                    d8Jar = d8JarFile,
                    androidSdkDir = sdkDirFile,
                    hubTip = activeTip,
                    forceFull = options.forceFull,
                    currentPinnedClasses = pinnedSorted,
                    currentPinnedPackages = pinnedPkgsSorted,
                    currentHotReloadPackages = spec.hotReloadPackages,
                )
            } catch (e: Exception) {
                val totalMs = (System.nanoTime() - totalStart) / 1_000_000L
                return SessionDeployReport(
                    ok = false,
                    status = DeployStatus.ERROR.name,
                    message = e.message ?: "D8 compilation failed",
                    device = device.displayName,
                    serial = device.serial,
                    transport = device.transport.name,
                    compileStrategy = compileOutcome.strategy,
                    compiledFiles = compileOutcome.compiledFileNames,
                    totalClasses = filterResult.includedClasses.size,
                    scanSrcMs = scanSrcMs,
                    compileMs = compileOutcome.compileMs,
                    abiCheckMs = abiCheckMs,
                    dexMs = (System.nanoTime() - tDex) / 1_000_000L,
                    totalMs = totalMs,
                    error = e.message ?: "D8 compilation failed",
                    errorCode = "DEX_ERROR",
                    errorDetails = e.stackTraceToString(),
                )
            }
            var dexMs = (System.nanoTime() - tDex) / 1_000_000L

            val pedroUnchangedForDelta = dexPlan.isDelta &&
                activeTip != null &&
                !options.forceFull &&
                !options.forceReload &&
                pedroReachabilityAnalyzer.isPedroReachableClosureUnchanged(
                    filterResult = filterResult,
                    previousPedroTunerClasses = activeTip.pedroTunerClasses,
                    changedClassNames = dexPlan.changedClassNames,
                )

            // Build primary manifest (delta or full) and lazy full fallback manifest provider
            fun createManifest(
                dexBytes: ByteArray,
                baseTip: HubTipState?,
                deltaCount: Int,
                pedroTunerUnchanged: Boolean,
            ): FlashManifest {
                val nowMs = System.currentTimeMillis()
                val sha = FlashConstants.sha256Hex(dexBytes)
                val genId = "gen-${nowMs}-${sha.take(8)}"
                return FlashManifest(
                    generationId = genId,
                    sha256 = sha,
                    dexSizeBytes = dexBytes.size.toLong(),
                    classCount = filterResult.includedClasses.size,
                    buildTimestampMs = nowMs,
                    hotReloadPackages = spec.hotReloadPackages,
                    pinnedClasses = pinnedSorted,
                    pinnedPackages = pinnedPkgsSorted,
                    sourceModule = spec.modulePath,
                    opModeClasses = filterResult.opModeClasses,
                    registrarClasses = filterResult.registrarClasses,
                    beforeReloadClasses = filterResult.beforeReloadClasses,
                    afterReloadClasses = filterResult.afterReloadClasses,
                    hardwareClasses = filterResult.hardwareClasses,
                    preIndexed = true,
                    deltaBaseGenerationId = baseTip?.generationId,
                    deltaBaseSha256 = baseTip?.sha256,
                    deltaDepth = if (baseTip != null) baseTip.deltaDepth + 1 else 0,
                    deltaClassCount = if (baseTip != null) deltaCount else 0,
                    panelsConfigClasses = filterResult.panelsConfigClasses,
                    pedroTunerClasses = filterResult.pedroTunerClasses,
                    ftcDashboardConfigClasses = filterResult.ftcDashboardConfigClasses,
                    pedroTunerUnchanged = pedroTunerUnchanged,
                )
            }

            val primaryManifest = createManifest(
                dexBytes = dexPlan.primaryDexBytes,
                baseTip = if (dexPlan.isDelta) activeTip else null,
                deltaCount = dexPlan.deltaClassCount,
                pedroTunerUnchanged = pedroUnchangedForDelta,
            )

            var fallbackDexMs = 0L
            val fullPayloadProvider: () -> Pair<FlashManifest, ByteArray> = {
                val tFallback = System.nanoTime()
                val fullBytes = dexPlan.buildFullDex()
                fallbackDexMs += (System.nanoTime() - tFallback) / 1_000_000L
                val fullManifest = createManifest(
                    dexBytes = fullBytes,
                    baseTip = null,
                    deltaCount = 0,
                    pedroTunerUnchanged = false,
                )
                fullManifest to fullBytes
            }

            // 7. Send over persistent HTTP/1.1 Keep-Alive ADB tunnel (with auto DELTA_BASE_MISMATCH fallback)
            val compressOpt = parseCompressOption(options.compress.ifBlank { spec.compressPayload })
            val forceStop = options.forceStop ?: spec.forceStopActiveOpMode
            val toastEnabled = options.toast ?: spec.notifyDriverStation

            val tTransfer = System.nanoTime()
            val outcome = try {
                transport.deploy(
                    device = device,
                    config = config,
                    manifest = primaryManifest,
                    dexBytes = dexPlan.primaryDexBytes,
                    fullPayloadProvider = fullPayloadProvider,
                    forceStop = forceStop,
                    forceReload = options.forceReload,
                    compress = compressOpt,
                    autoLaunchRobotController = spec.autoLaunchRobotController,
                    toast = toastEnabled,
                )
            } catch (e: Exception) {
                failedHubDeploySerials.add(device.serial)
                val totalMs = (System.nanoTime() - totalStart) / 1_000_000L
                return SessionDeployReport(
                    ok = false,
                    status = DeployStatus.ERROR.name,
                    message = e.message ?: "Deploy transfer failed",
                    device = device.displayName,
                    serial = device.serial,
                    transport = device.transport.name,
                    isDelta = dexPlan.isDelta,
                    compileStrategy = compileOutcome.strategy,
                    compiledFiles = compileOutcome.compiledFileNames,
                    changedClasses = dexPlan.changedSinceHub,
                    totalClasses = filterResult.includedClasses.size,
                    dexBytes = dexPlan.primaryDexBytes.size,
                    scanSrcMs = scanSrcMs,
                    compileMs = compileOutcome.compileMs,
                    abiCheckMs = abiCheckMs,
                    dexMs = dexMs + fallbackDexMs,
                    totalMs = totalMs,
                    error = e.message ?: "Deploy transfer failed",
                    errorCode = "DEPLOY_ERROR",
                    errorDetails = e.stackTraceToString(),
                )
            }
            val roundTripMs = (System.nanoTime() - tTransfer) / 1_000_000L
            dexMs += fallbackDexMs

            val res = outcome.result
            val hubReloadMs = res.reloadTimeMs
            val transferMs = (roundTripMs - hubReloadMs - fallbackDexMs).coerceAtLeast(0L)

            // 8. Update confirmed Control Hub tip state strictly according to DeployStatus!
            when (res.status) {
                DeployStatus.APPLIED -> {
                    val appliedGenId = res.generationId?.takeIf { it.isNotBlank() }
                        ?: outcome.appliedManifest.generationId
                    val appliedSha = res.sha256?.takeIf { it.isNotBlank() }
                        ?: outcome.appliedManifest.sha256
                    val appliedDepth = if (outcome.usedDelta) {
                        res.deltaDepth.takeIf { it > 0 } ?: outcome.appliedManifest.deltaDepth
                    } else {
                        0
                    }
                    hubTipsBySerial[device.serial] = HubTipState(
                        generationId = appliedGenId,
                        sha256 = appliedSha,
                        deltaDepth = appliedDepth,
                        classHashes = currentClassHashes,
                        pinnedClasses = pinnedSorted,
                        pinnedPackages = pinnedPkgsSorted,
                        hotReloadPackages = spec.hotReloadPackages,
                        pedroTunerClasses = filterResult.pedroTunerClasses,
                    )
                    failedHubDeploySerials.remove(device.serial)
                    deployCount++
                }
                DeployStatus.UNCHANGED -> {
                    if (hubTipsBySerial[device.serial] == null &&
                        !res.generationId.isNullOrBlank() &&
                        !res.sha256.isNullOrBlank()
                    ) {
                        hubTipsBySerial[device.serial] = HubTipState(
                            generationId = res.generationId!!,
                            sha256 = res.sha256!!,
                            deltaDepth = res.deltaDepth,
                            classHashes = currentClassHashes,
                            pinnedClasses = pinnedSorted,
                            pinnedPackages = pinnedPkgsSorted,
                            hotReloadPackages = spec.hotReloadPackages,
                            pedroTunerClasses = filterResult.pedroTunerClasses,
                        )
                    }
                    failedHubDeploySerials.remove(device.serial)
                    deployCount++
                }
                DeployStatus.CLEARED -> {
                    hubTipsBySerial.remove(device.serial)
                    failedHubDeploySerials.remove(device.serial)
                }
                DeployStatus.QUEUED -> {
                    // Never chain a delta on top of an unapplied queued state; keep any prior failed flag until applied.
                    hubTipsBySerial.remove(device.serial)
                }
                DeployStatus.DELTA_BASE_MISMATCH, DeployStatus.ERROR -> {
                    // Never chain a delta on top of a mismatched or errored state, and prevent silent UNCHANGED skip!
                    hubTipsBySerial.remove(device.serial)
                    failedHubDeploySerials.add(device.serial)
                }
            }

            val ok = res.status != DeployStatus.ERROR && res.status != DeployStatus.DELTA_BASE_MISMATCH
            val driftWarnings = if (ok && !outcome.stagedOffline) {
                evaluateBaseApkDriftLocked(
                    device = device,
                    config = config,
                    allAnalyzed = allAnalyzed,
                    pinnedClassNames = filterResult.pinnedClassNames,
                    forceRefreshFingerprint = !outcome.usedDelta,
                )
            } else {
                emptyList()
            }
            val totalMs = (System.nanoTime() - totalStart) / 1_000_000L
            val teleCount = res.opModes.count { it.flavor.equals("TELEOP", ignoreCase = true) }
            val autoCount = res.opModes.count { it.flavor.equals("AUTONOMOUS", ignoreCase = true) }

            return SessionDeployReport(
                ok = ok,
                status = res.status.name,
                message = res.message,
                device = device.displayName,
                serial = device.serial,
                transport = device.transport.name,
                isDelta = outcome.usedDelta,
                deltaDepth = if (outcome.usedDelta) {
                    res.deltaDepth.takeIf { it > 0 } ?: outcome.appliedManifest.deltaDepth
                } else {
                    0
                },
                deltaFallback = outcome.deltaFallback,
                compileStrategy = compileOutcome.strategy,
                compiledFiles = compileOutcome.compiledFileNames,
                changedClasses = if (outcome.usedDelta) dexPlan.deltaClassCount else dexPlan.changedSinceHub,
                totalClasses = filterResult.includedClasses.size,
                dexBytes = outcome.wireDexBytes,
                wireMode = when {
                    outcome.stagedOffline -> "staged"
                    outcome.usedGzip -> "gzip"
                    else -> "raw"
                },
                generationId = res.generationId ?: outcome.appliedManifest.generationId,
                sha256 = res.sha256 ?: outcome.appliedManifest.sha256,
                opModeCount = res.opModes.size,
                teleOpCount = teleCount,
                autoCount = autoCount,
                scanSrcMs = scanSrcMs,
                compileMs = compileOutcome.compileMs,
                abiCheckMs = abiCheckMs,
                dexMs = dexMs,
                transferMs = transferMs,
                hubReloadMs = hubReloadMs,
                dashboardRefreshMs = res.dashboardRefreshMs,
                refreshedDashboards = res.refreshedDashboards,
                warnings = driftWarnings,
                totalMs = totalMs,
                error = if (ok) null else res.message,
                errorCode = if (ok) null else "DEPLOY_ERROR",
                errorDetails = res.errorDetails,
                deployResult = res,
            )
        } catch (t: Throwable) {
            val totalMs = (System.nanoTime() - totalStart) / 1_000_000L
            return SessionDeployReport(
                ok = false,
                status = DeployStatus.ERROR.name,
                message = t.message ?: "Unexpected error in flashd",
                totalMs = totalMs,
                error = t.message ?: t.javaClass.simpleName,
                errorCode = "INTERNAL_ERROR",
                errorDetails = t.stackTraceToString(),
            )
        }
    }

    private fun evaluateBaseApkDriftLocked(
        device: AdbDevice,
        config: ConnectionConfig,
        allAnalyzed: Collection<AnalyzedClass>,
        pinnedClassNames: Set<String>,
        liveStatusHint: RuntimeStatus? = null,
        forceRefreshFingerprint: Boolean = false,
    ): List<String> {
        val baselineFile = BaseApkDriftChecker.resolveBaselineFile(spec)
        val existingBaseline = BaseApkDriftChecker.readBaseline(baselineFile)
        val snapshot = BaseApkDriftChecker.computeSnapshot(
            spec = spec,
            allAnalyzedClasses = allAnalyzed,
            pinnedClassNames = pinnedClassNames,
            digest = sha256Digest,
        )

        val cachedFp = baseApkFingerprintsBySerial[device.serial]
        val hintFp = liveStatusHint?.baseApkFingerprint?.trim()?.takeIf { it.isNotEmpty() }

        // Zero-RPC fast path: when hub fingerprint is already cached and matches baseline and
        // no structural hashes changed, skip any extra status round-trip (0 ms latency impact).
        if (!forceRefreshFingerprint && hintFp == null && cachedFp != null &&
            existingBaseline != null &&
            existingBaseline.baseApkFingerprint == cachedFp &&
            snapshot.matches(existingBaseline)
        ) {
            return emptyList()
        }

        val liveFp = hintFp
            ?: runCatching { transport.getStatus(device, config)?.baseApkFingerprint?.trim() }
                .getOrNull()
                ?.takeIf { it.isNotEmpty() }
            ?: cachedFp

        if (!liveFp.isNullOrBlank()) {
            baseApkFingerprintsBySerial[device.serial] = liveFp
        }

        return BaseApkDriftChecker.evaluateAndSyncBaseline(
            baselineFile = baselineFile,
            baseApkFingerprint = liveFp,
            snapshot = snapshot,
            existingBaseline = existingBaseline,
        )
    }

    private fun reloadSpecIfChangedLocked() {
        val mtime = specFile.lastModified()
        val len = specFile.length()
        if (mtime != specMtimeMs || len != specSizeBytes) {
            spec = ProjectSpec.fromFile(specFile)
            specMtimeMs = mtime
            specSizeBytes = len
            initialized = false
            sourceFingerprints.clear()
            kotlinClassMap.clear()
            javaClassMap.clear()
            sourceToKotlinClasses.clear()
            sourceToJavaClasses.clear()
            pedroReachabilityAnalyzer.clearCache()
        }
    }

    /**
     * Seeds `daemon-work/kotlin-classes` and `java-classes` from Gradle's existing compiled outputs
     * so the very first edit after `flashExportSpec` can immediately use the fast incremental path!
     *
     * Returns `true` if Gradle's outputs are missing/empty (requiring a clean full in-process compile).
     */
    private fun seedFromGradleClassesLocked(): Boolean {
        kotlinClassMap.clear()
        javaClassMap.clear()
        sourceToKotlinClasses.clear()
        sourceToJavaClasses.clear()

        val gradleKtDir = spec.kotlinClassesDir.takeIf { it.isNotBlank() }?.let(::File)
        val gradleJavaDir = spec.javaClassesDir.takeIf { it.isNotBlank() }?.let(::File)

        // Resolve Kotlin module name from spec or existing META-INF/*.kotlin_module
        resolvedKotlinModuleName = spec.kotlinModuleName.takeIf { it.isNotBlank() }
            ?: detectKotlinModuleName(gradleKtDir)
            ?: spec.modulePath.trimStart(':').replace(':', '_').ifBlank { "TeamCode" } + "_${spec.variant}"

        val hasGradleKtClasses = gradleKtDir != null && gradleKtDir.isDirectory && hasAnyClassFile(gradleKtDir)
        val hasGradleJavaClasses = gradleJavaDir != null && gradleJavaDir.isDirectory && hasAnyClassFile(gradleJavaDir)

        // Copy Gradle's classes into isolated daemon working dirs (never mutating Gradle's outputs)
        cleanDirectory(daemonKotlinClassesDir)
        cleanDirectory(daemonJavaClassesDir)
        cleanDirectory(preservedGeneratedClassesDir)

        if (gradleKtDir != null && hasGradleKtClasses) {
            copyDirectoryTree(gradleKtDir, daemonKotlinClassesDir)
            indexClassDirectoryLocked(daemonKotlinClassesDir, kotlinClassMap, sourceToKotlinClasses)
        }
        if (gradleJavaDir != null && hasGradleJavaClasses) {
            copyDirectoryTree(gradleJavaDir, daemonJavaClassesDir)
            indexClassDirectoryLocked(daemonJavaClassesDir, javaClassMap, sourceToJavaClasses)
            // Preserve BuildConfig / R / non-hot generated classes so full javac recompiles never lose them
            preserveGeneratedClassesLocked(daemonJavaClassesDir)
        }

        // If no classes were seeded at all, trigger a clean full in-process compile
        return kotlinClassMap.isEmpty() && javaClassMap.isEmpty()
    }

    private fun scanSourcesLocked(forceAllDirty: Boolean): SourceDiff {
        val currentSources = LinkedHashMap<String, SourceFingerprint>()
        val nowMs = System.currentTimeMillis()

        for (root in spec.allSourceDirs()) {
            root.walkTopDown()
                .onEnter { dir -> dir == root || (dir.name != "build" && !dir.name.startsWith(".")) }
                .filter { it.isFile && (it.name.endsWith(".kt") || it.name.endsWith(".java")) }
                .sortedBy { it.absolutePath }
                .forEach { file ->
                    val pathKey = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
                    if (pathKey in currentSources) return@forEach

                    val fileTime = Files.getLastModifiedTime(file.toPath())
                    val instant = fileTime.toInstant()
                    val mtimeNanos = instant.epochSecond * 1_000_000_000L + instant.nano
                    val mtimeMs = fileTime.toMillis()
                    val sizeBytes = file.length()
                    val prev = sourceFingerprints[pathKey]

                    // Hot-window guard: always re-hash files modified within the last 2 seconds so
                    // equal-length edits within the same OS mtime tick are never missed.
                    val inHotWindow = (nowMs - mtimeMs) in -5_000L..HOT_MTIME_WINDOW_MS
                    val fingerprint = if (prev != null && !inHotWindow &&
                        prev.mtimeNanos == mtimeNanos && prev.sizeBytes == sizeBytes
                    ) {
                        prev
                    } else {
                        val bytes = file.readBytes()
                        val sha = BytecodeAbiAnalyzer.sha256Hex(sha256Digest, bytes)
                        val pkg = extractPackageHint(bytes)
                        SourceFingerprint(
                            pathKey = pathKey,
                            file = file,
                            isKotlin = file.name.endsWith(".kt"),
                            packageHint = pkg,
                            mtimeNanos = mtimeNanos,
                            sizeBytes = sizeBytes,
                            sha256 = sha,
                        )
                    }
                    currentSources[pathKey] = fingerprint
                }
        }

        if (forceAllDirty) {
            return SourceDiff(
                allSources = currentSources,
                added = currentSources.values.toList(),
                modified = emptyList(),
                deleted = emptyList(),
                packageChanged = false,
            )
        }

        // First scan after seeding from Gradle classes: check each source file's mtime against its
        // seeded `.class` files AND check for orphaned seeded classes from deleted source files!
        if (!initialized) {
            val hotPrefixes = spec.hotReloadPackages
                .map { it.trim().removeSuffix(".") }
                .filter { it.isNotEmpty() }
                .map { "$it." }
            fun isTrackedHotClass(cls: String): Boolean {
                if (cls.endsWith(".BuildConfig") || cls.endsWith(".R") || cls.contains(".R$")) return false
                return hotPrefixes.isEmpty() || hotPrefixes.any { cls.startsWith(it) }
            }

            val currentKtKeys = currentSources.values.filter { it.isKotlin }.map { it.sourceKey }.toSet()
            val currentJavaKeys = currentSources.values.filter { !it.isKotlin }.map { it.sourceKey }.toSet()
            val hasOrphanSeededClass =
                sourceToKotlinClasses.entries.any { (srcKey, classes) ->
                    srcKey !in currentKtKeys && classes.any(::isTrackedHotClass)
                } || sourceToJavaClasses.entries.any { (srcKey, classes) ->
                    srcKey !in currentJavaKeys && classes.any(::isTrackedHotClass)
                }
            if (hasOrphanSeededClass) {
                return SourceDiff(
                    allSources = currentSources,
                    added = currentSources.values.toList(),
                    modified = emptyList(),
                    deleted = emptyList(),
                    packageChanged = false,
                    forceFullReason = "full-orphan-cleanup",
                )
            }

            val dirty = ArrayList<SourceFingerprint>()
            for (fp in currentSources.values) {
                val mappedClasses = if (fp.isKotlin) {
                    sourceToKotlinClasses[fp.sourceKey]
                } else {
                    sourceToJavaClasses[fp.sourceKey]
                }
                if (mappedClasses.isNullOrEmpty()) {
                    dirty.add(fp)
                    continue
                }
                val classMap = if (fp.isKotlin) kotlinClassMap else javaClassMap
                val minClassMtimeMs = mappedClasses.mapNotNull { classMap[it]?.file?.lastModified() }.minOrNull() ?: 0L
                val srcMtimeMs = fp.file.lastModified()
                if (srcMtimeMs > minClassMtimeMs) {
                    dirty.add(fp)
                }
            }
            return SourceDiff(
                allSources = currentSources,
                added = emptyList(),
                modified = dirty,
                deleted = emptyList(),
                packageChanged = false,
            )
        }

        val added = ArrayList<SourceFingerprint>()
        val modified = ArrayList<SourceFingerprint>()
        val deleted = ArrayList<SourceFingerprint>()
        var packageChanged = false

        for ((key, curr) in currentSources) {
            val prev = sourceFingerprints[key]
            if (prev == null) {
                added.add(curr)
            } else if (prev.sha256 != curr.sha256) {
                modified.add(curr)
                if (prev.packageHint != curr.packageHint) {
                    packageChanged = true
                }
            }
        }
        for ((key, prev) in sourceFingerprints) {
            if (key !in currentSources) {
                deleted.add(prev)
            }
        }

        return SourceDiff(
            allSources = currentSources,
            added = added,
            modified = modified,
            deleted = deleted,
            packageChanged = packageChanged,
        )
    }

    private fun compileDiffLocked(diff: SourceDiff, forceFullCompile: Boolean): CompileStepOutcome {
        if (!forceFullCompile && !diff.hasAnyChange && (kotlinClassMap.isNotEmpty() || javaClassMap.isNotEmpty())) {
            return CompileStepOutcome(
                success = true,
                strategy = "up-to-date",
                compiledFileNames = emptyList(),
                compileMs = 0L,
                abiCheckMs = 0L,
            )
        }

        if (forceFullCompile) {
            return compileFullCleanLocked(diff.allSources.values.toList(), reason = "full-initial")
        }

        if (diff.forceFullReason != null) {
            return compileFullCleanLocked(diff.allSources.values.toList(), reason = diff.forceFullReason)
        }

        if (diff.deleted.isNotEmpty()) {
            return compileFullCleanLocked(diff.allSources.values.toList(), reason = "full-deleted")
        }

        if (diff.packageChanged) {
            return compileFullCleanLocked(diff.allSources.values.toList(), reason = "full-package-changed")
        }

        val changed = diff.changedOrAdded
        val changedKt = changed.filter { it.isKotlin }
        val changedJava = changed.filter { !it.isKotlin }

        if (changedKt.isNotEmpty() && changedJava.isNotEmpty()) {
            return compileFullCleanLocked(diff.allSources.values.toList(), reason = "full-mixed")
        }

        if (changedJava.isNotEmpty()) {
            return compileIncrementalJavaLocked(changedJava, diff.allSources.values.toList())
        }

        return compileIncrementalKotlinLocked(changedKt, diff.allSources.values.toList())
    }

    private fun compileIncrementalJavaLocked(
        changedJava: List<SourceFingerprint>,
        allSources: List<SourceFingerprint>,
    ): CompileStepOutcome {
        val stageOut = File(stagingDir, "incr-java")
        cleanDirectory(stageOut)

        val cp = buildCompileClasspathLocked(includeDaemonKotlin = true, includeDaemonJava = true)
        val outcome = javaCompiler.compile(
            javaFiles = changedJava.map { it.file },
            outputDir = stageOut,
            classpathEntries = cp,
            spec = spec,
        )
        if (!outcome.success) {
            val full = compileFullCleanLocked(allSources, reason = "full-widened-java-error")
            return full.copy(compileMs = outcome.elapsedMs + full.compileMs)
        }

        val tAbi = System.nanoTime()
        val emitted = analyzeDirectoryClasses(stageOut)
        val widenReason = checkJavaAbiSoundnessLocked(changedJava, emitted)
        val abiCheckMs = (System.nanoTime() - tAbi) / 1_000_000L

        if (widenReason != null) {
            val full = compileFullCleanLocked(allSources, reason = widenReason)
            return full.copy(
                compileMs = outcome.elapsedMs + full.compileMs,
                abiCheckMs = abiCheckMs + full.abiCheckMs,
            )
        }

        commitStagedClassesLocked(
            stageOut = stageOut,
            targetDir = daemonJavaClassesDir,
            classMap = javaClassMap,
            sourceMap = sourceToJavaClasses,
            compiledSources = changedJava,
            emitted = emitted,
            copyMetaInf = false,
        )

        return CompileStepOutcome(
            success = true,
            strategy = "incremental-java",
            compiledFileNames = changedJava.map { it.file.name },
            compileMs = outcome.elapsedMs,
            abiCheckMs = abiCheckMs,
        )
    }

    private fun compileIncrementalKotlinLocked(
        changedKt: List<SourceFingerprint>,
        allSources: List<SourceFingerprint>,
    ): CompileStepOutcome {
        val stageOut = File(stagingDir, "incr-kt")
        cleanDirectory(stageOut)

        val cp = buildCompileClasspathLocked(includeDaemonKotlin = true, includeDaemonJava = true)
        val outcome = kotlinCompiler.compile(
            sourceFiles = changedKt.map { it.file },
            outputDir = stageOut,
            classpathEntries = cp,
            friendPaths = listOf(daemonKotlinClassesDir),
            javaSourceRoots = emptyList(),
            moduleName = resolvedKotlinModuleName,
            spec = spec,
        )
        if (!outcome.success) {
            val full = compileFullCleanLocked(allSources, reason = "full-widened-kt-error")
            return full.copy(compileMs = outcome.elapsedMs + full.compileMs)
        }

        val tAbi = System.nanoTime()
        val emitted = analyzeDirectoryClasses(stageOut)
        val widenReason = checkKotlinAbiSoundnessLocked(changedKt, emitted)
        val abiCheckMs = (System.nanoTime() - tAbi) / 1_000_000L

        if (widenReason != null) {
            val full = compileFullCleanLocked(allSources, reason = widenReason)
            return full.copy(
                compileMs = outcome.elapsedMs + full.compileMs,
                abiCheckMs = abiCheckMs + full.abiCheckMs,
            )
        }

        // Preserve existing META-INF/*.kotlin_module in daemonKotlinClassesDir!
        commitStagedClassesLocked(
            stageOut = stageOut,
            targetDir = daemonKotlinClassesDir,
            classMap = kotlinClassMap,
            sourceMap = sourceToKotlinClasses,
            compiledSources = changedKt,
            emitted = emitted,
            copyMetaInf = false,
        )

        return CompileStepOutcome(
            success = true,
            strategy = "incremental-kt",
            compiledFileNames = changedKt.map { it.file.name },
            compileMs = outcome.elapsedMs,
            abiCheckMs = abiCheckMs,
        )
    }

    /**
     * Soundness check for incremental Java compilation:
     * returns a non-null widening reason if ANY external ABI, `static final` constant value,
     * annotation, class hierarchy, or owned class set changed.
     */
    private fun checkJavaAbiSoundnessLocked(
        changedJava: List<SourceFingerprint>,
        emitted: List<AnalyzedClass>,
    ): String? {
        val emittedByName = emitted.associateBy { it.binaryName }
        for (cls in emitted) {
            if (cls.binaryName in kotlinClassMap) return "full-widened-java-cross-lang"
            val prev = javaClassMap[cls.binaryName]
            if (prev != null) {
                if (cls.abiHash != prev.abiHash) return "full-widened-java-abi"
            } else if (cls.isPinned) {
                return "full-widened-java-pinned"
            }
        }
        for (src in changedJava) {
            val prevOwned = sourceToJavaClasses[src.sourceKey].orEmpty()
            for (oldName in prevOwned) {
                if (oldName !in emittedByName) {
                    return "full-widened-java-removed-class"
                }
            }
        }
        return null
    }

    /**
     * Soundness check for incremental Kotlin compilation:
     * returns a non-null widening reason if ANY:
     * - ABI hash changed (superclass, interfaces, non-private fields/`const val` values, non-private
     *   method descriptors/exceptions/annotations, class annotations, `@kotlin.Metadata` d1/d2)
     * - Body of a class/facade containing a non-private `inline fun` or `inline` property accessor changed
     * - Brand-new Kotlin file facade (`*Kt.class`, k=2/5) was introduced (needs `.kotlin_module` refresh)
     * - Previously emitted `.class` file disappeared (renamed/deleted class or removed lambda)
     * - Newly `@Pinned` class was introduced
     */
    private fun checkKotlinAbiSoundnessLocked(
        changedKt: List<SourceFingerprint>,
        emitted: List<AnalyzedClass>,
    ): String? {
        val emittedByName = emitted.associateBy { it.binaryName }
        for (cls in emitted) {
            if (cls.binaryName in javaClassMap) return "full-widened-kt-cross-lang"
            val prev = kotlinClassMap[cls.binaryName]
            if (prev != null) {
                if (cls.abiHash != prev.abiHash) return "full-widened-kt-abi"
                if ((prev.hasNonPrivateInline || cls.hasNonPrivateInline) &&
                    cls.contentSha256 != prev.contentSha256
                ) {
                    return "full-widened-kt-inline"
                }
            } else {
                if (cls.isKotlinPackageFacade) return "full-widened-kt-facade"
                if (cls.isPinned) return "full-widened-kt-pinned"
            }
        }
        for (src in changedKt) {
            val prevOwned = sourceToKotlinClasses[src.sourceKey].orEmpty()
            for (oldName in prevOwned) {
                if (oldName !in emittedByName) {
                    return "full-widened-kt-removed-class"
                }
            }
        }
        return null
    }

    /**
     * Clean full in-process compile of all `.kt` files (with `.java` source roots visible) followed
     * by all `.java` files (with newly compiled Kotlin classes on classpath), atomically committing
     * into `daemonKotlinClassesDir` & `daemonJavaClassesDir` only if both succeed!
     */
    private fun compileFullCleanLocked(
        allSources: List<SourceFingerprint>,
        reason: String,
    ): CompileStepOutcome {
        val allKt = allSources.filter { it.isKotlin }.map { it.file }
        val allJava = allSources.filter { !it.isKotlin }.map { it.file }

        val stageKt = File(stagingDir, "full-kt")
        val stageJava = File(stagingDir, "full-java")
        cleanDirectory(stageKt)
        cleanDirectory(stageJava)

        var totalCompileMs = 0L

        if (allKt.isNotEmpty()) {
            val ktCp = buildCompileClasspathLocked(includeDaemonKotlin = false, includeDaemonJava = false)
            val javaRoots = if (allJava.isNotEmpty()) spec.allSourceDirs() else emptyList()
            val ktOutcome = kotlinCompiler.compile(
                sourceFiles = allKt,
                outputDir = stageKt,
                classpathEntries = ktCp,
                friendPaths = emptyList(),
                javaSourceRoots = javaRoots,
                moduleName = resolvedKotlinModuleName,
                spec = spec,
            )
            totalCompileMs += ktOutcome.elapsedMs
            if (!ktOutcome.success) {
                return CompileStepOutcome(
                    success = false,
                    strategy = reason,
                    compiledFileNames = allKt.map { it.name },
                    compileMs = totalCompileMs,
                    abiCheckMs = 0L,
                    errorSummary = ktOutcome.errors.firstOrNull() ?: "Kotlin compilation failed",
                    errorDetails = ktOutcome.formattedErrors(),
                )
            }
        }

        if (allJava.isNotEmpty()) {
            val javaCp = ArrayList<File>()
            if (allKt.isNotEmpty() && stageKt.isDirectory) javaCp.add(stageKt)
            javaCp.addAll(buildCompileClasspathLocked(includeDaemonKotlin = false, includeDaemonJava = false))
            val javaOutcome = javaCompiler.compile(
                javaFiles = allJava,
                outputDir = stageJava,
                classpathEntries = javaCp,
                spec = spec,
            )
            totalCompileMs += javaOutcome.elapsedMs
            if (!javaOutcome.success) {
                return CompileStepOutcome(
                    success = false,
                    strategy = reason,
                    compiledFileNames = allJava.map { it.name },
                    compileMs = totalCompileMs,
                    abiCheckMs = 0L,
                    errorSummary = javaOutcome.errors.firstOrNull() ?: "Java compilation failed",
                    errorDetails = javaOutcome.formattedErrors(),
                )
            }
        }

        // Atomic commit into daemon working dirs and rebuild in-memory class/ABI index
        val tAbi = System.nanoTime()
        cleanDirectory(daemonKotlinClassesDir)
        cleanDirectory(daemonJavaClassesDir)
        if (stageKt.isDirectory) copyDirectoryTree(stageKt, daemonKotlinClassesDir)
        if (stageJava.isDirectory) copyDirectoryTree(stageJava, daemonJavaClassesDir)

        kotlinClassMap.clear()
        javaClassMap.clear()
        sourceToKotlinClasses.clear()
        sourceToJavaClasses.clear()
        indexClassDirectoryLocked(daemonKotlinClassesDir, kotlinClassMap, sourceToKotlinClasses)
        indexClassDirectoryLocked(daemonJavaClassesDir, javaClassMap, sourceToJavaClasses)
        val abiCheckMs = (System.nanoTime() - tAbi) / 1_000_000L

        return CompileStepOutcome(
            success = true,
            strategy = reason,
            compiledFileNames = allSources.map { it.file.name },
            compileMs = totalCompileMs,
            abiCheckMs = abiCheckMs,
        )
    }

    private fun commitStagedClassesLocked(
        stageOut: File,
        targetDir: File,
        classMap: MutableMap<String, AnalyzedClass>,
        sourceMap: MutableMap<String, MutableSet<String>>,
        compiledSources: List<SourceFingerprint>,
        emitted: List<AnalyzedClass>,
        copyMetaInf: Boolean,
    ) {
        val stageRoot = stageOut.toPath()
        val targetRoot = targetDir.toPath()

        // Track newly committed class locations per binaryName
        val committedByName = LinkedHashMap<String, AnalyzedClass>(emitted.size)
        for (cls in emitted) {
            val rel = stageRoot.relativize(cls.file.toPath())
            if (!copyMetaInf && rel.toString().startsWith("META-INF")) continue
            val destPath = targetRoot.resolve(rel)
            Files.createDirectories(destPath.parent)
            Files.copy(cls.file.toPath(), destPath, StandardCopyOption.REPLACE_EXISTING)
            val committed = cls.copy(file = destPath.toFile())
            committedByName[committed.binaryName] = committed
            classMap[committed.binaryName] = committed
        }

        // Update source -> owned classes mappings
        val compiledKeys = compiledSources.map { it.sourceKey }.toSet()
        for (key in compiledKeys) {
            sourceMap[key] = LinkedHashSet()
        }
        for (cls in committedByName.values) {
            val srcName = cls.sourceFile
            if (srcName != null) {
                val key = "${cls.packageName}/$srcName"
                sourceMap.computeIfAbsent(key) { LinkedHashSet() }.add(cls.binaryName)
            }
        }
    }

    private fun buildCompileClasspathLocked(
        includeDaemonKotlin: Boolean,
        includeDaemonJava: Boolean,
    ): List<File> {
        val seen = LinkedHashSet<String>()
        val result = ArrayList<File>()
        fun addIfExists(f: File?) {
            if (f == null || !f.exists()) return
            val key = runCatching { f.canonicalPath }.getOrElse { f.absolutePath }
            if (seen.add(key)) result.add(f)
        }
        if (includeDaemonKotlin && kotlinClassMap.isNotEmpty()) addIfExists(daemonKotlinClassesDir)
        if (includeDaemonJava && javaClassMap.isNotEmpty()) addIfExists(daemonJavaClassesDir)
        if (preservedGeneratedClassesDir.isDirectory && hasAnyClassFile(preservedGeneratedClassesDir)) {
            addIfExists(preservedGeneratedClassesDir)
        }
        for (entry in spec.compileClasspath) {
            if (entry.isNotBlank()) addIfExists(File(entry))
        }
        if (spec.androidJar.isNotBlank()) {
            addIfExists(File(spec.androidJar))
        }
        return result
    }

    private fun buildDexClasspathLocked(): List<File> {
        val seen = LinkedHashSet<String>()
        val result = ArrayList<File>()
        fun add(f: File?) {
            if (f == null || !f.exists()) return
            val valid = f.isDirectory ||
                f.name.endsWith(".jar", ignoreCase = true) ||
                f.name.endsWith(".zip", ignoreCase = true) ||
                f.name.endsWith(".class", ignoreCase = true)
            if (!valid) return
            val key = runCatching { f.canonicalPath }.getOrElse { f.absolutePath }
            if (seen.add(key)) result.add(f)
        }
        add(daemonKotlinClassesDir)
        add(daemonJavaClassesDir)
        if (preservedGeneratedClassesDir.isDirectory && hasAnyClassFile(preservedGeneratedClassesDir)) {
            add(preservedGeneratedClassesDir)
        }
        for (entry in spec.compileClasspath) {
            if (entry.isNotBlank()) add(File(entry))
        }
        return result
    }

    private fun buildConnectionConfig(options: DeployRequestOptions): ConnectionConfig {
        val effectiveMode = options.mode.ifBlank { spec.connectionMode }
        val effectiveSerial = options.serial.ifBlank { spec.serial }.takeIf { it.isNotBlank() }
        val effectiveHost = options.wifiHost.ifBlank { spec.wifiHost }
        val effectivePort = if (options.wifiPort > 0) options.wifiPort else spec.wifiPort
        val effectiveServerPort = if (options.serverPort > 0) options.serverPort else spec.serverPort
        return ConnectionConfig(
            mode = ConnectionMode.parse(effectiveMode),
            serial = effectiveSerial,
            wifiHost = effectiveHost,
            wifiPort = effectivePort,
            autoConnectWifi = spec.autoConnectWifi,
            preferUsb = spec.preferUsb,
            serverPort = effectiveServerPort,
            adbPath = spec.adbPath.takeIf { it.isNotBlank() },
        )
    }

    private fun indexClassDirectoryLocked(
        dir: File,
        classMap: MutableMap<String, AnalyzedClass>,
        sourceMap: MutableMap<String, MutableSet<String>>,
    ) {
        if (!dir.isDirectory) return
        val analyzed = analyzeDirectoryClasses(dir)
        for (cls in analyzed) {
            classMap[cls.binaryName] = cls
            val srcName = cls.sourceFile
            if (srcName != null) {
                val key = "${cls.packageName}/$srcName"
                sourceMap.computeIfAbsent(key) { LinkedHashSet() }.add(cls.binaryName)
            }
        }
    }

    private fun preserveGeneratedClassesLocked(javaDir: File) {
        val rootPath = javaDir.toPath()
        val destRoot = preservedGeneratedClassesDir.toPath()
        for (cls in javaClassMap.values) {
            val name = cls.binaryName
            if (name.endsWith(".BuildConfig") || name.endsWith(".R") || name.contains(".R$")) {
                val rel = rootPath.relativize(cls.file.toPath())
                val dest = destRoot.resolve(rel)
                Files.createDirectories(dest.parent)
                Files.copy(cls.file.toPath(), dest, StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    private fun analyzeDirectoryClasses(dir: File): List<AnalyzedClass> {
        if (!dir.isDirectory) return emptyList()
        val out = ArrayList<AnalyzedClass>()
        dir.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".class") }
            .forEach { file ->
                BytecodeAbiAnalyzer.analyzeClassFile(file, sha256Digest)?.let { out.add(it) }
            }
        return out
    }

    companion object {
        private const val HOT_MTIME_WINDOW_MS = 2_000L

        internal fun parseCompressOption(raw: String?): Boolean? {
            val normalized = raw?.trim()?.lowercase().orEmpty()
            return when (normalized) {
                "", "auto" -> null
                "true", "yes", "1", "on", "gzip" -> true
                "false", "no", "0", "off", "none", "raw" -> false
                else -> throw IllegalArgumentException(
                    "Invalid compress option '$raw'. Expected AUTO, TRUE, or FALSE."
                )
            }
        }

        private val TOP_LEVEL_DECL_KEYWORDS = setOf(
            "import",
            "class",
            "interface",
            "object",
            "fun",
            "val",
            "var",
            "typealias",
            "enum",
            "sealed",
            "data",
            "value",
            "annotation",
            "record",
            "public",
            "private",
            "protected",
            "internal",
            "abstract",
            "final",
            "open",
            "const",
            "inline",
            "expect",
            "actual",
            "suspend",
        )

        internal fun extractPackageHint(bytes: ByteArray): String {
            // Fast scan of the first 16 KB for `package foo.bar`, cleanly skipping license headers,
            // comments, and single- or multi-line `@file:...(...)` / package annotations.
            val headLen = bytes.size.coerceAtMost(16_384)
            val text = String(bytes, 0, headLen, Charsets.UTF_8)
            var inBlockComment = false
            var parenDepth = 0
            for (rawLine in text.lineSequence()) {
                var line = rawLine.trim()
                if (inBlockComment) {
                    val endIdx = line.indexOf("*/")
                    if (endIdx < 0) continue
                    inBlockComment = false
                    line = line.substring(endIdx + 2).trim()
                }
                while (line.startsWith("/*")) {
                    val endIdx = line.indexOf("*/", startIndex = 2)
                    if (endIdx < 0) {
                        inBlockComment = true
                        line = ""
                        break
                    }
                    line = line.substring(endIdx + 2).trim()
                }
                if (line.isEmpty() || line.startsWith("//")) continue

                if (parenDepth > 0 || line.startsWith("@")) {
                    parenDepth = updateParenDepth(line, parenDepth)
                    continue
                }

                if (line.startsWith("package ") || line.startsWith("package\t")) {
                    val after = line.substring("package".length).trim()
                    val clean = after
                        .substringBefore("//")
                        .substringBefore("/*")
                        .substringBefore(';')
                        .trim()
                        .replace("`", "")
                    return clean
                }

                // Stop once we hit imports or top-level declarations (no package statement = default package)
                val firstToken = line.takeWhile { !it.isWhitespace() && it != '(' && it != '{' && it != '<' && it != ';' }
                if (firstToken in TOP_LEVEL_DECL_KEYWORDS) {
                    break
                }
            }
            return ""
        }

        private fun updateParenDepth(line: String, startDepth: Int): Int {
            var depth = startDepth
            var inString = false
            var escaped = false
            var i = 0
            while (i < line.length) {
                val ch = line[i]
                if (inString) {
                    if (escaped) {
                        escaped = false
                    } else if (ch == '\\') {
                        escaped = true
                    } else if (ch == '"') {
                        inString = false
                    }
                } else {
                    if (ch == '/' && i + 1 < line.length && line[i + 1] == '/') break
                    when (ch) {
                        '"' -> inString = true
                        '(' -> depth++
                        ')' -> if (depth > 0) depth--
                    }
                }
                i++
            }
            return depth
        }

        private fun detectKotlinModuleName(gradleKtDir: File?): String? {
            if (gradleKtDir == null || !gradleKtDir.isDirectory) return null
            val metaInf = File(gradleKtDir, "META-INF")
            if (!metaInf.isDirectory) return null
            return metaInf.listFiles { f -> f.isFile && f.name.endsWith(".kotlin_module") }
                ?.firstOrNull()
                ?.name
                ?.removeSuffix(".kotlin_module")
        }

        private fun hasAnyClassFile(dir: File): Boolean =
            dir.walkTopDown().any { it.isFile && it.name.endsWith(".class") }

        private fun cleanDirectory(dir: File) {
            if (dir.exists()) {
                dir.listFiles()?.forEach { it.deleteRecursively() }
            }
            dir.mkdirs()
        }

        private fun copyDirectoryTree(src: File, dst: File) {
            val srcRoot = src.toPath()
            val dstRoot = dst.toPath()
            Files.createDirectories(dstRoot)
            src.walkTopDown().forEach { f ->
                val rel = srcRoot.relativize(f.toPath())
                val target = dstRoot.resolve(rel)
                if (f.isDirectory) {
                    Files.createDirectories(target)
                } else {
                    Files.createDirectories(target.parent)
                    Files.copy(
                        f.toPath(),
                        target,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.COPY_ATTRIBUTES,
                    )
                }
            }
        }
    }
}
