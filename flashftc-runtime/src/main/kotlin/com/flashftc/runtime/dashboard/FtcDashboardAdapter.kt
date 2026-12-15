package com.flashftc.runtime.dashboard

import android.content.Context
import com.flashftc.runtime.ClassDelegationPolicy
import com.flashftc.runtime.HotLoadedClassLoader
import com.qualcomm.robotcore.util.RobotLog
import java.lang.ref.WeakReference
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.IdentityHashMap
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Hot-reload [DashboardAdapter] for **FTC Dashboard** (`com.acmerobotics.dashboard:dashboard`,
 * verified against real `0.4.17`, `0.5.1`, and `0.6.0` bytecode).
 *
 * Uses 100% cached reflection with zero compile-time dependency on FTC Dashboard and requires
 * **no Slothboard fork** — works directly with upstream `acmerobotics/ftc-dashboard`:
 * - Snapshots original base-APK `@Config` categories belonging to `hotReloadPackages` on first
 *   hot-reload without touching SDK/library `@Config` classes, `__hardware__`, or custom
 *   `addConfigVariable(...)` entries.
 * - Pre-builds fresh `CustomVariable` trees via `ReflectionConfig.createVariableFromClass(clazz)`
 *   outside FTC Dashboard's `configRoot` `Mutex`, then atomically swaps categories inside
 *   `FtcDashboard.withConfigRoot(...)` so live WebSocket edits never race with hot-reload.
 * - Broadcasts updated configs immediately (`updateConfig()`) and asynchronously refreshes FTC
 *   Dashboard's cached OpMode list (`FtcDashboard$ListOpModesRunnable`) so newly hot-loaded,
 *   renamed, or deleted OpModes and `@Config` categories update LIVE on connected browser tabs.
 * - Cleanly evicts all hot-loaded categories and restores base-APK `@Config` classes on [onClear]
 *   with zero stale `ChildFirstDexClassLoader` references retained.
 */
