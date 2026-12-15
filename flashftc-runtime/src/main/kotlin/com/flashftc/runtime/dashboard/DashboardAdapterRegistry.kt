package com.flashftc.runtime.dashboard

import android.content.Context
import com.qualcomm.robotcore.util.RobotLog
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Aggregated result of refreshing all available [DashboardAdapter]s after a hot-reload.
 */
data class DashboardBatchRefreshResult(
    val totalElapsedMs: Long,
    val refreshedDashboards: List<String>,
    val results: List<DashboardRefreshResult>,
) {
    companion object {
        val EMPTY = DashboardBatchRefreshResult(
            totalElapsedMs = 0L,
            refreshedDashboards = emptyList(),
            results = emptyList(),
        )
    }
}

/**
 * Thread-safe registry of [DashboardAdapter] implementations with zero-overhead availability caching
 * and strict fault isolation.
 *
 * - Registers the 3 built-in adapters (`PanelsDashboardAdapter`, `PedroTunerAdapter`,
 *   `FtcDashboardAdapter`) and allows teams to register custom adapters via [registerAdapter].
 * - Caches each adapter's [DashboardAdapter.isAvailable] result per [ClassLoader] using a single
 *   volatile reference so absent dashboards cost ~0 ns and allocate 0 objects on every deploy.
 * - Isolates every [Throwable] per adapter so a dashboard error can NEVER break OpMode hot-reload
 *   or rollback.
 */
