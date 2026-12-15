package com.flashftc.gradle

import com.flashftc.adb.AdbConnectionException
import com.flashftc.adb.AdbDevice
import com.flashftc.adb.ConnectionConfig
import com.flashftc.adb.ConnectionManager
import com.flashftc.adb.ConnectionMode
import com.flashftc.adb.FlashServerUnreachableException
import com.flashftc.adb.FlashTransportClient
import com.flashftc.protocol.DeployResult
import com.flashftc.protocol.DeployStatus
import com.flashftc.protocol.FlashConstants
import com.flashftc.protocol.FlashManifest
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.UntrackedTask
import java.io.File

internal fun buildConnectionConfig(
    mode: String,
    serial: String?,
    wifiHost: String,
    wifiPort: Int,
    autoConnectWifi: Boolean,
    preferUsb: Boolean,
    serverPort: Int,
    adbPath: String?,
): ConnectionConfig = ConnectionConfig(
    mode = ConnectionMode.parse(mode),
    serial = serial?.takeIf { it.isNotBlank() },
    wifiHost = wifiHost,
    wifiPort = wifiPort,
    autoConnectWifi = autoConnectWifi,
    preferUsb = preferUsb,
    serverPort = serverPort,
    adbPath = adbPath?.takeIf { it.isNotBlank() },
)

internal fun parseCompressOption(raw: String?): Boolean? {
    val normalized = raw?.trim()?.lowercase().orEmpty()
    return when (normalized) {
        "", "auto" -> null
        "true", "yes", "1", "on", "gzip" -> true
        "false", "no", "0", "off", "none", "raw" -> false
        else -> throw IllegalArgumentException(
            "Invalid flashFtc.compressPayload value '$raw'. Expected AUTO, TRUE, or FALSE."
        )
    }
}

internal data class DeployExecutionOutcome(
    val result: DeployResult,
    val sentManifest: FlashManifest,
    val sentBytesSize: Int,
    val usedDelta: Boolean,
    val fellBackFromDelta: Boolean,
    val staged: Boolean,
    val roundTripMs: Long,
    val baseApkFingerprint: String? = null,
)

/**
 * Orchestrates live deploy using persistent HTTP/1.1 Keep-Alive sessions, compact delta DEX
 * overlays (`delta.dex` + `delta-manifest.json`), automatic on-demand full DEX materialization
 * and retry on [DeployStatus.DELTA_BASE_MISMATCH], and offline ADB staged fallback.
 */
