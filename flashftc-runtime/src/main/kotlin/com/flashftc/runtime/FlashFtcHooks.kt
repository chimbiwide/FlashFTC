package com.flashftc.runtime

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import com.qualcomm.ftccommon.FtcEventLoop
import com.qualcomm.robotcore.util.RobotLog
import org.firstinspires.ftc.ftccommon.external.OnCreate
import org.firstinspires.ftc.ftccommon.external.OnCreateEventLoop
import org.firstinspires.ftc.ftccommon.external.OnDestroy
import java.lang.ref.WeakReference

/**
 * Tracks the latest active lifecycle owner [Context] via a [WeakReference] so that when FTC SDK
 * 12.0+ redirects `FtcRobotControllerActivity@A -> PermissionValidatorWrapper ->
 * FtcRobotControllerActivity@B`, the delayed `onDestroy(@A)` cannot shut down the live
 * `FlashRuntime` / `HotReloadServer` now owned by `@B`.
 */
internal class ActiveContextTracker {
    @Volatile
    private var activeContextRef: WeakReference<Any>? = null

    @Synchronized
    fun onCreate(context: Any) {
        activeContextRef = WeakReference(context)
    }

    @Synchronized
    fun onCreateEventLoop(context: Any) {
        if (activeContextRef?.get() == null) {
            activeContextRef = WeakReference(context)
        }
    }

    @Synchronized
    fun shouldShutdownOnDestroy(context: Any): Boolean {
        val active = activeContextRef?.get() ?: return false
        if (active === context) {
            activeContextRef = null
            return true
        }
        return false
    }

    @Synchronized
    fun reset() {
        activeContextRef = null
    }
}

/**
 * Automatic FTC SDK lifecycle entrypoints discovered by `AnnotatedHooksClassFilter`.
 *
 * Competition safety guard:
 * - Only activates in debuggable builds (`ApplicationInfo.FLAG_DEBUGGABLE`).
 * - In non-debuggable `release` APKs (or when manifest `<meta-data android:name="com.flashftc.enabled"
 *   android:value="false"/>` is set), FlashFTC automatically wipes any leftover cached/staged DEX
 *   bundles from earlier practice runs and stays completely inert.
 */
object FlashFtcHooks {
    private const val TAG = "FlashFTC:Hooks"
    private const val META_ENABLED_KEY = "com.flashftc.enabled"
    internal val contextTracker = ActiveContextTracker()

    internal fun isRuntimeAllowed(context: Context): Boolean {
        val isDebuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!isDebuggable) return false

        val explicitMeta = try {
            val appInfo = context.packageManager.getApplicationInfo(
                context.packageName,
                PackageManager.GET_META_DATA,
            )
            if (appInfo.metaData != null && appInfo.metaData.containsKey(META_ENABLED_KEY)) {
                appInfo.metaData.getBoolean(META_ENABLED_KEY, true)
            } else {
                true
            }
        } catch (_: Throwable) {
            true
        }
        return explicitMeta
    }

    @OnCreate
    @JvmStatic
    fun onCreate(context: Context) {
        if (!isRuntimeAllowed(context)) {
            RobotLog.ii(TAG, "FlashFTC disabled in non-debuggable/competition build; clearing any cached bundles.")
            StatePersistence.clearAllCaches(context)
            return
        }
        contextTracker.onCreate(context)
        RobotLog.ii(TAG, "Initializing FlashFTC runtime on Robot Controller")
        val runtime = FlashRuntime.getOrCreate(context)
        runtime.onStartupReconcile()
        runtime.startServer()
    }

    @OnCreateEventLoop
    @JvmStatic
    fun onCreateEventLoop(context: Context, ftcEventLoop: FtcEventLoop) {
        if (!isRuntimeAllowed(context)) {
            StatePersistence.clearAllCaches(context)
            return
        }
        contextTracker.onCreateEventLoop(context)
        RobotLog.ii(TAG, "Binding FlashFTC runtime to FtcEventLoop")
        val runtime = FlashRuntime.getOrCreate(context)
        runtime.startServer()
        runtime.onEventLoopCreated(ftcEventLoop)
    }

    @OnDestroy
    @JvmStatic
    fun onDestroy(context: Context) {
        if (!contextTracker.shouldShutdownOnDestroy(context)) {
            RobotLog.ii(
                TAG,
                "Ignoring stale @OnDestroy from %s (newer active Robot Controller context owns FlashFTC)",
                context.javaClass.simpleName,
            )
            return
        }
        RobotLog.ii(TAG, "Stopping FlashFTC runtime")
        FlashRuntime.shutdownAndClear()
    }
}
