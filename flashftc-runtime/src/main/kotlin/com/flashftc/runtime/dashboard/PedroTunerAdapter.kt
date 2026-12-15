package com.flashftc.runtime.dashboard

import android.content.Context
import com.flashftc.runtime.ClassScanner
import com.qualcomm.robotcore.util.RobotLog
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap

/**
 * [DashboardAdapter] for **Pedro Pathing AutoTune** (`com.pedropathing:tuning:1.0.1`+ on HTTP port
 * `10158` / WebSocket port `12649`), implemented with 100% cached reflection and zero compile-time
 * dependency on Pedro Pathing.
 *
 * ### Verified Pedro AutoTune `1.0.1` internals hooked
 * - `com.pedropathing.tuning.autotune.Tuner` (`@Retention(RUNTIME)`, `@Target(METHOD)`, `String name() default ""`)
 * - `com.pedropathing.tuning.autotune.Procedure` (`public final String name`, `public final String description`)
 * - `com.pedropathing.tuning.autotune.TunerRegistrar`:
 *   - `private static final List<RegisteredProcedure> procedures` (live list read on every `GET /api/tuners`
 *     request by `WebServer` on port `10158` and every `init` message by `WebSocketServer` on port `12649`)
 *   - `public static void register(String name, Procedure procedure)`
 * - `com.pedropathing.tuning.autotune.TunerRegistrar$RegisteredProcedure`:
 *   - `public final String name`, `public final String id`, `public final Procedure procedure`
 * - `com.pedropathing.tuning.autotune.TuningSession` (optional):
 *   - `private static final Object sessionLock`, `private static TuningSession currentSession`,
 *     `private final Procedure procedure`, `static void abort()` — used to abort a running session
 *     ONLY if it references a procedure being evicted so stale ClassLoader threads exit cleanly.
 * - `com.pedropathing.tuning.autotune.ImageRegistrar` (optional):
 *   - `private static final Map<String, ImageRegistrar$Image> images`, `Image.data` — evicts stale
 *     hot-loaded `Callable<InputStream>` lambdas and restores base-APK images on `onClear`.
 */