internal object FlashDeployExecutor {
    fun execute(
        payloadDir: File,
        dexCacheDir: File,
        minApi: Int,
        androidSdkDir: File?,
        device: AdbDevice,
        transport: FlashTransportClient,
        manager: ConnectionManager,
        serverPort: Int,
        forceStop: Boolean,
        forceReload: Boolean,
        compressOpt: Boolean?,
        autoLaunchRobotController: Boolean,
        toast: Boolean = true,
        logInfo: (String) -> Unit = {},
        logWarn: (String) -> Unit = {},
        backendOverride: DexBackend? = null,
    ): DeployExecutionOutcome {
        val dexFile = File(payloadDir, "payload.dex")
        val manifestFile = File(payloadDir, "manifest.json")
        val deltaDexFile = File(payloadDir, DeltaStateStore.DELTA_DEX_FILE_NAME)
        val deltaManifestFile = File(payloadDir, DeltaStateStore.DELTA_MANIFEST_FILE_NAME)

        val snapshots = DeltaStateStore.loadBuildSnapshots(payloadDir)
        val deltaState = DeltaStateStore.loadDeltaState(payloadDir)

        var cachedFullPayload: Pair<FlashManifest, ByteArray>? = null

        fun loadOrMaterializeFullPayload(): Pair<FlashManifest, ByteArray> {
            cachedFullPayload?.let { return it }
            val loaded = if (snapshots != null && !snapshots.fullPayloadFresh) {
                val fullBytes = DexCompiler.materializeFullDexFromCache(
                    expectedClassSha256s = snapshots.classes,
                    minApi = snapshots.minApi,
                    cacheDir = dexCacheDir,
                    workDir = File(payloadDir, "work"),
                    androidSdkDir = androidSdkDir,
                    backendOverride = backendOverride,
                )
                val sha = FlashConstants.sha256Hex(fullBytes)
                val nowMs = System.currentTimeMillis()
                val fullManifest = FlashManifest(
                    generationId = "gen-${nowMs}-${sha.take(8)}",
                    sha256 = sha,
                    dexSizeBytes = fullBytes.size.toLong(),
                    classCount = snapshots.classes.size,
                    buildTimestampMs = nowMs,
                    hotReloadPackages = snapshots.hotReloadPackages,
                    pinnedClasses = snapshots.pinnedClasses,
                    pinnedPackages = snapshots.pinnedPackages,
                    sourceModule = snapshots.sourceModule,
                    opModeClasses = snapshots.opModeClasses,
                    registrarClasses = snapshots.registrarClasses,
                    beforeReloadClasses = snapshots.beforeReloadClasses,
                    afterReloadClasses = snapshots.afterReloadClasses,
                    hardwareClasses = snapshots.hardwareClasses,
                    preIndexed = true,
                    panelsConfigClasses = snapshots.panelsConfigClasses,
                    pedroTunerClasses = snapshots.pedroTunerClasses,
                    ftcDashboardConfigClasses = snapshots.ftcDashboardConfigClasses,
                )
                DeltaStateStore.writeAtomically(dexFile, fullBytes)
                DeltaStateStore.writeAtomically(manifestFile, fullManifest.toJson().toByteArray(Charsets.UTF_8))
                DeltaStateStore.saveBuildSnapshots(payloadDir, snapshots.copy(fullPayloadFresh = true))
                fullManifest to fullBytes
            } else {
                require(dexFile.isFile && manifestFile.isFile) {
                    "FlashFTC payload missing in ${payloadDir.absolutePath}. Run flashDex first."
                }
                FlashManifest.fromJson(manifestFile.readText(Charsets.UTF_8)) to dexFile.readBytes()
            }
            cachedFullPayload = loaded
            return loaded
        }

        // Check if a valid delta payload matches the last deployed base in delta-state.json
        val validDeltaPayload: Pair<FlashManifest, ByteArray>? = if (
            !forceReload && deltaState != null && deltaDexFile.isFile && deltaManifestFile.isFile
        ) {
            val dm = runCatching {
                FlashManifest.fromJson(deltaManifestFile.readText(Charsets.UTF_8))
            }.getOrNull()
            if (dm != null &&
                dm.isDelta &&
                dm.deltaBaseGenerationId == deltaState.baseGenId &&
                dm.deltaBaseSha256 == deltaState.baseSha256 &&
                dm.dexSizeBytes == deltaDexFile.length()
            ) {
                dm to deltaDexFile.readBytes()
            } else {
                null
            }
        } else {
            null
        }

        // Fast 0-change check when current built classes match the last deployed tip exactly
        val zeroChangeSinceLastDeploy = !forceReload &&
            deltaState != null &&
            snapshots != null &&
            deltaState.minApi == snapshots.minApi &&
            deltaState.configHash == snapshots.configHash &&
            deltaState.baseClassSnapshots == snapshots.classes

        fun attemptLiveDeploy(): DeployExecutionOutcome {
            val transferStart = System.nanoTime()

            if (zeroChangeSinceLastDeploy) {
                val status = transport.getStatus(device.serial)
                if (status.hotLoaded &&
                    status.generationId == deltaState.baseGenId &&
                    status.sha256 == deltaState.baseSha256
                ) {
                    val elapsed = (System.nanoTime() - transferStart) / 1_000_000L
                    val stubManifest = validDeltaPayload?.first
                        ?: if (manifestFile.isFile) {
                            runCatching { FlashManifest.fromJson(manifestFile.readText(Charsets.UTF_8)) }.getOrNull()
                        } else {
                            null
                        }
                        ?: FlashManifest(
                            generationId = deltaState.baseGenId,
                            sha256 = deltaState.baseSha256,
                            dexSizeBytes = 0L,
                            classCount = snapshots.classes.size,
                            buildTimestampMs = System.currentTimeMillis(),
                            hotReloadPackages = snapshots.hotReloadPackages,
                            preIndexed = true,
                            panelsConfigClasses = snapshots.panelsConfigClasses,
                            pedroTunerClasses = snapshots.pedroTunerClasses,
                            ftcDashboardConfigClasses = snapshots.ftcDashboardConfigClasses,
                        )
                    return DeployExecutionOutcome(
                        result = DeployResult(
                            status = DeployStatus.UNCHANGED,
                            message = "Already running generation ${deltaState.baseGenId}",
                            generationId = status.generationId,
                            sha256 = status.sha256,
                            opModes = status.loadedOpModes,
                            activeOpMode = status.activeOpMode,
                            deltaDepth = status.deltaDepth,
                        ),
                        sentManifest = stubManifest,
                        sentBytesSize = 0,
                        usedDelta = deltaState.deltaDepth > 0,
                        fellBackFromDelta = false,
                        staged = false,
                        roundTripMs = elapsed,
                        baseApkFingerprint = status.baseApkFingerprint,
                    )
                }
            }

            if (validDeltaPayload != null) {
                val (deltaManifest, deltaBytes) = validDeltaPayload
                var fellBack = false
                val result = transport.deployDeltaOrFull(
                    device = device,
                    manifest = deltaManifest,
                    dexBytes = deltaBytes,
                    fullPayloadProvider = {
                        fellBack = true
                        loadOrMaterializeFullPayload()
                    },
                    forceStop = forceStop,
                    forceReload = forceReload,
                    compress = compressOpt,
                    onDeltaMismatch = { mismatch ->
                        logInfo(
                            "FlashFTC: Delta base mismatch on hub (${mismatch.message}); " +
                                "sending full merged payload over keep-alive session..."
                        )
                    },
                    toast = toast,
                )
                val elapsed = (System.nanoTime() - transferStart) / 1_000_000L
                val (sentManifest, sentSize) = if (fellBack) {
                    val (fm, fb) = loadOrMaterializeFullPayload()
                    fm to fb.size
                } else {
                    deltaManifest to deltaBytes.size
                }
                return DeployExecutionOutcome(
                    result = result,
                    sentManifest = sentManifest,
                    sentBytesSize = sentSize,
                    usedDelta = !fellBack,
                    fellBackFromDelta = fellBack,
                    staged = false,
                    roundTripMs = elapsed,
                )
            }

            val (fullManifest, fullBytes) = loadOrMaterializeFullPayload()
            val result = transport.deployDirect(
                device = device,
                manifest = fullManifest,
                dexBytes = fullBytes,
                forceStop = forceStop,
                forceReload = forceReload,
                compress = compressOpt,
                toast = toast,
            )
            val elapsed = (System.nanoTime() - transferStart) / 1_000_000L
            return DeployExecutionOutcome(
                result = result,
                sentManifest = fullManifest,
                sentBytesSize = fullBytes.size,
                usedDelta = false,
                fellBackFromDelta = false,
                staged = false,
                roundTripMs = elapsed,
            )
        }

        val outcome = try {
            attemptLiveDeploy()
        } catch (_: FlashServerUnreachableException) {
            var serverReady = false
            if (autoLaunchRobotController) {
                val started = runCatching { manager.ensureRobotControllerRunning(device) }.getOrDefault(false)
                if (started) {
                    logInfo("FlashFTC: Launching FTC Robot Controller on ${device.displayName}...")
                    val deadline = System.currentTimeMillis() + 12_000L
                    while (System.currentTimeMillis() < deadline) {
                        Thread.sleep(250)
                        if (transport.ping(device.serial)) {
                            serverReady = true
                            break
                        }
                    }
                }
            }

            if (!serverReady) {
                logWarn(
                    "FlashFTC runtime server (127.0.0.1:$serverPort) is not responding on ${device.displayName}. " +
                        "Pushing staged payload via ADB sync instead. Ensure a base APK containing flashftc-runtime is installed!"
                )
                val (fullManifest, fullBytes) = loadOrMaterializeFullPayload()
                transport.pushStaged(device.serial, fullManifest, fullBytes)
                DeltaStateStore.clearAllDeltaState(payloadDir)
                return DeployExecutionOutcome(
                    result = DeployResult(
                        status = DeployStatus.QUEUED,
                        message = "Staged payload pushed via ADB sync",
                        generationId = fullManifest.generationId,
                        sha256 = fullManifest.sha256,
                    ),
                    sentManifest = fullManifest,
                    sentBytesSize = fullBytes.size,
                    usedDelta = false,
                    fellBackFromDelta = false,
                    staged = true,
                    roundTripMs = 0L,
                )
            }

            attemptLiveDeploy()
        }

        // Persist updated delta chain tip after a confirmed APPLIED or UNCHANGED deploy
        if (snapshots != null &&
            (outcome.result.status == DeployStatus.APPLIED || outcome.result.status == DeployStatus.UNCHANGED)
        ) {
            val appliedGenId = outcome.result.generationId?.takeIf { it.isNotBlank() }
                ?: outcome.sentManifest.generationId
            val appliedSha = outcome.result.sha256?.takeIf { it.isNotBlank() }
                ?: outcome.sentManifest.sha256
            val appliedDepth = if (outcome.usedDelta) {
                outcome.result.deltaDepth.takeIf { it > 0 } ?: outcome.sentManifest.deltaDepth
            } else {
                0
            }
            if (appliedGenId.isNotBlank() && appliedSha.isNotBlank()) {
                DeltaStateStore.saveDeltaState(
                    payloadDir,
                    DeltaState(
                        baseGenId = appliedGenId,
                        baseSha256 = appliedSha,
                        deltaDepth = appliedDepth,
                        minApi = snapshots.minApi,
                        configHash = snapshots.configHash,
                        baseClassSnapshots = snapshots.classes,
                    ),
                )
            }
            if (!outcome.usedDelta) {
                DeltaStateStore.deleteDeltaPayload(payloadDir)
            }
        }

        val resolvedFingerprint = outcome.baseApkFingerprint
            ?: if (!outcome.staged && outcome.result.status != DeployStatus.ERROR) {
                runCatching { transport.getStatus(device.serial).baseApkFingerprint }.getOrNull()
            } else {
                null
            }

        return outcome.copy(baseApkFingerprint = resolvedFingerprint)
    }
}

