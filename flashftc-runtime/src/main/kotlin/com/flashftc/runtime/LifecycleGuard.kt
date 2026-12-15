package com.flashftc.runtime

import com.qualcomm.robotcore.eventloop.opmode.OpMode
import com.qualcomm.robotcore.eventloop.opmode.OpModeManagerImpl
import com.qualcomm.robotcore.eventloop.opmode.OpModeManagerNotifier
import com.qualcomm.robotcore.util.RobotLog
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal data class PendingSwap(
    val manifest: com.flashftc.protocol.FlashManifest,
    val dexLayers: List<ByteArray>,
    val baseDexFiles: List<File> = emptyList(),
    val deltaDepth: Int = 0,
    val clearEpoch: Long = 0L,
) {
    fun toDeltaBaseState(): DeltaBaseState = DeltaBaseState(
        generationId = manifest.generationId,
        sha256 = manifest.sha256,
        deltaDepth = deltaDepth,
        dexFiles = baseDexFiles,
        hasInMemoryStack = dexLayers.isNotEmpty(),
    )
}

/**
 * Guards active user OpModes from mid-run disruption (matching Sloth's safe lifecycle queuing).
 *
 * - FTC SDK keeps `DefaultOpMode` (`"$Stop$Robot$"`) active whenever the robot is idle;
 *   `DefaultOpMode` is NOT treated as a running user OpMode so hot-loads apply immediately while idle.
 * - If a real user OpMode is in INIT or RUNNING, reloads are persisted and queued, then applied
 *   automatically on a background thread immediately after `onOpModePostStop` completes.
 */
internal class LifecycleGuard(
    private val onReadyToApplyPending: (PendingSwap) -> Unit,
) : OpModeManagerNotifier.Notifications {

    @Volatile
    private var opModeManager: OpModeManagerImpl? = null

    private val runningFlag = AtomicBoolean(false)
    private val pendingSwap = AtomicReference<PendingSwap?>(null)

    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FlashFTC-SwapQueue").apply { isDaemon = true }
    }

    fun attach(manager: OpModeManagerImpl) {
        val previous = opModeManager
        if (previous != null && previous !== manager) {
            runCatching { previous.unregisterListener(this) }
        }
        opModeManager = manager
        manager.registerListener(this)
        runningFlag.set(isNonDefaultActive(manager))
    }

    fun detach() {
        opModeManager?.let { runCatching { it.unregisterListener(this) } }
        opModeManager = null
        runningFlag.set(false)
    }

    fun shutdown() {
        detach()
        clearPending()
        executor.shutdownNow()
    }

    fun isOpModeRunning(): Boolean {
        val mgr = opModeManager
        if (mgr != null) {
            val active = isNonDefaultActive(mgr)
            runningFlag.set(active)
            return active
        }
        return runningFlag.get()
    }

    fun activeOpModeName(): String? = opModeManager?.activeOpModeName

    fun pendingGenerationId(): String? = pendingSwap.get()?.manifest?.generationId

    fun peekPending(): PendingSwap? = pendingSwap.get()

    fun pendingKeepArtifactNames(): Set<String> {
        val pending = pendingSwap.get() ?: return emptySet()
        if (pending.baseDexFiles.isEmpty()) return emptySet()
        return pending.baseDexFiles.mapTo(HashSet(pending.baseDexFiles.size * 2)) { it.name }
    }

    fun enqueue(swap: PendingSwap) {
        pendingSwap.set(swap)
        if (!isOpModeRunning()) {
            drainPendingAsync()
        }
    }

    fun clearPending() {
        pendingSwap.set(null)
    }

    fun requestForceStopActiveOpMode() {
        val mgr = opModeManager ?: return
        if (isNonDefaultActive(mgr)) {
            RobotLog.ii(TAG, "Force-stopping active OpMode '%s' for FlashFTC hot-load", mgr.activeOpModeName)
            mgr.stopActiveOpMode()
        }
    }

    override fun onOpModePreInit(opMode: OpMode) {
        if (isDefaultOpMode(opMode)) {
            runningFlag.set(false)
            if (pendingSwap.get() != null) {
                drainPendingAsync()
            }
            return
        }
        runningFlag.set(true)
    }

    override fun onOpModePreStart(opMode: OpMode) {
        if (isDefaultOpMode(opMode)) {
            runningFlag.set(false)
            if (pendingSwap.get() != null) {
                drainPendingAsync()
            }
            return
        }
        runningFlag.set(true)
    }

    override fun onOpModePostStop(opMode: OpMode) {
        val mgr = opModeManager
        val stillActive = if (mgr != null) isNonDefaultActive(mgr) else false
        runningFlag.set(stillActive)
        if (!stillActive && pendingSwap.get() != null) {
            drainPendingAsync()
        }
    }

    private fun drainPendingAsync() {
        executor.execute {
            val swap = pendingSwap.getAndSet(null) ?: return@execute
            if (isOpModeRunning()) {
                pendingSwap.compareAndSet(null, swap)
                return@execute
            }
            try {
                onReadyToApplyPending(swap)
            } catch (t: Throwable) {
                RobotLog.ee(TAG, t, "Failed to apply queued FlashFTC hot-load %s", swap.manifest.generationId)
            }
        }
    }

    private fun isDefaultOpMode(opMode: OpMode): Boolean {
        return opMode is OpModeManagerImpl.DefaultOpMode ||
            opMode.javaClass.name == DEFAULT_OPMODE_CLASS_NAME
    }

    private fun isNonDefaultActive(manager: OpModeManagerImpl): Boolean {
        val active = manager.activeOpModeName ?: return false
        return active != OpModeManagerImpl.DEFAULT_OP_MODE_NAME
    }

    companion object {
        private const val TAG = "FlashFTC:Lifecycle"
        private const val DEFAULT_OPMODE_CLASS_NAME =
            "com.qualcomm.robotcore.eventloop.opmode.OpModeManagerImpl\$DefaultOpMode"
    }
}
