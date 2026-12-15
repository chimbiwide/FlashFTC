package com.flashftc.runtime.dashboard

import android.content.Context
import com.qualcomm.robotcore.util.RobotLog
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure-reflection [DashboardAdapter] for Panels (`com.bylazar:fullpanels` / `com.bylazar:configurables`
 * / `com.bylazar:panels`) with zero compile-time dependency on Panels.
 *
 * Verified directly against `com.bylazar:configurables:1.0.4`, `com.bylazar:panels:1.0.3`, and
 * `com.bylazar:opmodecontrol:1.0.3` (transitive dependencies of `com.bylazar:fullpanels:1.0.9`):
 * - Hooks `com.bylazar.configurables.Plugin.INSTANCE` (`configurableClasses`, `allFields`,
 *   `initialAFieldsMap`, `fieldsMap`, `getAllFieldsMap()`, inherited `wasRegistered` & `send(...)`)
 *   and `com.bylazar.configurables.GlobalConfigurables.INSTANCE` (`jvmFields`, `fieldsMap`).
 * - Captures a snapshot of base-APK `@Configurable` entries in `hotReloadPackages` on the first
 *   hot-reload so [onClear] cleanly restores them without touching third-party/SDK entries.
 * - Completely evicts stale `hotReloadPackages` entries (including Panels' internal temporary
 *   `MyField` entries with empty `className` and nested `CustomVariable`/`List`/`Map`/`Array`
 *   children) by tracking exact keys added to `GlobalConfigurables.fieldsMap` and instances added
 *   to `GlobalConfigurables.jvmFields` — guaranteeing zero `ChildFirstDexClassLoader` leaks.
 * - Uses a 3-way merge for scalar (`primitive`/boxed/`String`/`Enum`) fields: preserves values
 *   live-tuned in the Panels browser UI when the field's code default did not change, while
 *   immediately applying developer edits when the code default changed!
 * - Broadcasts `"initialConfigurables"` and `"configurables"` asynchronously over Panels' live
 *   WebSocket (`Socket` on port 8002) and triggers a best-effort async refresh of
 *   `com.bylazar.opmodecontrol.Plugin` so open browser tabs update live without blocking deploy.
 */