/**
 * Deploys the compiled `delta.dex` (when eligible) or full `payload.dex` + manifest to a REV
 * Control Hub or Robot Controller over a persistent Keep-Alive ADB tunnel and hot-swaps TeamCode
 * live without restarting the app.
 */
@UntrackedTask(because = "Deploys hot-load payload directly to an external FTC Control Hub over ADB")
abstract class FlashDeployTask : DefaultTask() {
    @get:Internal
    abstract val payloadDirectory: DirectoryProperty

    @get:Internal
    abstract val dexCacheDirectory: DirectoryProperty

    @get:Input
    abstract val minApi: Property<Int>

    @get:Input
    @get:Optional
    abstract val androidSdkPath: Property<String>

    @get:Input
    abstract val connectionMode: Property<String>

    @get:Input
    @get:Optional
    abstract val serial: Property<String>

    @get:Input
    abstract val wifiHost: Property<String>

    @get:Input
    abstract val wifiPort: Property<Int>

    @get:Input
    abstract val autoConnectWifi: Property<Boolean>

    @get:Input
    abstract val preferUsb: Property<Boolean>

    @get:Input
    abstract val serverPort: Property<Int>

    @get:Input
    abstract val forceStopActiveOpMode: Property<Boolean>

    @get:Input
    abstract val forceReload: Property<Boolean>