class FtcDashboardAdapter internal constructor(
    private val opModeRefreshExecutor: Executor? = null,
    private val logWarn: (String, Throwable?) -> Unit = defaultWarnLogger,
) : DashboardAdapter {

    constructor() : this(opModeRefreshExecutor = null, logWarn = defaultWarnLogger)

    override val name: String = ADAPTER_NAME

    private class ResolvedHandles(
        val dashboardClassLoader: ClassLoader,
        val ftcDashboardClass: Class<*>,
        val getInstanceMethod: Method,
        val withConfigRootMethod: Method,
        val updateConfigMethod: Method,
        val configAnnotationClass: Class<out Annotation>,
        val configValueMethod: Method,
        val disabledAnnotationClass: Class<out Annotation>?,
        val createVariableFromClassMethod: Method,
        val customVariableConsumerClass: Class<*>,
        val customVariableClass: Class<*>,
        val customVariablePutMethod: Method,
        val customVariableRemoveMethod: Method,
        val customVariableGetMethod: Method,
        val customVariableEntrySetMethod: Method,
        val customVariableGetValueMethod: Method,
        val configVariableIsReservedMethod: Method?,
        val basicVariableClass: Class<*>?,
        val basicVariableProviderField: Field?,
        val fieldProviderClass: Class<*>?,
        val fieldProviderFieldField: Field?,
        val fieldProviderParentField: Field?,
        val arrayProviderClass: Class<*>?,
        val arrayProviderFieldField: Field?,
        val arrayProviderParentField: Field?,
        val listOpModesRunnableCtor: Constructor<*>?,
    )

    private class CachedHandlesEntry(
        val probeLoaderRef: WeakReference<ClassLoader>,
        val dashboardLoaderRef: WeakReference<ClassLoader?>,
        val handles: ResolvedHandles?,
    )

    private sealed class BaseSnapshotEntry {
        class FromClass(
            val baseClass: Class<*>,
            val fallbackVariable: Any,
        ) : BaseSnapshotEntry()

        class FromVariable(
            val originalVariable: Any,
        ) : BaseSnapshotEntry()
    }

    private class CategoryInspection {
        val directStaticDeclaringClasses = ArrayList<Class<*>>(4)
        val nestedParentClasses = ArrayList<Class<*>>(2)
        var hasNonReflectionProvider: Boolean = false
    }

    private val handlesLock = Any()

    @Volatile
    private var cachedHandles: CachedHandlesEntry? = null

    internal val handleProbeCount = AtomicInteger(0)

    private val stateLock = Any()
    private var trackedDashboardInstance: WeakReference<Any>? = null
    private var baseSnapshotCaptured: Boolean = false
    private val baseSnapshot = LinkedHashMap<String, BaseSnapshotEntry>()
    private val shadowedExternalEntries = LinkedHashMap<String, Any>()
    private val activeHotCategories = LinkedHashSet<String>()

    private val opModeRefreshEpoch = AtomicLong(0L)

    override fun isAvailable(parentClassLoader: ClassLoader): Boolean {
        return resolveHandles(parentClassLoader) != null
    }

    override fun onHotReload(ctx: DashboardRefreshContext): DashboardRefreshResult {
        val t0 = System.nanoTime()
        return try {
            val handles = resolveHandles(ctx.classLoader)
                ?: return DashboardRefreshResult(
                    adapterName = name,
                    refreshedCount = 0,
                    elapsedMs = elapsedMs(t0),
                    details = "FtcDashboard not on classpath",
                )
            var baseCl: ClassLoader? = ctx.classLoader.parent
            while (baseCl is HotLoadedClassLoader) {
                baseCl = baseCl.parent
            }
            val baseLookupClassLoader = baseCl ?: handles.dashboardClassLoader

            val dashboard = invokeStatic(handles.getInstanceMethod)
                ?: return DashboardRefreshResult(
                    adapterName = name,
                    refreshedCount = 0,
                    elapsedMs = elapsedMs(t0),
                    details = "FtcDashboard instance not initialized",
                )

            val policy = ClassDelegationPolicy(
                hotReloadPackages = ctx.hotReloadPackages,
                pinnedClasses = ctx.manifest.pinnedClasses,
                pinnedPackages = ctx.manifest.pinnedPackages,
            )
            val normalizedPackages = normalizePackages(ctx.hotReloadPackages)

            // Build fresh CustomVariables OUTSIDE FTC Dashboard's configRoot lock so class
            // initialization and field reflection never hold the WebSocket config Mutex.
            val preparedEntries = LinkedHashMap<String, Any>(ctx.ftcDashboardClasses.size * 2)
            var skippedCount = 0
            for (clazz in ctx.ftcDashboardClasses) {
                val categoryName = try {
                    resolveConfigCategoryName(clazz, handles)
                } catch (t: Throwable) {
                    logWarn("Failed to inspect @Config annotation on ${clazz.name}", unwrap(t))
                    skippedCount++
                    continue
                }
                if (categoryName == null) {
                    skippedCount++
                    continue
                }
                val customVar = try {
                    handles.createVariableFromClassMethod.invoke(null, clazz)
                } catch (t: Throwable) {
                    logWarn(
                        "Failed to build FTC Dashboard config variable for ${clazz.name}",
                        unwrap(t),
                    )
                    skippedCount++
                    continue
                }
                if (customVar != null) {
                    preparedEntries[categoryName] = customVar
                } else {
                    skippedCount++
                }
            }

            var evictedCount = 0
            var registeredCount = 0
            var restoredExternalCount = 0

            synchronized(stateLock) {
                ensureTrackedInstanceLocked(dashboard)

                invokeWithConfigRoot(handles, dashboard) { configRoot ->
                    if (!baseSnapshotCaptured) {
                        captureBaseSnapshotLocked(
                            configRoot = configRoot,
                            handles = handles,
                            parentClassLoader = baseLookupClassLoader,
                            hotClasses = ctx.ftcDashboardClasses,
                            loadedClassNames = ctx.loadedClassesByName.keys,
                            policy = policy,
                            normalizedPackages = normalizedPackages,
                        )
                        baseSnapshotCaptured = true
                    }

                    // 1. Evict previously registered hot-loaded categories and restore any
                    //    external categories that are no longer shadowed.
                    if (activeHotCategories.isNotEmpty()) {
                        for (staleCat in activeHotCategories) {
                            if (getVariable(handles, configRoot, staleCat) != null) {
                                removeVariable(handles, configRoot, staleCat)
                                evictedCount++
                            }
                            val shadowed = shadowedExternalEntries.remove(staleCat)
                            if (shadowed != null) {
                                if (staleCat !in preparedEntries) {
                                    putVariable(handles, configRoot, staleCat, shadowed)
                                    restoredExternalCount++
                                } else {
                                    shadowedExternalEntries[staleCat] = shadowed
                                }
                            }
                        }
                        activeHotCategories.clear()
                    }

                    // 2. Evict snapshotted base-APK hotReloadPackages categories (first reload or
                    //    first reload after onClear) plus any remaining reflection-backed entries
                    //    belonging to hotReloadPackages.
                    for (baseCat in baseSnapshot.keys) {
                        if (getVariable(handles, configRoot, baseCat) != null) {
                            removeVariable(handles, configRoot, baseCat)
                            evictedCount++
                        }
                    }
                    if (normalizedPackages.isNotEmpty()) {
                        val extraStale = findRemainingHotCategories(configRoot, handles, policy)
                        for (staleCat in extraStale) {
                            if (getVariable(handles, configRoot, staleCat) != null) {
                                removeVariable(handles, configRoot, staleCat)
                                evictedCount++
                            }
                        }
                    }

                    // 3. Insert freshly built CustomVariables bound to the new ClassLoader.
                    for ((categoryName, newCustomVar) in preparedEntries) {
                        val existing = getVariable(handles, configRoot, categoryName)
                        if (existing != null &&
                            categoryName !in baseSnapshot &&
                            categoryName !in shadowedExternalEntries
                        ) {
                            shadowedExternalEntries[categoryName] = existing
                        }
                        putVariable(handles, configRoot, categoryName, newCustomVar)
                        activeHotCategories.add(categoryName)
                        registeredCount++
                    }
                }
            }

            // Broadcast updated config to all connected browser tabs immediately.
            // (Real DashboardCore.withConfigRoot also calls updateConfig() after releasing its
            // Mutex; invoking updateConfig() explicitly guarantees live push across forks/stubs.)
            if (evictedCount > 0 || registeredCount > 0 || restoredExternalCount > 0) {
                try {
                    handles.updateConfigMethod.invoke(dashboard)
                } catch (t: Throwable) {
                    logWarn("FtcDashboard.updateConfig() failed after hot-reload", unwrap(t))
                }
            }

            val opModesRefreshed = scheduleOpModeListRefresh(handles, dashboard)

            val details = buildString {
                append("evicted=").append(evictedCount)
                append(", registered=").append(registeredCount)
                if (skippedCount > 0) append(", skipped=").append(skippedCount)
                if (restoredExternalCount > 0) {
                    append(", restoredExternal=").append(restoredExternalCount)
                }
                if (opModesRefreshed) append(", opModes=refreshed")
            }

            DashboardRefreshResult(
                adapterName = name,
                refreshedCount = registeredCount,
                elapsedMs = elapsedMs(t0),
                details = details,
            )
        } catch (t: Throwable) {
            val cause = unwrap(t)
            logWarn("FtcDashboardAdapter.onHotReload() failed", cause)
            DashboardRefreshResult(
                adapterName = name,
                refreshedCount = 0,
                elapsedMs = elapsedMs(t0),
                details = "error: ${cause.javaClass.simpleName}: ${cause.message}",
            )
        }
    }

    override fun onClear(
        appContext: Context,
        parentClassLoader: ClassLoader,
        hotReloadPackages: List<String>,
    ) {
        try {
            val handles = resolveHandles(parentClassLoader) ?: return
            val dashboard = invokeStatic(handles.getInstanceMethod) ?: return

            var didMutate = false

            synchronized(stateLock) {
                if (trackedDashboardInstance?.get() !== dashboard) {
                    return
                }
                if (activeHotCategories.isEmpty() &&
                    baseSnapshot.isEmpty() &&
                    shadowedExternalEntries.isEmpty()
                ) {
                    return
                }

                // Rebuild fresh CustomVariables for snapshotted base-APK @Config classes outside
                // FTC Dashboard's configRoot Mutex.
                val rebuiltBaseEntries = LinkedHashMap<String, Any>(baseSnapshot.size * 2)
                for ((categoryName, entry) in baseSnapshot) {
                    when (entry) {
                        is BaseSnapshotEntry.FromClass -> {
                            val rebuilt = try {
                                handles.createVariableFromClassMethod.invoke(null, entry.baseClass)
                            } catch (t: Throwable) {
                                logWarn(
                                    "Failed to rebuild base FTC Dashboard config for ${entry.baseClass.name}; falling back to snapshot",
                                    unwrap(t),
                                )
                                null
                            }
                            rebuiltBaseEntries[categoryName] = rebuilt ?: entry.fallbackVariable
                        }
                        is BaseSnapshotEntry.FromVariable -> {
                            rebuiltBaseEntries[categoryName] = entry.originalVariable
                        }
                    }
                }

                val categoriesToRemove = ArrayList(activeHotCategories)
                val externalToRestore = LinkedHashMap(shadowedExternalEntries)

                invokeWithConfigRoot(handles, dashboard) { configRoot ->
                    for (hotCat in categoriesToRemove) {
                        if (getVariable(handles, configRoot, hotCat) != null) {
                            removeVariable(handles, configRoot, hotCat)
                            didMutate = true
                        }
                    }
                    for ((extCat, extVar) in externalToRestore) {
                        putVariable(handles, configRoot, extCat, extVar)
                        didMutate = true
                    }
                    for ((baseCat, baseVar) in rebuiltBaseEntries) {
                        putVariable(handles, configRoot, baseCat, baseVar)
                        didMutate = true
                    }
                }

                activeHotCategories.clear()
                shadowedExternalEntries.clear()
            }

            if (didMutate) {
                try {
                    handles.updateConfigMethod.invoke(dashboard)
                } catch (t: Throwable) {
                    logWarn("FtcDashboard.updateConfig() failed after clear", unwrap(t))
                }
            }

            scheduleOpModeListRefresh(handles, dashboard)
        } catch (t: Throwable) {
            logWarn("FtcDashboardAdapter.onClear() failed", unwrap(t))
        }
    }

    private fun ensureTrackedInstanceLocked(dashboard: Any) {
        if (trackedDashboardInstance?.get() !== dashboard) {
            trackedDashboardInstance = WeakReference(dashboard)
            baseSnapshotCaptured = false
            baseSnapshot.clear()
            shadowedExternalEntries.clear()
            activeHotCategories.clear()
        }
    }

    /**
     * Snapshots original base-APK `@Config` categories belonging to `hotReloadPackages` on the
     * first hot-reload while leaving all SDK/library `@Config` classes, `__hardware__`, and manual
     * `addConfigVariable(...)` entries completely untouched.
     */
    private fun captureBaseSnapshotLocked(
        configRoot: Any,
        handles: ResolvedHandles,
        parentClassLoader: ClassLoader,
        hotClasses: List<Class<*>>,
        loadedClassNames: Set<String>,
        policy: ClassDelegationPolicy,
        normalizedPackages: List<String>,
    ) {
        if (normalizedPackages.isEmpty()) return

        val unresolvedCategories = LinkedHashMap<String, Any>()

        // Pass 1: Inspect every top-level category currently in configRoot via FieldProvider /
        // ArrayProvider introspection (covers all primitive/String/Enum/array/team-object @Config
        // classes, including ones deleted or renamed before the first hot-reload).
        val entries = getCustomVariableEntries(handles, configRoot) ?: return
        for (entry in entries) {
            val categoryName = entry.key as? String ?: continue
            val configVar = entry.value ?: continue
            if (categoryName == HARDWARE_CATEGORY) continue
            if (!handles.customVariableClass.isInstance(configVar)) continue

            val inspection = inspectCategoryOwnership(configVar, handles)
            val matchingDirectClass = inspection.directStaticDeclaringClasses.firstOrNull { cls ->
                isHotReloadClass(cls.name, policy)
            }
            if (matchingDirectClass != null) {
                val exactConfigClass = inspection.directStaticDeclaringClasses.firstOrNull { cls ->
                    isHotReloadClass(cls.name, policy) &&
                        safeResolveCategoryName(cls, handles) == categoryName
                }
                baseSnapshot[categoryName] = if (exactConfigClass != null) {
                    BaseSnapshotEntry.FromClass(exactConfigClass, configVar)
                } else {
                    BaseSnapshotEntry.FromVariable(configVar)
                }
                continue
            }

            // Definitively external if it has static fields owned only by non-hotReload classes.
            if (inspection.directStaticDeclaringClasses.isNotEmpty()) {
                continue
            }

            // Nested object whose runtime class is inside hotReloadPackages.
            val matchingNested = inspection.nestedParentClasses.any { cls ->
                isHotReloadClass(cls.name, policy)
            }
            if (matchingNested) {
                baseSnapshot[categoryName] = BaseSnapshotEntry.FromVariable(configVar)
                continue
            }

            // Empty @Config class or @Config class with only SDK nested objects (e.g.
            // PIDFCoefficients) — resolve via parentClassLoader in Passes 2 and 3.
            if (!inspection.hasNonReflectionProvider) {
                unresolvedCategories[categoryName] = configVar
            }
        }

        // Pass 2: Probe parentClassLoader for known team class names (upgrades FromVariable
        // entries to FromClass and resolves empty / SDK-nested-only base @Config classes, even
        // when their @Config("...") name changed in the hot-reload!).
        val candidateClassNames = LinkedHashSet<String>(hotClasses.size + loadedClassNames.size)
        for (cls in hotClasses) {
            candidateClassNames.add(cls.name)
        }
        for (className in loadedClassNames) {
            candidateClassNames.add(className)
        }
        for (className in candidateClassNames) {
            if (!isHotReloadClass(className, policy)) continue
            val baseClass = loadClassQuietly(className, parentClassLoader) ?: continue
            val baseCategoryName = safeResolveCategoryName(baseClass, handles) ?: continue
            val existingVar = getVariable(handles, configRoot, baseCategoryName) ?: continue
            val existingEntry = baseSnapshot[baseCategoryName]
            if (existingEntry == null || existingEntry is BaseSnapshotEntry.FromVariable) {
                baseSnapshot[baseCategoryName] = BaseSnapshotEntry.FromClass(baseClass, existingVar)
            }
            unresolvedCategories.remove(baseCategoryName)
        }

        // Pass 3: For any still-unresolved empty / SDK-nested-only category (e.g. deleted before
        // the very first hot-reload), probe `<hotPkg>.<categoryName>` directly on parentClassLoader.
        if (unresolvedCategories.isNotEmpty()) {
            for ((categoryName, configVar) in unresolvedCategories) {
                if (categoryName in baseSnapshot) continue
                for (pkg in normalizedPackages) {
                    val candidateName = "$pkg.$categoryName"
                    if (!isHotReloadClass(candidateName, policy)) continue
                    val baseClass = loadClassQuietly(candidateName, parentClassLoader) ?: continue
                    if (safeResolveCategoryName(baseClass, handles) == categoryName) {
                        baseSnapshot[categoryName] = BaseSnapshotEntry.FromClass(baseClass, configVar)
                        break
                    }
                }
            }
        }
    }

    private fun findRemainingHotCategories(
        configRoot: Any,
        handles: ResolvedHandles,
        policy: ClassDelegationPolicy,
    ): List<String> {
        val entries = getCustomVariableEntries(handles, configRoot) ?: return emptyList()
        var stale: ArrayList<String>? = null
        for (entry in entries) {
            val categoryName = entry.key as? String ?: continue
            val configVar = entry.value ?: continue
            if (categoryName == HARDWARE_CATEGORY) continue
            if (!handles.customVariableClass.isInstance(configVar)) continue

            val inspection = inspectCategoryOwnership(configVar, handles)
            val isHotDirect = inspection.directStaticDeclaringClasses.any { cls ->
                isHotReloadClass(cls.name, policy)
            }
            val isHotNestedOnly = inspection.directStaticDeclaringClasses.isEmpty() &&
                inspection.nestedParentClasses.any { cls -> isHotReloadClass(cls.name, policy) }

            if (isHotDirect || isHotNestedOnly) {
                if (stale == null) stale = ArrayList()
                stale.add(categoryName)
            }
        }
        return stale ?: emptyList()
    }

    private fun inspectCategoryOwnership(
        rootVar: Any,
        handles: ResolvedHandles,
    ): CategoryInspection {
        val inspection = CategoryInspection()
        val visited = IdentityHashMap<Any, Boolean>()
        walkConfigVariable(rootVar, handles, inspection, visited, depth = 0)
        return inspection
    }

    private fun walkConfigVariable(
        node: Any,
        handles: ResolvedHandles,
        out: CategoryInspection,
        visited: IdentityHashMap<Any, Boolean>,
        depth: Int,
    ) {
        if (depth > MAX_INSPECT_DEPTH) return
        if (visited.put(node, java.lang.Boolean.TRUE) != null) return

        if (handles.customVariableClass.isInstance(node)) {
            // Guard against CustomVariable(null) created by ReflectionConfig for null static
            // object fields — calling entrySet() on CustomVariable(null) throws NPE!
            val entries = getCustomVariableEntries(handles, node) ?: return
            for (entry in entries) {
                val child = entry.value ?: continue
                walkConfigVariable(child, handles, out, visited, depth + 1)
            }
            return
        }

        val basicClass = handles.basicVariableClass
        val providerField = handles.basicVariableProviderField
        if (basicClass != null && providerField != null && basicClass.isInstance(node)) {
            val provider = runCatching { providerField.get(node) }.getOrNull() ?: return
            when {
                handles.fieldProviderClass != null && handles.fieldProviderClass.isInstance(provider) -> {
                    val field = runCatching {
                        handles.fieldProviderFieldField?.get(provider) as? Field
                    }.getOrNull()
                    val parent = runCatching {
                        handles.fieldProviderParentField?.get(provider)
                    }.getOrNull()
                    if (parent == null && field != null) {
                        out.directStaticDeclaringClasses.add(field.declaringClass)
                    } else if (parent != null) {
                        out.nestedParentClasses.add(parent.javaClass)
                    }
                }
                handles.arrayProviderClass != null && handles.arrayProviderClass.isInstance(provider) -> {
                    val field = runCatching {
                        handles.arrayProviderFieldField?.get(provider) as? Field
                    }.getOrNull()
                    val parent = runCatching {
                        handles.arrayProviderParentField?.get(provider)
                    }.getOrNull()
                    if (parent == null && field != null) {
                        out.directStaticDeclaringClasses.add(field.declaringClass)
                    } else if (parent != null) {
                        out.nestedParentClasses.add(parent.javaClass)
                    }
                }
                else -> {
                    out.hasNonReflectionProvider = true
                }
            }
        }
    }

    private fun scheduleOpModeListRefresh(handles: ResolvedHandles, dashboard: Any): Boolean {
        val ctor = handles.listOpModesRunnableCtor ?: return false
        val runnable = try {
            ctor.newInstance(dashboard) as? Runnable
        } catch (t: Throwable) {
            logWarn("Failed to instantiate FtcDashboard\$ListOpModesRunnable", unwrap(t))
            return false
        } ?: return false

        val epoch = opModeRefreshEpoch.incrementAndGet()
        val executor = opModeRefreshExecutor ?: sharedOpModeRefreshExecutor
        return try {
            executor.execute {
                if (opModeRefreshEpoch.get() != epoch) return@execute
                try {
                    runnable.run()
                } catch (t: Throwable) {
                    logWarn("FtcDashboard OpMode list refresh failed", unwrap(t))
                }
            }
            true
        } catch (t: Throwable) {
            logWarn("Failed to schedule FtcDashboard OpMode list refresh", t)
            false
        }
    }

    private fun invokeWithConfigRoot(
        handles: ResolvedHandles,
        dashboard: Any,
        block: (configRoot: Any) -> Unit,
    ) {
        val consumerProxy = Proxy.newProxyInstance(
            handles.dashboardClassLoader,
            arrayOf(handles.customVariableConsumerClass),
        ) { proxy, method, args ->
            when (method.name) {
                "accept" -> {
                    val configRoot = args?.firstOrNull()
                    if (configRoot != null) {
                        block(configRoot)
                    }
                    null
                }
                "toString" -> "FlashFTC-FtcDashboardConfigConsumer"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> null
            }
        }
        handles.withConfigRootMethod.invoke(dashboard, consumerProxy)
    }

    private fun resolveConfigCategoryName(clazz: Class<*>, handles: ResolvedHandles): String? {
        val configAnnotation = clazz.getAnnotation(handles.configAnnotationClass) ?: return null
        if (isDisabled(clazz, handles)) return null
        val altName = (handles.configValueMethod.invoke(configAnnotation) as? String).orEmpty()
        val categoryName = if (altName.isNotEmpty()) altName else clazz.simpleName
        if (categoryName.isEmpty() || isReservedKey(categoryName, handles)) {
            return null
        }
        return categoryName
    }

    private fun safeResolveCategoryName(clazz: Class<*>, handles: ResolvedHandles): String? {
        return try {
            resolveConfigCategoryName(clazz, handles)
        } catch (_: Throwable) {
            null
        }
    }

    private fun isDisabled(clazz: Class<*>, handles: ResolvedHandles): Boolean {
        val disabledClass = handles.disabledAnnotationClass
        if (disabledClass != null) {
            return clazz.isAnnotationPresent(disabledClass)
        }
        return clazz.annotations.any { it.annotationClass.java.name == DISABLED_ANNOTATION_CLASS }
    }

    private fun isReservedKey(key: String, handles: ResolvedHandles): Boolean {
        val isReservedMethod = handles.configVariableIsReservedMethod
        if (isReservedMethod != null) {
            val result = runCatching { isReservedMethod.invoke(null, key) as? Boolean }.getOrNull()
            if (result != null) return result
        }
        return key in FALLBACK_RESERVED_KEYS
    }

    private fun isHotReloadClass(className: String, policy: ClassDelegationPolicy): Boolean {
        if (className.startsWith(DASHBOARD_PACKAGE_PREFIX)) return false
        return policy.shouldLoadChildFirst(className)
    }

    private fun getVariable(handles: ResolvedHandles, customVar: Any, name: String): Any? {
        return handles.customVariableGetMethod.invoke(customVar, name)
    }

    private fun putVariable(handles: ResolvedHandles, customVar: Any, name: String, value: Any) {
        handles.customVariablePutMethod.invoke(customVar, name, value)
    }

    private fun removeVariable(handles: ResolvedHandles, customVar: Any, name: String) {
        handles.customVariableRemoveMethod.invoke(customVar, name)
    }

    @Suppress("UNCHECKED_CAST")
    private fun getCustomVariableEntries(
        handles: ResolvedHandles,
        customVar: Any,
    ): Set<Map.Entry<*, *>>? {
        // CustomVariable(null) has variables == null; getValue() returns that map directly.
        if (handles.customVariableGetValueMethod.invoke(customVar) == null) {
            return null
        }
        return handles.customVariableEntrySetMethod.invoke(customVar) as? Set<Map.Entry<*, *>>
    }

    private fun resolveHandles(classLoader: ClassLoader): ResolvedHandles? {
        val cached = cachedHandles
        if (cached != null) {
            val probeLoader = cached.probeLoaderRef.get()
            val dashLoader = cached.dashboardLoaderRef.get()
            if (probeLoader === classLoader ||
                (dashLoader != null && isSameOrAncestor(dashLoader, classLoader))
            ) {
                return cached.handles
            }
        }

        synchronized(handlesLock) {
            val recheck = cachedHandles
            if (recheck != null) {
                val probeLoader = recheck.probeLoaderRef.get()
                val dashLoader = recheck.dashboardLoaderRef.get()
                if (probeLoader === classLoader ||
                    (dashLoader != null && isSameOrAncestor(dashLoader, classLoader))
                ) {
                    return recheck.handles
                }
            }

            handleProbeCount.incrementAndGet()
            val resolved = probeHandles(classLoader)
            val effectiveLoader = resolved?.dashboardClassLoader ?: classLoader
            cachedHandles = CachedHandlesEntry(
                probeLoaderRef = WeakReference(effectiveLoader),
                dashboardLoaderRef = WeakReference(resolved?.dashboardClassLoader),
                handles = resolved,
            )
            return resolved
        }
    }

    private fun isSameOrAncestor(ancestor: ClassLoader, descendant: ClassLoader): Boolean {
        var cur: ClassLoader? = descendant
        while (cur != null) {
            if (cur === ancestor) return true
            cur = cur.parent
        }
        return false
    }

    @Suppress("UNCHECKED_CAST")
    private fun probeHandles(classLoader: ClassLoader): ResolvedHandles? {
        return try {
            val ftcDashboardClass = Class.forName(FTC_DASHBOARD_CLASS, false, classLoader)
            val dashboardClassLoader = ftcDashboardClass.classLoader
                ?: classLoader
            val configAnnotationRaw = Class.forName(CONFIG_ANNOTATION_CLASS, false, dashboardClassLoader)
            if (!Annotation::class.java.isAssignableFrom(configAnnotationRaw)) return null
            val configAnnotationClass = configAnnotationRaw as Class<out Annotation>

            val reflectionConfigClass = Class.forName(REFLECTION_CONFIG_CLASS, false, dashboardClassLoader)
            val consumerClass = Class.forName(CUSTOM_VARIABLE_CONSUMER_CLASS, false, dashboardClassLoader)
            val customVarClass = Class.forName(CUSTOM_VARIABLE_CLASS, false, dashboardClassLoader)
            val configVarClass = Class.forName(CONFIG_VARIABLE_CLASS, false, dashboardClassLoader)

            val getInstanceMethod = ftcDashboardClass.getMethod("getInstance")
            val withConfigRootMethod = ftcDashboardClass.getMethod("withConfigRoot", consumerClass)
            val updateConfigMethod = ftcDashboardClass.getMethod("updateConfig")
            val configValueMethod = configAnnotationClass.getMethod("value")
            val createVarFromClassMethod = reflectionConfigClass.getMethod(
                "createVariableFromClass",
                Class::class.java,
            )
            val putVarMethod = customVarClass.getMethod("putVariable", String::class.java, configVarClass)
            val removeVarMethod = customVarClass.getMethod("removeVariable", String::class.java)
            val getVarMethod = customVarClass.getMethod("getVariable", String::class.java)
            val entrySetMethod = customVarClass.getMethod("entrySet")
            val getValueMethod = customVarClass.getMethod("getValue")

            val disabledAnnotationClass = runCatching {
                val cls = Class.forName(DISABLED_ANNOTATION_CLASS, false, dashboardClassLoader)
                if (Annotation::class.java.isAssignableFrom(cls)) cls as Class<out Annotation> else null
            }.getOrNull()

            val isReservedMethod = runCatching {
                configVarClass.getMethod("isReserved", String::class.java)
            }.getOrNull()

            val basicVarClass = loadClassQuietly(BASIC_VARIABLE_CLASS, dashboardClassLoader)
            val basicVarProviderField = basicVarClass?.let { getDeclaredFieldAccessible(it, "provider") }

            val fieldProviderClass = loadClassQuietly(FIELD_PROVIDER_CLASS, dashboardClassLoader)
            val fieldProviderFieldField = fieldProviderClass?.let { getDeclaredFieldAccessible(it, "field") }
            val fieldProviderParentField = fieldProviderClass?.let { getDeclaredFieldAccessible(it, "parent") }

            val arrayProviderClass = loadClassQuietly(ARRAY_PROVIDER_CLASS, dashboardClassLoader)
            val arrayProviderFieldField = arrayProviderClass?.let { getDeclaredFieldAccessible(it, "field") }
            val arrayProviderParentField = arrayProviderClass?.let { getDeclaredFieldAccessible(it, "parent") }

            val listOpModesRunnableCtor = runCatching {
                val cls = Class.forName(LIST_OP_MODES_RUNNABLE_CLASS, false, dashboardClassLoader)
                if (Runnable::class.java.isAssignableFrom(cls)) {
                    cls.getDeclaredConstructor(ftcDashboardClass).apply { isAccessible = true }
                } else {
                    null
                }
            }.getOrNull()

            ResolvedHandles(
                dashboardClassLoader = dashboardClassLoader,
                ftcDashboardClass = ftcDashboardClass,
                getInstanceMethod = getInstanceMethod,
                withConfigRootMethod = withConfigRootMethod,
                updateConfigMethod = updateConfigMethod,
                configAnnotationClass = configAnnotationClass,
                configValueMethod = configValueMethod,
                disabledAnnotationClass = disabledAnnotationClass,
                createVariableFromClassMethod = createVarFromClassMethod,
                customVariableConsumerClass = consumerClass,
                customVariableClass = customVarClass,
                customVariablePutMethod = putVarMethod,
                customVariableRemoveMethod = removeVarMethod,
                customVariableGetMethod = getVarMethod,
                customVariableEntrySetMethod = entrySetMethod,
                customVariableGetValueMethod = getValueMethod,
                configVariableIsReservedMethod = isReservedMethod,
                basicVariableClass = basicVarClass,
                basicVariableProviderField = basicVarProviderField,
                fieldProviderClass = fieldProviderClass,
                fieldProviderFieldField = fieldProviderFieldField,
                fieldProviderParentField = fieldProviderParentField,
                arrayProviderClass = arrayProviderClass,
                arrayProviderFieldField = arrayProviderFieldField,
                arrayProviderParentField = arrayProviderParentField,
                listOpModesRunnableCtor = listOpModesRunnableCtor,
            )
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        private const val TAG = "FlashFTC:FtcDash"
        private const val MAX_INSPECT_DEPTH = 12
        private const val DASHBOARD_PACKAGE_PREFIX = "com.acmerobotics.dashboard."

        internal const val ADAPTER_NAME = "FtcDashboard"
        internal const val FTC_DASHBOARD_CLASS = "com.acmerobotics.dashboard.FtcDashboard"
        internal const val CONFIG_ANNOTATION_CLASS = "com.acmerobotics.dashboard.config.Config"
        internal const val DISABLED_ANNOTATION_CLASS = "com.qualcomm.robotcore.eventloop.opmode.Disabled"
        internal const val REFLECTION_CONFIG_CLASS = "com.acmerobotics.dashboard.config.reflection.ReflectionConfig"
        internal const val CUSTOM_VARIABLE_CONSUMER_CLASS = "com.acmerobotics.dashboard.CustomVariableConsumer"
        internal const val CUSTOM_VARIABLE_CLASS = "com.acmerobotics.dashboard.config.variable.CustomVariable"
        internal const val CONFIG_VARIABLE_CLASS = "com.acmerobotics.dashboard.config.variable.ConfigVariable"
        internal const val BASIC_VARIABLE_CLASS = "com.acmerobotics.dashboard.config.variable.BasicVariable"
        internal const val FIELD_PROVIDER_CLASS = "com.acmerobotics.dashboard.config.reflection.FieldProvider"
        internal const val ARRAY_PROVIDER_CLASS = "com.acmerobotics.dashboard.config.reflection.ArrayProvider"
        internal const val LIST_OP_MODES_RUNNABLE_CLASS = "com.acmerobotics.dashboard.FtcDashboard\$ListOpModesRunnable"
        internal const val HARDWARE_CATEGORY = "__hardware__"

        private val FALLBACK_RESERVED_KEYS = setOf(
            "__type",
            "__value",
            "__enumClass",
            "__enumValues",
        )

        private val defaultWarnLogger: (String, Throwable?) -> Unit = { msg, err ->
            runCatching {
                if (err != null) {
                    RobotLog.ww(TAG, err, "%s", msg)
                } else {
                    RobotLog.ww(TAG, "%s", msg)
                }
            }
        }

        private val opModeRefreshThreadCounter = AtomicInteger(1)
        private val sharedOpModeRefreshExecutor: ThreadPoolExecutor by lazy {
            ThreadPoolExecutor(
                1,
                1,
                60L,
                TimeUnit.SECONDS,
                LinkedBlockingQueue(),
                ThreadFactory { r ->
                    Thread(r, "FlashFTC-FtcDash-OpModes-${opModeRefreshThreadCounter.getAndIncrement()}").apply {
                        isDaemon = true
                    }
                },
            ).apply {
                allowCoreThreadTimeOut(true)
            }
        }

        private fun elapsedMs(startNs: Long): Long = (System.nanoTime() - startNs) / 1_000_000L

        private fun normalizePackages(packages: List<String>): List<String> {
            if (packages.isEmpty()) return emptyList()
            val out = ArrayList<String>(packages.size)
            for (raw in packages) {
                val cleaned = raw.trim().removeSuffix(".")
                if (cleaned.isNotEmpty()) out.add(cleaned)
            }
            return out
        }

        private fun invokeStatic(method: Method): Any? = method.invoke(null)

        private fun loadClassQuietly(name: String, loader: ClassLoader): Class<*>? {
            return try {
                Class.forName(name, false, loader)
            } catch (_: Throwable) {
                null
            }
        }

        private fun getDeclaredFieldAccessible(clazz: Class<*>, fieldName: String): Field? {
            return try {
                clazz.getDeclaredField(fieldName).apply { isAccessible = true }
            } catch (_: Throwable) {
                null
            }
        }

        private fun unwrap(t: Throwable): Throwable {
            return if (t is InvocationTargetException && t.targetException != null) {
                t.targetException
            } else {
                t
            }
        }
    }
}