class DashboardAdapterRegistry internal constructor(
    initialAdapters: List<DashboardAdapter>,
    private val logInfo: (String) -> Unit = { msg -> RobotLog.ii(TAG, "%s", msg) },
    private val logWarn: (String, Throwable?) -> Unit = { msg, err ->
        if (err != null) RobotLog.ww(TAG, err, "%s", msg) else RobotLog.ww(TAG, "%s", msg)
    },
) {
    private class AvailabilityCache(
        val classLoader: ClassLoader,
        val available: Boolean,
    )

    private class AdapterEntry(val adapter: DashboardAdapter) {
        @Volatile
        var cache: AvailabilityCache? = null
    }

    private val registrationLock = Any()
    private val entries = CopyOnWriteArrayList<AdapterEntry>().apply {
        for (adapter in initialAdapters) {
            add(AdapterEntry(adapter))
        }
    }

    constructor() : this(defaultBuiltInAdapters())

    /**
     * Registers a custom (or replacement) [DashboardAdapter]. If an adapter with the same
     * [DashboardAdapter.name] is already registered, it is replaced cleanly.
     */
    fun registerAdapter(adapter: DashboardAdapter) {
        synchronized(registrationLock) {
            entries.removeAll { it.adapter === adapter || it.adapter.name == adapter.name }
            entries.add(AdapterEntry(adapter))
        }
    }

    /**
     * Unregisters an adapter by [name]. Returns `true` if an adapter was removed.
     */
    fun unregisterAdapter(name: String): Boolean {
        synchronized(registrationLock) {
            return entries.removeAll { it.adapter.name == name }
        }
    }

    /**
     * Returns a snapshot of all currently registered adapters in execution order.
     */
    fun getRegisteredAdapters(): List<DashboardAdapter> = entries.map { it.adapter }

    /**
     * Clears cached availability results so the next call re-probes every adapter.
     */
    fun invalidateAvailabilityCache() {
        for (entry in entries) {
            entry.cache = null
        }
    }

    /**
     * Fast zero-allocation check indicating whether at least one registered dashboard adapter is
     * available on [parentClassLoader].
     */
    fun hasAnyAvailable(parentClassLoader: ClassLoader): Boolean {
        for (entry in entries) {
            if (isAdapterAvailable(entry, parentClassLoader)) return true
        }
        return false
    }

    /**
     * Returns the names of all adapters available on [parentClassLoader] (for `/flash/status`).
     */
    fun getDetectedDashboards(parentClassLoader: ClassLoader): List<String> {
        var detected: ArrayList<String>? = null
        for (entry in entries) {
            if (isAdapterAvailable(entry, parentClassLoader)) {
                if (detected == null) detected = ArrayList(entries.size)
                detected.add(entry.adapter.name)
            }
        }
        return detected ?: emptyList()
    }

    /**
     * Runs [DashboardAdapter.onHotReload] for every available adapter, isolating exceptions per
     * adapter and returning total elapsed milliseconds and formatted summary labels such as
     * `["Panels(3)", "Pedro(4)", "FtcDashboard(2)"]`.
     */
    fun onHotReload(
        parentClassLoader: ClassLoader,
        ctx: DashboardRefreshContext,
    ): DashboardBatchRefreshResult {
        var ranAny = false
        var totalStartNs = 0L
        var refreshedSummaries: ArrayList<String>? = null
        var results: ArrayList<DashboardRefreshResult>? = null

        for (entry in entries) {
            if (!isAdapterAvailable(entry, parentClassLoader)) continue
            if (!ranAny) {
                ranAny = true
                totalStartNs = System.nanoTime()
            }
            val adapter = entry.adapter
            val tAdapter0 = System.nanoTime()
            try {
                val raw = adapter.onHotReload(ctx)
                val normalizedName = raw.adapterName.ifBlank { adapter.name }
                val normalizedElapsed = if (raw.elapsedMs >= 0L) {
                    raw.elapsedMs
                } else {
                    (System.nanoTime() - tAdapter0) / 1_000_000L
                }
                val normalized = if (normalizedName == raw.adapterName && normalizedElapsed == raw.elapsedMs) {
                    raw
                } else {
                    raw.copy(adapterName = normalizedName, elapsedMs = normalizedElapsed)
                }
                if (results == null) results = ArrayList(entries.size)
                results.add(normalized)
                if (normalized.refreshedCount >= 0) {
                    if (refreshedSummaries == null) refreshedSummaries = ArrayList(entries.size)
                    refreshedSummaries.add("$normalizedName(${normalized.refreshedCount})")
                }
                val detailsSuffix = if (!normalized.details.isNullOrBlank()) " (${normalized.details})" else ""
                logInfo(
                    "Refreshed dashboard $normalizedName: ${normalized.refreshedCount} item(s) in ${normalized.elapsedMs}ms$detailsSuffix"
                )
            } catch (t: Throwable) {
                logWarn("Dashboard adapter '${adapter.name}' failed during onHotReload(); continuing", t)
            }
        }

        if (!ranAny) {
            return DashboardBatchRefreshResult.EMPTY
        }
        val totalElapsedMs = (System.nanoTime() - totalStartNs) / 1_000_000L
        return DashboardBatchRefreshResult(
            totalElapsedMs = totalElapsedMs,
            refreshedDashboards = refreshedSummaries ?: emptyList(),
            results = results ?: emptyList(),
        )
    }

    /**
     * Runs [DashboardAdapter.onClear] for every available adapter, isolating exceptions per adapter.
     */
    fun onClear(
        appContext: Context,
        parentClassLoader: ClassLoader,
        hotReloadPackages: List<String>,
    ) {
        for (entry in entries) {
            if (!isAdapterAvailable(entry, parentClassLoader)) continue
            val adapter = entry.adapter
            try {
                adapter.onClear(appContext, parentClassLoader, hotReloadPackages)
                logInfo("Cleared hot-loaded dashboard entries for ${adapter.name}")
            } catch (t: Throwable) {
                logWarn("Dashboard adapter '${adapter.name}' failed during onClear(); continuing", t)
            }
        }
    }

    private fun isAdapterAvailable(entry: AdapterEntry, parentClassLoader: ClassLoader): Boolean {
        val cached = entry.cache
        if (cached != null && cached.classLoader === parentClassLoader) {
            return cached.available
        }
        synchronized(entry) {
            val recheck = entry.cache
            if (recheck != null && recheck.classLoader === parentClassLoader) {
                return recheck.available
            }
            val available = try {
                entry.adapter.isAvailable(parentClassLoader)
            } catch (t: Throwable) {
                logWarn("Dashboard adapter '${entry.adapter.name}' threw during isAvailable()", t)
                false
            }
            entry.cache = AvailabilityCache(parentClassLoader, available)
            return available
        }
    }

    companion object {
        private const val TAG = "FlashFTC:Dashboard"

        internal fun defaultBuiltInAdapters(): List<DashboardAdapter> = listOf(
            PanelsDashboardAdapter(),
            PedroTunerAdapter(),
            FtcDashboardAdapter(),
        )
    }
}