    @get:Input
    @get:Optional
    abstract val adbPath: Property<String>

    @get:Input
    abstract val autoLaunchRobotController: Property<Boolean>

    @get:Input
    @get:Optional
    abstract val compressPayload: Property<String>

    @get:Input
    abstract val notifyDriverStation: Property<Boolean>

    @get:Input
    abstract val projectDirPath: Property<String>

    @get:Input
    abstract val rootProjectDirPath: Property<String>

    @get:Input
    abstract val modulePath: Property<String>

    @get:Input
    abstract val variant: Property<String>

    @get:Input
    abstract val manifestFiles: ListProperty<String>

    @get:Input
    abstract val resourceDirs: ListProperty<String>

    @get:Input
    abstract val buildFiles: ListProperty<String>

    @TaskAction
    fun deploy() {
        val totalStart = System.nanoTime()
        val payloadDir = payloadDirectory.get().asFile
        val cacheDir = dexCacheDirectory.orNull?.asFile ?: File(payloadDir, "dex-cache")
        val sdkDir = androidSdkPath.orNull?.takeIf { it.isNotBlank() }?.let(::File)
        val compressOpt = parseCompressOption(compressPayload.orNull)

        val config = buildConnectionConfig(
            mode = connectionMode.get(),
            serial = serial.orNull,
            wifiHost = wifiHost.get(),
            wifiPort = wifiPort.get(),
            autoConnectWifi = autoConnectWifi.get(),
            preferUsb = preferUsb.get(),
            serverPort = serverPort.get(),
            adbPath = adbPath.orNull,
        )

        val manager = ConnectionManager(config)
        val device = manager.resolveTarget(config)
        val transport = FlashTransportClient(manager.protocol, config.serverPort)

        val outcome = FlashDeployExecutor.execute(
            payloadDir = payloadDir,
            dexCacheDir = cacheDir,
            minApi = minApi.get(),
            androidSdkDir = sdkDir,
            device = device,
            transport = transport,
            manager = manager,
            serverPort = config.serverPort,
            forceStop = forceStopActiveOpMode.get(),
            forceReload = forceReload.get(),
            compressOpt = compressOpt,
            autoLaunchRobotController = autoLaunchRobotController.get(),
            toast = notifyDriverStation.get(),
            logInfo = { logger.lifecycle(it) },
            logWarn = { logger.warn(it) },
        )

        if (outcome.staged) {
            logger.lifecycle(
                "FlashFTC Staged Push Complete [${device.displayName}] -> ${outcome.sentManifest.generationId} (${"%.1f".format(outcome.sentBytesSize / 1024.0)} KB). " +
                    "Payload will load automatically when the Robot Controller with flashftc-runtime starts."
            )
            return
        }

        val result = outcome.result
        val manifest = outcome.sentManifest
        val totalMs = (System.nanoTime() - totalStart) / 1_000_000L

        val teleOpCount = result.opModes.count { it.flavor.equals("TELEOP", ignoreCase = true) }
        val autoCount = result.opModes.count { it.flavor.equals("AUTONOMOUS", ignoreCase = true) }
        val usedGzip = compressOpt ?: FlashTransportClient.shouldAutoCompress(device.transport, outcome.sentBytesSize)
        val wireMode = if (outcome.sentBytesSize == 0) "skip" else if (usedGzip) "gzip" else "raw"
        val payloadKind = when {
            outcome.usedDelta -> "DELTA (depth=${manifest.deltaDepth}, ${manifest.deltaClassCount}/${manifest.classCount} classes)"
            outcome.fellBackFromDelta -> "FULL (fallback from delta, ${manifest.classCount} classes)"
            else -> "FULL (${manifest.classCount} classes)"
        }
        val breakdown = if (
            result.dexWriteMs > 0L || result.classLoaderMs > 0L || result.scanMs > 0L ||
            result.swapMs > 0L || result.notifyMs > 0L || result.dashboardRefreshMs > 0L ||
            result.refreshedDashboards.isNotEmpty()
        ) {
            val dashPart = if (result.dashboardRefreshMs > 0L || result.refreshedDashboards.isNotEmpty()) {
                ", dash=${result.dashboardRefreshMs}ms"
            } else {
                ""
            }
            " [write=${result.dexWriteMs}ms, load=${result.classLoaderMs}ms, scan=${result.scanMs}ms, swap=${result.swapMs}ms, notify=${result.notifyMs}ms$dashPart]"
        } else {
            ""
        }

        logger.lifecycle("")
        logger.lifecycle("FlashFTC Hot-Load [${device.displayName}]")
        logger.lifecycle("   Status:   ${result.status} -- ${result.message}")
        logger.lifecycle(
            "   Payload:  ${"%.1f".format(outcome.sentBytesSize / 1024.0)} KB $payloadKind (preIndexed=${manifest.preIndexed}, sha256=${manifest.sha256.take(12)})"
        )
        if (result.opModes.isNotEmpty()) {
            logger.lifecycle("   OpModes:  ${result.opModes.size} registered ($teleOpCount TeleOp, $autoCount Autonomous)")
        }
        if (result.refreshedDashboards.isNotEmpty()) {
            logger.lifecycle(
                "   Dashboards: dash ${result.dashboardRefreshMs}ms [${result.refreshedDashboards.joinToString(", ")}]"
            )
        }
        logger.lifecycle(
            "   Timing:   transfer+swap ${outcome.roundTripMs}ms ($wireMode, on-hub ${result.reloadTimeMs}ms$breakdown) | deploy total ${totalMs}ms"
        )

        val baseApkFingerprint = outcome.baseApkFingerprint
        if (result.status != DeployStatus.ERROR && !baseApkFingerprint.isNullOrBlank()) {
            val driftEval = runCatching {
                val buildSnapshots = DeltaStateStore.loadBuildSnapshots(payloadDir)
                val snapshot = BaseApkDriftDetector.computeSnapshot(
                    rootProjectDir = File(rootProjectDirPath.get()),
                    projectDir = File(projectDirPath.get()),
                    variant = variant.get(),
                    dependenciesHash = buildSnapshots?.dependenciesHash.orEmpty(),
                    pinnedClassHashes = buildSnapshots?.pinnedClassHashes.orEmpty(),
                    configuredManifestFiles = manifestFiles.get(),
                    configuredResourceDirs = resourceDirs.get(),
                    configuredBuildFiles = buildFiles.get(),
                )
                BaseApkDriftDetector.evaluateAndUpdateBaseline(
                    baselineFile = BaseApkDriftDetector.baselineFile(payloadDir),
                    baseApkFingerprint = baseApkFingerprint,
                    current = snapshot,
                    checkBuildFiles = false,
                )
            }.getOrNull()

            if (driftEval != null && driftEval.hasDrift) {
                logger.warn("")
                for (line in BaseApkDriftDetector.formatWarningLines(driftEval.reasons, modulePath.get())) {
                    logger.warn(line)
                }
            }
        }
        logger.lifecycle("")

        if (result.status == DeployStatus.ERROR) {
            val details = result.errorDetails?.let { "\n$it" }.orEmpty()
            throw AdbConnectionException("FlashFTC hot-load failed on ${device.displayName}: ${result.message}$details")
        }
    }
}

