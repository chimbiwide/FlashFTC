package com.flashftc.runtime

import android.content.Context
import com.flashftc.annotations.OnAfterHotReload
import com.flashftc.annotations.OnBeforeHotReload
import com.flashftc.protocol.FlashManifest
import com.qualcomm.robotcore.eventloop.opmode.Autonomous
import com.qualcomm.robotcore.eventloop.opmode.Disabled
import com.qualcomm.robotcore.eventloop.opmode.OpMode
import com.qualcomm.robotcore.eventloop.opmode.OpModeManager
import com.qualcomm.robotcore.eventloop.opmode.OpModeRegistrar
import com.qualcomm.robotcore.eventloop.opmode.TeleOp
import com.qualcomm.robotcore.util.RobotLog
import org.firstinspires.ftc.robotcore.internal.opmode.OpModeMeta
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal data class LoadedClassEntry(
    val className: String,
    val loadedClass: Class<*>? = null,
    val loadWarning: String? = null,
    val loadError: Throwable? = null,
)

internal data class DiscoveredOpMode(
    val meta: OpModeMeta,
    val opModeClass: Class<out OpMode>,
)

internal data class HookMethod(
    val declaringClass: Class<*>,
    val method: Method,
    val instance: Any?,
)

internal data class ScanResult(
    val opModes: List<DiscoveredOpMode>,
    val registrarMethods: List<Method>,
    val beforeReloadHooks: List<HookMethod>,
    val afterReloadHooks: List<HookMethod>,
    val hardwareConfigClasses: List<Class<*>>,
    val warnings: List<String>,
    val inspectedClassCount: Int = 0,
    val loadedClassesByName: Map<String, Class<*>> = emptyMap(),
    val panelsClasses: List<Class<*>> = emptyList(),
    val pedroTunerClasses: List<Class<*>> = emptyList(),
    val ftcDashboardClasses: List<Class<*>> = emptyList(),
)

/**
 * Scans classes in a [LoadedGeneration] to discover FTC OpModes (`@TeleOp`, `@Autonomous`),
 * `@OpModeRegistrar` methods, FlashFTC lifecycle hooks (`@OnBeforeHotReload`, `@OnAfterHotReload`),
 * and custom hardware configuration classes.
 *
 * When `manifest.preIndexed == true`, ONLY the union of pre-indexed class names from the build-time
 * ASM pass is loaded (~12 classes instead of 150+), and each class only runs the reflection checks
 * for its indexed categories—eliminating `declaredMethods` and `@kotlin.Metadata` reflection over
 * all non-matching classes.
 */
internal object ClassScanner {
    private const val TAG = "FlashFTC:Scanner"
    internal const val PARALLEL_LOAD_THRESHOLD = 4
    internal const val LOADER_THREAD_COUNT = 4

    internal const val PANELS_CONFIGURABLE_ANNOTATION =
        "com.bylazar.configurables.annotations.Configurable"
    internal const val PANELS_IGNORE_ANNOTATION =
        "com.bylazar.configurables.annotations.IgnoreConfigurable"
    internal const val PEDRO_TUNER_ANNOTATION =
        "com.pedropathing.tuning.autotune.Tuner"
    internal const val FTC_DASHBOARD_CONFIG_ANNOTATION =
        "com.acmerobotics.dashboard.config.Config"
    internal const val DISABLED_ANNOTATION =
        "com.qualcomm.robotcore.eventloop.opmode.Disabled"

