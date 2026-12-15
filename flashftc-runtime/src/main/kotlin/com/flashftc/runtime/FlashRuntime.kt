package com.flashftc.runtime

import android.content.Context
import com.flashftc.protocol.DeployResult
import com.flashftc.protocol.DeployStatus
import com.flashftc.protocol.FlashConstants
import com.flashftc.protocol.FlashManifest
import com.flashftc.protocol.MiniJson
import com.flashftc.protocol.OpModeInfo
import com.flashftc.protocol.RuntimeStatus
import com.flashftc.runtime.dashboard.DashboardAdapter
import com.flashftc.runtime.dashboard.DashboardAdapterRegistry
import com.flashftc.runtime.dashboard.DashboardBatchRefreshResult
import com.flashftc.runtime.dashboard.DashboardRefreshContext
import com.qualcomm.ftccommon.FtcEventLoop
import com.qualcomm.robotcore.util.RobotLog
import org.firstinspires.ftc.robotcore.internal.opmode.RegisteredOpModes
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Listener interface allowing FTC team code or third-party integrations (such as Panels or
 * custom tuning dashboards) to observe FlashFTC hot-reload events.
 */
interface FlashReloadListener {
    fun onBeforeHotReload(currentGenerationId: String?) {}
    fun onAfterHotReload(
        generationId: String,
        classLoader: ClassLoader,
        opModes: List<OpModeInfo>,
    ) {}
    fun onHotReloadCleared() {}
}

/**
 * Core FlashFTC runtime singleton running inside the FTC Robot Controller app.
 *
 * Automatically initialized by [FlashFtcHooks] via the FTC SDK's `@OnCreate`, `@OnCreateEventLoop`,
 * and `@OnDestroy` lifecycle annotations—zero manual wiring in `FtcRobotControllerActivity` needed.
 */
class FlashRuntime private constructor(private val appContext: Context) : HotReloadRequestHandler {
    private val startedAtMs = System.currentTimeMillis()
    private val swapLock = Any()
    private val persistenceLock = Any()
    private val persistEpoch = AtomicLong(0L)
    private val clearEpoch = AtomicLong(0L)