/**
 * Inspects attached wired USB & Wi-Fi ADB Control Hubs and live FlashFTC runtime status.
 */
@UntrackedTask(because = "Queries live device and runtime status over ADB")
abstract class FlashStatusTask : DefaultTask() {
    @get:Input
    abstract val connectionMode: Property<String>

    @get:Input
    @get:Optional
    abstract val serial: Property<String>

    @get:Input
    abstract val wifiHost: Property<String>

    @get:Input
    abstract val wifiPort: Property<Int>

    @get:Input
    abstract val autoConnectWifi: Property<Boolean>

    @get:Input
    abstract val preferUsb: Property<Boolean>

    @get:Input
    abstract val serverPort: Property<Int>

    @get:Input
    @get:Optional
    abstract val adbPath: Property<String>

    @TaskAction
    fun checkStatus() {
        val config = buildConnectionConfig(
            mode = connectionMode.get(),
            serial = serial.orNull,
            wifiHost = wifiHost.get(),
            wifiPort = wifiPort.get(),
            autoConnectWifi = autoConnectWifi.get(),
            preferUsb = preferUsb.get(),
            serverPort = serverPort.get(),
            adbPath = adbPath.orNull,
        )
        val manager = ConnectionManager(config)
        val devices = manager.listDevices()

        logger.lifecycle("FlashFTC ADB Devices (${devices.size}):")
        if (devices.isEmpty()) {
            logger.lifecycle("  <none connected>")
        } else {
            for (d in devices) {
                logger.lifecycle("  - ${d.displayName} [state=${d.state}, controlHub=${d.isControlHub}]")
            }
        }

        val target = manager.resolveTarget(config)
        val hub = manager.inspectHub(target)
        logger.lifecycle("")
        logger.lifecycle("Active Target: ${target.displayName}")
        logger.lifecycle("  Android:     ${hub.androidRelease} (API ${hub.sdkInt}, ${hub.cpuAbi})")
        logger.lifecycle("  Wi-Fi ADB:   ${hub.wlanIp ?: "n/a"}:${hub.adbTcpPort ?: config.wifiPort}")
        logger.lifecycle(
            "  RC App:      installed=${hub.robotControllerInstalled}, running=${hub.robotControllerRunning} (pid=${hub.robotControllerPid ?: "none"})"
        )

        val transport = FlashTransportClient(manager.protocol, config.serverPort)
        val status = try {
            transport.getStatus(target.serial)
        } catch (_: FlashServerUnreachableException) {
            logger.lifecycle("  FlashFTC:    NOT REACHABLE on loopback:${config.serverPort} (install a base APK with flashftc-runtime)")
            return
        }

        val deltaInfo = if (status.deltaDepth > 0) ", deltaDepth=${status.deltaDepth}" else ""
        logger.lifecycle("  FlashFTC:    ONLINE (v${status.runtimeVersion}, uptime=${status.uptimeMs / 1000}s)")
        logger.lifecycle("  Base APK:    fp=${status.baseApkFingerprint?.take(12) ?: "n/a"}")
        logger.lifecycle("  Hot-Loaded:  ${status.hotLoaded} (gen=${status.generationId ?: "base-apk"}, sha=${status.sha256?.take(12) ?: "-"}$deltaInfo)")
        logger.lifecycle("  OpMode:      active=${status.activeOpMode ?: "none"} (running=${status.opModeRunning}, pending=${status.pendingGenerationId ?: "none"})")
        if (status.detectedDashboards.isNotEmpty()) {
            logger.lifecycle("  Dashboards:  ${status.detectedDashboards.joinToString(", ")}")
        }
        if (status.loadedOpModes.isNotEmpty()) {
            logger.lifecycle("  Loaded OpModes (${status.loadedOpModes.size}):")
            for (op in status.loadedOpModes) {
                val trans = op.autoTransition?.let { " -> $it" }.orEmpty()
                logger.lifecycle("    [${op.flavor}] ${op.name} (${op.group})$trans")
            }
        }
    }
}

