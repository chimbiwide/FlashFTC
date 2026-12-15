package com.flashftc.runtime

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.qualcomm.robotcore.robocol.Command
import com.qualcomm.robotcore.util.GlobalWarningSource
import com.qualcomm.robotcore.util.RobotLog
import org.firstinspires.ftc.robotcore.internal.network.NetworkConnectionHandler
import org.firstinspires.ftc.robotcore.internal.network.RobotCoreCommandList
import org.firstinspires.ftc.robotcore.internal.system.AppUtil
import org.firstinspires.ftc.robotcore.internal.ui.UILocation
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Abstraction for dispatching toast notifications so [DriverStationFeedback] can be unit-tested
 * on pure JVM without Android/FTC SDK mocks.
 */
internal fun interface ToastDispatcher {
    fun showToast(message: String)
}

/**
 * Abstraction for registering/unregistering the FTC SDK [GlobalWarningSource] adapter so unit
 * tests do not require `compileOnly` FTC SDK jars on the JVM test classpath.
 */
internal interface WarningSourceRegistrar {
    fun register(feedback: DriverStationFeedback)
    fun unregister()
}

/**
 * Provides zero-hot-path-latency Driver Hub + Robot Controller UX feedback for FlashFTC deploys:
 *
 * 1. **Live Toasts** (asynchronous on a single-thread `FlashFTC-Feedback` daemon executor):
 *    - Uses FTC SDK 12.0's [AppUtil.showToast] (`UILocation.BOTH` when a Driver Station peer is
 *      connected, `UILocation.ONLY_LOCAL` otherwise so stale `CMD_SHOW_TOAST` commands never pile
 *      up in `SendOnceRunnable.pendingCommands`).
 *    - On Android 11+ (API 30+) or if [AppUtil.getDefContext] is unavailable, safely dispatches a
 *      standard local [Toast] on the main looper (avoiding `AppUtil$13`'s `Toast.getView()` NPE)
 *      and sends [RobotCoreCommandList.CMD_SHOW_TOAST] directly via [NetworkConnectionHandler].
 *    - Coalesces bursts so rapid consecutive deploys only surface the latest toast, and catches
 *      all exceptions so deploy reliability is never impacted when no Driver Station is connected.
 *    - Respects manifest `<meta-data android:name="com.flashftc.toast" android:value="false"/>`
 *      and per-request `?toast=false` on `POST /flash/deploy` & `POST /flash/clear`.
 *
 * 2. **Driver Station Global Warning Banner** (via FTC SDK's [GlobalWarningSource]):
 *    - Registered with [RobotLog.registerGlobalWarningSource] on construction (via a strongly
 *      referenced [GlobalWarningSource] bridge so `RobotLog`'s `WeakHashMap` retains it) and
 *      cleanly unregistered with [RobotLog.unregisterGlobalWarningSource] on [shutdown].
 *    - Displays a concise, actionable banner (`"FlashFTC hot-load error: <first-line summary>"`)
 *      when a hot-load fails, and automatically clears on the next successful hot-load
 *      (`APPLIED` / `UNCHANGED`) or on `clearHotLoad()`.
 */