    private val dexLoader = DexPayloadLoader(appContext)
    private val persistence = StatePersistence(appContext)
    private val swapper = OpModeHotSwapper(appContext)
    private val feedback = DriverStationFeedback(appContext)
    private val dashboardRegistry = DashboardAdapterRegistry()
    private val lifecycleGuard = LifecycleGuard { pending ->
        applyPendingSwapNow(pending)
    }
    private val server = HotReloadServer(FlashConstants.DEFAULT_SERVER_PORT, this)
    private val listeners = CopyOnWriteArrayList<FlashReloadListener>()
    private val bootRestoreExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FlashFTC-BootRestore").apply { isDaemon = true }
    }
    private val persistenceExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FlashFTC-Persist").apply { isDaemon = true }
    }

    @Volatile
    private var eventLoop: FtcEventLoop? = null

    @Volatile
    private var activeGeneration: LoadedGeneration? = null

    @Volatile
    private var activeBeforeHooks: List<HookMethod> = emptyList()

    @Volatile
    private var lastHotReloadPackages: List<String> = listOf(FlashConstants.DEFAULT_HOT_RELOAD_PACKAGE)

    @Volatile
    private var lastError: String? = null

    @Volatile
    private var pendingShowToast: Boolean = true

    val isHotLoaded: Boolean get() = activeGeneration != null
    val currentGenerationId: String? get() = activeGeneration?.manifest?.generationId
    val currentClassLoader: ClassLoader? get() = activeGeneration?.classLoader

    fun addReloadListener(listener: FlashReloadListener) {
        listeners.addIfAbsent(listener)
    }

    fun removeReloadListener(listener: FlashReloadListener) {
        listeners.remove(listener)
    }

    /**
     * Registers a custom [DashboardAdapter] (or overrides an existing one by name) to be refreshed
     * automatically after every hot-reload and rolled back on `flashClear`.
     */
    fun registerDashboardAdapter(adapter: DashboardAdapter) {
        dashboardRegistry.registerAdapter(adapter)
    }

    /**
     * Unregisters a [DashboardAdapter] by its [DashboardAdapter.name].
     */
    fun unregisterDashboardAdapter(name: String): Boolean {
        return dashboardRegistry.unregisterAdapter(name)
    }

    private fun parentClassLoader(): ClassLoader =
        appContext.classLoader ?: FlashRuntime::class.java.classLoader!!

    internal fun onStartupReconcile() {
        synchronized(persistenceLock) {
            persistence.reconcileWithBaseApk()
        }
    }

    @Volatile
    private var isShutdown = false

    internal fun startServer() {
        if (isShutdown) return
        server.start()
    }

    internal fun shutdown() {
        isShutdown = true
        server.stop()
        lifecycleGuard.shutdown()
        swapper.shutdown()
        feedback.shutdown()
        bootRestoreExecutor.shutdownNow()
        persistenceExecutor.shutdown()
        runCatching { persistenceExecutor.awaitTermination(500, TimeUnit.MILLISECONDS) }
    }

    internal fun onEventLoopCreated(loop: FtcEventLoop) {
        eventLoop = loop
        val opModeMgr = loop.opModeManager
        if (opModeMgr != null) {
            lifecycleGuard.attach(opModeMgr)
        }

        // Restore persisted (or staged) hot-load bundle asynchronously once base OpModes finish registering
        bootRestoreExecutor.execute {
            awaitPendingPersistence()

            val current = activeGeneration
            if (current != null) {
                // Event loop restarted (e.g. "Restart Robot") while process stayed alive: re-apply active generation
                val persisted = synchronized(persistenceLock) { persistence.loadIfValid() }
                if (persisted != null) {
                    RobotLog.ii(
                        TAG,
                        "Re-applying active FlashFTC generation %s (layers=%d) after EventLoop recreate",
                        persisted.manifest.generationId,
                        persisted.dexStackBytes.size,
                    )
                    applyLoadedStackNow(
                        manifest = persisted.manifest,
                        dexLayers = persisted.dexStackBytes,
                        baseDexFiles = emptyList(),
                        deltaDepth = (persisted.dexStackBytes.size - 1).coerceAtLeast(0),
                        schedulePersist = false,
                        isBootRestore = false,
                        skipShaVerification = true,
                        showToast = false,
                        notifyFeedback = false,
                    )
                }
                return@execute
            }

            val persisted = synchronized(persistenceLock) { persistence.loadIfValid() } ?: return@execute
            RobotLog.ii(
                TAG,
                "Restoring persisted FlashFTC generation %s (layers=%d) on startup",
                persisted.manifest.generationId,
                persisted.dexStackBytes.size,
            )
            val result = applyLoadedStackNow(
                manifest = persisted.manifest,
                dexLayers = persisted.dexStackBytes,
                baseDexFiles = emptyList(),
                deltaDepth = (persisted.dexStackBytes.size - 1).coerceAtLeast(0),
                schedulePersist = false,
                isBootRestore = true,
                skipShaVerification = true,
                showToast = false,
                notifyFeedback = false,
            )
            if (result.status == DeployStatus.ERROR) {
                RobotLog.ee(
                    TAG,
                    "Failed to restore persisted FlashFTC generation (%s); clearing broken bundle and keeping base APK.",
                    result.message,
                )
                persistEpoch.incrementAndGet()
                synchronized(persistenceLock) {
                    persistence.clear()
                    dexLoader.clearAllGeneratedFiles()
                }
            }
        }
    }

    override fun getStatus(): RuntimeStatus {
        val current = activeGeneration
        val detectedDashboards = dashboardRegistry.getDetectedDashboards(parentClassLoader())
        return RuntimeStatus(
            hotLoaded = current != null,
            generationId = current?.manifest?.generationId,
            sha256 = current?.manifest?.sha256,
            pendingGenerationId = lifecycleGuard.pendingGenerationId(),
            activeOpMode = lifecycleGuard.activeOpModeName(),
            opModeRunning = lifecycleGuard.isOpModeRunning(),
            eventLoopBound = eventLoop != null,
            uptimeMs = System.currentTimeMillis() - startedAtMs,
            baseApkUpdateTimeMs = persistence.currentBaseApkUpdateTimeMs(),
            baseApkFingerprint = persistence.currentBaseApkFingerprint(),
            loadedOpModes = swapper.getLastRegisteredOpModes(),
            lastError = lastError,
            deltaDepth = current?.deltaDepth ?: 0,
            detectedDashboards = detectedDashboards,
            activeWarning = feedback.currentWarning(),
        )
    }

    override fun inspectRegisteredOpModeJson(opModeName: String?): String {
        val registered = RegisteredOpModes.getInstance()
        val allOpModes = registered.opModes
        if (opModeName.isNullOrBlank()) {
            return MiniJson.encodeObject(
                linkedMapOf(
                    "totalRegistered" to allOpModes.size,
                    "names" to allOpModes.map { it.name },
                )
            )
        }
        val meta = runCatching { registered.getOpModeMetadata(opModeName) }.getOrNull()
        val instance = if (meta != null) {
            runCatching { registered.getOpMode(opModeName) }.getOrNull()
        } else {
            null
        }
        val instanceCl = instance?.javaClass?.classLoader
        val isHotLoadedCl = instanceCl != null && (
            instanceCl is HotLoadedClassLoader ||
                instanceCl.parent is HotLoadedClassLoader ||
                instanceCl === activeGeneration?.classLoader
            )
        return MiniJson.encodeObject(
            linkedMapOf(
                "found" to (instance != null),
                "name" to opModeName,
                "className" to instance?.javaClass?.name,
                "classLoader" to instanceCl?.javaClass?.name,
                "isHotLoadedClassLoader" to isHotLoadedCl,
                "flavor" to meta?.flavor?.name,
                "group" to meta?.group,
                "autoTransition" to meta?.autoTransition,
            )
        )
    }

    override fun onDeployError(message: String) {
        lastError = message
        feedback.notifyError(message)
    }

    override fun handleIncomingDeploy(
        manifest: FlashManifest,
        dexBytes: ByteArray,
        forceStop: Boolean,
        forceReload: Boolean,
    ): DeployResult = handleIncomingDeploy(
        manifest = manifest,
        dexBytes = dexBytes,
        forceStop = forceStop,
        forceReload = forceReload,
        showToast = true,
    )

    override fun handleIncomingDeploy(
        manifest: FlashManifest,
        dexBytes: ByteArray,
        forceStop: Boolean,
        forceReload: Boolean,
        showToast: Boolean,
    ): DeployResult {
        val t0 = System.nanoTime()
        // Compute SHA-256 ONCE per deploy and verify manifest integrity up front
        val incomingSha = FlashConstants.sha256Hex(dexBytes)
        if (manifest.sha256.isNotBlank() && !manifest.sha256.equals(incomingSha, ignoreCase = true)) {
            val msg = "DEX SHA-256 mismatch: manifest=${manifest.sha256}, actual=$incomingSha"
            lastError = msg
            RobotLog.ee(TAG, "%s", msg)
            feedback.notifyError(msg)
            return DeployResult(
                status = DeployStatus.ERROR,
                message = msg,
                generationId = manifest.generationId,
                sha256 = incomingSha,
                activeOpMode = lifecycleGuard.activeOpModeName(),
            )
        }

        val normalizedManifest = if (manifest.sha256.isBlank()) {
            manifest.copy(sha256 = incomingSha)
        } else {
            manifest
        }

        if (lifecycleGuard.isOpModeRunning() && forceStop) {
            lifecycleGuard.requestForceStopActiveOpMode()
            val deadline = System.currentTimeMillis() + 3_000L
            while (lifecycleGuard.isOpModeRunning() && System.currentTimeMillis() < deadline) {
                Thread.sleep(25)
            }
        }

        return synchronized(swapLock) {
            val current = activeGeneration
            if (!forceReload && current != null && lifecycleGuard.pendingGenerationId() == null) {
                val isSameFull = !normalizedManifest.isDelta &&
                    !current.manifest.isDelta &&
                    current.manifest.sha256.equals(incomingSha, ignoreCase = true)
                val isSameDelta = normalizedManifest.isDelta &&
                    current.manifest.isDelta &&
                    current.manifest.sha256.equals(incomingSha, ignoreCase = true) &&
                    current.manifest.deltaBaseGenerationId == normalizedManifest.deltaBaseGenerationId &&
                    (normalizedManifest.deltaBaseSha256 == null ||
                        current.manifest.deltaBaseSha256.equals(normalizedManifest.deltaBaseSha256, ignoreCase = true))
                if (isSameFull || isSameDelta) {
                    lastError = null
                    feedback.notifyUnchanged()
                    return@synchronized DeployResult(
                        status = DeployStatus.UNCHANGED,
                        message = "Payload SHA-256 matches active generation ${current.manifest.generationId}",
                        generationId = current.manifest.generationId,
                        sha256 = current.manifest.sha256,
                        opModes = swapper.getLastRegisteredOpModes(),
                        activeOpMode = lifecycleGuard.activeOpModeName(),
                        deltaDepth = current.deltaDepth,
                    )
                }
            }

            if (lifecycleGuard.isOpModeRunning()) {
                return@synchronized enqueuePendingWhileRunningLocked(
                    manifest = normalizedManifest,
                    dexBytes = dexBytes,
                    t0 = t0,
                    showToast = showToast,
                )
            }

            if (normalizedManifest.isDelta) {
                val baseState = current?.toDeltaBaseState()
                when (val validation = DeltaOverlayValidator.validate(normalizedManifest, baseState)) {
                    is DeltaValidationResult.Mismatch -> {
                        RobotLog.ii(
                            TAG,
                            "Delta base mismatch for %s: %s",
                            normalizedManifest.generationId,
                            validation.reason,
                        )
                        return@synchronized DeployResult(
                            status = DeployStatus.DELTA_BASE_MISMATCH,
                            message = validation.reason,
                            generationId = current?.manifest?.generationId,
                            sha256 = current?.manifest?.sha256,
                            reloadTimeMs = (System.nanoTime() - t0) / 1_000_000L,
                            activeOpMode = lifecycleGuard.activeOpModeName(),
                            deltaDepth = current?.deltaDepth ?: 0,
                        )
                    }
                    is DeltaValidationResult.Valid -> {
                        return@synchronized applyDeltaOverlayLocked(
                            manifest = normalizedManifest.copy(deltaDepth = validation.nextDepth),
                            deltaDexBytes = dexBytes,
                            baseGeneration = current!!,
                            t0 = t0,
                            showToast = showToast,
                            forceReload = forceReload,
                        )
                    }
                }
            }

            applyLoadedStackLocked(
                manifest = normalizedManifest.copy(deltaDepth = 0),
                dexLayers = listOf(dexBytes),
                baseDexFiles = emptyList(),
                deltaDepth = 0,
                schedulePersist = true,
                isBootRestore = false,
                skipShaVerification = true,
                t0 = t0,
                showToast = showToast,
                notifyFeedback = true,
                forceReload = forceReload,
            )
        }
    }

    private fun enqueuePendingWhileRunningLocked(
        manifest: FlashManifest,
        dexBytes: ByteArray,
        t0: Long,
        showToast: Boolean,
    ): DeployResult {
        val currentClearEpoch = clearEpoch.get()
        val existingPending = lifecycleGuard.peekPending()
        val current = activeGeneration

        val pending: PendingSwap
        val persistSources: List<DexLayerSource>
        if (manifest.isDelta) {
            val baseState = existingPending?.toDeltaBaseState() ?: current?.toDeltaBaseState()
            when (val validation = DeltaOverlayValidator.validate(manifest, baseState)) {
                is DeltaValidationResult.Mismatch -> {
                    RobotLog.ii(
                        TAG,
                        "Delta base mismatch while queued for %s: %s",
                        manifest.generationId,
                        validation.reason,
                    )
                    return DeployResult(
                        status = DeployStatus.DELTA_BASE_MISMATCH,
                        message = validation.reason,
                        generationId = baseState?.generationId,
                        sha256 = baseState?.sha256,
                        reloadTimeMs = (System.nanoTime() - t0) / 1_000_000L,
                        activeOpMode = lifecycleGuard.activeOpModeName(),
                        deltaDepth = baseState?.deltaDepth ?: 0,
                    )
                }
                is DeltaValidationResult.Valid -> {
                    val nextDepth = validation.nextDepth
                    val normalized = manifest.copy(deltaDepth = nextDepth)
                    pending = if (existingPending != null) {
                        PendingSwap(
                            manifest = normalized,
                            dexLayers = listOf(dexBytes) + existingPending.dexLayers,
                            baseDexFiles = existingPending.baseDexFiles,
                            deltaDepth = nextDepth,
                            clearEpoch = currentClearEpoch,
                        )
                    } else {
                        val active = current!!
                        if (active.dexFiles.isNotEmpty()) {
                            PendingSwap(
                                manifest = normalized,
                                dexLayers = listOf(dexBytes),
                                baseDexFiles = active.dexFiles,
                                deltaDepth = nextDepth,
                                clearEpoch = currentClearEpoch,
                            )
                        } else {
                            PendingSwap(
                                manifest = normalized,
                                dexLayers = listOf(dexBytes) + active.inMemoryDexBuffers,
                                baseDexFiles = emptyList(),
                                deltaDepth = nextDepth,
                                clearEpoch = currentClearEpoch,
                            )
                        }
                    }
                    persistSources = pending.dexLayers.map { DexLayerSource.FromBytes(it) } +
                        pending.baseDexFiles.map { DexLayerSource.FromFile(it) }
                }
            }
        } else {
            val normalized = manifest.copy(deltaDepth = 0)
            pending = PendingSwap(
                manifest = normalized,
                dexLayers = listOf(dexBytes),
                baseDexFiles = emptyList(),
                deltaDepth = 0,
                clearEpoch = currentClearEpoch,
            )
            persistSources = listOf(DexLayerSource.FromBytes(dexBytes))
        }

        // Persist asynchronously immediately so power-cycling while queued preserves latest deploy/stack
        schedulePersistStackAndCleanupAsync(
            manifest = pending.manifest,
            layerSources = persistSources,
            keepArtifactNames = emptySet(),
        )
        pendingShowToast = showToast
        lifecycleGuard.enqueue(pending)
        feedback.notifyQueued(showToast = showToast)
        val activeName = lifecycleGuard.activeOpModeName()
        RobotLog.ii(
            TAG,
            "Queued FlashFTC generation %s (deltaDepth=%d) until active OpMode '%s' stops",
            pending.manifest.generationId,
            pending.deltaDepth,
            activeName,
        )
        return DeployResult(
            status = DeployStatus.QUEUED,
            message = "Active OpMode '$activeName' is running; hot-load queued and will apply automatically on STOP.",
            generationId = pending.manifest.generationId,
            sha256 = pending.manifest.sha256,
            activeOpMode = activeName,
            deltaDepth = pending.deltaDepth,
        )
    }

    private fun applyPendingSwapNow(pending: PendingSwap) {
        synchronized(swapLock) {
            if (pending.clearEpoch != clearEpoch.get()) {
                RobotLog.ii(
                    TAG,
                    "Ignoring stale queued FlashFTC generation %s after clear",
                    pending.manifest.generationId,
                )
                return
            }
            if (pending.baseDexFiles.isNotEmpty() &&
                pending.baseDexFiles.any { !it.isFile || it.length() <= 0L }
            ) {
                RobotLog.ww(
                    TAG,
                    "Skipping queued delta generation %s because prior stack file is no longer present",
                    pending.manifest.generationId,
                )
                return
            }
            val showToast = pendingShowToast
            pendingShowToast = true
            applyLoadedStackLocked(
                manifest = pending.manifest,
                dexLayers = pending.dexLayers,
                baseDexFiles = pending.baseDexFiles,
                deltaDepth = pending.deltaDepth,
                schedulePersist = false,
                isBootRestore = false,
                skipShaVerification = true,
                t0 = System.nanoTime(),
                showToast = showToast,
                notifyFeedback = true,
                // Always run full dashboard refresh after queued/coalesced swaps (earlier queued layers
                // may have touched dashboard classes even if the latest queued delta did not).
                forceReload = true,
            )
        }
    }

    private fun applyLoadedStackNow(
        manifest: FlashManifest,
        dexLayers: List<ByteArray>,
        baseDexFiles: List<File>,
        deltaDepth: Int,
        schedulePersist: Boolean,
        isBootRestore: Boolean,
        skipShaVerification: Boolean,
        showToast: Boolean = true,
        notifyFeedback: Boolean = true,
    ): DeployResult {
        val t0 = System.nanoTime()
        return synchronized(swapLock) {
            applyLoadedStackLocked(
                manifest = manifest,
                dexLayers = dexLayers,
                baseDexFiles = baseDexFiles,
                deltaDepth = deltaDepth,
                schedulePersist = schedulePersist,
                isBootRestore = isBootRestore,
                skipShaVerification = skipShaVerification,
                t0 = t0,
                showToast = showToast,
                notifyFeedback = notifyFeedback,
                forceReload = true,
            )
        }
    }

    private fun applyDeltaOverlayLocked(
        manifest: FlashManifest,
        deltaDexBytes: ByteArray,
        baseGeneration: LoadedGeneration,
        t0: Long,
        showToast: Boolean,
        forceReload: Boolean = false,
    ): DeployResult {
        return try {
            val parentCl = parentClassLoader()
            val loaded = dexLoader.loadDeltaOverlay(
                manifest = manifest,
                deltaDexBytes = deltaDexBytes,
                baseGeneration = baseGeneration,
                parentClassLoader = parentCl,
                skipShaVerification = true,
            )
            finishSwapLocked(
                loaded = loaded,
                schedulePersist = true,
                isBootRestore = false,
                t0 = t0,
                showToast = showToast,
                notifyFeedback = true,
                forceReload = forceReload,
            )
        } catch (t: Throwable) {
            val message = "Delta hot-load failed: ${t.message ?: t.javaClass.simpleName}"
            lastError = "${t.javaClass.simpleName}: ${t.message}"
            RobotLog.ee(TAG, t, "FlashFTC delta hot-load failed for generation %s", manifest.generationId)
            feedback.notifyError(message)
            DeployResult(
                status = DeployStatus.ERROR,
                message = message,
                generationId = manifest.generationId,
                sha256 = manifest.sha256,
                reloadTimeMs = (System.nanoTime() - t0) / 1_000_000L,
                activeOpMode = lifecycleGuard.activeOpModeName(),
                errorDetails = t.stackTraceToString(),
                deltaDepth = activeGeneration?.deltaDepth ?: 0,
            )
        }
    }

    private fun applyLoadedStackLocked(
        manifest: FlashManifest,
        dexLayers: List<ByteArray>,
        baseDexFiles: List<File>,
        deltaDepth: Int,
        schedulePersist: Boolean,
        isBootRestore: Boolean,
        skipShaVerification: Boolean,
        t0: Long,
        showToast: Boolean = true,
        notifyFeedback: Boolean = true,
        forceReload: Boolean = false,
    ): DeployResult {
        return try {
            val parentCl = parentClassLoader()
            val loaded = dexLoader.loadStack(
                manifest = manifest,
                dexLayers = dexLayers,
                parentClassLoader = parentCl,
                baseDexFiles = baseDexFiles,
                deltaDepth = deltaDepth,
                skipShaVerification = skipShaVerification,
            )
            finishSwapLocked(
                loaded = loaded,
                schedulePersist = schedulePersist,
                isBootRestore = isBootRestore,
                t0 = t0,
                showToast = showToast,
                notifyFeedback = notifyFeedback,
                forceReload = forceReload,
            )
        } catch (t: Throwable) {
            val message = "Hot-load failed: ${t.message ?: t.javaClass.simpleName}"
            lastError = "${t.javaClass.simpleName}: ${t.message}"
            RobotLog.ee(TAG, t, "FlashFTC hot-load failed for generation %s", manifest.generationId)
            if (notifyFeedback) {
                feedback.notifyError(message)
            }
            DeployResult(
                status = DeployStatus.ERROR,
                message = message,
                generationId = manifest.generationId,
                sha256 = manifest.sha256,
                reloadTimeMs = (System.nanoTime() - t0) / 1_000_000L,
                activeOpMode = lifecycleGuard.activeOpModeName(),
                errorDetails = t.stackTraceToString(),
                deltaDepth = activeGeneration?.deltaDepth ?: 0,
            )
        }
    }

    private fun finishSwapLocked(
        loaded: LoadedGeneration,
        schedulePersist: Boolean,
        isBootRestore: Boolean,
        t0: Long,
        showToast: Boolean = true,
        notifyFeedback: Boolean = true,
        forceReload: Boolean = false,
    ): DeployResult {
        val manifest = loaded.manifest

        // 2. Scan classes (parallel 4-core pre-indexed load when manifest.preIndexed == true)
        val tScan0 = System.nanoTime()
        val scanResult = ClassScanner.scan(loaded)
        val scanMs = (System.nanoTime() - tScan0) / 1_000_000L

        // Guard on boot restore: never replace working base-APK OpModes with an empty broken bundle
        if (isBootRestore && scanResult.opModes.isEmpty() && scanResult.registrarMethods.isEmpty()) {
            throw IllegalStateException(
                "Persisted FlashFTC bundle ${manifest.generationId} contains 0 loadable OpModes; refusing to override base APK."
            )
        }

        // 3. Invoke before-reload hooks on previous generation + listeners
        val tBeforeHooks0 = System.nanoTime()
        invokeBeforeReloadHooks()
        val beforeHooksMs = (System.nanoTime() - tBeforeHooks0) / 1_000_000L

        // 4. Atomically swap OpModes in RegisteredOpModes & notify Driver Station
        val swapOutcome = swapper.applySwap(
            scanResult = scanResult,
            hotReloadPackages = manifest.hotReloadPackages,
            eventLoop = eventLoop,
        )
        val registeredOpModes = swapOutcome.opModes

        activeGeneration = loaded
        activeBeforeHooks = scanResult.beforeReloadHooks
        lastHotReloadPackages = manifest.hotReloadPackages.ifEmpty {
            listOf(FlashConstants.DEFAULT_HOT_RELOAD_PACKAGE)
        }
        lastError = null

        // 4b. Refresh available ecosystem dashboards (Panels, Pedro Pathing, FTC Dashboard, custom adapters)
        val parentCl = parentClassLoader()
        val dashboardOutcome = if (dashboardRegistry.hasAnyAvailable(parentCl)) {
            dashboardRegistry.onHotReload(
                parentClassLoader = parentCl,
                ctx = DashboardRefreshContext(
                    appContext = appContext,
                    classLoader = loaded.classLoader,
                    manifest = manifest,
                    hotReloadPackages = manifest.hotReloadPackages,
                    loadedClassesByName = scanResult.loadedClassesByName,
                    panelsClasses = scanResult.panelsClasses,
                    pedroTunerClasses = scanResult.pedroTunerClasses,
                    ftcDashboardClasses = scanResult.ftcDashboardClasses,
                    forceReload = forceReload,
                ),
            )
        } else {
            DashboardBatchRefreshResult.EMPTY
        }

        // 5. Invoke after-reload hooks & listeners
        val tAfterHooks0 = System.nanoTime()
        invokeAfterReloadHooks(scanResult.afterReloadHooks, loaded, registeredOpModes)
        val afterHooksMs = (System.nanoTime() - tAfterHooks0) / 1_000_000L

        val swapMs = beforeHooksMs + swapOutcome.swapMs
        val notifyMs = swapOutcome.notifyMs + afterHooksMs
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L

        // 6. Persist to disk + prune old generations asynchronously AFTER swap succeeds
        if (schedulePersist) {
            val layerSources = if (loaded.inMemoryDexBuffers.isNotEmpty()) {
                loaded.inMemoryDexBuffers.map { DexLayerSource.FromBytes(it) }
            } else {
                loaded.dexFiles.map { DexLayerSource.FromFile(it) }
            }
            schedulePersistStackAndCleanupAsync(
                manifest = manifest,
                layerSources = layerSources,
                keepArtifactNames = loaded.keepArtifactNames,
            )
        } else if (loaded.keepArtifactNames.isNotEmpty()) {
            scheduleCleanupAsync(loaded.keepArtifactNames)
        }

        if (notifyFeedback) {
            feedback.notifyApplied(
                reloadMs = elapsedMs,
                opModeCount = registeredOpModes.size,
                refreshedDashboards = dashboardOutcome.refreshedDashboards,
                showToast = showToast,
            )
        }

        RobotLog.ii(
            TAG,
            "Applied %s in %dms (write=%dms, cl=%dms, scan=%dms, swap=%dms, dash=%dms %s, notify=%dms, deltaDepth=%d, preIndexed=%s, classes=%d/%d)",
            manifest.generationId,
            elapsedMs,
            loaded.dexWriteMs,
            loaded.classLoaderMs,
            scanMs,
            swapMs,
            dashboardOutcome.totalElapsedMs,
            dashboardOutcome.refreshedDashboards,
            notifyMs,
            loaded.deltaDepth,
            manifest.preIndexed,
            scanResult.inspectedClassCount,
            manifest.classCount,
        )

        val warnSuffix = if (scanResult.warnings.isNotEmpty()) {
            " (${scanResult.warnings.size} warning(s))"
        } else {
            ""
        }

        return DeployResult(
            status = DeployStatus.APPLIED,
            message = "Applied generation ${manifest.generationId} with ${registeredOpModes.size} OpMode(s)$warnSuffix",
            generationId = manifest.generationId,
            sha256 = manifest.sha256,
            reloadTimeMs = elapsedMs,
            opModes = registeredOpModes,
            activeOpMode = lifecycleGuard.activeOpModeName(),
            dexWriteMs = loaded.dexWriteMs,
            classLoaderMs = loaded.classLoaderMs,
            scanMs = scanMs,
            swapMs = swapMs,
            notifyMs = notifyMs,
            deltaDepth = loaded.deltaDepth,
            dashboardRefreshMs = dashboardOutcome.totalElapsedMs,
            refreshedDashboards = dashboardOutcome.refreshedDashboards,
        )
    }

    /**
     * Clears persisted hot-loaded bundles and restores the base APK's original OpModes live.
     */
    override fun clearHotLoad(): DeployResult = clearHotLoad(showToast = true)

    override fun clearHotLoad(showToast: Boolean): DeployResult {
        val t0 = System.nanoTime()
        return synchronized(swapLock) {
            try {
                val packagesToClear = activeGeneration?.manifest?.hotReloadPackages
                    ?.ifEmpty { lastHotReloadPackages }
                    ?: lastHotReloadPackages
                clearEpoch.incrementAndGet()
                pendingShowToast = true
                lifecycleGuard.clearPending()
                invokeBeforeReloadHooks()
                persistEpoch.incrementAndGet()
                synchronized(persistenceLock) {
                    persistence.clear()
                    dexLoader.clearAllGeneratedFiles()
                }

                val restored = swapper.restoreBaseApkOpModes(eventLoop)
                activeGeneration = null
                activeBeforeHooks = emptyList()
                lastError = null

                val parentCl = parentClassLoader()
                val dashClearMs = if (dashboardRegistry.hasAnyAvailable(parentCl)) {
                    val tDash0 = System.nanoTime()
                    dashboardRegistry.onClear(appContext, parentCl, packagesToClear)
                    (System.nanoTime() - tDash0) / 1_000_000L
                } else {
                    0L
                }

                for (listener in listeners) {
                    runCatching { listener.onHotReloadCleared() }
                }

                feedback.notifyCleared(showToast = showToast)

                DeployResult(
                    status = DeployStatus.CLEARED,
                    message = "Cleared hot-loaded code and restored ${restored.size} base-APK OpMode(s).",
                    reloadTimeMs = (System.nanoTime() - t0) / 1_000_000L,
                    opModes = restored,
                    activeOpMode = lifecycleGuard.activeOpModeName(),
                    deltaDepth = 0,
                    dashboardRefreshMs = dashClearMs,
                )
            } catch (t: Throwable) {
                val message = "Failed to clear hot-loaded code: ${t.message ?: t.javaClass.simpleName}"
                lastError = "${t.javaClass.simpleName}: ${t.message}"
                feedback.notifyError(message)
                DeployResult(
                    status = DeployStatus.ERROR,
                    message = message,
                    errorDetails = t.stackTraceToString(),
                )
            }
        }
    }

    private fun schedulePersistStackAndCleanupAsync(
        manifest: FlashManifest,
        layerSources: List<DexLayerSource>,
        keepArtifactNames: Set<String>,
    ) {
        val epoch = persistEpoch.incrementAndGet()
        runCatching {
            persistenceExecutor.execute {
                synchronized(persistenceLock) {
                    if (persistEpoch.get() != epoch) return@execute
                    try {
                        persistence.saveStack(manifest, layerSources)
                    } catch (t: Throwable) {
                        RobotLog.ww(TAG, t, "Failed to persist incoming FlashFTC payload")
                    }
                    val protectedNames = collectProtectedArtifactNames(keepArtifactNames)
                    if (protectedNames.isNotEmpty()) {
                        dexLoader.cleanupOldGenerations(protectedNames)
                    }
                }
            }
        }
    }

    private fun scheduleCleanupAsync(keepArtifactNames: Set<String>) {
        runCatching {
            persistenceExecutor.execute {
                synchronized(persistenceLock) {
                    val protectedNames = collectProtectedArtifactNames(keepArtifactNames)
                    if (protectedNames.isNotEmpty()) {
                        dexLoader.cleanupOldGenerations(protectedNames)
                    }
                }
            }
        }
    }

    private fun collectProtectedArtifactNames(extraNames: Set<String>): Set<String> {
        val protectedNames = HashSet<String>(extraNames.size + 8)
        protectedNames.addAll(extraNames)
        activeGeneration?.keepArtifactNames?.let { protectedNames.addAll(it) }
        protectedNames.addAll(lifecycleGuard.pendingKeepArtifactNames())
        return protectedNames
    }

    private fun awaitPendingPersistence() {
        runCatching {
            persistenceExecutor.submit {}.get(2, TimeUnit.SECONDS)
        }
    }

    private fun invokeBeforeReloadHooks() {
        val prevGenId = activeGeneration?.manifest?.generationId
        for (hook in activeBeforeHooks) {
            try {
                hook.method.invoke(hook.instance)
            } catch (t: Throwable) {
                RobotLog.ww(TAG, t, "Error in @OnBeforeHotReload %s.%s", hook.declaringClass.name, hook.method.name)
            }
        }
        for (listener in listeners) {
            runCatching { listener.onBeforeHotReload(prevGenId) }
        }
    }

    private fun invokeAfterReloadHooks(
        hooks: List<HookMethod>,
        loaded: LoadedGeneration,
        opModes: List<OpModeInfo>,
    ) {
        for (hook in hooks) {
            try {
                hook.method.invoke(hook.instance)
            } catch (t: Throwable) {
                RobotLog.ww(TAG, t, "Error in @OnAfterHotReload %s.%s", hook.declaringClass.name, hook.method.name)
            }
        }
        for (listener in listeners) {
            runCatching {
                listener.onAfterHotReload(loaded.manifest.generationId, loaded.classLoader, opModes)
            }
        }
    }

    companion object {
        private const val TAG = "FlashFTC:Runtime"

        @Volatile
        private var instance: FlashRuntime? = null

        @JvmStatic
        fun getInstance(): FlashRuntime? = instance

        internal fun getOrCreate(context: Context): FlashRuntime {
            val existing = instance
            if (existing != null && !existing.isShutdown) return existing
            return synchronized(this) {
                val curr = instance
                if (curr != null && !curr.isShutdown) {
                    curr
                } else {
                    FlashRuntime(context.applicationContext).also { instance = it }
                }
            }
        }

        internal fun shutdownAndClear() {
            val toStop = synchronized(this) {
                val curr = instance
                instance = null
                curr
            }
            toStop?.shutdown()
        }
    }
}