/**
 * Connects ADB to the Control Hub over Wi-Fi (`192.168.43.1:5555` by default), optionally
 * bootstrapping `adb tcpip 5555` from a wired USB connection first (`-Pflash.bootstrap=true`).
 */
@UntrackedTask(because = "Mutates live ADB Wi-Fi connection state")
abstract class FlashConnectWifiTask : DefaultTask() {
    @get:Input
    abstract val wifiHost: Property<String>

    @get:Input
    abstract val wifiPort: Property<Int>

    @get:Input
    abstract val bootstrapFromUsb: Property<Boolean>

    @get:Input
    @get:Optional
    abstract val serial: Property<String>

    @get:Input
    @get:Optional
    abstract val adbPath: Property<String>

    @TaskAction
    fun connectWifi() {
        val config = buildConnectionConfig(
            mode = "WIFI",
            serial = serial.orNull,
            wifiHost = wifiHost.get(),
            wifiPort = wifiPort.get(),
            autoConnectWifi = true,
            preferUsb = false,
            serverPort = 18345,
            adbPath = adbPath.orNull,
        )
        val manager = ConnectionManager(config)

        if (bootstrapFromUsb.get()) {
            val (address, connected) = manager.enableWifiAdbFromUsb(
                usbSerial = serial.orNull?.takeIf { it.isNotBlank() },
                port = wifiPort.get(),
                connectImmediately = true,
            )
            if (connected != null) {
                logger.lifecycle("FlashFTC Wi-Fi ADB enabled and connected: ${connected.displayName}")
            } else {
                logger.lifecycle(
                    "FlashFTC enabled TCP/IP ADB on $address via USB. Connect your PC to the Control Hub Wi-Fi and run flashConnectWifi again."
                )
            }
            return
        }

        val device = manager.connectWifi(wifiHost.get(), wifiPort.get())
        logger.lifecycle("FlashFTC connected over Wi-Fi ADB: ${device.displayName}")
    }
}

