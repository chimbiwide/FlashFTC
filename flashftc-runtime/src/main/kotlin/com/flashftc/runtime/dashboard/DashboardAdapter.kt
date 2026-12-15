package com.flashftc.runtime.dashboard

import android.content.Context
import com.flashftc.protocol.FlashManifest

/**
 * Context passed to each available [DashboardAdapter] immediately after OpModes are swapped
 * during a FlashFTC hot-reload.
 */
data class DashboardRefreshContext(
    val appContext: Context,
    val classLoader: ClassLoader,
    val manifest: FlashManifest,
    val hotReloadPackages: List<String>,
    val loadedClassesByName: Map<String, Class<*>>,
    val panelsClasses: List<Class<*>>,
    val pedroTunerClasses: List<Class<*>>,
    val ftcDashboardClasses: List<Class<*>>,
    val forceReload: Boolean = false,
)

/**
 * Summary returned by [DashboardAdapter.onHotReload] for logging and deploy telemetry.
 */
data class DashboardRefreshResult(
    val adapterName: String,
    val refreshedCount: Int,
    val elapsedMs: Long,
    val details: String? = null,
)

/**
 * Pluggable adapter bridging FlashFTC hot-reloads to third-party FTC dashboards and tuners
 * (such as Panels, Pedro Pathing Autotuner, and FTC Dashboard) using pure cached reflection
 * with zero compile-time dependency on those libraries.
 */
interface DashboardAdapter {
    /** Short human-readable dashboard identifier (e.g. `"Panels"`, `"Pedro"`, `"FtcDashboard"`). */
    val name: String

    /**
     * Fast reflection check (cached per adapter by [DashboardAdapterRegistry]): returns `true`
     * if this dashboard library is present on the APK classpath.
     *
     * Because the result is cached so absent dashboards cost 0 ns on every deploy, implementations
     * should test library classpath presence (e.g. `Class.forName(..., false, parentClassLoader)`)
     * rather than transient lazy-singleton state, and handle uninitialized singletons gracefully
     * inside [onHotReload] and [onClear].
     */
    fun isAvailable(parentClassLoader: ClassLoader): Boolean

    /**
     * Called right after OpModes are swapped. Must NEVER throw uncaught exceptions; must evict
     * stale [DashboardRefreshContext.hotReloadPackages] entries and register the newly loaded ones.
     */
    fun onHotReload(ctx: DashboardRefreshContext): DashboardRefreshResult

    /**
     * Called on `flashClear` to evict hot-loaded entries and restore base-APK dashboard entries cleanly.
     */
    fun onClear(appContext: Context, parentClassLoader: ClassLoader, hotReloadPackages: List<String>)
}