internal class DriverStationFeedback internal constructor(
    private val manifestToastEnabled: Boolean,
    private val toastDispatcher: ToastDispatcher,
    private val warningRegistrar: WarningSourceRegistrar = FtcRobotLogWarningRegistrar(),
    private val logInfo: (String) -> Unit = { msg ->
        runCatching { RobotLog.ii(TAG, "%s", msg) }
    },
    private val logWarn: (String, Throwable?) -> Unit = { msg, err ->
        runCatching {
            if (err != null) RobotLog.ww(TAG, err, "%s", msg) else RobotLog.ww(TAG, "%s", msg)
        }
    },
    executorOverride: ExecutorService? = null,
) {

    private val isShutdown = AtomicBoolean(false)
    private val registered = AtomicBoolean(false)
    private val toastEpoch = AtomicLong(0L)
    private val activeWarning = AtomicReference<String?>(null)
    private val warningSuppressionCount = AtomicInteger(0)

    private val ownsExecutor: Boolean = executorOverride == null
    private val executor: ExecutorService = executorOverride ?: Executors.newSingleThreadExecutor { r ->
        Thread(r, EXECUTOR_THREAD_NAME).apply { isDaemon = true }
    }

    constructor(appContext: Context) : this(
        manifestToastEnabled = isToastEnabledInManifest(appContext),
        toastDispatcher = FtcSdkToastDispatcher(appContext.applicationContext ?: appContext),
    )

    init {
        if (registered.compareAndSet(false, true)) {
            runCatching { warningRegistrar.register(this) }
                .onSuccess {
                    logInfo("Registered DriverStationFeedback as GlobalWarningSource (toastEnabled=$manifestToastEnabled)")
                }
                .onFailure { err ->
                    registered.set(false)
                    logWarn("Failed to register DriverStationFeedback as GlobalWarningSource", err)
                }
        }
    }

    /**
     * Clears any active error warning banner and asynchronously dispatches the Applied toast.
     */
    fun notifyApplied(
        reloadMs: Long,
        opModeCount: Int,
        refreshedDashboards: List<String> = emptyList(),
        showToast: Boolean = true,
    ) {
        if (isShutdown.get()) return
        clearGlobalWarning()
        if (!shouldDispatchToast(showToast)) return
        enqueueToast(formatAppliedToast(reloadMs, opModeCount, refreshedDashboards))
    }

    /**
     * Clears any active error warning banner when a deploy succeeds as `UNCHANGED`.
     */
    fun notifyUnchanged() {
        if (isShutdown.get()) return
        clearGlobalWarning()
    }

    /**
     * Asynchronously dispatches the Queued toast when an active OpMode defers hot-load application.
     */
    fun notifyQueued(showToast: Boolean = true) {
        if (isShutdown.get()) return
        if (!shouldDispatchToast(showToast)) return
        enqueueToast(formatQueuedToast())
    }

    /**
     * Clears any active error warning banner and asynchronously dispatches the Cleared toast.
     */
    fun notifyCleared(showToast: Boolean = true) {
        if (isShutdown.get()) return
        clearGlobalWarning()
        if (!shouldDispatchToast(showToast)) return
        enqueueToast(formatClearedToast())
    }

    /**
     * Sets a concise, actionable Driver Station warning banner for a hot-load failure.
     */
    fun notifyError(errorMessage: String?) {
        if (isShutdown.get()) return
        val formatted = formatErrorWarning(errorMessage)
        activeWarning.set(formatted)
        logWarn("Driver Station warning set: $formatted", null)
    }

    /**
     * Clears any active warning, unregisters from [RobotLog], and shuts down the async executor.
     */
    fun shutdown() {
        if (!isShutdown.compareAndSet(false, true)) return
        toastEpoch.incrementAndGet()
        clearGlobalWarning()
        if (registered.compareAndSet(true, false)) {
            runCatching { warningRegistrar.unregister() }
                .onSuccess {
                    logInfo("Unregistered DriverStationFeedback GlobalWarningSource")
                }
                .onFailure { err ->
                    logWarn("Failed to unregister DriverStationFeedback GlobalWarningSource", err)
                }
        }
        if (ownsExecutor) {
            executor.shutdownNow()
            runCatching { executor.awaitTermination(SHUTDOWN_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
        }
    }

    /**
     * Thread-safe read of the active Driver Station warning message, or `null` when clear.
     */
    fun currentWarning(): String? = activeWarning.get()?.takeIf { it.isNotBlank() }

    internal fun currentGlobalWarning(): String? {
        if (warningSuppressionCount.get() > 0) return null
        return activeWarning.get()
    }

    internal fun shouldTriggerWarningSound(): Boolean = false

    internal fun suppressGlobalWarning(suppress: Boolean) {
        if (suppress) {
            warningSuppressionCount.incrementAndGet()
        } else {
            warningSuppressionCount.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
        }
    }

    internal fun setGlobalWarning(warning: String?) {
        val trimmed = warning?.trim()
        if (trimmed.isNullOrEmpty()) {
            clearGlobalWarning()
        } else if (!isShutdown.get()) {
            activeWarning.set(trimmed)
        }
    }

    internal fun clearGlobalWarning() {
        val previous = activeWarning.getAndSet(null)
        if (previous != null) {
            logInfo("Driver Station warning cleared")
        }
    }

    private fun shouldDispatchToast(requestShowToast: Boolean): Boolean {
        return manifestToastEnabled && requestShowToast && !isShutdown.get()
    }

    private fun enqueueToast(message: String) {
        val epoch = toastEpoch.incrementAndGet()
        runCatching {
            executor.execute {
                if (isShutdown.get() || toastEpoch.get() != epoch) return@execute
                try {
                    toastDispatcher.showToast(message)
                } catch (t: Throwable) {
                    logWarn("Failed to dispatch Driver Station toast: $message", t)
                }
            }
        }.onFailure { err ->
            if (!isShutdown.get()) {
                logWarn("Failed to enqueue Driver Station toast", err)
            }
        }
    }

    /**
     * Bridges [DriverStationFeedback] to FTC SDK's [GlobalWarningSource] and retains a strong
     * reference while registered so `RobotLog`'s `WeakHashMap` never prematurely collects it.
     */
    private class FtcRobotLogWarningRegistrar : WarningSourceRegistrar {
        private val lock = Any()
        private var bridge: GlobalWarningSource? = null

        override fun register(feedback: DriverStationFeedback) {
            val source = synchronized(lock) {
                if (bridge != null) return
                FtcGlobalWarningBridge(feedback).also { bridge = it }
            }
            RobotLog.registerGlobalWarningSource(source)
        }

        override fun unregister() {
            val source = synchronized(lock) {
                val current = bridge
                bridge = null
                current
            } ?: return
            RobotLog.unregisterGlobalWarningSource(source)
        }
    }

    private class FtcGlobalWarningBridge(
        private val owner: DriverStationFeedback,
    ) : GlobalWarningSource {
        override fun getGlobalWarning(): String? = owner.currentGlobalWarning()
        override fun shouldTriggerWarningSound(): Boolean = owner.shouldTriggerWarningSound()
        override fun suppressGlobalWarning(suppress: Boolean) = owner.suppressGlobalWarning(suppress)
        override fun setGlobalWarning(warning: String?) = owner.setGlobalWarning(warning)
        override fun clearGlobalWarning() = owner.clearGlobalWarning()
    }

    private class FtcSdkToastDispatcher(
        private val appContext: Context,
    ) : ToastDispatcher {
        override fun showToast(message: String) {
            val peerConnected = runCatching {
                NetworkConnectionHandler.getInstance().isPeerConnected
            }.getOrDefault(false)
            val location = if (peerConnected) UILocation.BOTH else UILocation.ONLY_LOCAL

            val appUtilContext = runCatching { AppUtil.getDefContext() }.getOrNull()
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R && appUtilContext != null) {
                AppUtil.getInstance().showToast(location, message, Toast.LENGTH_SHORT)
            } else {
                // On API 30+ (or when AppUtil hasn't initialized its default Application), avoid
                // AppUtil$13 calling Toast.getView().findViewById(...) which throws NPE on main looper.
                runCatching {
                    Handler(Looper.getMainLooper()).post {
                        runCatching {
                            Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                if (peerConnected) {
                    val payload = RobotCoreCommandList.ShowToast().apply {
                        this.message = message
                        this.duration = Toast.LENGTH_SHORT
                    }
                    NetworkConnectionHandler.getInstance().sendCommand(
                        Command(RobotCoreCommandList.CMD_SHOW_TOAST, payload.serialize())
                    )
                }
            }

            runCatching {
                RobotLog.ii(TAG, "Dispatched toast (%s): %s", location.name, message)
            }
        }
    }

    companion object {
        internal const val TAG = "FlashFTC:Feedback"
        internal const val META_TOAST_KEY = "com.flashftc.toast"
        internal const val EXECUTOR_THREAD_NAME = "FlashFTC-Feedback"
        internal const val ERROR_WARNING_PREFIX = "FlashFTC hot-load error:"
        private const val MAX_WARNING_SUMMARY_CHARS = 160
        private const val SHUTDOWN_TIMEOUT_MS = 200L

        internal fun formatAppliedToast(
            reloadMs: Long,
            opModeCount: Int,
            refreshedDashboards: List<String> = emptyList(),
        ): String {
            val safeMs = reloadMs.coerceAtLeast(0L)
            val safeCount = opModeCount.coerceAtLeast(0)
            val opModeLabel = if (safeCount == 1) "1 OpMode" else "$safeCount OpModes"
            val dashboards = normalizeDashboardNames(refreshedDashboards)
            val dashSuffix = if (dashboards.isNotEmpty()) {
                " [${dashboards.joinToString(", ")}]"
            } else {
                ""
            }
            return "FlashFTC: loaded in ${safeMs}ms ($opModeLabel)$dashSuffix"
        }

        internal fun formatQueuedToast(): String =
            "FlashFTC: update queued - stop OpMode to apply"

        internal fun formatClearedToast(): String =
            "FlashFTC: cleared - restored base APK"

        internal fun formatErrorWarning(message: String?): String {
            val firstLine = message
                ?.lineSequence()
                ?.map { it.trim() }
                ?.firstOrNull { it.isNotEmpty() }
                ?: "Unknown error"
            val stripped = if (firstLine.startsWith(ERROR_WARNING_PREFIX, ignoreCase = true)) {
                firstLine.substring(ERROR_WARNING_PREFIX.length).trim().ifEmpty { "Unknown error" }
            } else {
                firstLine
            }
            val concise = if (stripped.length > MAX_WARNING_SUMMARY_CHARS) {
                stripped.substring(0, MAX_WARNING_SUMMARY_CHARS - 3).trimEnd() + "..."
            } else {
                stripped
            }
            return "$ERROR_WARNING_PREFIX $concise"
        }

        internal fun normalizeDashboardNames(refreshedDashboards: List<String>): List<String> {
            if (refreshedDashboards.isEmpty()) return emptyList()
            val result = LinkedHashSet<String>(refreshedDashboards.size)
            for (raw in refreshedDashboards) {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) continue
                val parenIdx = trimmed.indexOf('(')
                if (parenIdx >= 0 && trimmed.endsWith(")")) {
                    val name = trimmed.substring(0, parenIdx).trim()
                    val countStr = trimmed.substring(parenIdx + 1, trimmed.length - 1).trim()
                    val count = countStr.toIntOrNull()
                    if (name.isNotEmpty() && (count == null || count > 0)) {
                        result.add(name)
                    }
                } else {
                    result.add(trimmed)
                }
            }
            return result.toList()
        }

        @Suppress("DEPRECATION")
        internal fun isToastEnabledInManifest(context: Context): Boolean {
            return try {
                val appInfo = context.packageManager.getApplicationInfo(
                    context.packageName,
                    PackageManager.GET_META_DATA,
                )
                val meta = appInfo.metaData
                if (meta != null && meta.containsKey(META_TOAST_KEY)) {
                    meta.getBoolean(META_TOAST_KEY, true)
                } else {
                    true
                }
            } catch (_: Throwable) {
                true
            }
        }
    }
}