/**
 * Clears any persisted hot-loaded bundle on the Control Hub and restores base-APK OpModes live.
 */
@UntrackedTask(because = "Clears live and staged hot-load bundles on an external FTC Control Hub over ADB")
abstract class FlashClearTask : DefaultTask() {
    @get:Internal
    abstract val payloadDirectory: DirectoryProperty

    @get:Input
    abstract val connectionMode: Property<String>

    @get:Input
    @get:Optional
    abstract val serial: Property<String>

    @get:Input
    abstract val wifiHost: Property<String>

    @get:Input
    abstract val wifiPort: Property<Int>

    @get:Input
    abstract val autoConnectWifi: Property<Boolean>

    @get:Input
    abstract val preferUsb: Property<Boolean>

    @get:Input
    abstract val serverPort: Property<Int>

    @get:Input
    @get:Optional
    abstract val adbPath: Property<String>

    @get:Input
    abstract val notifyDriverStation: Property<Boolean>

    @TaskAction
    fun clearHub() {
        val config = buildConnectionConfig(
            mode = connectionMode.get(),
            serial = serial.orNull,
            wifiHost = wifiHost.get(),
            wifiPort = wifiPort.get(),
            autoConnectWifi = autoConnectWifi.get(),
            preferUsb = preferUsb.get(),
            serverPort = serverPort.get(),
            adbPath = adbPath.orNull,
        )
        val manager = ConnectionManager(config)
        val device = manager.resolveTarget(config)
        val transport = FlashTransportClient(manager.protocol, config.serverPort)

        payloadDirectory.orNull?.asFile?.let { dir ->
            DeltaStateStore.clearAllDeltaState(dir)
        }

        transport.clearStaged(device.serial)
        try {
            val result = transport.clear(device.serial, toast = notifyDriverStation.get())
            logger.lifecycle("FlashFTC Clear [${device.displayName}]: ${result.status} -- ${result.message}")
        } catch (_: FlashServerUnreachableException) {
            logger.lifecycle("FlashFTC Clear [${device.displayName}]: Cleared staged sdcard payload (RC runtime not currently running).")
        }
    }
}
