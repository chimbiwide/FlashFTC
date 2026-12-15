package com.flashftc.runtime.dashboard

import android.content.Context
import com.flashftc.protocol.FlashManifest
import com.flashftc.runtime.ClassScanner
import com.flashftc.runtime.LoadedGeneration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DashboardAdapterRegistryTest {

    // Test fixture annotations for fallback ClassScanner verification (isolated from real dashboard packages)
    @Retention(AnnotationRetention.RUNTIME)
    @Target(AnnotationTarget.CLASS)
    annotation class FakePanelsConfigurable

    @Retention(AnnotationRetention.RUNTIME)
    @Target(AnnotationTarget.CLASS)
    annotation class FakePanelsIgnore

    @Retention(AnnotationRetention.RUNTIME)
    @Target(AnnotationTarget.FUNCTION)
    annotation class FakePedroTuner

    @Retention(AnnotationRetention.RUNTIME)
    @Target(AnnotationTarget.CLASS)
    annotation class FakeFtcDashConfig

    @Retention(AnnotationRetention.RUNTIME)
    @Target(AnnotationTarget.CLASS)
    annotation class FakeDisabled

    @FakePanelsConfigurable
    class SamplePanelsConfig

    @FakePanelsConfigurable
    @FakePanelsIgnore
    class IgnoredPanelsConfig

    class SamplePedroTuners {
        @FakePedroTuner
        fun tuneDrive() {}
    }

    @FakeFtcDashConfig
    class SampleFtcDashConfig

    @FakeFtcDashConfig
    @FakeDisabled
    class DisabledFtcDashConfig

    @FakePanelsConfigurable
    @FakeFtcDashConfig
    class DualDashboardConfig {
        @FakePedroTuner
        fun tuneAll() {}
    }

    class PlainHelperClass

    private fun allocateStubContext(): Context {
        val unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe")
        unsafeField.isAccessible = true
        val unsafe = unsafeField.get(null)
        val allocateMethod = unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
        return allocateMethod.invoke(unsafe, android.content.ContextWrapper::class.java) as Context
    }

    private fun sampleManifest(
        panels: List<String> = emptyList(),
        pedro: List<String> = emptyList(),
        ftcDash: List<String> = emptyList(),
        preIndexed: Boolean = true,
    ): FlashManifest = FlashManifest(
        generationId = "gen-test-1",
        sha256 = "0123456789abcdef",
        dexSizeBytes = 1024L,
        classCount = 10,
        buildTimestampMs = 1_765_000_000_000L,
        hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
        preIndexed = preIndexed,
        panelsConfigClasses = panels,
        pedroTunerClasses = pedro,
        ftcDashboardConfigClasses = ftcDash,
    )

    private fun sampleContext(
        classLoader: ClassLoader = javaClass.classLoader!!,
        manifest: FlashManifest = sampleManifest(),
        panelsClasses: List<Class<*>> = emptyList(),
        pedroTunerClasses: List<Class<*>> = emptyList(),
        ftcDashboardClasses: List<Class<*>> = emptyList(),
        loadedClassesByName: Map<String, Class<*>> = emptyMap(),
    ): DashboardRefreshContext = DashboardRefreshContext(
        appContext = allocateStubContext(),
        classLoader = classLoader,
        manifest = manifest,
        hotReloadPackages = manifest.hotReloadPackages,
        loadedClassesByName = loadedClassesByName,
        panelsClasses = panelsClasses,
        pedroTunerClasses = pedroTunerClasses,
        ftcDashboardClasses = ftcDashboardClasses,
    )

    @Test
    fun `default registry wires all three built-in adapters and no-ops cleanly when absent from classpath`() {
        val registry = DashboardAdapterRegistry()
        assertEquals(
            listOf("Panels", "Pedro", "FtcDashboard"),
            registry.getRegisteredAdapters().map { it.name },
        )

        // Isolate from any test-classpath classes by using bootstrap/platform classloader
        val bareCl = object : ClassLoader(null) {}
        assertFalse(registry.hasAnyAvailable(bareCl))
        assertTrue(registry.getDetectedDashboards(bareCl).isEmpty())

        val ctx = sampleContext(classLoader = bareCl)
        assertEquals(DashboardBatchRefreshResult.EMPTY, registry.onHotReload(bareCl, ctx))
        registry.onClear(ctx.appContext, bareCl, ctx.hotReloadPackages)
    }

    @Test
    fun `availability check is cached per classloader and absent dashboards incur zero reload or clear calls`() {
        val availableProbes = AtomicInteger(0)
        val absentProbes = AtomicInteger(0)
        val absentReloads = AtomicInteger(0)
        val absentClears = AtomicInteger(0)
        val availableReloads = AtomicInteger(0)
        val availableClears = AtomicInteger(0)

        val presentAdapter = object : DashboardAdapter {
            override val name = "Panels"
            override fun isAvailable(parentClassLoader: ClassLoader): Boolean {
                availableProbes.incrementAndGet()
                return true
            }

            override fun onHotReload(ctx: DashboardRefreshContext): DashboardRefreshResult {
                availableReloads.incrementAndGet()
                return DashboardRefreshResult(name, ctx.panelsClasses.size, 2L)
            }

            override fun onClear(appContext: Context, parentClassLoader: ClassLoader, hotReloadPackages: List<String>) {
                availableClears.incrementAndGet()
            }
        }

        val absentAdapter = object : DashboardAdapter {
            override val name = "FtcDashboard"
            override fun isAvailable(parentClassLoader: ClassLoader): Boolean {
                absentProbes.incrementAndGet()
                return false
            }

            override fun onHotReload(ctx: DashboardRefreshContext): DashboardRefreshResult {
                absentReloads.incrementAndGet()
                return DashboardRefreshResult(name, 99, 1L)
            }

            override fun onClear(appContext: Context, parentClassLoader: ClassLoader, hotReloadPackages: List<String>) {
                absentClears.incrementAndGet()
            }
        }

        val registry = DashboardAdapterRegistry(
            initialAdapters = listOf(presentAdapter, absentAdapter),
            logInfo = {},
            logWarn = { _, _ -> },
        )
        val cl1 = object : ClassLoader(javaClass.classLoader) {}
        val ctx = sampleContext(panelsClasses = listOf(SamplePanelsConfig::class.java))

        // Repeated calls with same ClassLoader must probe isAvailable() ONLY ONCE
        assertTrue(registry.hasAnyAvailable(cl1))
        assertEquals(listOf("Panels"), registry.getDetectedDashboards(cl1))
        assertEquals(listOf("Panels"), registry.getDetectedDashboards(cl1))

        val r1 = registry.onHotReload(cl1, ctx)
        val r2 = registry.onHotReload(cl1, ctx)
        registry.onClear(ctx.appContext, cl1, ctx.hotReloadPackages)

        assertEquals(1, availableProbes.get(), "Present adapter availability should be cached after first call")
        assertEquals(1, absentProbes.get(), "Absent adapter availability should be cached after first call")
        assertEquals(2, availableReloads.get())
        assertEquals(1, availableClears.get())
        assertEquals(0, absentReloads.get(), "Absent adapter must never run onHotReload")
        assertEquals(0, absentClears.get(), "Absent adapter must never run onClear")
        assertEquals(listOf("Panels(1)"), r1.refreshedDashboards)
        assertEquals(listOf("Panels(1)"), r2.refreshedDashboards)

        // Invalidating cache forces a fresh probe
        registry.invalidateAvailabilityCache()
        assertEquals(listOf("Panels"), registry.getDetectedDashboards(cl1))
        assertEquals(2, availableProbes.get())
        assertEquals(2, absentProbes.get())

        // Different ClassLoader instance triggers a fresh probe cleanly
        val cl2 = object : ClassLoader(javaClass.classLoader) {}
        assertEquals(listOf("Panels"), registry.getDetectedDashboards(cl2))
        assertEquals(3, availableProbes.get())
        assertEquals(3, absentProbes.get())
    }

    @Test
    fun `availability probe runs at most once under concurrent access`() {
        val probeCount = AtomicInteger(0)
        val slowAdapter = object : DashboardAdapter {
            override val name = "Pedro"
            override fun isAvailable(parentClassLoader: ClassLoader): Boolean {
                probeCount.incrementAndGet()
                Thread.sleep(25)
                return true
            }

            override fun onHotReload(ctx: DashboardRefreshContext) = DashboardRefreshResult(name, 0, 0L)
            override fun onClear(appContext: Context, parentClassLoader: ClassLoader, hotReloadPackages: List<String>) {}
        }

        val registry = DashboardAdapterRegistry(
            initialAdapters = listOf(slowAdapter),
            logInfo = {},
            logWarn = { _, _ -> },
        )
        val cl = object : ClassLoader(javaClass.classLoader) {}
        val threads = 8
        val startGate = CountDownLatch(1)
        val doneLatch = CountDownLatch(threads)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(threads) {
                pool.execute {
                    startGate.await()
                    assertEquals(listOf("Pedro"), registry.getDetectedDashboards(cl))
                    doneLatch.countDown()
                }
            }
            startGate.countDown()
            assertTrue(doneLatch.await(3, TimeUnit.SECONDS))
            assertEquals(1, probeCount.get(), "Double-checked locking must invoke isAvailable exactly once")
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `fault isolation catches Throwable in isAvailable, onHotReload, and onClear without blocking sibling adapters`() {
        val warnings = Collections.synchronizedList(ArrayList<String>())
        val siblingReloads = AtomicInteger(0)
        val siblingClears = AtomicInteger(0)

        val brokenProbeAdapter = object : DashboardAdapter {
            override val name = "BrokenProbe"
            override fun isAvailable(parentClassLoader: ClassLoader): Boolean {
                throw LinkageError("simulated incompatible dashboard jar")
            }

            override fun onHotReload(ctx: DashboardRefreshContext) = DashboardRefreshResult(name, 0, 0L)
            override fun onClear(appContext: Context, parentClassLoader: ClassLoader, hotReloadPackages: List<String>) {}
        }

        val brokenRuntimeAdapter = object : DashboardAdapter {
            override val name = "BrokenRuntime"
            override fun isAvailable(parentClassLoader: ClassLoader) = true
            override fun onHotReload(ctx: DashboardRefreshContext): DashboardRefreshResult {
                throw NoSuchMethodError("simulated internal method rename")
            }

            override fun onClear(appContext: Context, parentClassLoader: ClassLoader, hotReloadPackages: List<String>) {
                throw IllegalStateException("simulated clear failure")
            }
        }

        val healthyAdapter = object : DashboardAdapter {
            override val name = "HealthyDash"
            override fun isAvailable(parentClassLoader: ClassLoader) = true
            override fun onHotReload(ctx: DashboardRefreshContext): DashboardRefreshResult {
                siblingReloads.incrementAndGet()
                return DashboardRefreshResult(name, 3, 1L, "ok")
            }

            override fun onClear(appContext: Context, parentClassLoader: ClassLoader, hotReloadPackages: List<String>) {
                siblingClears.incrementAndGet()
            }
        }

        val registry = DashboardAdapterRegistry(
            initialAdapters = listOf(brokenProbeAdapter, brokenRuntimeAdapter, healthyAdapter),
            logInfo = {},
            logWarn = { msg, _ -> warnings.add(msg) },
        )
        val cl = javaClass.classLoader!!
        val ctx = sampleContext()

        assertEquals(listOf("BrokenRuntime", "HealthyDash"), registry.getDetectedDashboards(cl))

        val batch = registry.onHotReload(cl, ctx)
        assertEquals(1, siblingReloads.get(), "Healthy sibling adapter must still execute after error")
        assertEquals(listOf("HealthyDash(3)"), batch.refreshedDashboards)
        assertEquals(1, batch.results.size)

        registry.onClear(ctx.appContext, cl, ctx.hotReloadPackages)
        assertEquals(1, siblingClears.get(), "Healthy sibling adapter must still clear after error")
        assertTrue(warnings.size >= 3, "All three isolated failures should have been logged as warnings")
    }

    @Test
    fun `reload, clear, and custom adapter registration lifecycle works end-to-end`() {
        val events = ArrayList<String>()
        var receivedClearPackages: List<String> = emptyList()
        var receivedPanels: List<Class<*>> = emptyList()
        var receivedPedro: List<Class<*>> = emptyList()
        var receivedFtcDash: List<Class<*>> = emptyList()

        val panels = object : DashboardAdapter {
            override val name = "Panels"
            override fun isAvailable(parentClassLoader: ClassLoader) = true
            override fun onHotReload(ctx: DashboardRefreshContext): DashboardRefreshResult {
                events.add("reload:Panels")
                receivedPanels = ctx.panelsClasses
                return DashboardRefreshResult(name, ctx.panelsClasses.size, 2L)
            }

            override fun onClear(appContext: Context, parentClassLoader: ClassLoader, hotReloadPackages: List<String>) {
                events.add("clear:Panels")
                receivedClearPackages = hotReloadPackages
            }
        }
        val pedro = object : DashboardAdapter {
            override val name = "Pedro"
            override fun isAvailable(parentClassLoader: ClassLoader) = true
            override fun onHotReload(ctx: DashboardRefreshContext): DashboardRefreshResult {
                events.add("reload:Pedro")
                receivedPedro = ctx.pedroTunerClasses
                return DashboardRefreshResult(name, ctx.pedroTunerClasses.size, 1L)
            }

            override fun onClear(appContext: Context, parentClassLoader: ClassLoader, hotReloadPackages: List<String>) {
                events.add("clear:Pedro")
            }
        }
        val ftcDash = object : DashboardAdapter {
            override val name = "FtcDashboard"
            override fun isAvailable(parentClassLoader: ClassLoader) = true
            override fun onHotReload(ctx: DashboardRefreshContext): DashboardRefreshResult {
                events.add("reload:FtcDashboard")
                receivedFtcDash = ctx.ftcDashboardClasses
                return DashboardRefreshResult(name, ctx.ftcDashboardClasses.size, 1L)
            }

            override fun onClear(appContext: Context, parentClassLoader: ClassLoader, hotReloadPackages: List<String>) {
                events.add("clear:FtcDashboard")
            }
        }

        val registry = DashboardAdapterRegistry(
            initialAdapters = listOf(panels, pedro),
            logInfo = {},
            logWarn = { _, _ -> },
        )
        // Register custom/additional adapter programmatically
        registry.registerAdapter(ftcDash)
        assertEquals(listOf("Panels", "Pedro", "FtcDashboard"), registry.getRegisteredAdapters().map { it.name })

        // Re-registering same name replaces without duplicating
        registry.registerAdapter(ftcDash)
        assertEquals(3, registry.getRegisteredAdapters().size)

        val cl = javaClass.classLoader!!
        val ctx = sampleContext(
            panelsClasses = listOf(SamplePanelsConfig::class.java, DualDashboardConfig::class.java),
            pedroTunerClasses = listOf(SamplePedroTuners::class.java),
            ftcDashboardClasses = listOf(SampleFtcDashConfig::class.java, DualDashboardConfig::class.java),
        )
        val batch = registry.onHotReload(cl, ctx)
        assertEquals(listOf("Panels(2)", "Pedro(1)", "FtcDashboard(2)"), batch.refreshedDashboards)
        assertTrue(batch.totalElapsedMs >= 0L)
        assertEquals(listOf(SamplePanelsConfig::class.java, DualDashboardConfig::class.java), receivedPanels)
        assertEquals(listOf(SamplePedroTuners::class.java), receivedPedro)
        assertEquals(listOf(SampleFtcDashConfig::class.java, DualDashboardConfig::class.java), receivedFtcDash)

        registry.onClear(ctx.appContext, cl, listOf("org.firstinspires.ftc.teamcode", "com.team.custom"))
        assertEquals(listOf("org.firstinspires.ftc.teamcode", "com.team.custom"), receivedClearPackages)
        assertEquals(
            listOf(
                "reload:Panels",
                "reload:Pedro",
                "reload:FtcDashboard",
                "clear:Panels",
                "clear:Pedro",
                "clear:FtcDashboard",
            ),
            events,
        )

        // Unregister removes cleanly
        assertTrue(registry.unregisterAdapter("FtcDashboard"))
        assertFalse(registry.unregisterAdapter("NonExistent"))
        assertEquals(listOf("Panels", "Pedro"), registry.getDetectedDashboards(cl))

        // Registry with zero available adapters returns EMPTY immediately
        val emptyRegistry = DashboardAdapterRegistry(
            initialAdapters = emptyList(),
            logInfo = {},
            logWarn = { _, _ -> },
        )
        assertFalse(emptyRegistry.hasAnyAvailable(cl))
        assertTrue(emptyRegistry.getDetectedDashboards(cl).isEmpty())
        assertEquals(DashboardBatchRefreshResult.EMPTY, emptyRegistry.onHotReload(cl, ctx))
    }

    @Test
    fun `ClassScanner pre-indexed routing loads all dashboard classes in one parallel batch and preserves categories`() {
        val panelsName = SamplePanelsConfig::class.java.name
        val pedroName = SamplePedroTuners::class.java.name
        val ftcDashName = SampleFtcDashConfig::class.java.name
        val dualName = DualDashboardConfig::class.java.name
        val helperName = PlainHelperClass::class.java.name

        val manifest = sampleManifest(
            panels = listOf(panelsName, dualName, panelsName), // intentional duplicate
            pedro = listOf(pedroName, dualName),
            ftcDash = listOf(ftcDashName, dualName),
            preIndexed = true,
        ).copy(
            // Include enough distinct candidates (>= 4) to exercise the 4-core parallel pre-indexed path
            hardwareClasses = listOf(helperName),
        )

        val candidates = ClassScanner.collectPreIndexedCandidates(manifest)
        assertEquals(
            listOf(helperName, panelsName, dualName, pedroName, ftcDashName),
            candidates,
        )

        val seenThreads = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
        val trackingCl = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (name.startsWith("com.flashftc.runtime.dashboard.DashboardAdapterRegistryTest\$")) {
                    seenThreads.add(Thread.currentThread().name)
                    Thread.sleep(10)
                }
                return super.loadClass(name, resolve)
            }
        }

        val gen = LoadedGeneration(
            manifest = manifest,
            classLoader = trackingCl,
            classNames = emptyList(),
            dexFiles = emptyList(),
            dexWriteMs = 0L,
            classLoaderMs = 0L,
        )

        val scanResult = ClassScanner.scan(gen)
        assertEquals(5, scanResult.inspectedClassCount)
        assertEquals(listOf(SamplePanelsConfig::class.java, DualDashboardConfig::class.java), scanResult.panelsClasses)
        assertEquals(listOf(DualDashboardConfig::class.java, SamplePedroTuners::class.java), scanResult.pedroTunerClasses)
        assertEquals(listOf(DualDashboardConfig::class.java, SampleFtcDashConfig::class.java), scanResult.ftcDashboardClasses)
        assertSame(SamplePanelsConfig::class.java, scanResult.loadedClassesByName[panelsName])
        assertSame(DualDashboardConfig::class.java, scanResult.loadedClassesByName[dualName])
        assertSame(SamplePedroTuners::class.java, scanResult.loadedClassesByName[pedroName])
        assertSame(SampleFtcDashConfig::class.java, scanResult.loadedClassesByName[ftcDashName])
        assertTrue(
            seenThreads.any { it.startsWith("FlashFTC-Loader-") },
            "Expected parallel 4-core loading of pre-indexed dashboard classes, saw threads: $seenThreads",
        )
    }

    @Test
    fun `ClassScanner fallback scan filters Panels, Pedro, and FTC Dashboard annotations accurately`() {
        // Verify exact production annotation binary names match real verified library bytecode
        assertEquals(
            "com.bylazar.configurables.annotations.Configurable",
            ClassScanner.PANELS_CONFIGURABLE_ANNOTATION,
        )
        assertEquals(
            "com.bylazar.configurables.annotations.IgnoreConfigurable",
            ClassScanner.PANELS_IGNORE_ANNOTATION,
        )
        assertEquals(
            "com.pedropathing.tuning.autotune.Tuner",
            ClassScanner.PEDRO_TUNER_ANNOTATION,
        )
        assertEquals(
            "com.acmerobotics.dashboard.config.Config",
            ClassScanner.FTC_DASHBOARD_CONFIG_ANNOTATION,
        )

        val allClassNames = listOf(
            SamplePanelsConfig::class.java.name,
            IgnoredPanelsConfig::class.java.name,
            SamplePedroTuners::class.java.name,
            SampleFtcDashConfig::class.java.name,
            DisabledFtcDashConfig::class.java.name,
            DualDashboardConfig::class.java.name,
            PlainHelperClass::class.java.name,
        )

        val result = ClassScanner.scanAllClasses(
            classNames = allClassNames,
            classLoader = javaClass.classLoader!!,
            panelsConfigurableAnnotationName = FakePanelsConfigurable::class.java.name,
            panelsIgnoreAnnotationName = FakePanelsIgnore::class.java.name,
            pedroTunerAnnotationName = FakePedroTuner::class.java.name,
            ftcDashboardConfigAnnotationName = FakeFtcDashConfig::class.java.name,
            disabledAnnotationName = FakeDisabled::class.java.name,
        )

        assertEquals(
            listOf(SamplePanelsConfig::class.java, DualDashboardConfig::class.java),
            result.panelsClasses,
            "Panels fallback scan must include @Configurable and exclude @IgnoreConfigurable",
        )
        assertEquals(
            listOf(SamplePedroTuners::class.java, DualDashboardConfig::class.java),
            result.pedroTunerClasses,
            "Pedro fallback scan must detect method-level @Tuner classes",
        )
        assertEquals(
            listOf(SampleFtcDashConfig::class.java, DualDashboardConfig::class.java),
            result.ftcDashboardClasses,
            "FTC Dashboard fallback scan must include @Config and exclude @Disabled",
        )
        assertEquals(allClassNames.size, result.loadedClassesByName.size)
    }
}