class PanelsDashboardAdapter internal constructor(
    private val broadcastExecutor: Executor,
    private val logInfo: (String) -> Unit,
    private val logWarn: (String, Throwable?) -> Unit,
) : DashboardAdapter {

    constructor() : this(
        broadcastExecutor = defaultBroadcastExecutor,
        logInfo = { msg -> runCatching { RobotLog.ii(TAG, "%s", msg) } },
        logWarn = { msg, err ->
            runCatching {
                if (err != null) RobotLog.ww(TAG, err, "%s", msg) else RobotLog.ww(TAG, "%s", msg)
            }
        },
    )

    override val name: String = ADAPTER_NAME

    private val lock = Any()
    private val broadcastEpoch = AtomicLong(0L)

    @Volatile
    private var cachedHandles: PanelsHandles? = null

    private var baseSnapshotCaptured: Boolean = false
    private val baseJvmFieldsSnapshot = ArrayList<Any>()
    private val baseFieldsMapSnapshot = LinkedHashMap<Any, Any>()
    private val basePluginFieldsMapSnapshot = LinkedHashMap<Any, Any>()
    private val baseAllFieldsSnapshot = ArrayList<Any>()
    private val baseInitialFieldsMapSnapshot = LinkedHashMap<String, List<Any>>()
    private val baseConfigurableClassesSnapshot = ArrayList<Any>()

    private val trackedHotJvmFields: MutableSet<Any> = Collections.newSetFromMap(IdentityHashMap())
    private val trackedHotFieldsMapKeys = HashSet<Any>()
    private val trackedHotClassNames = HashSet<String>()
    private val previousCodeDefaults = HashMap<FieldKey, String>()

    override fun isAvailable(parentClassLoader: ClassLoader): Boolean {
        return try {
            Class.forName(CONFIGURABLES_PLUGIN_CLASS, false, parentClassLoader)
            Class.forName(GLOBAL_CONFIGURABLES_CLASS, false, parentClassLoader)
            true
        } catch (_: Throwable) {
            false
        }
    }

    override fun onHotReload(ctx: DashboardRefreshContext): DashboardRefreshResult {
        val t0 = System.nanoTime()
        return try {
            val handles = resolveHandles(ctx.classLoader)
                ?: runCatching { ctx.appContext.classLoader }.getOrNull()?.let { resolveHandles(it) }
                ?: return DashboardRefreshResult(
                    adapterName = name,
                    refreshedCount = 0,
                    elapsedMs = elapsedMs(t0),
                    details = "Panels classes unavailable",
                )

            val pluginInstance = handles.getPluginInstance()
            val globalInstance = handles.getGlobalInstance()
            if (pluginInstance == null || globalInstance == null) {
                return DashboardRefreshResult(
                    adapterName = name,
                    refreshedCount = 0,
                    elapsedMs = elapsedMs(t0),
                    details = "Panels singletons unavailable",
                )
            }

            if (!isConfigurablesPluginReady(handles, pluginInstance, globalInstance)) {
                return DashboardRefreshResult(
                    adapterName = name,
                    refreshedCount = 0,
                    elapsedMs = elapsedMs(t0),
                    details = "Panels Configurables not yet registered",
                )
            }

            var registeredClassCount = 0
            var registeredFieldCount = 0
            var evictedFieldCount = 0
            var preservedFieldCount = 0
            var shouldBroadcast = false
            var initialSnapshotForBroadcast: Map<String, List<Any>>? = null
            var currentSnapshotForBroadcast: Any? = null

            synchronized(lock) {
                val normalizedPrefixes = normalizePrefixes(ctx.hotReloadPackages)

                // Deduplicate incoming classes while honoring @IgnoreConfigurable
                val incomingClasses = LinkedHashMap<String, Class<*>>(ctx.panelsClasses.size)
                for (clazz in ctx.panelsClasses) {
                    if (isIgnoredClass(clazz, handles.ignoreConfigurableClass)) continue
                    if (!incomingClasses.containsKey(clazz.name)) {
                        incomingClasses[clazz.name] = clazz
                    }
                }
                val incomingClassNames = incomingClasses.keys

                // Read current live registries once
                val currentJvmFields = handles.getJvmFields(globalInstance)
                val currentFieldsMap = handles.getFieldsMap(globalInstance)
                val currentPluginFieldsMap = handles.getPluginFieldsMap(pluginInstance)
                val currentAllFields = handles.getAllFields(pluginInstance)
                val currentInitialMap = handles.getInitialAFieldsMap(pluginInstance)
                val currentClassEntries = handles.getConfigurableClasses(pluginInstance)

                // Capture base-APK snapshot ONCE before the very first hot-reload mutation
                if (!baseSnapshotCaptured) {
                    captureBaseSnapshotLocked(
                        handles = handles,
                        normalizedPrefixes = normalizedPrefixes,
                        incomingClassNames = incomingClassNames,
                        jvmFields = currentJvmFields,
                        fieldsMap = currentFieldsMap,
                        pluginFieldsMap = currentPluginFieldsMap,
                        allFields = currentAllFields,
                        initialMap = currentInitialMap,
                        classEntries = currentClassEntries,
                    )
                }

                // Capture live values + initial code defaults of outgoing hot fields for 3-way preservation
                val previousLiveFields = capturePreviousLiveValuesLocked(
                    handles = handles,
                    jvmFields = currentJvmFields,
                    initialMap = currentInitialMap,
                    normalizedPrefixes = normalizedPrefixes,
                    incomingClassNames = incomingClassNames,
                )

                // 1. Filter out stale hot-reload entries while preserving all non-hot (SDK/library) entries
                val retainedJvmFields = ArrayList<Any>(currentJvmFields.size)
                for (gf in currentJvmFields) {
                    if (isHotJvmField(handles, gf, normalizedPrefixes, incomingClassNames)) {
                        evictedFieldCount++
                    } else {
                        retainedJvmFields.add(gf)
                    }
                }

                val workingFieldsMap = ConcurrentHashMap<Any, Any>(currentFieldsMap.size + 16)
                var evictedMapEntries = 0
                for ((k, v) in currentFieldsMap) {
                    if (k == null || v == null) continue
                    if (isHotMyFieldEntry(handles, k, v, normalizedPrefixes, incomingClassNames)) {
                        evictedMapEntries++
                    } else {
                        workingFieldsMap[k] = v
                    }
                }

                var cleanedPluginFieldsMap: MutableMap<Any, Any>? = null
                if (currentPluginFieldsMap != null && currentPluginFieldsMap.isNotEmpty()) {
                    val mapCopy = ConcurrentHashMap<Any, Any>(currentPluginFieldsMap.size)
                    for ((k, v) in currentPluginFieldsMap) {
                        if (k == null || v == null) continue
                        if (!isHotMyFieldEntry(handles, k, v, normalizedPrefixes, incomingClassNames)) {
                            mapCopy[k] = v
                        }
                    }
                    cleanedPluginFieldsMap = mapCopy
                }

                val retainedAllFields = ArrayList<Any>(currentAllFields.size)
                var evictedAllFields = 0
                for (jsonObj in currentAllFields) {
                    val clsName = normalizeClassName(handles.getJsonClassName(jsonObj))
                    if (isHotClassName(clsName, normalizedPrefixes, incomingClassNames)) {
                        evictedAllFields++
                    } else {
                        retainedAllFields.add(jsonObj)
                    }
                }

                val updatedInitialMap = TreeMap<String, MutableList<Any>>()
                var evictedInitialClasses = 0
                for ((rawClsName, list) in currentInitialMap) {
                    val clsName = normalizeClassName(rawClsName)
                    if (isHotClassName(clsName, normalizedPrefixes, incomingClassNames)) {
                        evictedInitialClasses++
                    } else {
                        updatedInitialMap[rawClsName] = ArrayList(list)
                    }
                }

                val updatedClassEntries = ArrayList<Any>(currentClassEntries.size + incomingClasses.size)
                var evictedClassEntries = 0
                for (entry in currentClassEntries) {
                    val clsName = normalizeClassName(handles.getClassEntryName(entry))
                    if (isHotClassName(clsName, normalizedPrefixes, incomingClassNames)) {
                        evictedClassEntries++
                    } else {
                        updatedClassEntries.add(entry)
                    }
                }

                val evictedAnything = evictedFieldCount > 0 ||
                    evictedMapEntries > 0 ||
                    evictedAllFields > 0 ||
                    evictedInitialClasses > 0 ||
                    evictedClassEntries > 0

                // Fast path: nothing to evict and nothing new to register
                if (!evictedAnything && incomingClasses.isEmpty()) {
                    trackedHotJvmFields.clear()
                    trackedHotFieldsMapKeys.clear()
                    trackedHotClassNames.clear()
                    previousCodeDefaults.clear()
                } else {
                    // Install cleaned live collections before constructing new GenericFields
                    // (MyField.<init> and ProcessValueKt write into GlobalConfigurables.INSTANCE)
                    val workingJvmFields = ArrayList<Any>(retainedJvmFields.size + incomingClasses.size * 4)
                    workingJvmFields.addAll(retainedJvmFields)
                    handles.setJvmFields(globalInstance, workingJvmFields)
                    handles.setFieldsMap(globalInstance, workingFieldsMap)
                    if (cleanedPluginFieldsMap != null) {
                        handles.setPluginFieldsMap(pluginInstance, cleanedPluginFieldsMap)
                    }

                    val fieldsMapKeysBefore = HashSet<Any>(workingFieldsMap.keys)
                    val jvmSizeBefore = workingJvmFields.size

                    val explicitlyCreatedFields: MutableSet<Any> = Collections.newSetFromMap(IdentityHashMap())
                    val updatedAllFields = ArrayList<Any>(retainedAllFields.size + incomingClasses.size * 4)
                    updatedAllFields.addAll(retainedAllFields)

                    val newTrackedClassNames = HashSet<String>(incomingClasses.size)
                    val newCodeDefaults = HashMap<FieldKey, String>()

                    // 2. Register every newly hot-loaded @Configurable class (and optional $Companion)
                    for ((className, clazz) in incomingClasses) {
                        newTrackedClassNames.add(className)
                        registeredClassCount++
                        handles.newClassEntry(className)?.let { updatedClassEntries.add(it) }

                        val scanTargets = ArrayList<Class<*>>(2)
                        scanTargets.add(clazz)
                        val companionClass = tryLoadCompanion(ctx, className)
                        if (companionClass != null && companionClass !== clazz) {
                            scanTargets.add(companionClass)
                        }

                        for (targetClass in scanTargets) {
                            val effectiveClassName = if (targetClass.name.endsWith("\$Companion")) {
                                className
                            } else {
                                targetClass.name
                            }
                            val declaredFields = try {
                                targetClass.declaredFields
                            } catch (t: Throwable) {
                                logWarn("Failed to read declaredFields for Panels @Configurable ${targetClass.name}", t)
                                continue
                            }

                            for (field in declaredFields) {
                                try {
                                    if (!isPanelsConfigurableField(field, handles.ignoreConfigurableClass)) {
                                        continue
                                    }
                                    field.isAccessible = true

                                    val fieldKey = FieldKey(effectiveClassName, field.name)
                                    val scalarCodeDefault = if (isPreservableScalarType(field.type)) {
                                        readStaticFieldValue(field)
                                    } else {
                                        UNPRESERVABLE_SENTINEL
                                    }
                                    val newCodeDefaultFormatted = if (scalarCodeDefault !== UNPRESERVABLE_SENTINEL) {
                                        formatPanelsValue(scalarCodeDefault)
                                    } else {
                                        null
                                    }

                                    // Construct GenericField while the static field still holds its code default
                                    val genericField = handles.newGenericField(effectiveClassName, field)
                                    workingJvmFields.add(genericField)
                                    explicitlyCreatedFields.add(genericField)
                                    registeredFieldCount++

                                    val initialJson = handles.getToJsonType(genericField)
                                    if (newCodeDefaultFormatted != null) {
                                        newCodeDefaults[fieldKey] = newCodeDefaultFormatted
                                    } else if (initialJson != null) {
                                        handles.getJsonValue(initialJson)?.let { newCodeDefaults[fieldKey] = it }
                                    }

                                    // 3-way merge: preserve user's Panels UI tuning if code default is unchanged
                                    var currentJson = initialJson
                                    val prevSnapshot = previousLiveFields[fieldKey]
                                    if (prevSnapshot != null &&
                                        newCodeDefaultFormatted != null &&
                                        prevSnapshot.wasUserTuned &&
                                        prevSnapshot.codeDefaultFormatted == newCodeDefaultFormatted
                                    ) {
                                        val restored = coercePreservedValue(prevSnapshot, field.type)
                                        if (restored !== UNPRESERVABLE_SENTINEL) {
                                            field.set(null, restored)
                                            preservedFieldCount++
                                            currentJson = handles.getToJsonType(genericField)
                                        }
                                    }

                                    if (initialJson != null && !isExcludedJsonClass(handles.getJsonClassName(initialJson))) {
                                        val jsonCls = handles.getJsonClassName(initialJson) ?: effectiveClassName
                                        updatedInitialMap.getOrPut(jsonCls) { ArrayList() }.add(initialJson)
                                    }
                                    if (currentJson != null && !isExcludedJsonClass(handles.getJsonClassName(currentJson))) {
                                        updatedAllFields.add(currentJson)
                                    }
                                } catch (t: Throwable) {
                                    logWarn(
                                        "Failed to register Panels field ${targetClass.name}.${field.name}; skipping field",
                                        t,
                                    )
                                }
                            }
                        }
                    }

                    // 3. Collect ALL newly added GenericFields (including any self-referential ones
                    //    appended by ProcessValueKt) and ALL newly added fieldsMap UUID keys
                    val newTrackedJvmFields: MutableSet<Any> = Collections.newSetFromMap(IdentityHashMap())
                    for (i in jvmSizeBefore until workingJvmFields.size) {
                        val gf = workingJvmFields[i]
                        newTrackedJvmFields.add(gf)
                        if (gf !in explicitlyCreatedFields) {
                            val extraJson = runCatching { handles.getToJsonType(gf) }.getOrNull()
                            if (extraJson != null && !isExcludedJsonClass(handles.getJsonClassName(extraJson))) {
                                updatedAllFields.add(extraJson)
                                val jsonCls = handles.getJsonClassName(extraJson)
                                    ?: handles.getGenericFieldClassName(gf)
                                    ?: ""
                                if (jsonCls.isNotEmpty()) {
                                    updatedInitialMap.getOrPut(jsonCls) { ArrayList() }.add(extraJson)
                                }
                            }
                        }
                    }

                    val newTrackedMapKeys = HashSet<Any>()
                    for (key in workingFieldsMap.keys) {
                        if (key !in fieldsMapKeysBefore) {
                            newTrackedMapKeys.add(key)
                        }
                    }

                    // 4. Publish CME-safe final collections into Panels singletons
                    handles.setJvmFields(globalInstance, CopyOnWriteArrayList(workingJvmFields))
                    handles.setAllFields(pluginInstance, CopyOnWriteArrayList(updatedAllFields))
                    handles.setInitialAFieldsMap(pluginInstance, updatedInitialMap)
                    handles.setConfigurableClasses(pluginInstance, updatedClassEntries)

                    // 5. Swap tracked hot sets (zero retained references to evicted generation!)
                    trackedHotJvmFields.clear()
                    trackedHotJvmFields.addAll(newTrackedJvmFields)
                    trackedHotFieldsMapKeys.clear()
                    trackedHotFieldsMapKeys.addAll(newTrackedMapKeys)
                    trackedHotClassNames.clear()
                    trackedHotClassNames.addAll(newTrackedClassNames)
                    previousCodeDefaults.clear()
                    previousCodeDefaults.putAll(newCodeDefaults)

                    shouldBroadcast = true
                    initialSnapshotForBroadcast = copyInitialMap(updatedInitialMap)
                    currentSnapshotForBroadcast = handles.getAllFieldsMap(pluginInstance)
                }
            }

            // Broadcast asynchronously outside lock so network I/O never stalls hot-reload
            if (shouldBroadcast) {
                scheduleBroadcast(
                    handles = handles,
                    pluginInstance = pluginInstance,
                    initialMapSnapshot = initialSnapshotForBroadcast ?: emptyMap(),
                    currentMapSnapshot = currentSnapshotForBroadcast ?: emptyMap<String, Any>(),
                    refreshOpModeControl = true,
                )
            } else {
                scheduleOpModeControlRefreshOnly(handles)
            }

            val elapsed = elapsedMs(t0)
            val details = "classes=$registeredClassCount, fields=$registeredFieldCount, " +
                "evicted=$evictedFieldCount, preserved=$preservedFieldCount"
            DashboardRefreshResult(
                adapterName = name,
                refreshedCount = registeredClassCount,
                elapsedMs = elapsed,
                details = details,
            )
        } catch (t: Throwable) {
            logWarn("PanelsDashboardAdapter.onHotReload failed", t)
            DashboardRefreshResult(
                adapterName = name,
                refreshedCount = 0,
                elapsedMs = elapsedMs(t0),
                details = "error: ${t.message ?: t.javaClass.simpleName}",
            )
        }
    }

    override fun onClear(
        appContext: Context,
        parentClassLoader: ClassLoader,
        hotReloadPackages: List<String>,
    ) {
        try {
            val handles = resolveHandles(parentClassLoader)
                ?: runCatching { appContext.classLoader }.getOrNull()?.let { resolveHandles(it) }
                ?: return

            val pluginInstance = handles.getPluginInstance() ?: return
            val globalInstance = handles.getGlobalInstance() ?: return

            var shouldBroadcast = false
            var initialSnapshotForBroadcast: Map<String, List<Any>>? = null
            var currentSnapshotForBroadcast: Any? = null

            synchronized(lock) {
                // Never wipe base-APK configurables if nothing was ever hot-loaded
                if (!baseSnapshotCaptured &&
                    trackedHotJvmFields.isEmpty() &&
                    trackedHotFieldsMapKeys.isEmpty() &&
                    trackedHotClassNames.isEmpty()
                ) {
                    scheduleOpModeControlRefreshOnly(handles)
                    return
                }

                val normalizedPrefixes = normalizePrefixes(hotReloadPackages)

                // 1. Remove hot entries and preserve all non-hot (SDK/library) entries
                val currentJvmFields = handles.getJvmFields(globalInstance)
                val restoredJvmFields = ArrayList<Any>(currentJvmFields.size + baseJvmFieldsSnapshot.size)
                val seenJvmFields: MutableSet<Any> = Collections.newSetFromMap(IdentityHashMap())
                for (gf in currentJvmFields) {
                    if (!isHotJvmField(handles, gf, normalizedPrefixes, emptySet())) {
                        restoredJvmFields.add(gf)
                        seenJvmFields.add(gf)
                    }
                }
                for (baseGf in baseJvmFieldsSnapshot) {
                    if (seenJvmFields.add(baseGf)) {
                        restoredJvmFields.add(baseGf)
                    }
                }

                val currentFieldsMap = handles.getFieldsMap(globalInstance)
                val restoredFieldsMap = ConcurrentHashMap<Any, Any>(
                    currentFieldsMap.size + baseFieldsMapSnapshot.size
                )
                for ((k, v) in currentFieldsMap) {
                    if (k == null || v == null) continue
                    if (!isHotMyFieldEntry(handles, k, v, normalizedPrefixes, emptySet())) {
                        restoredFieldsMap[k] = v
                    }
                }
                for ((k, v) in baseFieldsMapSnapshot) {
                    restoredFieldsMap[k] = v
                }

                val currentPluginFieldsMap = handles.getPluginFieldsMap(pluginInstance)
                if (currentPluginFieldsMap != null &&
                    (currentPluginFieldsMap.isNotEmpty() || basePluginFieldsMapSnapshot.isNotEmpty())
                ) {
                    val restoredPluginMap = ConcurrentHashMap<Any, Any>(
                        currentPluginFieldsMap.size + basePluginFieldsMapSnapshot.size
                    )
                    for ((k, v) in currentPluginFieldsMap) {
                        if (k == null || v == null) continue
                        if (!isHotMyFieldEntry(handles, k, v, normalizedPrefixes, emptySet())) {
                            restoredPluginMap[k] = v
                        }
                    }
                    for ((k, v) in basePluginFieldsMapSnapshot) {
                        restoredPluginMap[k] = v
                    }
                    handles.setPluginFieldsMap(pluginInstance, restoredPluginMap)
                }

                val currentAllFields = handles.getAllFields(pluginInstance)
                val restoredAllFields = ArrayList<Any>(currentAllFields.size + baseAllFieldsSnapshot.size)
                for (jsonObj in currentAllFields) {
                    val clsName = normalizeClassName(handles.getJsonClassName(jsonObj))
                    if (!isHotClassName(clsName, normalizedPrefixes, emptySet())) {
                        restoredAllFields.add(jsonObj)
                    }
                }
                if (baseJvmFieldsSnapshot.isNotEmpty()) {
                    var serializedAny = false
                    for (baseGf in baseJvmFieldsSnapshot) {
                        val jsonObj = runCatching { handles.getToJsonType(baseGf) }.getOrNull()
                        if (jsonObj != null && !isExcludedJsonClass(handles.getJsonClassName(jsonObj))) {
                            restoredAllFields.add(jsonObj)
                            serializedAny = true
                        }
                    }
                    if (!serializedAny) {
                        restoredAllFields.addAll(baseAllFieldsSnapshot)
                    }
                } else {
                    restoredAllFields.addAll(baseAllFieldsSnapshot)
                }

                val currentInitialMap = handles.getInitialAFieldsMap(pluginInstance)
                val restoredInitialMap = TreeMap<String, MutableList<Any>>()
                for ((rawClsName, list) in currentInitialMap) {
                    val clsName = normalizeClassName(rawClsName)
                    if (!isHotClassName(clsName, normalizedPrefixes, emptySet())) {
                        restoredInitialMap[rawClsName] = ArrayList(list)
                    }
                }
                for ((rawClsName, list) in baseInitialFieldsMapSnapshot) {
                    restoredInitialMap[rawClsName] = ArrayList(list)
                }

                val currentClassEntries = handles.getConfigurableClasses(pluginInstance)
                val restoredClassEntries = ArrayList<Any>(
                    currentClassEntries.size + baseConfigurableClassesSnapshot.size
                )
                val seenClassNames = HashSet<String>()
                for (entry in currentClassEntries) {
                    val clsName = normalizeClassName(handles.getClassEntryName(entry))
                    if (!isHotClassName(clsName, normalizedPrefixes, emptySet())) {
                        restoredClassEntries.add(entry)
                        seenClassNames.add(clsName)
                    }
                }
                for (baseEntry in baseConfigurableClassesSnapshot) {
                    val clsName = normalizeClassName(handles.getClassEntryName(baseEntry))
                    if (seenClassNames.add(clsName)) {
                        restoredClassEntries.add(baseEntry)
                    }
                }

                // 2. Publish restored base-APK state
                handles.setJvmFields(globalInstance, CopyOnWriteArrayList(restoredJvmFields))
                handles.setFieldsMap(globalInstance, restoredFieldsMap)
                handles.setAllFields(pluginInstance, CopyOnWriteArrayList(restoredAllFields))
                handles.setInitialAFieldsMap(pluginInstance, restoredInitialMap)
                handles.setConfigurableClasses(pluginInstance, restoredClassEntries)

                val restoredClassCount = baseConfigurableClassesSnapshot.size
                val restoredFieldCount = baseJvmFieldsSnapshot.size

                // 3. Release all tracking & snapshot state so future reloads re-snapshot cleanly
                trackedHotJvmFields.clear()
                trackedHotFieldsMapKeys.clear()
                trackedHotClassNames.clear()
                previousCodeDefaults.clear()
                baseJvmFieldsSnapshot.clear()
                baseFieldsMapSnapshot.clear()
                basePluginFieldsMapSnapshot.clear()
                baseAllFieldsSnapshot.clear()
                baseInitialFieldsMapSnapshot.clear()
                baseConfigurableClassesSnapshot.clear()
                baseSnapshotCaptured = false

                shouldBroadcast = true
                initialSnapshotForBroadcast = copyInitialMap(restoredInitialMap)
                currentSnapshotForBroadcast = handles.getAllFieldsMap(pluginInstance)

                logInfo(
                    "Panels rollback restored $restoredClassCount base class(es), $restoredFieldCount field(s)"
                )
            }

            if (shouldBroadcast) {
                scheduleBroadcast(
                    handles = handles,
                    pluginInstance = pluginInstance,
                    initialMapSnapshot = initialSnapshotForBroadcast ?: emptyMap(),
                    currentMapSnapshot = currentSnapshotForBroadcast ?: emptyMap<String, Any>(),
                    refreshOpModeControl = true,
                )
            }
        } catch (t: Throwable) {
            logWarn("PanelsDashboardAdapter.onClear failed", t)
        }
    }

    private fun captureBaseSnapshotLocked(
        handles: PanelsHandles,
        normalizedPrefixes: List<String>,
        incomingClassNames: Set<String>,
        jvmFields: List<Any>,
        fieldsMap: Map<*, *>,
        pluginFieldsMap: Map<*, *>?,
        allFields: List<Any>,
        initialMap: Map<String, List<Any>>,
        classEntries: List<Any>,
    ) {
        baseJvmFieldsSnapshot.clear()
        baseFieldsMapSnapshot.clear()
        basePluginFieldsMapSnapshot.clear()
        baseAllFieldsSnapshot.clear()
        baseInitialFieldsMapSnapshot.clear()
        baseConfigurableClassesSnapshot.clear()

        for (gf in jvmFields) {
            if (isHotJvmField(handles, gf, normalizedPrefixes, incomingClassNames)) {
                baseJvmFieldsSnapshot.add(gf)
            }
        }
        for ((k, v) in fieldsMap) {
            if (k == null || v == null) continue
            if (isHotMyFieldEntry(handles, k, v, normalizedPrefixes, incomingClassNames)) {
                baseFieldsMapSnapshot[k] = v
            }
        }
        if (pluginFieldsMap != null) {
            for ((k, v) in pluginFieldsMap) {
                if (k == null || v == null) continue
                if (isHotMyFieldEntry(handles, k, v, normalizedPrefixes, incomingClassNames)) {
                    basePluginFieldsMapSnapshot[k] = v
                }
            }
        }
        for (jsonObj in allFields) {
            val clsName = normalizeClassName(handles.getJsonClassName(jsonObj))
            if (isHotClassName(clsName, normalizedPrefixes, incomingClassNames)) {
                baseAllFieldsSnapshot.add(jsonObj)
            }
        }
        for ((rawClsName, list) in initialMap) {
            val clsName = normalizeClassName(rawClsName)
            if (isHotClassName(clsName, normalizedPrefixes, incomingClassNames)) {
                baseInitialFieldsMapSnapshot[rawClsName] = ArrayList(list)
            }
        }
        for (entry in classEntries) {
            val clsName = normalizeClassName(handles.getClassEntryName(entry))
            if (isHotClassName(clsName, normalizedPrefixes, incomingClassNames)) {
                baseConfigurableClassesSnapshot.add(entry)
            }
        }
        baseSnapshotCaptured = true
    }

    private fun capturePreviousLiveValuesLocked(
        handles: PanelsHandles,
        jvmFields: List<Any>,
        initialMap: Map<String, List<Any>>,
        normalizedPrefixes: List<String>,
        incomingClassNames: Set<String>,
    ): Map<FieldKey, PreviousFieldSnapshot> {
        if (jvmFields.isEmpty()) return emptyMap()

        // Fallback initial defaults from Panels' initialAFieldsMap (needed on very first hot-reload)
        val panelsInitialDefaults = HashMap<FieldKey, String>()
        for ((rawClsName, jsonList) in initialMap) {
            val clsName = normalizeClassName(rawClsName)
            if (!isHotClassName(clsName, normalizedPrefixes, incomingClassNames)) continue
            for (jsonObj in jsonList) {
                val fieldName = handles.getJsonFieldName(jsonObj) ?: continue
                val valueStr = handles.getJsonValue(jsonObj) ?: continue
                panelsInitialDefaults[FieldKey(clsName, fieldName)] = valueStr
            }
        }

        val result = HashMap<FieldKey, PreviousFieldSnapshot>()
        for (gf in jvmFields) {
            if (!isHotJvmField(handles, gf, normalizedPrefixes, incomingClassNames)) continue
            val field = handles.getGenericFieldReference(gf) ?: continue
            if (!isPreservableScalarType(field.type)) continue
            val clsName = normalizeClassName(
                handles.getGenericFieldClassName(gf) ?: field.declaringClass.name
            )
            val key = FieldKey(clsName, field.name)
            val liveValue = readStaticFieldValue(field)
            if (liveValue === UNPRESERVABLE_SENTINEL) continue
            val liveFormatted = formatPanelsValue(liveValue)
            val codeDefaultFormatted = previousCodeDefaults[key] ?: panelsInitialDefaults[key]
            val wasTuned = codeDefaultFormatted != null && liveFormatted != codeDefaultFormatted

            val isEnum = field.type.isEnum
            val enumName = if (isEnum && liveValue is Enum<*>) liveValue.name else null
            val safeLiveValue = if (isEnum) null else liveValue

            result[key] = PreviousFieldSnapshot(
                typeName = canonicalTypeKey(field.type),
                isEnum = isEnum,
                enumName = enumName,
                scalarValue = safeLiveValue,
                codeDefaultFormatted = codeDefaultFormatted,
                wasUserTuned = wasTuned,
            )
        }
        return result
    }

    private fun isConfigurablesPluginReady(
        handles: PanelsHandles,
        pluginInstance: Any,
        globalInstance: Any,
    ): Boolean {
        val registered = handles.getWasRegistered(pluginInstance)
        if (handles.hasPanelsHostClass && registered != null) {
            return registered
        }
        if (registered != false) return true
        // Fallback only when com.bylazar.panels.Panels host class is absent (e.g. minimal custom setup)
        return handles.getJvmFields(globalInstance).isNotEmpty() ||
            handles.getAllFields(pluginInstance).isNotEmpty() ||
            handles.getConfigurableClasses(pluginInstance).isNotEmpty()
    }

    private fun isHotJvmField(
        handles: PanelsHandles,
        genericField: Any,
        normalizedPrefixes: List<String>,
        incomingClassNames: Set<String>,
    ): Boolean {
        if (genericField in trackedHotJvmFields) return true
        val clsName = normalizeClassName(handles.getGenericFieldClassName(genericField))
        if (isHotClassName(clsName, normalizedPrefixes, incomingClassNames)) return true
        val ref = handles.getGenericFieldReference(genericField)
        if (ref != null && isHotClassName(ref.declaringClass.name, normalizedPrefixes, incomingClassNames)) {
            return true
        }
        return false
    }

    private fun isHotMyFieldEntry(
        handles: PanelsHandles,
        key: Any,
        myField: Any,
        normalizedPrefixes: List<String>,
        incomingClassNames: Set<String>,
    ): Boolean {
        if (key in trackedHotFieldsMapKeys) return true
        var current: Any? = myField
        var depth = 0
        while (current != null && depth < MAX_PARENT_FIELD_DEPTH) {
            val clsName = normalizeClassName(handles.getMyFieldClassName(current))
            if (isHotClassName(clsName, normalizedPrefixes, incomingClassNames)) return true
            val ref = handles.getMyFieldRef(current)
            if (ref != null && isHotClassName(ref.declaringClass.name, normalizedPrefixes, incomingClassNames)) {
                return true
            }
            val type = handles.getMyFieldType(current)
            if (type != null && isHotClassName(type.name, normalizedPrefixes, incomingClassNames)) {
                return true
            }
            current = handles.getMyFieldParent(current)
            depth++
        }
        return false
    }

    private fun isHotClassName(
        className: String,
        normalizedPrefixes: List<String>,
        incomingClassNames: Set<String>,
    ): Boolean {
        if (className.isEmpty()) return false
        if (className in trackedHotClassNames || className in incomingClassNames) return true
        for (i in normalizedPrefixes.indices) {
            if (className.startsWith(normalizedPrefixes[i])) return true
        }
        return false
    }

    private fun scheduleBroadcast(
        handles: PanelsHandles,
        pluginInstance: Any,
        initialMapSnapshot: Map<String, List<Any>>,
        currentMapSnapshot: Any,
        refreshOpModeControl: Boolean,
    ) {
        val epoch = broadcastEpoch.incrementAndGet()
        broadcastExecutor.execute {
            if (broadcastEpoch.get() != epoch) return@execute
            try {
                if (canBroadcastConfigurables(handles)) {
                    handles.send(pluginInstance, MSG_INITIAL_CONFIGURABLES, initialMapSnapshot)
                    handles.send(pluginInstance, MSG_CONFIGURABLES, currentMapSnapshot)
                }
            } catch (t: Throwable) {
                logWarn("Panels WebSocket broadcast failed (non-fatal)", t)
            }
            if (refreshOpModeControl && broadcastEpoch.get() == epoch) {
                refreshOpModeControlSafe(handles)
            }
        }
    }

    private fun scheduleOpModeControlRefreshOnly(handles: PanelsHandles) {
        if (handles.opModeControlPluginInstance == null || handles.fetcherRoutineCtor == null) return
        val epoch = broadcastEpoch.incrementAndGet()
        broadcastExecutor.execute {
            if (broadcastEpoch.get() != epoch) return@execute
            refreshOpModeControlSafe(handles)
        }
    }

    private fun canBroadcastConfigurables(handles: PanelsHandles): Boolean {
        // If com.bylazar.panels.Panels is not present (e.g. minimal mock), allow Plugin.send() directly
        if (!handles.hasPanelsHostClass) return true
        val socket = handles.getPanelsSocket() ?: return false
        val clients = handles.getSocketClients(socket) ?: return true
        return clients.isNotEmpty()
    }

    private fun refreshOpModeControlSafe(handles: PanelsHandles) {
        try {
            val opModePlugin = handles.opModeControlPluginInstance ?: return
            val fetcherCtor = handles.fetcherRoutineCtor ?: return
            if (handles.getWasRegistered(opModePlugin) == false) return
            val managerRef = handles.getOpModeControlManagerRef() ?: return
            if (managerRef.get() == null) return
            if (handles.hasPanelsHostClass && handles.getPanelsSocket() == null) return
            val runnable = fetcherCtor.newInstance() as? Runnable ?: return
            runnable.run()
        } catch (t: Throwable) {
            logWarn("Panels OpModeControl refresh failed (non-fatal)", t)
        }
    }

    private fun tryLoadCompanion(ctx: DashboardRefreshContext, className: String): Class<*>? {
        val companionName = "$className\$Companion"
        ctx.loadedClassesByName[companionName]?.let { return it }
        return try {
            ctx.classLoader.loadClass(companionName)
        } catch (_: Throwable) {
            null
        }
    }

    private fun isIgnoredClass(clazz: Class<*>, ignoreAnnotation: Class<out Annotation>?): Boolean {
        if (ignoreAnnotation != null) {
            if (runCatching { clazz.isAnnotationPresent(ignoreAnnotation) }.getOrDefault(false)) {
                return true
            }
        }
        return runCatching {
            clazz.annotations.any { it.annotationClass.java.name == IGNORE_CONFIGURABLE_CLASS }
        }.getOrDefault(false)
    }

    private fun isPanelsConfigurableField(
        field: Field,
        ignoreAnnotation: Class<out Annotation>?,
    ): Boolean {
        val mods = field.modifiers
        if (Modifier.isFinal(mods) || !Modifier.isStatic(mods) || field.isSynthetic) {
            return false
        }
        if (ignoreAnnotation != null) {
            if (runCatching { field.isAnnotationPresent(ignoreAnnotation) }.getOrDefault(false)) {
                return false
            }
        }
        return runCatching {
            field.annotations.none { it.annotationClass.java.name == IGNORE_CONFIGURABLE_CLASS }
        }.getOrDefault(true)
    }

    private fun resolveHandles(classLoader: ClassLoader): PanelsHandles? {
        val pluginClass = try {
            Class.forName(CONFIGURABLES_PLUGIN_CLASS, false, classLoader)
        } catch (_: Throwable) {
            return null
        }

        val existing = cachedHandles
        if (existing != null && existing.pluginClass === pluginClass) {
            return existing
        }

        return synchronized(lock) {
            val recheck = cachedHandles
            if (recheck != null && recheck.pluginClass === pluginClass) {
                return@synchronized recheck
            }
            val built = try {
                PanelsHandles.resolve(pluginClass, classLoader)
            } catch (t: Throwable) {
                logWarn("Failed to resolve Panels reflection handles", t)
                null
            }
            if (built != null) {
                cachedHandles = built
            }
            built
        }
    }

    private data class FieldKey(
        val className: String,
        val fieldName: String,
    )

    private data class PreviousFieldSnapshot(
        val typeName: String,
        val isEnum: Boolean,
        val enumName: String?,
        val scalarValue: Any?,
        val codeDefaultFormatted: String?,
        val wasUserTuned: Boolean,
    )

    private class PanelsHandles(
        val pluginClass: Class<*>,
        private val pluginInstanceField: Field,
        private val getConfigurableClassesMethod: Method,
        private val setConfigurableClassesMethod: Method,
        private val getAllFieldsMethod: Method,
        private val setAllFieldsMethod: Method,
        private val getAllFieldsMapMethod: Method,
        private val getInitialAFieldsMapMethod: Method,
        private val setInitialAFieldsMapMethod: Method,
        private val getPluginFieldsMapMethod: Method?,
        private val setPluginFieldsMapMethod: Method?,
        private val getWasRegisteredMethod: Method?,
        private val sendMethod: Method?,
        private val globalInstanceField: Field,
        private val getJvmFieldsMethod: Method,
        private val setJvmFieldsMethod: Method,
        private val getGlobalFieldsMapMethod: Method,
        private val setGlobalFieldsMapMethod: Method,
        private val genericFieldCtor: Constructor<*>,
        private val genericFieldGetClassNameMethod: Method,
        private val genericFieldGetReferenceMethod: Method,
        private val genericFieldGetToJsonTypeMethod: Method,
        private val jsonGetClassNameMethod: Method,
        private val jsonGetFieldNameMethod: Method?,
        private val jsonGetValueMethod: Method?,
        private val myFieldGetClassNameMethod: Method?,
        private val myFieldGetRefMethod: Method?,
        private val myFieldGetTypeMethod: Method?,
        private val myFieldGetParentFieldMethod: Method?,
        val ignoreConfigurableClass: Class<out Annotation>?,
        private val classEntryCtor: Constructor<*>?,
        private val classEntryGetClassNameMethod: Method?,
        val hasPanelsHostClass: Boolean,
        private val panelsSocketField: Field?,
        private val socketGetClientsMethod: Method?,
        val opModeControlPluginInstance: Any?,
        private val opModeControlManagerRefField: Field?,
        val fetcherRoutineCtor: Constructor<*>?,
    ) {
        fun getPluginInstance(): Any? = pluginInstanceField.get(null)
        fun getGlobalInstance(): Any? = globalInstanceField.get(null)

        fun getWasRegistered(plugin: Any): Boolean? =
            getWasRegisteredMethod?.invoke(plugin) as? Boolean

        @Suppress("UNCHECKED_CAST")
        fun getJvmFields(global: Any): List<Any> =
            (getJvmFieldsMethod.invoke(global) as? List<Any>) ?: emptyList()

        fun setJvmFields(global: Any, list: List<Any>) {
            setJvmFieldsMethod.invoke(global, list)
        }

        fun getFieldsMap(global: Any): Map<*, *> =
            (getGlobalFieldsMapMethod.invoke(global) as? Map<*, *>) ?: emptyMap<Any, Any>()

        fun setFieldsMap(global: Any, map: Map<*, *>) {
            setGlobalFieldsMapMethod.invoke(global, map)
        }

        fun getPluginFieldsMap(plugin: Any): Map<*, *>? =
            getPluginFieldsMapMethod?.invoke(plugin) as? Map<*, *>

        fun setPluginFieldsMap(plugin: Any, map: Map<*, *>) {
            setPluginFieldsMapMethod?.invoke(plugin, map)
        }

        @Suppress("UNCHECKED_CAST")
        fun getAllFields(plugin: Any): List<Any> =
            (getAllFieldsMethod.invoke(plugin) as? List<Any>) ?: emptyList()

        fun setAllFields(plugin: Any, list: List<Any>) {
            setAllFieldsMethod.invoke(plugin, list)
        }

        fun getAllFieldsMap(plugin: Any): Any =
            getAllFieldsMapMethod.invoke(plugin) ?: emptyMap<String, List<Any>>()

        @Suppress("UNCHECKED_CAST")
        fun getInitialAFieldsMap(plugin: Any): Map<String, List<Any>> =
            (getInitialAFieldsMapMethod.invoke(plugin) as? Map<String, List<Any>>) ?: emptyMap()

        fun setInitialAFieldsMap(plugin: Any, map: Map<String, List<Any>>) {
            setInitialAFieldsMapMethod.invoke(plugin, map)
        }

        @Suppress("UNCHECKED_CAST")
        fun getConfigurableClasses(plugin: Any): List<Any> =
            (getConfigurableClassesMethod.invoke(plugin) as? List<Any>) ?: emptyList()

        fun setConfigurableClasses(plugin: Any, list: List<Any>) {
            setConfigurableClassesMethod.invoke(plugin, list)
        }

        fun newGenericField(className: String, field: Field): Any =
            genericFieldCtor.newInstance(className, field)

        fun getGenericFieldClassName(genericField: Any): String? =
            genericFieldGetClassNameMethod.invoke(genericField) as? String

        fun getGenericFieldReference(genericField: Any): Field? =
            genericFieldGetReferenceMethod.invoke(genericField) as? Field

        fun getToJsonType(genericField: Any): Any? =
            genericFieldGetToJsonTypeMethod.invoke(genericField)

        fun getJsonClassName(json: Any): String? =
            jsonGetClassNameMethod.invoke(json) as? String

        fun getJsonFieldName(json: Any): String? =
            jsonGetFieldNameMethod?.invoke(json) as? String

        fun getJsonValue(json: Any): String? =
            jsonGetValueMethod?.invoke(json) as? String

        fun getMyFieldClassName(myField: Any): String? =
            myFieldGetClassNameMethod?.invoke(myField) as? String

        fun getMyFieldRef(myField: Any): Field? =
            myFieldGetRefMethod?.invoke(myField) as? Field

        fun getMyFieldType(myField: Any): Class<*>? =
            myFieldGetTypeMethod?.invoke(myField) as? Class<*>

        fun getMyFieldParent(myField: Any): Any? =
            myFieldGetParentFieldMethod?.invoke(myField)

        fun newClassEntry(className: String): Any? =
            classEntryCtor?.newInstance(className)

        fun getClassEntryName(entry: Any): String? =
            classEntryGetClassNameMethod?.invoke(entry) as? String

        fun send(plugin: Any, type: String, data: Any) {
            sendMethod?.invoke(plugin, type, data)
        }

        fun getPanelsSocket(): Any? =
            runCatching { panelsSocketField?.get(null) }.getOrNull()

        fun getSocketClients(socket: Any): Collection<*>? =
            runCatching { socketGetClientsMethod?.invoke(socket) as? Collection<*> }.getOrNull()

        fun getOpModeControlManagerRef(): java.lang.ref.WeakReference<*>? =
            runCatching { opModeControlManagerRefField?.get(null) as? java.lang.ref.WeakReference<*> }.getOrNull()

        companion object {
            fun resolve(pluginClass: Class<*>, classLoader: ClassLoader): PanelsHandles {
                val cl = pluginClass.classLoader ?: classLoader
                val globalClass = Class.forName(GLOBAL_CONFIGURABLES_CLASS, true, cl)
                val genericFieldClass = Class.forName(GENERIC_FIELD_CLASS, true, cl)
                val genericTypeJsonClass = Class.forName(GENERIC_TYPE_JSON_CLASS, true, cl)
                val myFieldClass = runCatching { Class.forName(MY_FIELD_CLASS, false, cl) }.getOrNull()
                @Suppress("UNCHECKED_CAST")
                val ignoreAnnotation = runCatching {
                    Class.forName(IGNORE_CONFIGURABLE_CLASS, false, cl) as? Class<out Annotation>
                }.getOrNull()
                val classEntryClass = runCatching { Class.forName(CLASS_ENTRY_CLASS, false, cl) }.getOrNull()

                val pluginInstanceField = pluginClass.getField("INSTANCE")
                val globalInstanceField = globalClass.getField("INSTANCE")

                // Optional host Panels & Socket classes (used to guard broadcast when socket uninitialized)
                val panelsClass = runCatching { Class.forName(PANELS_CLASS, false, cl) }.getOrNull()
                val panelsSocketField = panelsClass?.let { cls ->
                    runCatching { cls.getDeclaredField("socket").apply { isAccessible = true } }.getOrNull()
                }
                val socketGetClientsMethod = runCatching {
                    Class.forName(PANELS_SOCKET_CLASS, false, cl).getMethod("getClients")
                }.getOrNull()

                // Optional Panels OpModeControl plugin (refreshes OpMode list in Panels UI)
                val opModeControlClass = runCatching {
                    Class.forName(OPMODE_CONTROL_PLUGIN_CLASS, false, cl)
                }.getOrNull()
                val opModeControlInstance = opModeControlClass?.let { cls ->
                    runCatching { cls.getField("INSTANCE").get(null) }.getOrNull()
                }
                val opModeControlManagerRefField = opModeControlClass?.let { cls ->
                    runCatching { cls.getDeclaredField("opModeManagerRef").apply { isAccessible = true } }.getOrNull()
                }
                val fetcherRoutineCtor = runCatching {
                    Class.forName(OPMODE_CONTROL_FETCHER_CLASS, false, cl)
                        .getDeclaredConstructor()
                        .apply { isAccessible = true }
                }.getOrNull()

                return PanelsHandles(
                    pluginClass = pluginClass,
                    pluginInstanceField = pluginInstanceField,
                    getConfigurableClassesMethod = pluginClass.getMethod("getConfigurableClasses"),
                    setConfigurableClassesMethod = pluginClass.getMethod("setConfigurableClasses", List::class.java),
                    getAllFieldsMethod = pluginClass.getMethod("getAllFields"),
                    setAllFieldsMethod = pluginClass.getMethod("setAllFields", List::class.java),
                    getAllFieldsMapMethod = pluginClass.getMethod("getAllFieldsMap"),
                    getInitialAFieldsMapMethod = pluginClass.getMethod("getInitialAFieldsMap"),
                    setInitialAFieldsMapMethod = pluginClass.getMethod("setInitialAFieldsMap", Map::class.java),
                    getPluginFieldsMapMethod = runCatching { pluginClass.getMethod("getFieldsMap") }.getOrNull(),
                    setPluginFieldsMapMethod = runCatching {
                        pluginClass.getMethod("setFieldsMap", Map::class.java)
                    }.getOrNull(),
                    getWasRegisteredMethod = runCatching { pluginClass.getMethod("getWasRegistered") }.getOrNull(),
                    sendMethod = runCatching {
                        pluginClass.getMethod("send", String::class.java, Any::class.java)
                    }.getOrNull(),
                    globalInstanceField = globalInstanceField,
                    getJvmFieldsMethod = globalClass.getMethod("getJvmFields"),
                    setJvmFieldsMethod = globalClass.getMethod("setJvmFields", List::class.java),
                    getGlobalFieldsMapMethod = globalClass.getMethod("getFieldsMap"),
                    setGlobalFieldsMapMethod = globalClass.getMethod("setFieldsMap", Map::class.java),
                    genericFieldCtor = genericFieldClass.getConstructor(String::class.java, Field::class.java),
                    genericFieldGetClassNameMethod = genericFieldClass.getMethod("getClassName"),
                    genericFieldGetReferenceMethod = genericFieldClass.getMethod("getReference"),
                    genericFieldGetToJsonTypeMethod = genericFieldClass.getMethod("getToJsonType"),
                    jsonGetClassNameMethod = genericTypeJsonClass.getMethod("getClassName"),
                    jsonGetFieldNameMethod = runCatching { genericTypeJsonClass.getMethod("getFieldName") }.getOrNull(),
                    jsonGetValueMethod = runCatching { genericTypeJsonClass.getMethod("getValue") }.getOrNull(),
                    myFieldGetClassNameMethod = myFieldClass?.let {
                        runCatching { it.getMethod("getClassName") }.getOrNull()
                    },
                    myFieldGetRefMethod = myFieldClass?.let {
                        runCatching { it.getMethod("getRef") }.getOrNull()
                    },
                    myFieldGetTypeMethod = myFieldClass?.let {
                        runCatching { it.getMethod("getType") }.getOrNull()
                    },
                    myFieldGetParentFieldMethod = myFieldClass?.let {
                        runCatching { it.getMethod("getParentField") }.getOrNull()
                    },
                    ignoreConfigurableClass = ignoreAnnotation,
                    classEntryCtor = classEntryClass?.let {
                        runCatching { it.getConstructor(String::class.java) }.getOrNull()
                    },
                    classEntryGetClassNameMethod = classEntryClass?.let {
                        runCatching { it.getMethod("getClassName") }.getOrNull()
                    },
                    hasPanelsHostClass = panelsClass != null,
                    panelsSocketField = panelsSocketField,
                    socketGetClientsMethod = socketGetClientsMethod,
                    opModeControlPluginInstance = opModeControlInstance,
                    opModeControlManagerRefField = opModeControlManagerRefField,
                    fetcherRoutineCtor = fetcherRoutineCtor,
                )
            }
        }
    }

    companion object {
        private const val TAG = "FlashFTC:Panels"
        internal const val ADAPTER_NAME = "Panels"

        internal const val CONFIGURABLE_ANNOTATION_CLASS =
            "com.bylazar.configurables.annotations.Configurable"
        internal const val IGNORE_CONFIGURABLE_CLASS =
            "com.bylazar.configurables.annotations.IgnoreConfigurable"
        internal const val CONFIGURABLES_PLUGIN_CLASS =
            "com.bylazar.configurables.Plugin"
        internal const val GLOBAL_CONFIGURABLES_CLASS =
            "com.bylazar.configurables.GlobalConfigurables"
        internal const val GENERIC_FIELD_CLASS =
            "com.bylazar.configurables.variables.generics.GenericField"
        internal const val GENERIC_TYPE_JSON_CLASS =
            "com.bylazar.configurables.GenericTypeJson"
        internal const val MY_FIELD_CLASS =
            "com.bylazar.configurables.variables.MyField"
        internal const val CLASS_ENTRY_CLASS =
            "com.bylazar.panels.reflection.ClassFinder\$ClassEntry"
        internal const val PANELS_CLASS =
            "com.bylazar.panels.Panels"
        internal const val PANELS_SOCKET_CLASS =
            "com.bylazar.panels.server.Socket"
        internal const val OPMODE_CONTROL_PLUGIN_CLASS =
            "com.bylazar.opmodecontrol.Plugin"
        internal const val OPMODE_CONTROL_FETCHER_CLASS =
            "com.bylazar.opmodecontrol.Plugin\$FetcherRoutine"

        private const val MSG_INITIAL_CONFIGURABLES = "initialConfigurables"
        private const val MSG_CONFIGURABLES = "configurables"
        private const val EXCLUDED_CLASSLOADER_NAME = "class java.lang.ClassLoader"
        private const val EXCLUDED_UNSAFE_NAME = "class sun.misc.Unsafe"
        private const val MAX_PARENT_FIELD_DEPTH = 64

        private val UNPRESERVABLE_SENTINEL = Any()

        private val defaultBroadcastExecutor: Executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "FlashFTC-PanelsBroadcast").apply { isDaemon = true }
        }

        internal fun normalizePrefixes(hotReloadPackages: List<String>): List<String> =
            hotReloadPackages
                .map { it.trim().removeSuffix(".") }
                .filter { it.isNotEmpty() }
                .map { "$it." }

        internal fun normalizeClassName(raw: String?): String {
            if (raw.isNullOrEmpty()) return ""
            return when {
                raw.startsWith("class ") -> raw.substring(6)
                raw.startsWith("interface ") -> raw.substring(10)
                else -> raw
            }
        }

        internal fun isExcludedJsonClass(rawClassName: String?): Boolean =
            rawClassName == EXCLUDED_CLASSLOADER_NAME || rawClassName == EXCLUDED_UNSAFE_NAME

        internal fun formatPanelsValue(value: Any?): String {
            return when (value) {
                is Float, is Double -> {
                    String.format(Locale.US, "%.10f", value)
                        .trimEnd('0')
                        .trimEnd('.')
                }
                else -> value.toString()
            }
        }

        private fun isPreservableScalarType(type: Class<*>): Boolean =
            type.isPrimitive ||
                type == Boolean::class.javaObjectType ||
                type == Byte::class.javaObjectType ||
                type == Short::class.javaObjectType ||
                type == Char::class.javaObjectType ||
                type == Int::class.javaObjectType ||
                type == Long::class.javaObjectType ||
                type == Float::class.javaObjectType ||
                type == Double::class.javaObjectType ||
                type == String::class.java ||
                type.isEnum

        private fun canonicalTypeKey(type: Class<*>): String = when (type) {
            Boolean::class.javaPrimitiveType, Boolean::class.javaObjectType -> "boolean"
            Byte::class.javaPrimitiveType, Byte::class.javaObjectType -> "byte"
            Short::class.javaPrimitiveType, Short::class.javaObjectType -> "short"
            Char::class.javaPrimitiveType, Char::class.javaObjectType -> "char"
            Int::class.javaPrimitiveType, Int::class.javaObjectType -> "int"
            Long::class.javaPrimitiveType, Long::class.javaObjectType -> "long"
            Float::class.javaPrimitiveType, Float::class.javaObjectType -> "float"
            Double::class.javaPrimitiveType, Double::class.javaObjectType -> "double"
            else -> type.name
        }

        private fun readStaticFieldValue(field: Field): Any? {
            return try {
                field.isAccessible = true
                field.get(null)
            } catch (_: Throwable) {
                UNPRESERVABLE_SENTINEL
            }
        }

        private fun coercePreservedValue(
            snapshot: PreviousFieldSnapshot,
            targetType: Class<*>,
        ): Any? {
            if (canonicalTypeKey(targetType) != snapshot.typeName) {
                return UNPRESERVABLE_SENTINEL
            }
            if (snapshot.isEnum) {
                val targetName = snapshot.enumName ?: return null
                val constants = targetType.enumConstants ?: return UNPRESERVABLE_SENTINEL
                return constants.firstOrNull { (it as? Enum<*>)?.name == targetName }
                    ?: UNPRESERVABLE_SENTINEL
            }
            val value = snapshot.scalarValue
            if (value == null && targetType.isPrimitive) {
                return UNPRESERVABLE_SENTINEL
            }
            return value
        }

        private fun copyInitialMap(
            source: Map<String, List<Any>>,
        ): Map<String, List<Any>> {
            val copy = TreeMap<String, List<Any>>()
            for ((k, v) in source) {
                copy[k] = ArrayList(v)
            }
            return copy
        }

        private fun elapsedMs(startNs: Long): Long =
            ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
    }
}