    private val loaderThreadCounter = AtomicInteger(1)
    private val loaderPool: ThreadPoolExecutor = ThreadPoolExecutor(
        LOADER_THREAD_COUNT,
        LOADER_THREAD_COUNT,
        120L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
        ThreadFactory { r ->
            Thread(r, "FlashFTC-Loader-${loaderThreadCounter.getAndIncrement()}").apply {
                isDaemon = true
            }
        },
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    private val HARDWARE_ANNOTATION_NAMES = setOf(
        "com.qualcomm.robotcore.hardware.configuration.annotations.I2cDeviceType",
        "com.qualcomm.robotcore.hardware.configuration.annotations.MotorType",
        "com.qualcomm.robotcore.hardware.configuration.annotations.ServoType",
        "com.qualcomm.robotcore.hardware.configuration.annotations.AnalogSensorType",
        "com.qualcomm.robotcore.hardware.configuration.annotations.DigitalIoDeviceType",
        "com.qualcomm.robotcore.hardware.configuration.annotations.DeviceProperties",
        "com.qualcomm.robotcore.hardware.configuration.annotations.DevicesProperties",
    )

    private val isFtcSdkAvailable: Boolean by lazy {
        runCatching {
            Class.forName(
                "com.qualcomm.robotcore.eventloop.opmode.OpMode",
                false,
                ClassScanner::class.java.classLoader,
            )
        }.isSuccess
    }

    private val hardwareAnnotationClasses: Array<Class<out Annotation>> by lazy {
        HARDWARE_ANNOTATION_NAMES.mapNotNull { name ->
            runCatching {
                @Suppress("UNCHECKED_CAST")
                Class.forName(name) as Class<out Annotation>
            }.getOrNull()
        }.toTypedArray()
    }

    fun scan(generation: LoadedGeneration): ScanResult {
        val manifest = generation.manifest
        return if (manifest.preIndexed) {
            scanPreIndexed(manifest, generation.classLoader)
        } else {
            scanAllClasses(generation.classNames, generation.classLoader)
        }
    }

    /**
     * Determines whether a DEX class name can be safely skipped during a non-pre-indexed fallback
     * scan (e.g. raw CLI deploy without manifest).
     *
     * Skips D8 synthetic lambdas, Kotlin companion/WhenMappings/DefaultImpls/inline-lambda classes,
     * anonymous numeric inner classes (`Foo$1`), and Android `R`/`BuildConfig` classes, while
     * preserving named static inner classes (`Outer$InnerOpMode`, `Outer$InnerHookObject`).
     */
    internal fun shouldSkipInFallbackScan(className: String): Boolean {
        if (className.endsWith(".R") || className.contains(".R$") || className.endsWith(".BuildConfig")) {
            return true
        }
        val firstDollar = className.indexOf('$')
        if (firstDollar < 0) return false

        if (className.contains("\$\$ExternalSyntheticLambda") ||
            className.contains("\$\$Lambda\$") ||
            className.contains("\$-CC") ||
            className.contains("\$inlined\$") ||
            className.endsWith("\$Companion") ||
            className.endsWith("\$WhenMappings") ||
            className.endsWith("\$DefaultImpls")
        ) {
            return true
        }

        // Anonymous inner classes end with $<digits> (e.g. Foo$1, Foo$bar$2)
        val lastDollar = className.lastIndexOf('$')
        if (lastDollar >= 0 && lastDollar + 1 < className.length) {
            var allDigits = true
            for (i in (lastDollar + 1) until className.length) {
                val c = className[i]
                if (c !in '0'..'9') {
                    allDigits = false
                    break
                }
            }
            if (allDigits) return true
        }

        return false
    }

    /**
     * Collects the deduplicated ordered union of pre-indexed candidate class names from [manifest].
     */
    internal fun collectPreIndexedCandidates(manifest: FlashManifest): List<String> {
        val hasExtras = manifest.registrarClasses.isNotEmpty() ||
            manifest.beforeReloadClasses.isNotEmpty() ||
            manifest.afterReloadClasses.isNotEmpty() ||
            manifest.hardwareClasses.isNotEmpty() ||
            manifest.panelsConfigClasses.isNotEmpty() ||
            manifest.pedroTunerClasses.isNotEmpty() ||
            manifest.ftcDashboardConfigClasses.isNotEmpty()
        if (!hasExtras) {
            return deduplicateOrdered(manifest.opModeClasses)
        }
        val all = LinkedHashSet<String>(
            manifest.opModeClasses.size +
                manifest.registrarClasses.size +
                manifest.beforeReloadClasses.size +
                manifest.afterReloadClasses.size +
                manifest.hardwareClasses.size +
                manifest.panelsConfigClasses.size +
                manifest.pedroTunerClasses.size +
                manifest.ftcDashboardConfigClasses.size
        )
        all.addAll(manifest.opModeClasses)
        all.addAll(manifest.registrarClasses)
        all.addAll(manifest.beforeReloadClasses)
        all.addAll(manifest.afterReloadClasses)
        all.addAll(manifest.hardwareClasses)
        all.addAll(manifest.panelsConfigClasses)
        all.addAll(manifest.pedroTunerClasses)
        all.addAll(manifest.ftcDashboardConfigClasses)
        return ArrayList(all)
    }

    /**
     * Loads [candidates] via [classLoader], fanning out across the persistent 4-thread
     * `FlashFTC-Loader` daemon pool (matching RK3328's 4 Cortex-A53 cores) when
     * `candidates.size >= PARALLEL_LOAD_THRESHOLD`, and returns results in exact candidate index order.
     */
    internal fun loadClassesForPreIndexed(
        candidates: List<String>,
        classLoader: ClassLoader,
    ): Array<LoadedClassEntry> {
        val n = candidates.size
        if (n == 0) return emptyArray()
        if (n < PARALLEL_LOAD_THRESHOLD) {
            return Array(n) { i -> tryLoadClass(classLoader, candidates[i]) }
        }

        val outcomes = arrayOfNulls<LoadedClassEntry>(n)
        runParallelIndexLoop(n) { idx ->
            outcomes[idx] = tryLoadClass(classLoader, candidates[idx])
        }
        return Array(n) { i -> outcomes[i] ?: tryLoadClass(classLoader, candidates[i]) }
    }

    /**
     * Best-effort parallel class pre-definition/linking (`initialize = false`, zero `<clinit>`
     * side effects) across the shared 4-core `FlashFTC-Loader` daemon pool.
     */
    internal fun preloadClasses(
        classNames: List<String>,
        classLoader: ClassLoader,
    ) {
        val n = classNames.size
        if (n < 2) {
            if (n == 1) {
                runCatching { classLoader.loadClass(classNames[0]) }
            }
            return
        }
        runParallelIndexLoop(n) { idx ->
            runCatching { classLoader.loadClass(classNames[idx]) }
        }
    }

    private fun runParallelIndexLoop(count: Int, task: (Int) -> Unit) {
        val nextIndex = AtomicInteger(0)
        val workerCount = minOf(LOADER_THREAD_COUNT, count)
        val poolWorkers = (workerCount - 1).coerceAtLeast(0)
        val latch = CountDownLatch(poolWorkers)

        val workLoop = {
            while (true) {
                val idx = nextIndex.getAndIncrement()
                if (idx >= count) break
                task(idx)
            }
        }

        for (w in 0 until poolWorkers) {
            val submitted = try {
                loaderPool.execute {
                    try {
                        workLoop()
                    } finally {
                        latch.countDown()
                    }
                }
                true
            } catch (_: Throwable) {
                false
            }
            if (!submitted) {
                latch.countDown()
            }
        }

        // Calling thread participates as worker #0 to avoid an idle context switch
        workLoop()

        if (poolWorkers > 0) {
            try {
                latch.await()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun tryLoadClass(classLoader: ClassLoader, className: String): LoadedClassEntry {
        return try {
            LoadedClassEntry(
                className = className,
                loadedClass = classLoader.loadClass(className),
            )
        } catch (t: Throwable) {
            LoadedClassEntry(
                className = className,
                loadWarning = "Failed to load $className: ${t.javaClass.simpleName}: ${t.message}",
                loadError = t,
            )
        }
    }

    private data class PreIndexedCandidateOutcome(
        val className: String,
        val loadedClass: Class<*>? = null,
        val opMode: DiscoveredOpMode? = null,
        val warning: String? = null,
        val error: Throwable? = null,
        val isLoadError: Boolean = false,
    )

    private fun scanPreIndexed(
        manifest: FlashManifest,
        classLoader: ClassLoader,
    ): ScanResult {
        val opModes = ArrayList<DiscoveredOpMode>(manifest.opModeClasses.size)
        val registrars = ArrayList<Method>(manifest.registrarClasses.size)
        val beforeHooks = ArrayList<HookMethod>(manifest.beforeReloadClasses.size)
        val afterHooks = ArrayList<HookMethod>(manifest.afterReloadClasses.size)
        val hardwareClasses = ArrayList<Class<*>>(manifest.hardwareClasses.size)
        val panelsClasses = ArrayList<Class<*>>(manifest.panelsConfigClasses.size)
        val pedroTunerClasses = ArrayList<Class<*>>(manifest.pedroTunerClasses.size)
        val ftcDashboardClasses = ArrayList<Class<*>>(manifest.ftcDashboardConfigClasses.size)
        val warnings = ArrayList<String>()

        val candidates = collectPreIndexedCandidates(manifest)
        val loadedClassesByName = LinkedHashMap<String, Class<*>>(candidates.size * 2)
        if (candidates.isEmpty()) {
            return ScanResult(
                opModes = opModes,
                registrarMethods = registrars,
                beforeReloadHooks = beforeHooks,
                afterReloadHooks = afterHooks,
                hardwareConfigClasses = hardwareClasses,
                warnings = warnings,
                inspectedClassCount = 0,
                loadedClassesByName = loadedClassesByName,
                panelsClasses = panelsClasses,
                pedroTunerClasses = pedroTunerClasses,
                ftcDashboardClasses = ftcDashboardClasses,
            )
        }

        val opModeSet = if (manifest.opModeClasses.isEmpty()) emptySet() else manifest.opModeClasses.toHashSet()
        val registrarSet = if (manifest.registrarClasses.isEmpty()) emptySet() else manifest.registrarClasses.toHashSet()
        val beforeSet = if (manifest.beforeReloadClasses.isEmpty()) emptySet() else manifest.beforeReloadClasses.toHashSet()
        val afterSet = if (manifest.afterReloadClasses.isEmpty()) emptySet() else manifest.afterReloadClasses.toHashSet()
        val hardwareSet = if (manifest.hardwareClasses.isEmpty()) emptySet() else manifest.hardwareClasses.toHashSet()
        val panelsSet = if (manifest.panelsConfigClasses.isEmpty()) emptySet() else manifest.panelsConfigClasses.toHashSet()
        val pedroSet = if (manifest.pedroTunerClasses.isEmpty()) emptySet() else manifest.pedroTunerClasses.toHashSet()
        val ftcDashSet = if (manifest.ftcDashboardConfigClasses.isEmpty()) emptySet() else manifest.ftcDashboardConfigClasses.toHashSet()
        val hasMethodOrHardwareOrDashboard = registrarSet.isNotEmpty() ||
            beforeSet.isNotEmpty() ||
            afterSet.isNotEmpty() ||
            hardwareSet.isNotEmpty() ||
            panelsSet.isNotEmpty() ||
            pedroSet.isNotEmpty() ||
            ftcDashSet.isNotEmpty()

        // Parallel 4-core class loading + @TeleOp/@Autonomous inspection across ALL pre-indexed categories
        val outcomes = arrayOfNulls<PreIndexedCandidateOutcome>(candidates.size)
        val processCandidate: (Int) -> Unit = { idx ->
            val className = candidates[idx]
            val loaded = tryLoadClass(classLoader, className)
            val clazz = loaded.loadedClass
            if (clazz == null) {
                outcomes[idx] = PreIndexedCandidateOutcome(
                    className = className,
                    warning = loaded.loadWarning,
                    error = loaded.loadError,
                    isLoadError = true,
                )
            } else if (className in opModeSet) {
                val localOpModes = ArrayList<DiscoveredOpMode>(1)
                val localWarnings = ArrayList<String>(1)
                var inspectErr: Throwable? = null
                try {
                    scanOpModeClass(clazz, localOpModes, localWarnings)
                } catch (t: Throwable) {
                    localWarnings.add("Error inspecting $className: ${t.javaClass.simpleName}: ${t.message}")
                    inspectErr = t
                }
                outcomes[idx] = PreIndexedCandidateOutcome(
                    className = className,
                    loadedClass = clazz,
                    opMode = localOpModes.firstOrNull(),
                    warning = localWarnings.firstOrNull(),
                    error = inspectErr,
                    isLoadError = false,
                )
            } else {
                outcomes[idx] = PreIndexedCandidateOutcome(
                    className = className,
                    loadedClass = clazz,
                )
            }
        }

        if (candidates.size >= PARALLEL_LOAD_THRESHOLD) {
            runParallelIndexLoop(candidates.size, processCandidate)
        } else {
            for (i in candidates.indices) {
                processCandidate(i)
            }
        }

        for (i in outcomes.indices) {
            val outcome = outcomes[i] ?: continue
            val className = outcome.className
            val clazz = outcome.loadedClass
            outcome.opMode?.let { opModes.add(it) }
            outcome.warning?.let { warnings.add(it) }
            val err = outcome.error
            if (err != null) {
                if (outcome.isLoadError) {
                    RobotLog.ww(TAG, err, "Skipping unloadable class %s", className)
                } else {
                    RobotLog.ww(TAG, err, "Error inspecting class %s", className)
                }
            }
            if (clazz == null) continue
            loadedClassesByName[className] = clazz

            if (!hasMethodOrHardwareOrDashboard) continue
            try {
                val needRegistrars = className in registrarSet
                val needBefore = className in beforeSet
                val needAfter = className in afterSet
                if (needRegistrars || needBefore || needAfter) {
                    scanMethods(
                        clazz = clazz,
                        scanRegistrars = needRegistrars,
                        scanBeforeHooks = needBefore,
                        scanAfterHooks = needAfter,
                        registrarsOut = registrars,
                        beforeOut = beforeHooks,
                        afterOut = afterHooks,
                    )
                }
                if (className in hardwareSet && hasHardwareTypeAnnotation(clazz)) {
                    hardwareClasses.add(clazz)
                }
                if (className in panelsSet) {
                    panelsClasses.add(clazz)
                }
                if (className in pedroSet) {
                    pedroTunerClasses.add(clazz)
                }
                if (className in ftcDashSet) {
                    ftcDashboardClasses.add(clazz)
                }
            } catch (t: Throwable) {
                warnings.add("Error inspecting $className: ${t.javaClass.simpleName}: ${t.message}")
                RobotLog.ww(TAG, t, "Error inspecting class %s", className)
            }
        }

        return ScanResult(
            opModes = opModes,
            registrarMethods = registrars,
            beforeReloadHooks = beforeHooks,
            afterReloadHooks = afterHooks,
            hardwareConfigClasses = hardwareClasses,
            warnings = warnings,
            inspectedClassCount = candidates.size,
            loadedClassesByName = loadedClassesByName,
            panelsClasses = panelsClasses,
            pedroTunerClasses = pedroTunerClasses,
            ftcDashboardClasses = ftcDashboardClasses,
        )
    }

    private fun deduplicateOrdered(names: List<String>): List<String> {
        if (names.size <= 1) return names
        val seen = LinkedHashSet<String>(names.size * 2)
        seen.addAll(names)
        return ArrayList(seen)
    }

    internal fun scanAllClasses(
        classNames: List<String>,
        classLoader: ClassLoader,
        panelsConfigurableAnnotationName: String = PANELS_CONFIGURABLE_ANNOTATION,
        panelsIgnoreAnnotationName: String = PANELS_IGNORE_ANNOTATION,
        pedroTunerAnnotationName: String = PEDRO_TUNER_ANNOTATION,
        ftcDashboardConfigAnnotationName: String = FTC_DASHBOARD_CONFIG_ANNOTATION,
        disabledAnnotationName: String = DISABLED_ANNOTATION,
    ): ScanResult {
        val opModes = ArrayList<DiscoveredOpMode>()
        val registrars = ArrayList<Method>()
        val beforeHooks = ArrayList<HookMethod>()
        val afterHooks = ArrayList<HookMethod>()
        val hardwareClasses = ArrayList<Class<*>>()
        val panelsClasses = ArrayList<Class<*>>()
        val pedroTunerClasses = ArrayList<Class<*>>()
        val ftcDashboardClasses = ArrayList<Class<*>>()
        val loadedClassesByName = LinkedHashMap<String, Class<*>>()
        val warnings = ArrayList<String>()
        var inspected = 0

        // Resolve optional ecosystem dashboard annotations once per fallback scan (0 cost if absent)
        val panelsConfigurableAnn = resolveOptionalAnnotation(classLoader, panelsConfigurableAnnotationName)
        val panelsIgnoreAnn = if (panelsConfigurableAnn != null) {
            resolveOptionalAnnotation(classLoader, panelsIgnoreAnnotationName)
        } else {
            null
        }
        val pedroTunerAnn = resolveOptionalAnnotation(classLoader, pedroTunerAnnotationName)
        val ftcDashboardConfigAnn = resolveOptionalAnnotation(classLoader, ftcDashboardConfigAnnotationName)
        val disabledAnn = if (ftcDashboardConfigAnn != null) {
            resolveOptionalAnnotation(classLoader, disabledAnnotationName)
        } else {
            null
        }

        val ftcSdkAvailable = isFtcSdkAvailable
        for (i in classNames.indices) {
            val className = classNames[i]
            if (shouldSkipInFallbackScan(className)) continue
            inspected++

            val clazz = loadClassOrWarn(classLoader, className, warnings) ?: continue
            loadedClassesByName[className] = clazz
            try {
                if (ftcSdkAvailable) {
                    scanOpModeClass(clazz, opModes, warnings)
                }
                val hasPedroTuner = scanMethods(
                    clazz = clazz,
                    scanRegistrars = ftcSdkAvailable,
                    scanBeforeHooks = true,
                    scanAfterHooks = true,
                    registrarsOut = registrars,
                    beforeOut = beforeHooks,
                    afterOut = afterHooks,
                    pedroTunerAnnotation = pedroTunerAnn,
                )
                if (hasPedroTuner) {
                    pedroTunerClasses.add(clazz)
                }
                if (ftcSdkAvailable && hasHardwareTypeAnnotation(clazz)) {
                    hardwareClasses.add(clazz)
                }
                if (panelsConfigurableAnn != null &&
                    clazz.isAnnotationPresent(panelsConfigurableAnn) &&
                    (panelsIgnoreAnn == null || !clazz.isAnnotationPresent(panelsIgnoreAnn))
                ) {
                    panelsClasses.add(clazz)
                }
                if (ftcDashboardConfigAnn != null &&
                    clazz.isAnnotationPresent(ftcDashboardConfigAnn) &&
                    (disabledAnn == null || !clazz.isAnnotationPresent(disabledAnn))
                ) {
                    ftcDashboardClasses.add(clazz)
                }
            } catch (t: Throwable) {
                warnings.add("Error inspecting $className: ${t.javaClass.simpleName}: ${t.message}")
                RobotLog.ww(TAG, t, "Error inspecting class %s", className)
            }
        }

        return ScanResult(
            opModes = opModes,
            registrarMethods = registrars,
            beforeReloadHooks = beforeHooks,
            afterReloadHooks = afterHooks,
            hardwareConfigClasses = hardwareClasses,
            warnings = warnings,
            inspectedClassCount = inspected,
            loadedClassesByName = loadedClassesByName,
            panelsClasses = panelsClasses,
            pedroTunerClasses = pedroTunerClasses,
            ftcDashboardClasses = ftcDashboardClasses,
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun resolveOptionalAnnotation(
        classLoader: ClassLoader,
        annotationClassName: String,
    ): Class<out Annotation>? {
        return try {
            val clazz = Class.forName(annotationClassName, false, classLoader)
            if (clazz.isAnnotation) clazz as Class<out Annotation> else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun loadClassOrWarn(
        classLoader: ClassLoader,
        className: String,
        warnings: MutableList<String>,
    ): Class<*>? {
        return try {
            classLoader.loadClass(className)
        } catch (t: Throwable) {
            warnings.add("Failed to load $className: ${t.javaClass.simpleName}: ${t.message}")
            RobotLog.ww(TAG, t, "Skipping unloadable class %s", className)
            null
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun scanOpModeClass(
        clazz: Class<*>,
        out: MutableList<DiscoveredOpMode>,
        warnings: MutableList<String>,
    ) {
        if (clazz.isAnnotationPresent(Disabled::class.java)) return

        val teleOp = clazz.getAnnotation(TeleOp::class.java)
        val autonomous = clazz.getAnnotation(Autonomous::class.java)
        if (teleOp == null && autonomous == null) return

        if (teleOp != null && autonomous != null) {
            warnings.add("${clazz.name} has both @TeleOp and @Autonomous; skipping")
            return
        }

        if (!OpMode::class.java.isAssignableFrom(clazz)) {
            warnings.add("${clazz.name} is annotated as OpMode but does not extend OpMode")
            return
        }

        val mods = clazz.modifiers
        if (Modifier.isAbstract(mods) || Modifier.isInterface(mods) || !Modifier.isPublic(mods)) {
            return
        }
        // Only query enclosingClass (which parses DEX InnerClasses metadata) for non-static nested classes
        if (!Modifier.isStatic(mods) && clazz.name.indexOf('$') >= 0 && clazz.enclosingClass != null) {
            warnings.add("${clazz.name} is a non-static inner OpMode class; skipping")
            return
        }

        val hasNoArgCtor = try {
            val ctor = clazz.getDeclaredConstructor()
            Modifier.isPublic(ctor.modifiers)
        } catch (_: NoSuchMethodException) {
            false
        }
        if (!hasNoArgCtor) {
            warnings.add("${clazz.name} has no public zero-arg constructor; skipping")
            return
        }

        val builder = OpModeMeta.Builder()
            .setSource(OpModeMeta.Source.ANDROID_STUDIO)

        val rawName: String
        val rawGroup: String
        if (teleOp != null) {
            builder.setFlavor(OpModeMeta.Flavor.TELEOP)
            rawName = teleOp.name
            rawGroup = teleOp.group
        } else {
            builder.setFlavor(OpModeMeta.Flavor.AUTONOMOUS)
            rawName = autonomous!!.name
            rawGroup = autonomous.group
            if (autonomous.preselectTeleOp.isNotBlank()) {
                builder.setTransitionTarget(autonomous.preselectTeleOp.trim())
            }
        }

        val finalName = rawName.trim().ifEmpty { clazz.simpleName }
        if (!OpModeMeta.nameIsLegalForOpMode(finalName, false)) {
            warnings.add("${clazz.name} has illegal OpMode name '$finalName'; skipping")
            return
        }

        builder.setName(finalName)
        if (rawGroup.isNotBlank()) {
            builder.setGroup(rawGroup.trim())
        }

        out.add(
            DiscoveredOpMode(
                meta = builder.build(),
                opModeClass = clazz as Class<out OpMode>,
            )
        )
    }

    /**
     * Single-pass method inspector covering `@OpModeRegistrar`, `@OnBeforeHotReload`,
     * `@OnAfterHotReload`, and optional Pedro `@Tuner` so `clazz.declaredMethods` is allocated
     * at most once per class.
     *
     * @return `true` if [pedroTunerAnnotation] was non-null and present on any declared method.
     */
    private fun scanMethods(
        clazz: Class<*>,
        scanRegistrars: Boolean,
        scanBeforeHooks: Boolean,
        scanAfterHooks: Boolean,
        registrarsOut: MutableList<Method>,
        beforeOut: MutableList<HookMethod>,
        afterOut: MutableList<HookMethod>,
        pedroTunerAnnotation: Class<out Annotation>? = null,
    ): Boolean {
        val methods = clazz.declaredMethods
        if (methods.isEmpty()) return false

        var kotlinObjectChecked = false
        var kotlinObjectInstance: Any? = null
        var hasPedroTuner = false

        for (i in methods.indices) {
            val method = methods[i]

            if (pedroTunerAnnotation != null && !hasPedroTuner && method.isAnnotationPresent(pedroTunerAnnotation)) {
                hasPedroTuner = true
            }

            if (scanRegistrars && method.isAnnotationPresent(OpModeRegistrar::class.java)) {
                val mods = method.modifiers
                if (Modifier.isStatic(mods) && Modifier.isPublic(mods)) {
                    val params = method.parameterTypes
                    val validSignature =
                        (params.size == 1 && params[0] == OpModeManager::class.java) ||
                            (params.size == 2 && params[0] == Context::class.java && params[1] == OpModeManager::class.java)
                    if (validSignature) {
                        registrarsOut.add(method)
                    }
                }
            }

            if (scanBeforeHooks || scanAfterHooks) {
                val isBefore = scanBeforeHooks && method.isAnnotationPresent(OnBeforeHotReload::class.java)
                val isAfter = scanAfterHooks && method.isAnnotationPresent(OnAfterHotReload::class.java)
                if (!isBefore && !isAfter) continue
                if (method.parameterTypes.isNotEmpty()) continue

                val isStatic = Modifier.isStatic(method.modifiers)
                val targetInstance = if (isStatic) {
                    null
                } else {
                    if (!kotlinObjectChecked) {
                        kotlinObjectChecked = true
                        kotlinObjectInstance = resolveKotlinObjectInstance(clazz)
                    }
                    kotlinObjectInstance ?: continue
                }

                method.isAccessible = true
                val hook = HookMethod(clazz, method, targetInstance)
                if (isBefore) beforeOut.add(hook)
                if (isAfter) afterOut.add(hook)
            }
        }
        return hasPedroTuner
    }

    private fun resolveKotlinObjectInstance(clazz: Class<*>): Any? {
        return runCatching {
            val field = clazz.getDeclaredField("INSTANCE")
            if (Modifier.isStatic(field.modifiers)) {
                field.isAccessible = true
                field.get(null)
            } else {
                null
            }
        }.getOrNull()
    }

    private fun hasHardwareTypeAnnotation(clazz: Class<*>): Boolean {
        val resolved = hardwareAnnotationClasses
        if (resolved.isNotEmpty()) {
            for (i in resolved.indices) {
                if (clazz.isAnnotationPresent(resolved[i])) return true
            }
            return false
        }
        return clazz.declaredAnnotations.any { ann ->
            ann.annotationClass.java.name in HARDWARE_ANNOTATION_NAMES
        }
    }
}