class PedroTunerAdapter internal constructor(
    private val logInfo: (String) -> Unit,
    private val logWarn: (String, Throwable?) -> Unit,
) : DashboardAdapter {

    constructor() : this(
        logInfo = { msg -> safeRobotLogInfo(msg) },
        logWarn = { msg, err -> safeRobotLogWarn(msg, err) },
    )

    override val name: String = ADAPTER_NAME

    private val handleLock = Any()
    private val stateLock = Any()

    @Volatile
    private var cachedHandles: PedroHandles? = null

    private var baseSnapshotCaptured: Boolean = false
    private val baseSnapshot = ArrayList<Any>()
    private val trackedHotLoadedIds = LinkedHashSet<String>()
    private val trackedHotLoadedRefs = ArrayList<WeakReference<Any>>()
    private var hasCompletedHotReload: Boolean = false
    private var lastRefreshedTunerClassNames: List<String> = emptyList()
    private var lastRefreshedHotReloadPackages: List<String> = emptyList()
    private val knownProcedureClassNames = LinkedHashSet<String>()

    private var baseImageSnapshotCaptured: Boolean = false
    private val baseImageSnapshot = LinkedHashMap<Any, Any>()
    private val trackedHotLoadedImageKeys = LinkedHashSet<Any>()

    private class PedroHandles(
        val definingLoader: ClassLoader?,
        val tunerAnnotationClass: Class<out Annotation>,
        val tunerNameMethod: Method,
        val procedureClass: Class<*>,
        val procedureNameField: Field,
        val proceduresField: Field,
        val registerMethod: Method,
        val regNameField: Field,
        val regIdField: Field,
        val regProcedureField: Field,
        val sessionLockField: Field?,
        val currentSessionField: Field?,
        val sessionProcedureField: Field?,
        val sessionAbortMethod: Method?,
        val imagesField: Field?,
        val imageDataField: Field?,
    )

    private class PendingTuner(
        val annotationName: String,
        val effectiveName: String,
        val procedure: Any,
    )

    override fun isAvailable(parentClassLoader: ClassLoader): Boolean {
        return try {
            Class.forName(TUNER_REGISTRAR_CLASS, false, parentClassLoader)
            Class.forName(TUNER_ANNOTATION_CLASS, false, parentClassLoader)
            Class.forName(PROCEDURE_CLASS, false, parentClassLoader)
            true
        } catch (_: Throwable) {
            false
        }
    }

    override fun onHotReload(ctx: DashboardRefreshContext): DashboardRefreshResult {
        val t0 = System.nanoTime()
        return try {
            val handles = resolveHandles(ctx.classLoader)
                ?: return DashboardRefreshResult(
                    adapterName = name,
                    refreshedCount = 0,
                    elapsedMs = elapsedMs(t0),
                    details = "Pedro AutoTune handles unavailable",
                )

            val normalizedPrefixes = normalizePrefixes(ctx.hotReloadPackages)

            // Deduplicate classes while preserving deterministic order
            val uniqueClasses = LinkedHashSet<Class<*>>(ctx.pedroTunerClasses.size)
            for (clazz in ctx.pedroTunerClasses) {
                uniqueClasses.add(clazz)
            }

            var evictedCount = 0
            var registeredCount = 0
            var skippedInvalid = 0
            var failedInvocations = 0
            val evictedProcedures = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())

            synchronized(stateLock) {
                // Fast 0 ms path: when a delta deploy's bytecode reachability analysis proved zero
                // Pedro-reachable classes changed (and not --force), verify live tracked entries in
                // TunerRegistrar.procedures and skip re-loading/re-verifying all Procedure classes!
                if (canSkipDeltaRefreshLocked(handles, ctx)) {
                    val activeCount = trackedHotLoadedIds.size.coerceAtLeast(trackedHotLoadedRefs.size)
                    return DashboardRefreshResult(
                        adapterName = name,
                        refreshedCount = 0,
                        elapsedMs = elapsedMs(t0),
                        details = "unchanged (delta skipped, $activeCount active)",
                    )
                }

                // Pre-define/link known Procedure classes across all CPU cores (initialize = false,
                // zero <clinit> side effects) before invoking @Tuner factories serially.
                if (uniqueClasses.isNotEmpty() && knownProcedureClassNames.size >= 2) {
                    ClassScanner.preloadClasses(ArrayList(knownProcedureClassNames), ctx.classLoader)
                }

                // 1. Snapshot & evict stale ImageRegistrar entries BEFORE invoking @Tuner factories so any
                //    images registered by new Procedure constructors are preserved and tracked cleanly.
                val imageKeysBefore = prepareImagesForHotReloadLocked(handles, normalizedPrefixes)

                // 2. Scan and invoke every valid @Tuner factory method on the NEW ClassLoader classes
                //    BEFORE mutating TunerRegistrar.procedures so the live list mutation window is ~us.
                val pending = ArrayList<PendingTuner>(uniqueClasses.size * 4)
                for (clazz in uniqueClasses) {
                    val methods = try {
                        clazz.declaredMethods
                    } catch (t: Throwable) {
                        logWarn("Failed to inspect declared methods of ${clazz.name}", t)
                        continue
                    }
                    // Filter with isAnnotationPresent() first to avoid allocating ART AnnotationFactory
                    // dynamic proxies for non-@Tuner helper methods, and sort only @Tuner methods.
                    val tunerMethods = ArrayList<Method>(4)
                    for (method in methods) {
                        if (method.isSynthetic || method.isBridge) continue
                        val hasTuner = try {
                            method.isAnnotationPresent(handles.tunerAnnotationClass)
                        } catch (_: Throwable) {
                            false
                        }
                        if (hasTuner) {
                            tunerMethods.add(method)
                        }
                    }
                    if (tunerMethods.size > 1) {
                        tunerMethods.sortBy { it.name }
                    }
                    for (method in tunerMethods) {
                        if (!Modifier.isStatic(method.modifiers)) {
                            skippedInvalid++
                            logWarn("Skipping @Tuner ${clazz.name}.${method.name}: method is not static", null)
                            continue
                        }
                        // Use parameterTypes.isEmpty() (NOT getParameterCount(), which requires Android API 26+)
                        if (method.parameterTypes.isNotEmpty()) {
                            skippedInvalid++
                            logWarn(
                                "Skipping @Tuner ${clazz.name}.${method.name}: has ${method.parameterTypes.size} parameter(s), expected 0",
                                null,
                            )
                            continue
                        }
                        if (!handles.procedureClass.isAssignableFrom(method.returnType)) {
                            skippedInvalid++
                            logWarn(
                                "Skipping @Tuner ${clazz.name}.${method.name}: returns ${method.returnType.name}, expected Procedure",
                                null,
                            )
                            continue
                        }

                        val procedure = try {
                            method.isAccessible = true
                            method.invoke(null)
                        } catch (t: Throwable) {
                            failedInvocations++
                            val cause = if (t is InvocationTargetException && t.cause != null) t.cause else t
                            logWarn("Failed invoking @Tuner ${clazz.name}.${method.name}", cause)
                            continue
                        }

                        if (procedure == null || !handles.procedureClass.isInstance(procedure)) {
                            failedInvocations++
                            logWarn(
                                "Skipping @Tuner ${clazz.name}.${method.name}: returned null or non-Procedure",
                                null,
                            )
                            continue
                        }

                        val annotation = try {
                            method.getAnnotation(handles.tunerAnnotationClass)
                        } catch (_: Throwable) {
                            null
                        }
                        val annotationName = if (annotation != null) {
                            try {
                                (handles.tunerNameMethod.invoke(annotation) as? String).orEmpty()
                            } catch (_: Throwable) {
                                ""
                            }
                        } else {
                            ""
                        }
                        val procedureName = try {
                            (handles.procedureNameField.get(procedure) as? String).orEmpty()
                        } catch (_: Throwable) {
                            ""
                        }
                        val effectiveName = annotationName.ifEmpty { procedureName }
                        pending.add(
                            PendingTuner(
                                annotationName = annotationName,
                                effectiveName = effectiveName,
                                procedure = procedure,
                            )
                        )
                    }
                }

                // Track any new ImageRegistrar keys registered during factory invocation
                recordNewlyRegisteredImageKeysLocked(handles, imageKeysBefore)

                // Track (effectiveName, procedureClassName) pairs for hot-loaded @Tuner methods whose
                // returned Procedure subclass lives outside hotReloadPackages, so any matching base-APK
                // entry is snapshotted & replaced without touching unrelated library tuners.
                val pendingExternalKeys = HashSet<Pair<String, String>>()
                for (item in pending) {
                    val procClassName = item.procedure.javaClass.name
                    if (!matchesAnyPrefix(procClassName, normalizedPrefixes)) {
                        pendingExternalKeys.add(item.effectiveName to procClassName)
                    }
                }

                // 3. Atomically evict stale hotReloadPackages/tracked entries and register new ones.
                val procedures = getMutableProceduresList(handles)
                    ?: return DashboardRefreshResult(
                        adapterName = name,
                        refreshedCount = 0,
                        elapsedMs = elapsedMs(t0),
                        details = "TunerRegistrar.procedures is unavailable or not mutable",
                    )

                synchronized(procedures) {
                    if (!baseSnapshotCaptured) {
                        baseSnapshot.clear()
                        for (entry in procedures) {
                            if (entry == null) continue
                            val proc = readRegisteredProcedure(handles, entry) ?: continue
                            if (matchesAnyPrefix(proc.javaClass.name, normalizedPrefixes)) {
                                baseSnapshot.add(entry)
                            }
                        }
                        baseSnapshotCaptured = true
                    }

                    val iter = procedures.iterator()
                    while (iter.hasNext()) {
                        val entry = iter.next() ?: continue
                        val entryId = readRegisteredId(handles, entry)
                        val proc = readRegisteredProcedure(handles, entry)
                        val procClassName = proc?.javaClass?.name

                        val isTracked = isTrackedHotLoadedLocked(entry, entryId)
                        val isInBaseSnapshot = containsByIdentity(baseSnapshot, entry)
                        val isHotPackage = procClassName != null && matchesAnyPrefix(procClassName, normalizedPrefixes)
                        val isOverriddenExternalBase = if (
                            !isTracked && !isInBaseSnapshot && !isHotPackage &&
                            proc != null && procClassName != null &&
                            pendingExternalKeys.isNotEmpty() &&
                            proc.javaClass.classLoader !== ctx.classLoader
                        ) {
                            val entryName = readRegisteredName(handles, entry).orEmpty()
                            (entryName to procClassName) in pendingExternalKeys
                        } else {
                            false
                        }

                        if (isOverriddenExternalBase) {
                            baseSnapshot.add(entry)
                        }

                        if (isTracked || isInBaseSnapshot || isHotPackage || isOverriddenExternalBase) {
                            iter.remove()
                            evictedCount++
                            if (proc != null) {
                                evictedProcedures.add(proc)
                            }
                        }
                    }

                    trackedHotLoadedIds.clear()
                    trackedHotLoadedRefs.clear()

                    for (item in pending) {
                        try {
                            val sizeBefore = procedures.size
                            handles.registerMethod.invoke(null, item.annotationName, item.procedure)
                            registeredCount++
                            if (procedures.size > sizeBefore) {
                                val added = findRegisteredEntry(handles, procedures, item.procedure)
                                if (added != null) {
                                    trackHotLoadedEntryLocked(handles, added)
                                }
                            }
                        } catch (t: Throwable) {
                            failedInvocations++
                            val cause = if (t is InvocationTargetException && t.cause != null) t.cause else t
                            logWarn("Failed to register Pedro @Tuner '${item.effectiveName}'", cause)
                        }
                    }

                    knownProcedureClassNames.clear()
                    for (item in pending) {
                        knownProcedureClassNames.add(item.procedure.javaClass.name)
                    }
                    hasCompletedHotReload = true
                    lastRefreshedTunerClassNames = ArrayList(ctx.manifest.pedroTunerClasses)
                    lastRefreshedHotReloadPackages = ArrayList(ctx.hotReloadPackages)
                }
            }

            // 4. Abort any active TuningSession ONLY if it is running a procedure that was just evicted.
            if (evictedProcedures.isNotEmpty()) {
                abortActiveSessionIfStale(handles, evictedProcedures, normalizedPrefixes)
            }

            val elapsed = elapsedMs(t0)
            val details = buildString {
                append("evicted=").append(evictedCount)
                append(", registered=").append(registeredCount)
                if (skippedInvalid > 0) append(", skippedInvalid=").append(skippedInvalid)
                if (failedInvocations > 0) append(", failed=").append(failedInvocations)
            }
            DashboardRefreshResult(
                adapterName = name,
                refreshedCount = registeredCount,
                elapsedMs = elapsed,
                details = details,
            )
        } catch (t: Throwable) {
            logWarn("Unexpected error during Pedro Pathing hot-reload refresh", t)
            DashboardRefreshResult(
                adapterName = name,
                refreshedCount = 0,
                elapsedMs = elapsedMs(t0),
                details = "error: ${t.javaClass.simpleName}: ${t.message}",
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
            val normalizedPrefixes = normalizePrefixes(hotReloadPackages)
            val evictedProcedures = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())

            synchronized(stateLock) {
                if (!baseSnapshotCaptured &&
                    trackedHotLoadedIds.isEmpty() &&
                    trackedHotLoadedRefs.isEmpty() &&
                    !hasCompletedHotReload
                ) {
                    return
                }

                val procedures = getMutableProceduresList(handles)
                if (procedures != null) {
                    synchronized(procedures) {
                        val iter = procedures.iterator()
                        while (iter.hasNext()) {
                            val entry = iter.next() ?: continue
                            val entryId = readRegisteredId(handles, entry)
                            val proc = readRegisteredProcedure(handles, entry)
                            val procClassName = proc?.javaClass?.name

                            val isTracked = isTrackedHotLoadedLocked(entry, entryId)
                            val isBase = containsByIdentity(baseSnapshot, entry)
                            val isHotPackage = !isBase && procClassName != null &&
                                matchesAnyPrefix(procClassName, normalizedPrefixes)

                            if (isTracked || isHotPackage) {
                                iter.remove()
                                if (proc != null) {
                                    evictedProcedures.add(proc)
                                }
                            }
                        }

                        trackedHotLoadedIds.clear()
                        trackedHotLoadedRefs.clear()

                        var restoredCount = 0
                        for (baseEntry in baseSnapshot) {
                            if (!containsByIdentity(procedures, baseEntry)) {
                                procedures.add(baseEntry)
                                restoredCount++
                            }
                        }
                        logInfo(
                            "Cleared ${evictedProcedures.size} hot-loaded Pedro @Tuner(s) and restored $restoredCount base-APK @Tuner(s)"
                        )
                    }
                }

                knownProcedureClassNames.clear()
                hasCompletedHotReload = false
                lastRefreshedTunerClassNames = emptyList()
                lastRefreshedHotReloadPackages = emptyList()

                restoreBaseImagesOnClearLocked(handles, normalizedPrefixes)
            }

            if (evictedProcedures.isNotEmpty()) {
                abortActiveSessionIfStale(handles, evictedProcedures, normalizedPrefixes)
            }
        } catch (t: Throwable) {
            logWarn("Unexpected error during Pedro Pathing onClear()", t)
        }
    }

    private fun canSkipDeltaRefreshLocked(
        handles: PedroHandles,
        ctx: DashboardRefreshContext,
    ): Boolean {
        if (!ctx.manifest.isDelta || !ctx.manifest.pedroTunerUnchanged || ctx.forceReload) {
            return false
        }
        if (!baseSnapshotCaptured || !hasCompletedHotReload) {
            return false
        }
        val manifestTuners = ctx.manifest.pedroTunerClasses
        if (manifestTuners.isEmpty() || manifestTuners != lastRefreshedTunerClassNames) {
            return false
        }
        if (ctx.hotReloadPackages != lastRefreshedHotReloadPackages) {
            return false
        }
        val procedures = getMutableProceduresList(handles) ?: return false
        synchronized(procedures) {
            if (trackedHotLoadedIds.isNotEmpty()) {
                var remaining = trackedHotLoadedIds.size
                val matched = HashSet<String>(remaining * 2)
                for (i in procedures.indices) {
                    val entry = procedures[i] ?: continue
                    val entryId = readRegisteredId(handles, entry)
                    if (!entryId.isNullOrEmpty() && entryId in trackedHotLoadedIds && matched.add(entryId)) {
                        remaining--
                        if (remaining == 0) return true
                    }
                }
                return false
            }
            if (trackedHotLoadedRefs.isNotEmpty()) {
                var liveRefs = 0
                for (i in trackedHotLoadedRefs.indices) {
                    val ref = trackedHotLoadedRefs[i].get() ?: return false
                    if (!containsByIdentity(procedures, ref)) return false
                    liveRefs++
                }
                return liveRefs > 0
            }
            return false
        }
    }

    private fun resolveHandles(loader: ClassLoader): PedroHandles? {
        val existing = cachedHandles
        if (existing != null && isSameOrAncestor(existing.definingLoader, loader)) {
            return existing
        }
        synchronized(handleLock) {
            val recheck = cachedHandles
            if (recheck != null && isSameOrAncestor(recheck.definingLoader, loader)) {
                return recheck
            }
            return try {
                val loaded = loadHandles(loader)
                cachedHandles = loaded
                loaded
            } catch (t: Throwable) {
                logWarn("Failed to resolve Pedro Pathing AutoTune reflection handles", t)
                null
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun loadHandles(loader: ClassLoader): PedroHandles {
        val tunerRegistrarClass = Class.forName(TUNER_REGISTRAR_CLASS, true, loader)
        val definingLoader = tunerRegistrarClass.classLoader
        val tunerAnnotationClass = Class.forName(TUNER_ANNOTATION_CLASS, true, loader) as Class<out Annotation>
        val tunerNameMethod = tunerAnnotationClass.getMethod("name").apply { isAccessible = true }
        val procedureClass = Class.forName(PROCEDURE_CLASS, true, loader)
        val procedureNameField = procedureClass.getField("name").apply { isAccessible = true }

        val proceduresField = tunerRegistrarClass.getDeclaredField("procedures").apply { isAccessible = true }
        val registerMethod = tunerRegistrarClass.getMethod("register", String::class.java, procedureClass)
            .apply { isAccessible = true }

        val registeredProcedureClass = Class.forName(REGISTERED_PROCEDURE_CLASS, true, loader)
        val regNameField = registeredProcedureClass.getField("name").apply { isAccessible = true }
        val regIdField = registeredProcedureClass.getField("id").apply { isAccessible = true }
        val regProcedureField = registeredProcedureClass.getField("procedure").apply { isAccessible = true }

        var sessionLockField: Field? = null
        var currentSessionField: Field? = null
        var sessionProcedureField: Field? = null
        var sessionAbortMethod: Method? = null
        runCatching {
            val sessionClass = Class.forName(TUNING_SESSION_CLASS, true, loader)
            sessionLockField = sessionClass.getDeclaredField("sessionLock").apply { isAccessible = true }
            currentSessionField = sessionClass.getDeclaredField("currentSession").apply { isAccessible = true }
            sessionProcedureField = sessionClass.getDeclaredField("procedure").apply { isAccessible = true }
            sessionAbortMethod = sessionClass.getDeclaredMethod("abort").apply { isAccessible = true }
        }

        var imagesField: Field? = null
        var imageDataField: Field? = null
        runCatching {
            val imageRegistrarClass = Class.forName(IMAGE_REGISTRAR_CLASS, true, loader)
            val imageClass = Class.forName(IMAGE_REGISTRAR_IMAGE_CLASS, true, loader)
            imagesField = imageRegistrarClass.getDeclaredField("images").apply { isAccessible = true }
            imageDataField = imageClass.getDeclaredField("data").apply { isAccessible = true }
        }

        return PedroHandles(
            definingLoader = definingLoader,
            tunerAnnotationClass = tunerAnnotationClass,
            tunerNameMethod = tunerNameMethod,
            procedureClass = procedureClass,
            procedureNameField = procedureNameField,
            proceduresField = proceduresField,
            registerMethod = registerMethod,
            regNameField = regNameField,
            regIdField = regIdField,
            regProcedureField = regProcedureField,
            sessionLockField = sessionLockField,
            currentSessionField = currentSessionField,
            sessionProcedureField = sessionProcedureField,
            sessionAbortMethod = sessionAbortMethod,
            imagesField = imagesField,
            imageDataField = imageDataField,
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun getMutableProceduresList(handles: PedroHandles): MutableList<Any?>? {
        return try {
            handles.proceduresField.get(null) as? MutableList<Any?>
        } catch (t: Throwable) {
            logWarn("Failed to access TunerRegistrar.procedures", t)
            null
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun getMutableImagesMap(handles: PedroHandles): MutableMap<Any?, Any?>? {
        val field = handles.imagesField ?: return null
        return try {
            field.get(null) as? MutableMap<Any?, Any?>
        } catch (_: Throwable) {
            null
        }
    }

    private fun prepareImagesForHotReloadLocked(
        handles: PedroHandles,
        normalizedPrefixes: List<String>,
    ): Set<Any?> {
        val images = getMutableImagesMap(handles) ?: return emptySet()
        synchronized(images) {
            if (!baseImageSnapshotCaptured) {
                baseImageSnapshot.clear()
                for ((key, value) in images) {
                    if (key == null || value == null) continue
                    val dataClass = readImageDataClassName(handles, value)
                    if (dataClass != null && matchesAnyPrefix(dataClass, normalizedPrefixes)) {
                        baseImageSnapshot[key] = value
                    }
                }
                baseImageSnapshotCaptured = true
            }

            if (images.isEmpty()) {
                trackedHotLoadedImageKeys.clear()
                return emptySet()
            }

            val iter = images.entries.iterator()
            while (iter.hasNext()) {
                val (key, value) = iter.next()
                val dataClass = if (value != null) readImageDataClassName(handles, value) else null
                val shouldEvict = (key != null && (key in trackedHotLoadedImageKeys || key in baseImageSnapshot)) ||
                    (dataClass != null && matchesAnyPrefix(dataClass, normalizedPrefixes))
                if (shouldEvict) {
                    iter.remove()
                }
            }
            trackedHotLoadedImageKeys.clear()
            return if (images.isEmpty()) emptySet() else HashSet(images.keys)
        }
    }

    private fun recordNewlyRegisteredImageKeysLocked(
        handles: PedroHandles,
        keysBefore: Set<Any?>,
    ) {
        val images = getMutableImagesMap(handles) ?: return
        synchronized(images) {
            if (images.isEmpty()) return
            for (key in images.keys) {
                if (key != null && key !in keysBefore) {
                    trackedHotLoadedImageKeys.add(key)
                }
            }
        }
    }

    private fun restoreBaseImagesOnClearLocked(
        handles: PedroHandles,
        normalizedPrefixes: List<String>,
    ) {
        val images = getMutableImagesMap(handles) ?: return
        synchronized(images) {
            if (!baseImageSnapshotCaptured && trackedHotLoadedImageKeys.isEmpty()) return
            if (images.isNotEmpty()) {
                val iter = images.entries.iterator()
                while (iter.hasNext()) {
                    val (key, value) = iter.next()
                    val isTracked = key != null && key in trackedHotLoadedImageKeys
                    val isBaseKey = key != null && key in baseImageSnapshot
                    val dataClass = if (!isBaseKey && value != null) readImageDataClassName(handles, value) else null
                    val isHotPackage = dataClass != null && matchesAnyPrefix(dataClass, normalizedPrefixes)
                    if (isTracked || isHotPackage) {
                        iter.remove()
                    }
                }
            }
            trackedHotLoadedImageKeys.clear()
            for ((key, value) in baseImageSnapshot) {
                images[key] = value
            }
        }
    }

    private fun abortActiveSessionIfStale(
        handles: PedroHandles,
        evictedProcedures: Set<Any>,
        normalizedPrefixes: List<String>,
    ) {
        val lockField = handles.sessionLockField ?: return
        val currentField = handles.currentSessionField ?: return
        val procField = handles.sessionProcedureField ?: return
        val abortMethod = handles.sessionAbortMethod ?: return

        val shouldAbort = try {
            val sessionLock = lockField.get(null) ?: return
            val activeProcedure = synchronized(sessionLock) {
                val session = currentField.get(null) ?: return
                procField.get(session)
            } ?: return

            activeProcedure in evictedProcedures ||
                matchesAnyPrefix(activeProcedure.javaClass.name, normalizedPrefixes)
        } catch (t: Throwable) {
            logWarn("Failed to inspect active Pedro TuningSession", t)
            false
        }

        if (shouldAbort) {
            try {
                abortMethod.invoke(null)
                logInfo("Aborted active Pedro TuningSession referencing evicted procedure")
            } catch (t: Throwable) {
                logWarn("Failed to abort active Pedro TuningSession", t)
            }
        }
    }

    private fun trackHotLoadedEntryLocked(handles: PedroHandles, entry: Any) {
        val id = readRegisteredId(handles, entry)
        if (!id.isNullOrEmpty()) {
            trackedHotLoadedIds.add(id)
        }
        trackedHotLoadedRefs.add(WeakReference(entry))
    }

    private fun isTrackedHotLoadedLocked(entry: Any, entryId: String?): Boolean {
        if (!entryId.isNullOrEmpty() && entryId in trackedHotLoadedIds) {
            return true
        }
        for (i in trackedHotLoadedRefs.indices) {
            if (trackedHotLoadedRefs[i].get() === entry) {
                return true
            }
        }
        return false
    }

    private fun findRegisteredEntry(
        handles: PedroHandles,
        procedures: List<Any?>,
        procedure: Any,
    ): Any? {
        for (i in procedures.size - 1 downTo 0) {
            val candidate = procedures[i] ?: continue
            if (readRegisteredProcedure(handles, candidate) === procedure) {
                return candidate
            }
        }
        return null
    }

    private fun readRegisteredName(handles: PedroHandles, entry: Any): String? =
        try {
            handles.regNameField.get(entry) as? String
        } catch (_: Throwable) {
            null
        }

    private fun readRegisteredId(handles: PedroHandles, entry: Any): String? =
        try {
            handles.regIdField.get(entry) as? String
        } catch (_: Throwable) {
            null
        }

    private fun readRegisteredProcedure(handles: PedroHandles, entry: Any): Any? =
        try {
            handles.regProcedureField.get(entry)
        } catch (_: Throwable) {
            null
        }

    private fun readImageDataClassName(handles: PedroHandles, image: Any): String? {
        val dataField = handles.imageDataField ?: return null
        return try {
            dataField.get(image)?.javaClass?.name
        } catch (_: Throwable) {
            null
        }
    }

    private fun isSameOrAncestor(ancestor: ClassLoader?, candidate: ClassLoader): Boolean {
        if (ancestor == null) return false
        var cur: ClassLoader? = candidate
        while (cur != null) {
            if (cur === ancestor) return true
            cur = cur.parent
        }
        return false
    }

    private fun containsByIdentity(list: List<Any?>, target: Any): Boolean {
        for (i in list.indices) {
            if (list[i] === target) return true
        }
        return false
    }

    private fun normalizePrefixes(packages: List<String>): List<String> =
        packages.mapNotNull { pkg ->
            val trimmed = pkg.trim().removeSuffix(".")
            if (trimmed.isEmpty()) null else "$trimmed."
        }

    private fun matchesAnyPrefix(className: String, normalizedPrefixes: List<String>): Boolean {
        for (i in normalizedPrefixes.indices) {
            if (className.startsWith(normalizedPrefixes[i])) return true
        }
        return false
    }

    private fun elapsedMs(startNs: Long): Long = (System.nanoTime() - startNs) / 1_000_000L

    companion object {
        private const val TAG = "FlashFTC:Pedro"
        const val ADAPTER_NAME = "Pedro"

        const val TUNER_ANNOTATION_CLASS = "com.pedropathing.tuning.autotune.Tuner"
        const val TUNER_ANNOTATION_DESCRIPTOR = "Lcom/pedropathing/tuning/autotune/Tuner;"
        const val PROCEDURE_CLASS = "com.pedropathing.tuning.autotune.Procedure"
        const val TUNER_REGISTRAR_CLASS = "com.pedropathing.tuning.autotune.TunerRegistrar"
        const val REGISTERED_PROCEDURE_CLASS = "com.pedropathing.tuning.autotune.TunerRegistrar\$RegisteredProcedure"
        const val TUNING_SESSION_CLASS = "com.pedropathing.tuning.autotune.TuningSession"
        const val IMAGE_REGISTRAR_CLASS = "com.pedropathing.tuning.autotune.ImageRegistrar"
        const val IMAGE_REGISTRAR_IMAGE_CLASS = "com.pedropathing.tuning.autotune.ImageRegistrar\$Image"

        private fun safeRobotLogInfo(msg: String) {
            try {
                RobotLog.ii(TAG, "%s", msg)
            } catch (_: LinkageError) {
            } catch (_: RuntimeException) {
            }
        }

        private fun safeRobotLogWarn(msg: String, err: Throwable?) {
            try {
                if (err != null) {
                    RobotLog.ww(TAG, err, "%s", msg)
                } else {
                    RobotLog.ww(TAG, "%s", msg)
                }
            } catch (_: LinkageError) {
            } catch (_: RuntimeException) {
            }
        }
    }
}
