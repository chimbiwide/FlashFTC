package com.flashftc.runtime.dashboard

import android.content.Context
import com.flashftc.protocol.FlashManifest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.Field
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * Thorough JUnit 5 test suite for [PanelsDashboardAdapter] using an isolated, dynamically compiled
 * replica of Panels 1.0.9 (`com.bylazar:configurables:1.0.4` + `com.bylazar:panels:1.0.3` +
 * `com.bylazar:opmodecontrol:1.0.3`) with exact verified bytecode signatures, plus real isolated
 * child-first [URLClassLoader]s for Gen 1 / Gen 2 / Gen 3 hot-reloads.
 */
class PanelsDashboardAdapterTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `isAvailable checks classpath statically without initializing Panels singletons`() {
        val adapter = createSyncAdapter()

        // Default test classpath does not include Panels
        val emptyCl = URLClassLoader(emptyArray(), null)
        assertFalse(adapter.isAvailable(emptyCl))
        assertFalse(adapter.isAvailable(PanelsDashboardAdapterTest::class.java.classLoader!!))

        // Compile isolated Panels 1.0.9 replica
        val harness = buildPanelsHarness("avail-check")
        assertTrue(adapter.isAvailable(harness.baseClassLoader))

        // Verify isAvailable did NOT run Plugin static initializer
        val initTracker = harness.baseClassLoader.loadClass("com.bylazar.configurables.InitTracker")
        val initialized = initTracker.getField("pluginClinitRan").getBoolean(null)
        assertFalse(initialized, "isAvailable() must use Class.forName(..., false, cl) and not run <clinit>")
    }

    @Test
    fun `onHotReload gracefully no-ops when Panels is absent or not yet registered`() {
        val adapter = createSyncAdapter()

        // 1. Panels absent
        val emptyCl = URLClassLoader(emptyArray(), null)
        val absentResult = adapter.onHotReload(
            makeContext(
                classLoader = emptyCl,
                hotReloadPackages = listOf(TEAM_PKG),
                panelsClasses = emptyList(),
            )
        )
        assertEquals("Panels", absentResult.adapterName)
        assertEquals(0, absentResult.refreshedCount)

        // 2. Panels on classpath, but Plugin.wasRegistered == false and registries empty
        val harness = buildPanelsHarness("unregistered")
        harness.setPluginRegistered(false)
        val gen1 = harness.compileHotGeneration(
            "gen1",
            mapOf(
                "$TEAM_PKG.EarlyConfig" to """
                    package $TEAM_PKG;
                    import com.bylazar.configurables.annotations.Configurable;
                    @Configurable
                    public class EarlyConfig {
                        public static double kP = 1.0;
                    }
                """.trimIndent()
            )
        )
        val earlyClass = gen1.loadClass("$TEAM_PKG.EarlyConfig")
        val unregResult = adapter.onHotReload(
            makeContext(
                classLoader = gen1,
                hotReloadPackages = listOf(TEAM_PKG),
                panelsClasses = listOf(earlyClass),
            )
        )
        assertEquals(0, unregResult.refreshedCount)
        assertTrue(harness.getJvmFields().isEmpty())
        assertTrue(harness.getSentMessages().isEmpty())
    }

    @Test
    fun `defers safely while Panels StartRoutine onRegister is mid-flight with wasRegistered false`() {
        val harness = buildPanelsHarness("in-flight-register")
        harness.setSocketReadyWithClient(true)

        // Simulate Panels$StartRoutine mid-onRegister(): configurableClasses and jvmFields are
        // already partially populated BEFORE Plugin.registerInternal sets wasRegistered = true!
        harness.setPluginRegistered(false)
        harness.registerBaseClass("$TEAM_PKG.DriveConfig")
        harness.registerBaseClass("$LIB_PKG.LibConfig")
        val jvmBefore = harness.getJvmFields().toList()
        val allBefore = harness.getAllFields().toList()
        val classesBefore = harness.getConfigurableClassNames().toList()

        val gen1 = harness.compileHotGeneration(
            "gen1",
            mapOf(
                "$TEAM_PKG.DriveConfig" to """
                    package $TEAM_PKG;
                    import com.bylazar.configurables.annotations.Configurable;
                    @Configurable
                    public class DriveConfig {
                        public static double kP = 8.5;
                    }
                """.trimIndent(),
            )
        )
        val driveGen1 = gen1.loadClass("$TEAM_PKG.DriveConfig")
        val adapter = createSyncAdapter()

        harness.clearSentMessages()
        val deferred = adapter.onHotReload(
            makeContext(gen1, listOf(TEAM_PKG), listOf(driveGen1))
        )
        assertEquals(0, deferred.refreshedCount)
        assertEquals("Panels Configurables not yet registered", deferred.details)
        // Must NOT mutate any Panels collection or send WebSocket messages while onRegister is in flight
        assertEquals(jvmBefore, harness.getJvmFields())
        assertEquals(allBefore, harness.getAllFields())
        assertEquals(classesBefore, harness.getConfigurableClassNames())
        assertTrue(harness.getSentMessages().isEmpty())

        // Once Panels$StartRoutine finishes and flips wasRegistered = true, reload + rollback work cleanly
        harness.setPluginRegistered(true)
        val applied = adapter.onHotReload(
            makeContext(gen1, listOf(TEAM_PKG), listOf(driveGen1))
        )
        assertEquals(1, applied.refreshedCount)
        assertEquals("8.5", harness.getAllFieldsMapAsStrings()["$TEAM_PKG.DriveConfig"]?.get("kP"))

        // Verify base snapshot was captured AFTER wasRegistered became true and restores cleanly on clear
        adapter.onClear(dummyContext(harness.baseClassLoader), harness.baseClassLoader, listOf(TEAM_PKG))
        assertEquals("1", harness.getAllFieldsMapAsStrings()["$TEAM_PKG.DriveConfig"]?.get("kP"))
        assertEquals("42", harness.getAllFieldsMapAsStrings()["$LIB_PKG.LibConfig"]?.get("libGain"))
    }

    @Test
    fun `hot-swaps edited, added, and deleted Configurable classes while preserving non-hot library entries`() {
        val harness = buildPanelsHarness("hot-swap-full")
        harness.setPluginRegistered(true)
        harness.setSocketReadyWithClient(true)
        harness.registerBaseClass("$TEAM_PKG.DriveConfig")
        harness.registerBaseClass("$LIB_PKG.LibConfig")

        val baseLibJvmField = harness.getJvmFields().single { harness.gfClassName(it) == "$LIB_PKG.LibConfig" }
        val adapter = createSyncAdapter()

        // --- Generation 1: Edit DriveConfig, add ShooterConfig (with nested custom field + $Companion),
        //     and pass an @IgnoreConfigurable class that must be ignored ---
        val gen1 = harness.compileHotGeneration(
            "gen1",
            mapOf(
                "com.bylazar.opmodecontrol.Plugin" to """
                package com.bylazar.opmodecontrol;
                import java.lang.ref.WeakReference;
                import java.util.concurrent.atomic.AtomicInteger;
                public final class Plugin extends com.bylazar.panels.plugins.Plugin {
                    public static final Plugin INSTANCE = new Plugin();
                    private static WeakReference<Object> opModeManagerRef = null;
                    public static final AtomicInteger fetchCount = new AtomicInteger(0);
                    public static void setManagerRef(Object mgr) {
                        opModeManagerRef = mgr == null ? null : new WeakReference<>(mgr);
                    }
                    public static final class FetcherRoutine implements Runnable {
                        public FetcherRoutine() {}
                        @Override
                        public void run() {
                            fetchCount.incrementAndGet();
                        }
                    }
                }
            """.trimIndent(),
            "$TEAM_PKG.DriveConfig" to """
                    package $TEAM_PKG;
                    import com.bylazar.configurables.annotations.Configurable;
                    import com.bylazar.configurables.annotations.IgnoreConfigurable;
                    @Configurable
                    public class DriveConfig {
                        public static double kP = 2.5;
                        public static double kD = 0.05;
                        public static final double FINAL_CONST = 99.0;
                        public double instanceOnly = 7.0;
                        @IgnoreConfigurable
                        public static double ignoredField = 123.0;
                        public static class Companion {
                            public static int companionBoost = 7;
                        }
                    }
                """.trimIndent(),
                "$TEAM_PKG.ShooterConfig" to """
                    package $TEAM_PKG;
                    import com.bylazar.configurables.annotations.Configurable;
                    @Configurable
                    public class ShooterConfig {
                        public static int targetRpm = 3200;
                        public static boolean enabled = true;
                        public static CustomPid pid = new CustomPid();
                        public static class CustomPid {
                            public double p = 0.4;
                        }
                    }
                """.trimIndent(),
                "$TEAM_PKG.IgnoredConfig" to """
                    package $TEAM_PKG;
                    import com.bylazar.configurables.annotations.Configurable;
                    import com.bylazar.configurables.annotations.IgnoreConfigurable;
                    @Configurable
                    @IgnoreConfigurable
                    public class IgnoredConfig {
                        public static double secret = 1.0;
                    }
                """.trimIndent(),
            )
        )

        val driveGen1 = gen1.loadClass("$TEAM_PKG.DriveConfig")
        val shooterGen1 = gen1.loadClass("$TEAM_PKG.ShooterConfig")
        val ignoredGen1 = gen1.loadClass("$TEAM_PKG.IgnoredConfig")

        harness.clearSentMessages()
        val res1 = adapter.onHotReload(
            makeContext(
                classLoader = gen1,
                hotReloadPackages = listOf(TEAM_PKG),
                panelsClasses = listOf(driveGen1, shooterGen1, ignoredGen1),
            )
        )

        assertEquals("Panels", res1.adapterName)
        assertEquals(2, res1.refreshedCount, "IgnoredConfig must be skipped; details=${res1.details}")

        // Verify LibConfig is 100% untouched (exact same GenericField instance!)
        val libGfAfterGen1 = harness.getJvmFields().single { harness.gfClassName(it) == "$LIB_PKG.LibConfig" }
        assertSame(baseLibJvmField, libGfAfterGen1)

        // Verify DriveConfig & ShooterConfig fields reflect Gen 1 ClassLoader
        val allMap1 = harness.getAllFieldsMapAsStrings()
        assertEquals(setOf("$LIB_PKG.LibConfig", "$TEAM_PKG.DriveConfig", "$TEAM_PKG.ShooterConfig"), allMap1.keys)
        assertEquals(
            mapOf("kP" to "2.5", "kD" to "0.05", "companionBoost" to "7"),
            allMap1["$TEAM_PKG.DriveConfig"],
        )
        assertEquals("3200", allMap1["$TEAM_PKG.ShooterConfig"]?.get("targetRpm"))
        assertEquals("true", allMap1["$TEAM_PKG.ShooterConfig"]?.get("enabled"))
        assertFalse(allMap1.containsKey("$TEAM_PKG.IgnoredConfig"))

        // Every hot GenericField in jvmFields MUST point to Gen 1 ClassLoader (zero base CL refs!)
        val hotGfs1 = harness.getJvmFields().filter { harness.gfClassName(it).startsWith("$TEAM_PKG.") }
        assertTrue(hotGfs1.isNotEmpty())
        for (gf in hotGfs1) {
            assertSame(gen1, harness.gfField(gf).declaringClass.classLoader)
        }

        // Verify live WebSocket broadcast sent BOTH initialConfigurables and configurables
        val sent1 = harness.getSentMessages()
        assertEquals(listOf("initialConfigurables", "configurables"), sent1.map { it.first })

        // Verify Panels UI edit via GlobalConfigurables.fieldsMap mutates Gen 1 hot class's static field!
        harness.simulateUiEdit("$TEAM_PKG.ShooterConfig", "targetRpm", "3650")
        assertEquals(3650, shooterGen1.getField("targetRpm").getInt(null))

        // --- Generation 2: Delete ShooterConfig, add IntakeConfig ---
        val gen2 = harness.compileHotGeneration(
            "gen2",
            mapOf(
                "com.bylazar.opmodecontrol.Plugin" to """
                package com.bylazar.opmodecontrol;
                import java.lang.ref.WeakReference;
                import java.util.concurrent.atomic.AtomicInteger;
                public final class Plugin extends com.bylazar.panels.plugins.Plugin {
                    public static final Plugin INSTANCE = new Plugin();
                    private static WeakReference<Object> opModeManagerRef = null;
                    public static final AtomicInteger fetchCount = new AtomicInteger(0);
                    public static void setManagerRef(Object mgr) {
                        opModeManagerRef = mgr == null ? null : new WeakReference<>(mgr);
                    }
                    public static final class FetcherRoutine implements Runnable {
                        public FetcherRoutine() {}
                        @Override
                        public void run() {
                            fetchCount.incrementAndGet();
                        }
                    }
                }
            """.trimIndent(),
            "$TEAM_PKG.DriveConfig" to """
                    package $TEAM_PKG;
                    import com.bylazar.configurables.annotations.Configurable;
                    @Configurable
                    public class DriveConfig {
                        public static double kP = 3.0;
                    }
                """.trimIndent(),
                "$TEAM_PKG.IntakeConfig" to """
                    package $TEAM_PKG;
                    import com.bylazar.configurables.annotations.Configurable;
                    @Configurable
                    public class IntakeConfig {
                        public static double power = 0.85;
                    }
                """.trimIndent(),
            )
        )
        val driveGen2 = gen2.loadClass("$TEAM_PKG.DriveConfig")
        val intakeGen2 = gen2.loadClass("$TEAM_PKG.IntakeConfig")

        harness.clearSentMessages()
        val res2 = adapter.onHotReload(
            makeContext(
                classLoader = gen2,
                hotReloadPackages = listOf(TEAM_PKG),
                panelsClasses = listOf(driveGen2, intakeGen2),
            )
        )
        assertEquals(2, res2.refreshedCount)

        val allMap2 = harness.getAllFieldsMapAsStrings()
        assertEquals(setOf("$LIB_PKG.LibConfig", "$TEAM_PKG.DriveConfig", "$TEAM_PKG.IntakeConfig"), allMap2.keys)
        assertFalse(allMap2.containsKey("$TEAM_PKG.ShooterConfig"), "Deleted ShooterConfig must be evicted")
        assertEquals(mapOf("kP" to "3"), allMap2["$TEAM_PKG.DriveConfig"])
        assertEquals(mapOf("power" to "0.85"), allMap2["$TEAM_PKG.IntakeConfig"])
        assertFalse(harness.getConfigurableClassNames().contains("$TEAM_PKG.ShooterConfig"))
        assertTrue(harness.getConfigurableClassNames().contains("$TEAM_PKG.IntakeConfig"))

        // ZERO Gen 1 ClassLoader references anywhere in jvmFields OR fieldsMap (including temp "" entries!)
        harness.assertNoClassLoaderReferences(gen1)
    }

    @Test
    fun `3-way merge preserves UI-tuned scalar and enum values when code default is unchanged, but applies code edits`() {
        val harness = buildPanelsHarness("three-way-merge")
        harness.setPluginRegistered(true)
        harness.setSocketReadyWithClient(true)
        val adapter = createSyncAdapter()

        val gen1 = harness.compileHotGeneration(
            "gen1",
            mapOf(
                "$TEAM_PKG.TuneConfig" to """
                    package $TEAM_PKG;
                    import com.bylazar.configurables.annotations.Configurable;
                    @Configurable
                    public class TuneConfig {
                        public enum Mode { SLOW, FAST }
                        public static double kP = 1.25;
                        public static String label = "v1";
                        public static Mode mode = Mode.SLOW;
                    }
                """.trimIndent(),
            )
        )
        val tuneGen1 = gen1.loadClass("$TEAM_PKG.TuneConfig")
        adapter.onHotReload(
            makeContext(gen1, listOf(TEAM_PKG), listOf(tuneGen1))
        )

        // User live-tunes kP, label, and mode in the Panels browser UI
        harness.simulateUiEdit("$TEAM_PKG.TuneConfig", "kP", "1.85")
        harness.simulateUiEdit("$TEAM_PKG.TuneConfig", "label", "tuned-in-ui")
        harness.simulateUiEdit("$TEAM_PKG.TuneConfig", "mode", "FAST")
        assertEquals(1.85, tuneGen1.getField("kP").getDouble(null), 1e-9)

        // Gen 2: developer edited an unrelated OpMode AND changed `label` default to "v2",
        // while leaving `kP` default at 1.25 and `mode` default at SLOW.
        val gen2 = harness.compileHotGeneration(
            "gen2",
            mapOf(
                "$TEAM_PKG.TuneConfig" to """
                    package $TEAM_PKG;
                    import com.bylazar.configurables.annotations.Configurable;
                    @Configurable
                    public class TuneConfig {
                        public enum Mode { SLOW, FAST }
                        public static double kP = 1.25;
                        public static String label = "v2";
                        public static Mode mode = Mode.SLOW;
                    }
                """.trimIndent(),
            )
        )
        val tuneGen2 = gen2.loadClass("$TEAM_PKG.TuneConfig")
        val res2 = adapter.onHotReload(
            makeContext(gen2, listOf(TEAM_PKG), listOf(tuneGen2))
        )
        assertTrue(res2.details?.contains("preserved=2") == true, "Expected kP + mode preserved: ${res2.details}")

        // kP and mode were preserved; label picked up developer's new code default "v2"!
        assertEquals(1.85, tuneGen2.getField("kP").getDouble(null), 1e-9)
        assertEquals("v2", tuneGen2.getField("label").get(null))
        val gen2ModeVal = tuneGen2.getField("mode").get(null) as Enum<*>
        assertEquals("FAST", gen2ModeVal.name)
        // Enum instance MUST belong to Gen 2 ClassLoader (zero Gen 1 leak!)
        assertSame(gen2, gen2ModeVal.javaClass.classLoader)

        // initialAFieldsMap keeps code defaults ("1.25", "v2", "SLOW") while allFields has live values!
        val initialMap2 = harness.getInitialFieldsMapAsStrings()["$TEAM_PKG.TuneConfig"]
        val currentMap2 = harness.getAllFieldsMapAsStrings()["$TEAM_PKG.TuneConfig"]
        assertEquals("1.25", initialMap2?.get("kP"))
        assertEquals("1.85", currentMap2?.get("kP"))
        assertEquals("v2", initialMap2?.get("label"))
        assertEquals("v2", currentMap2?.get("label"))
        assertEquals("SLOW", initialMap2?.get("mode"))
        assertEquals("FAST", currentMap2?.get("mode"))

        // Gen 3: developer bakes a new kP default (3.5) into code -> must apply 3.5!
        val gen3 = harness.compileHotGeneration(
            "gen3",
            mapOf(
                "$TEAM_PKG.TuneConfig" to """
                    package $TEAM_PKG;
                    import com.bylazar.configurables.annotations.Configurable;
                    @Configurable
                    public class TuneConfig {
                        public enum Mode { SLOW, FAST }
                        public static double kP = 3.5;
                        public static String label = "v2";
                        public static Mode mode = Mode.SLOW;
                    }
                """.trimIndent(),
            )
        )
        val tuneGen3 = gen3.loadClass("$TEAM_PKG.TuneConfig")
        adapter.onHotReload(makeContext(gen3, listOf(TEAM_PKG), listOf(tuneGen3)))
        assertEquals(3.5, tuneGen3.getField("kP").getDouble(null), 1e-9)
        harness.assertNoClassLoaderReferences(gen1)
        harness.assertNoClassLoaderReferences(gen2)
    }

    @Test
    fun `onClear restores base-APK Configurables cleanly, evicts all hot ClassLoaders, and no-ops before first reload`() {
        val harness = buildPanelsHarness("clear-rollback")
        harness.setPluginRegistered(true)
        harness.setSocketReadyWithClient(true)
        harness.registerBaseClass("$TEAM_PKG.DriveConfig")
        harness.registerBaseClass("$LIB_PKG.LibConfig")

        val baseDriveFieldCount = harness.getJvmFields().count { harness.gfClassName(it) == "$TEAM_PKG.DriveConfig" }
        assertTrue(baseDriveFieldCount > 0)
        val baseLibGf = harness.getJvmFields().single { harness.gfClassName(it) == "$LIB_PKG.LibConfig" }
        val baseDriveGfs = harness.getJvmFields().filter { harness.gfClassName(it) == "$TEAM_PKG.DriveConfig" }

        val adapter = createSyncAdapter()

        // 1. Calling onClear BEFORE any hot-reload MUST NOT wipe base-APK configurables
        adapter.onClear(dummyContext(harness.baseClassLoader), harness.baseClassLoader, listOf(TEAM_PKG))
        assertEquals(
            setOf("$LIB_PKG.LibConfig", "$TEAM_PKG.DriveConfig"),
            harness.getAllFieldsMapAsStrings().keys,
        )

        // 2. Hot-reload replacing DriveConfig and adding BrandNewConfig
        val gen1 = harness.compileHotGeneration(
            "gen1",
            mapOf(
                "com.bylazar.opmodecontrol.Plugin" to """
                package com.bylazar.opmodecontrol;
                import java.lang.ref.WeakReference;
                import java.util.concurrent.atomic.AtomicInteger;
                public final class Plugin extends com.bylazar.panels.plugins.Plugin {
                    public static final Plugin INSTANCE = new Plugin();
                    private static WeakReference<Object> opModeManagerRef = null;
                    public static final AtomicInteger fetchCount = new AtomicInteger(0);
                    public static void setManagerRef(Object mgr) {
                        opModeManagerRef = mgr == null ? null : new WeakReference<>(mgr);
                    }
                    public static final class FetcherRoutine implements Runnable {
                        public FetcherRoutine() {}
                        @Override
                        public void run() {
                            fetchCount.incrementAndGet();
                        }
                    }
                }
            """.trimIndent(),
            "$TEAM_PKG.DriveConfig" to """
                    package $TEAM_PKG;
                    import com.bylazar.configurables.annotations.Configurable;
                    @Configurable
                    public class DriveConfig {
                        public static double kP = 9.99;
                    }
                """.trimIndent(),
                "$TEAM_PKG.BrandNewConfig" to """
                    package $TEAM_PKG;
                    import com.bylazar.configurables.annotations.Configurable;
                    @Configurable
                    public class BrandNewConfig {
                        public static int speed = 500;
                    }
                """.trimIndent(),
            )
        )
        adapter.onHotReload(
            makeContext(
                gen1,
                listOf(TEAM_PKG),
                listOf(gen1.loadClass("$TEAM_PKG.DriveConfig"), gen1.loadClass("$TEAM_PKG.BrandNewConfig")),
            )
        )
        assertEquals("9.99", harness.getAllFieldsMapAsStrings()["$TEAM_PKG.DriveConfig"]?.get("kP"))
        assertTrue(harness.getAllFieldsMapAsStrings().containsKey("$TEAM_PKG.BrandNewConfig"))

        // 3. onClear: evicts ALL Gen 1 entries, restores base DriveConfig, keeps LibConfig untouched, broadcasts!
        harness.clearSentMessages()
        adapter.onClear(dummyContext(harness.baseClassLoader), harness.baseClassLoader, listOf(TEAM_PKG))

        val restoredMap = harness.getAllFieldsMapAsStrings()
        assertEquals(setOf("$LIB_PKG.LibConfig", "$TEAM_PKG.DriveConfig"), restoredMap.keys)
        assertEquals("1", restoredMap["$TEAM_PKG.DriveConfig"]?.get("kP"))
        assertFalse(restoredMap.containsKey("$TEAM_PKG.BrandNewConfig"))
        assertSame(baseLibGf, harness.getJvmFields().single { harness.gfClassName(it) == "$LIB_PKG.LibConfig" })
        val restoredDriveGfs = harness.getJvmFields().filter { harness.gfClassName(it) == "$TEAM_PKG.DriveConfig" }
        assertEquals(baseDriveGfs.size, restoredDriveGfs.size)
        for (i in baseDriveGfs.indices) {
            assertSame(baseDriveGfs[i], restoredDriveGfs[i])
        }
        harness.assertNoClassLoaderReferences(gen1)
        assertEquals(listOf("initialConfigurables", "configurables"), harness.getSentMessages().map { it.first })

        // 4. Hot-reloading AGAIN after onClear still works and re-snapshots cleanly!
        val gen2 = harness.compileHotGeneration(
            "gen2",
            mapOf(
                "com.bylazar.opmodecontrol.Plugin" to """
                package com.bylazar.opmodecontrol;
                import java.lang.ref.WeakReference;
                import java.util.concurrent.atomic.AtomicInteger;
                public final class Plugin extends com.bylazar.panels.plugins.Plugin {
                    public static final Plugin INSTANCE = new Plugin();
                    private static WeakReference<Object> opModeManagerRef = null;
                    public static final AtomicInteger fetchCount = new AtomicInteger(0);
                    public static void setManagerRef(Object mgr) {
                        opModeManagerRef = mgr == null ? null : new WeakReference<>(mgr);
                    }
                    public static final class FetcherRoutine implements Runnable {
                        public FetcherRoutine() {}
                        @Override
                        public void run() {
                            fetchCount.incrementAndGet();
                        }
                    }
                }
            """.trimIndent(),
            "$TEAM_PKG.DriveConfig" to """
                    package $TEAM_PKG;
                    import com.bylazar.configurables.annotations.Configurable;
                    @Configurable
                    public class DriveConfig {
                        public static double kP = 4.25;
                    }
                """.trimIndent(),
            )
        )
        adapter.onHotReload(makeContext(gen2, listOf(TEAM_PKG), listOf(gen2.loadClass("$TEAM_PKG.DriveConfig"))))
        assertEquals("4.25", harness.getAllFieldsMapAsStrings()["$TEAM_PKG.DriveConfig"]?.get("kP"))
        adapter.onClear(dummyContext(harness.baseClassLoader), harness.baseClassLoader, listOf(TEAM_PKG))
        assertEquals("1", harness.getAllFieldsMapAsStrings()["$TEAM_PKG.DriveConfig"]?.get("kP"))
        harness.assertNoClassLoaderReferences(gen2)
    }

    @Test
    fun `deleting all hot-reload Configurable classes evicts ghosts and preserves library Configurables`() {
        val harness = buildPanelsHarness("delete-all")
        harness.setPluginRegistered(true)
        harness.setSocketReadyWithClient(true)
        harness.registerBaseClass("$TEAM_PKG.DriveConfig")
        harness.registerBaseClass("$LIB_PKG.LibConfig")

        val adapter = createSyncAdapter()
        val gen1 = harness.compileHotGeneration("gen1-empty", emptyMap())

        harness.clearSentMessages()
        val res = adapter.onHotReload(makeContext(gen1, listOf(TEAM_PKG), emptyList()))
        assertEquals(0, res.refreshedCount)
        assertEquals(setOf("$LIB_PKG.LibConfig"), harness.getAllFieldsMapAsStrings().keys)
        assertEquals(listOf("$LIB_PKG.LibConfig"), harness.getConfigurableClassNames())
        assertEquals(listOf("initialConfigurables", "configurables"), harness.getSentMessages().map { it.first })
    }

    @Test
    fun `handles uninitialized socket, zero connected clients, send failures, and broken classes safely`() {
        val harness = buildPanelsHarness("fault-isolation")
        harness.setPluginRegistered(true)
        val adapter = createSyncAdapter()

        val gen1 = harness.compileHotGeneration(
            "gen1",
            mapOf(
                "$TEAM_PKG.BrokenConfig" to """
                    package $TEAM_PKG;
                    import com.bylazar.configurables.annotations.Configurable;
                    @Configurable
                    public class BrokenConfig {
                        static {
                            if (true) throw new RuntimeException("boom in clinit");
                        }
                        public static double x = 1.0;
                    }
                """.trimIndent(),
                "$TEAM_PKG.HealthyConfig" to """
                    package $TEAM_PKG;
                    import com.bylazar.configurables.annotations.Configurable;
                    @Configurable
                    public class HealthyConfig {
                        public static double gain = 7.5;
                    }
                """.trimIndent(),
            )
        )
        val brokenCls = Class.forName("$TEAM_PKG.BrokenConfig", false, gen1)
        val healthyCls = gen1.loadClass("$TEAM_PKG.HealthyConfig")

        // 1. Socket == null -> must NOT throw UninitializedPropertyAccessException; skips send()
        harness.setSocketNull()
        harness.clearSentMessages()
        val res1 = adapter.onHotReload(makeContext(gen1, listOf(TEAM_PKG), listOf(brokenCls, healthyCls)))
        assertEquals(2, res1.refreshedCount)
        assertEquals("7.5", harness.getAllFieldsMapAsStrings()["$TEAM_PKG.HealthyConfig"]?.get("gain"))
        assertTrue(harness.getSentMessages().isEmpty(), "Must not call send() when Panels.socket is null")

        // 2. Socket initialized with 0 clients -> skips send() cleanly
        harness.setSocketReadyWithClient(false)
        harness.clearSentMessages()
        adapter.onHotReload(makeContext(gen1, listOf(TEAM_PKG), listOf(healthyCls)))
        assertTrue(harness.getSentMessages().isEmpty(), "Must skip send() when zero browser clients connected")

        // 3. Socket has clients, but send() throws -> fault isolated, onHotReload still succeeds!
        harness.setSocketReadyWithClient(true)
        harness.setThrowOnSend(true)
        val res3 = adapter.onHotReload(makeContext(gen1, listOf(TEAM_PKG), listOf(healthyCls)))
        assertEquals(1, res3.refreshedCount)
        assertEquals("7.5", harness.getAllFieldsMapAsStrings()["$TEAM_PKG.HealthyConfig"]?.get("gain"))
    }

    @Test
    fun `public no-arg constructor dispatches async broadcast and refreshes within milliseconds`() {
        val harness = buildPanelsHarness("async-default-ctor")
        harness.setPluginRegistered(true)
        harness.setSocketReadyWithClient(true)
        val latch = CountDownLatch(2)
        harness.setOnSendCallback { latch.countDown() }

        // Uses public no-arg constructor (same as DashboardAdapterRegistry.defaultBuiltInAdapters())
        val adapter = PanelsDashboardAdapter()
        assertTrue(adapter.isAvailable(harness.baseClassLoader))

        val gen1 = harness.compileHotGeneration(
            "gen1",
            mapOf(
                "$TEAM_PKG.FastConfig" to """
                    package $TEAM_PKG;
                    import com.bylazar.configurables.annotations.Configurable;
                    @Configurable
                    public class FastConfig {
                        public static double a = 1.0;
                        public static double b = 2.0;
                        public static double c = 3.0;
                    }
                """.trimIndent(),
            )
        )
        val fastCls = gen1.loadClass("$TEAM_PKG.FastConfig")

        // Warm-up reflection handles on first call
        val first = adapter.onHotReload(makeContext(gen1, listOf(TEAM_PKG), listOf(fastCls)))
        assertEquals(1, first.refreshedCount)
        assertTrue(latch.await(2, TimeUnit.SECONDS), "Async broadcast should deliver both WS messages")

        // Steady-state cached reflection reload should be ultra-fast (<50 ms even on busy CI JVM)
        val second = adapter.onHotReload(makeContext(gen1, listOf(TEAM_PKG), listOf(fastCls)))
        assertEquals(1, second.refreshedCount)
        assertTrue(second.elapsedMs < 50L, "Expected cached reload <50ms, was ${second.elapsedMs}ms")
        assertNotEquals(0, harness.getAllFieldsMapAsStrings().size)
    }

    @Test
    fun `supports Kotlin object private static fields, self-referential GenericFields with class prefix, and OpModeControl refresh`() {
        val harness = buildPanelsHarness("kotlin-obj-and-opmodecontrol")
        harness.setPluginRegistered(true)
        harness.setSocketReadyWithClient(true)
        val adapter = createSyncAdapter()

        // 1. Kotlin object style (private static backing field + public static final INSTANCE)
        //    plus a self-referential custom field (which appends an extra GenericField with "class " prefix)
        val gen1 = harness.compileHotGeneration(
            "gen1",
            mapOf(
                "$TEAM_PKG.KotlinObjectConfig" to """
                    package $TEAM_PKG;
                    import com.bylazar.configurables.annotations.Configurable;
                    @Configurable
                    public final class KotlinObjectConfig {
                        public static final KotlinObjectConfig INSTANCE = new KotlinObjectConfig();
                        private static double privateGain = 0.75;
                        public static SelfRefNode node = new SelfRefNode();
                        public static class SelfRefNode {
                            public static SelfRefNode DEFAULT = null;
                        }
                    }
                """.trimIndent(),
            )
        )
        val objCls = gen1.loadClass("$TEAM_PKG.KotlinObjectConfig")

        // OpModeControl initially has null managerRef -> FetcherRoutine must NOT run
        harness.setOpModeControlState(registered = true, managerActive = false)
        assertEquals(0, harness.getOpModeControlFetchCount())

        val res1 = adapter.onHotReload(makeContext(gen1, listOf(TEAM_PKG), listOf(objCls)))
        assertEquals(1, res1.refreshedCount)
        assertEquals(0, harness.getOpModeControlFetchCount(), "FetcherRoutine must not run without live OpModeManager")

        val fields1 = harness.getAllFieldsMapAsStrings()["$TEAM_PKG.KotlinObjectConfig"]
        assertNotNull(fields1)
        assertEquals("0.75", fields1?.get("privateGain"))
        assertFalse(fields1!!.containsKey("INSTANCE"), "static final INSTANCE must be excluded")
        // Verify self-referential extra GenericField with "class " prefix was also captured
        assertTrue(
            harness.getAllFieldsMapAsStrings().keys.any {
                it == "class $TEAM_PKG.KotlinObjectConfig\$SelfRefNode"
            },
            "Self-referential GenericField should be registered: ${harness.getAllFieldsMapAsStrings().keys}",
        )

        // UI edits private static field cleanly
        harness.simulateUiEdit("$TEAM_PKG.KotlinObjectConfig", "privateGain", "1.4")
        val privField = objCls.getDeclaredField("privateGain").apply { isAccessible = true }
        assertEquals(1.4, privField.getDouble(null), 1e-9)

        // Enable live OpModeControl manager -> next reload triggers FetcherRoutine.run()
        harness.setOpModeControlState(registered = true, managerActive = true)
        val gen2 = harness.compileHotGeneration(
            "gen2",
            mapOf(
                "$TEAM_PKG.KotlinObjectConfig" to """
                    package $TEAM_PKG;
                    import com.bylazar.configurables.annotations.Configurable;
                    @Configurable
                    public final class KotlinObjectConfig {
                        public static final KotlinObjectConfig INSTANCE = new KotlinObjectConfig();
                        private static double privateGain = 0.75;
                    }
                """.trimIndent(),
            )
        )
        val objCls2 = gen2.loadClass("$TEAM_PKG.KotlinObjectConfig")
        adapter.onHotReload(makeContext(gen2, listOf(TEAM_PKG), listOf(objCls2)))

        // privateGain preserved at 1.4, self-referential "class ..." entry cleanly evicted, OpModeControl refreshed!
        val privField2 = objCls2.getDeclaredField("privateGain").apply { isAccessible = true }
        assertEquals(1.4, privField2.getDouble(null), 1e-9)
        assertFalse(
            harness.getAllFieldsMapAsStrings().keys.any { it.contains("SelfRefNode") },
            "Self-referential entry with 'class ' prefix must be evicted cleanly",
        )
        assertEquals(1, harness.getOpModeControlFetchCount())
        harness.assertNoClassLoaderReferences(gen1)
    }

    private fun createSyncAdapter(): PanelsDashboardAdapter = PanelsDashboardAdapter(
        broadcastExecutor = Executor { it.run() },
        logInfo = {},
        logWarn = { _, _ -> },
    )

    private fun makeContext(
        classLoader: ClassLoader,
        hotReloadPackages: List<String>,
        panelsClasses: List<Class<*>>,
    ): DashboardRefreshContext = DashboardRefreshContext(
        appContext = dummyContext(classLoader.parent ?: classLoader),
        classLoader = classLoader,
        manifest = FlashManifest(
            generationId = "test-gen",
            sha256 = "0".repeat(64),
            dexSizeBytes = 1024L,
            classCount = panelsClasses.size,
            buildTimestampMs = 1_700_000_000_000L,
            hotReloadPackages = hotReloadPackages,
            panelsConfigClasses = panelsClasses.map { it.name },
        ),
        hotReloadPackages = hotReloadPackages,
        loadedClassesByName = panelsClasses.associateBy { it.name },
        panelsClasses = panelsClasses,
        pedroTunerClasses = emptyList(),
        ftcDashboardClasses = emptyList(),
    )

    private fun dummyContext(classLoader: ClassLoader): Context {
        // Abstract android.content.Context isn't an interface, so use a minimal Proxy-free subclass
        return object : android.content.ContextWrapper(null) {
            override fun getClassLoader(): ClassLoader = classLoader
        }
    }

    private fun buildPanelsHarness(name: String): PanelsTestHarness {
        val root = tempDir.resolve(name).toFile().apply { mkdirs() }
        val baseOut = File(root, "base-classes").apply { mkdirs() }

        val sources = linkedMapOf(
            "com.bylazar.configurables.InitTracker" to """
                package com.bylazar.configurables;
                public final class InitTracker {
                    public static volatile boolean pluginClinitRan = false;
                }
            """.trimIndent(),
            "com.bylazar.configurables.annotations.Configurable" to """
                package com.bylazar.configurables.annotations;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.RUNTIME)
                @Target(ElementType.TYPE)
                public @interface Configurable {}
            """.trimIndent(),
            "com.bylazar.configurables.annotations.IgnoreConfigurable" to """
                package com.bylazar.configurables.annotations;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.RUNTIME)
                @Target({ElementType.TYPE, ElementType.FIELD})
                public @interface IgnoreConfigurable {}
            """.trimIndent(),
            "com.bylazar.panels.reflection.ClassFinder" to """
                package com.bylazar.panels.reflection;
                public final class ClassFinder {
                    public static final class ClassEntry {
                        private final String className;
                        public ClassEntry(String className) { this.className = className; }
                        public String getClassName() { return className; }
                    }
                }
            """.trimIndent(),
            "com.bylazar.panels.server.Socket" to """
                package com.bylazar.panels.server;
                import java.util.*;
                public final class Socket {
                    private final Set<Object> clients = new LinkedHashSet<>();
                    public Set<Object> getClients() { return clients; }
                }
            """.trimIndent(),
            "com.bylazar.panels.Panels" to """
                package com.bylazar.panels;
                import com.bylazar.panels.server.Socket;
                public final class Panels {
                    public static final Panels INSTANCE = new Panels();
                    public static Socket socket = null;
                    public Socket getSocket() {
                        if (socket == null) throw new IllegalStateException("lateinit property socket has not been initialized");
                        return socket;
                    }
                }
            """.trimIndent(),
            "com.bylazar.configurables.GenericTypeJson" to """
                package com.bylazar.configurables;
                public final class GenericTypeJson {
                    private final String id;
                    private final String className;
                    private final String fieldName;
                    private final String value;
                    public GenericTypeJson(String id, String className, String fieldName, String value) {
                        this.id = id;
                        this.className = className;
                        this.fieldName = fieldName;
                        this.value = value;
                    }
                    public String getId() { return id; }
                    public String getClassName() { return className; }
                    public String getFieldName() { return fieldName; }
                    public String getValue() { return value; }
                }
            """.trimIndent(),
            "com.bylazar.configurables.variables.MyField" to """
                package com.bylazar.configurables.variables;
                import com.bylazar.configurables.GenericTypeJson;
                import com.bylazar.configurables.GlobalConfigurables;
                import java.lang.reflect.Field;
                import java.util.Locale;
                import java.util.UUID;
                public final class MyField {
                    private final String name;
                    private final Class<?> type;
                    private final Field ref;
                    private final MyField parentField;
                    private final String className;
                    private final String id = UUID.randomUUID().toString();
                    public MyField(String name, Class<?> type, Field ref, MyField parentField, String className) {
                        this.name = name;
                        this.type = type;
                        this.ref = ref;
                        this.parentField = parentField;
                        this.className = className;
                        if (ref != null) ref.setAccessible(true);
                        GlobalConfigurables.INSTANCE.getFieldsMap().put(this.id, this);
                    }
                    public String getName() { return name; }
                    public Class<?> getType() { return type; }
                    public Field getRef() { return ref; }
                    public MyField getParentField() { return parentField; }
                    public String getClassName() { return className; }
                    public String getId() { return id; }
                    public Object getValue() {
                        try {
                            Object owner = parentField != null ? parentField.getValue() : null;
                            return ref != null ? ref.get(owner) : null;
                        } catch (Exception e) { throw new RuntimeException(e); }
                    }
                    public boolean setValue(String newValue) {
                        try {
                            Object owner = parentField != null ? parentField.getValue() : null;
                            Object converted = convert(newValue, type);
                            ref.set(owner, converted);
                            return true;
                        } catch (Exception e) { return false; }
                    }
                    private static Object convert(String raw, Class<?> t) {
                        if (t == double.class || t == Double.class) return Double.parseDouble(raw);
                        if (t == float.class || t == Float.class) return Float.parseFloat(raw);
                        if (t == int.class || t == Integer.class) return Integer.parseInt(raw);
                        if (t == long.class || t == Long.class) return Long.parseLong(raw);
                        if (t == boolean.class || t == Boolean.class) return Boolean.parseBoolean(raw);
                        if (t == String.class) return raw;
                        if (t.isEnum()) {
                            for (Object c : t.getEnumConstants()) {
                                if (c.toString().equals(raw)) return c;
                            }
                        }
                        throw new IllegalArgumentException("Unsupported type " + t);
                    }
                    public GenericTypeJson getToJsonType() {
                        Object v = getValue();
                        String str;
                        if (v instanceof Double || v instanceof Float) {
                            str = String.format(Locale.US, "%.10f", v).replaceAll("0+$", "").replaceAll("\\.$", "");
                        } else {
                            str = String.valueOf(v);
                        }
                        return new GenericTypeJson(id, className, name, str);
                    }
                }
            """.trimIndent(),
            "com.bylazar.configurables.variables.generics.GenericField" to """
                package com.bylazar.configurables.variables.generics;
                import com.bylazar.configurables.GenericTypeJson;
                import com.bylazar.configurables.variables.MyField;
                import java.lang.reflect.Field;
                public final class GenericField {
                    private final String className;
                    private final Field reference;
                    private final MyField myField;
                    public GenericField(String className, Field reference) {
                        this.className = className;
                        this.reference = reference;
                        // Reproduce real Panels 1.0.4 MyFieldKt.convertToMyField() creating temporary
                        // MyField instances with className == "" in GlobalConfigurables.fieldsMap!
                        new MyField(reference.getName(), reference.getType(), reference, null, "");
                        new MyField(reference.getName(), reference.getType(), reference, null, "");
                        this.myField = new MyField(reference.getName(), reference.getType(), reference, null, className);
                        // Also reproduce nested custom-object MyField registration (including anonymous "" temp
                        // and ProcessValueKt's self-referential GenericField with "class " prefix!)
                        Class<?> ft = reference.getType();
                        if (!ft.isPrimitive() && ft != String.class && !ft.isEnum() && !ft.getName().startsWith("java.")) {
                            for (Field sub : ft.getDeclaredFields()) {
                                if (sub.getType() == ft) {
                                    String selfKey = ft.toString();
                                    boolean exists = false;
                                    for (GenericField existing : com.bylazar.configurables.GlobalConfigurables.INSTANCE.getJvmFields()) {
                                        if (existing.getClassName().equals(selfKey) && existing.getReference().getName().equals(sub.getName())) {
                                            exists = true;
                                            break;
                                        }
                                    }
                                    if (!exists && !className.equals(selfKey)) {
                                        GenericField selfGf = new GenericField(selfKey, sub);
                                        com.bylazar.configurables.GlobalConfigurables.INSTANCE.getJvmFields().add(selfGf);
                                    }
                                } else {
                                    new MyField(sub.getName(), sub.getType(), null, null, "");
                                    new MyField(sub.getName(), sub.getType(), sub, this.myField, className);
                                }
                            }
                        }
                    }
                    public String getClassName() { return className; }
                    public Field getReference() { return reference; }
                    public GenericTypeJson getToJsonType() { return myField.getToJsonType(); }
                }
            """.trimIndent(),
            "com.bylazar.configurables.GlobalConfigurables" to """
                package com.bylazar.configurables;
                import com.bylazar.configurables.variables.MyField;
                import com.bylazar.configurables.variables.generics.GenericField;
                import java.util.*;
                public final class GlobalConfigurables {
                    public static final GlobalConfigurables INSTANCE = new GlobalConfigurables();
                    private static List<GenericField> jvmFields = new ArrayList<>();
                    private static Map<String, MyField> fieldsMap = new LinkedHashMap<>();
                    public List<GenericField> getJvmFields() { return jvmFields; }
                    public void setJvmFields(List<GenericField> list) { jvmFields = list; }
                    public Map<String, MyField> getFieldsMap() { return fieldsMap; }
                    public void setFieldsMap(Map<String, MyField> map) { fieldsMap = map; }
                }
            """.trimIndent(),
            "com.bylazar.panels.plugins.Plugin" to """
                package com.bylazar.panels.plugins;
                import java.util.*;
                public abstract class Plugin {
                    private boolean wasRegistered = false;
                    public boolean throwOnSend = false;
                    public Runnable onSendCallback = null;
                    public final List<Object[]> sentMessages = Collections.synchronizedList(new ArrayList<>());
                    public boolean getWasRegistered() { return wasRegistered; }
                    public void setWasRegistered(boolean v) { wasRegistered = v; }
                    public void send(String type, Object data) {
                        if (throwOnSend) throw new RuntimeException("simulated websocket send error");
                        sentMessages.add(new Object[]{type, data});
                        Runnable cb = onSendCallback;
                        if (cb != null) cb.run();
                    }
                }
            """.trimIndent(),
            "com.bylazar.configurables.Plugin" to """
                package com.bylazar.configurables;
                import com.bylazar.configurables.variables.MyField;
                import com.bylazar.panels.reflection.ClassFinder;
                import java.util.*;
                public final class Plugin extends com.bylazar.panels.plugins.Plugin {
                    public static final Plugin INSTANCE;
                    private static Map<String, MyField> fieldsMap = new LinkedHashMap<>();
                    private static List<ClassFinder.ClassEntry> configurableClasses = new ArrayList<>();
                    private static List<GenericTypeJson> allFields = new ArrayList<>();
                    private static Map<String, List<GenericTypeJson>> initialAFieldsMap = new TreeMap<>();
                    static {
                        InitTracker.pluginClinitRan = true;
                        INSTANCE = new Plugin();
                    }
                    public Map<String, MyField> getFieldsMap() { return fieldsMap; }
                    public void setFieldsMap(Map<String, MyField> map) { fieldsMap = map; }
                    public List<ClassFinder.ClassEntry> getConfigurableClasses() { return configurableClasses; }
                    public void setConfigurableClasses(List<ClassFinder.ClassEntry> list) { configurableClasses = list; }
                    public List<GenericTypeJson> getAllFields() { return allFields; }
                    public void setAllFields(List<GenericTypeJson> list) { allFields = list; }
                    public Map<String, List<GenericTypeJson>> getAllFieldsMap() {
                        TreeMap<String, List<GenericTypeJson>> map = new TreeMap<>();
                        for (GenericTypeJson f : allFields) {
                            map.computeIfAbsent(f.getClassName(), k -> new ArrayList<>()).add(f);
                        }
                        return map;
                    }
                    public Map<String, List<GenericTypeJson>> getInitialAFieldsMap() { return initialAFieldsMap; }
                    public void setInitialAFieldsMap(Map<String, List<GenericTypeJson>> map) { initialAFieldsMap = map; }
                }
            """.trimIndent(),
            "com.bylazar.opmodecontrol.Plugin" to """
                package com.bylazar.opmodecontrol;
                import java.lang.ref.WeakReference;
                import java.util.concurrent.atomic.AtomicInteger;
                public final class Plugin extends com.bylazar.panels.plugins.Plugin {
                    public static final Plugin INSTANCE = new Plugin();
                    private static WeakReference<Object> opModeManagerRef = null;
                    public static final AtomicInteger fetchCount = new AtomicInteger(0);
                    public static void setManagerRef(Object mgr) {
                        opModeManagerRef = mgr == null ? null : new WeakReference<>(mgr);
                    }
                    public static final class FetcherRoutine implements Runnable {
                        public FetcherRoutine() {}
                        @Override
                        public void run() {
                            fetchCount.incrementAndGet();
                        }
                    }
                }
            """.trimIndent(),
            "$TEAM_PKG.DriveConfig" to """
                package $TEAM_PKG;
                import com.bylazar.configurables.annotations.Configurable;
                @Configurable
                public class DriveConfig {
                    public static double kP = 1.0;
                    public static int maxSpeed = 100;
                }
            """.trimIndent(),
            "$LIB_PKG.LibConfig" to """
                package $LIB_PKG;
                import com.bylazar.configurables.annotations.Configurable;
                @Configurable
                public class LibConfig {
                    public static double libGain = 42.0;
                }
            """.trimIndent(),
        )

        compileJavaSources(sources, baseOut, classpath = emptyList())
        val baseCl = URLClassLoader(arrayOf(baseOut.toURI().toURL()), PanelsDashboardAdapterTest::class.java.classLoader)
        return PanelsTestHarness(root, baseOut, baseCl)
    }

    private inner class PanelsTestHarness(
        private val rootDir: File,
        private val baseOutDir: File,
        val baseClassLoader: URLClassLoader,
    ) {
        private val pluginClass by lazy { baseClassLoader.loadClass("com.bylazar.configurables.Plugin") }
        private val pluginInstance by lazy { pluginClass.getField("INSTANCE").get(null)!! }
        private val globalClass by lazy { baseClassLoader.loadClass("com.bylazar.configurables.GlobalConfigurables") }
        private val globalInstance by lazy { globalClass.getField("INSTANCE").get(null)!! }
        private val genericFieldClass by lazy {
            baseClassLoader.loadClass("com.bylazar.configurables.variables.generics.GenericField")
        }
        private val classEntryClass by lazy {
            baseClassLoader.loadClass("com.bylazar.panels.reflection.ClassFinder\$ClassEntry")
        }
        private val panelsClass by lazy { baseClassLoader.loadClass("com.bylazar.panels.Panels") }
        private val socketClass by lazy { baseClassLoader.loadClass("com.bylazar.panels.server.Socket") }

        fun setPluginRegistered(registered: Boolean) {
            pluginClass.getMethod("setWasRegistered", Boolean::class.javaPrimitiveType).invoke(pluginInstance, registered)
        }

        fun setSocketNull() {
            panelsClass.getField("socket").set(null, null)
        }

        @Suppress("UNCHECKED_CAST")
        fun setSocketReadyWithClient(withClient: Boolean) {
            val socket = socketClass.getConstructor().newInstance()
            if (withClient) {
                val clients = socketClass.getMethod("getClients").invoke(socket) as MutableSet<Any>
                clients.add("mock-ws-client")
            }
            panelsClass.getField("socket").set(null, socket)
        }

        fun setThrowOnSend(shouldThrow: Boolean) {
            pluginClass.getField("throwOnSend").setBoolean(pluginInstance, shouldThrow)
        }

        fun setOnSendCallback(callback: Runnable?) {
            pluginClass.getField("onSendCallback").set(pluginInstance, callback)
        }

        private var strongOpModeManagerPin: Any? = null

        fun setOpModeControlState(registered: Boolean, managerActive: Boolean) {
            val opModePluginClass = baseClassLoader.loadClass("com.bylazar.opmodecontrol.Plugin")
            val opModePluginInstance = opModePluginClass.getField("INSTANCE").get(null)!!
            opModePluginClass.getMethod("setWasRegistered", Boolean::class.javaPrimitiveType)
                .invoke(opModePluginInstance, registered)
            strongOpModeManagerPin = if (managerActive) Any() else null
            opModePluginClass.getMethod("setManagerRef", Any::class.java)
                .invoke(null, strongOpModeManagerPin)
        }

        fun getOpModeControlFetchCount(): Int {
            val opModePluginClass = baseClassLoader.loadClass("com.bylazar.opmodecontrol.Plugin")
            val counter = opModePluginClass.getField("fetchCount").get(null) as java.util.concurrent.atomic.AtomicInteger
            return counter.get()
        }

        @Suppress("UNCHECKED_CAST")
        fun registerBaseClass(className: String) {
            val cls = baseClassLoader.loadClass(className)
            val gfCtor = genericFieldClass.getConstructor(String::class.java, Field::class.java)
            val entryCtor = classEntryClass.getConstructor(String::class.java)

            val jvmFields = ArrayList(getJvmFields())
            val allFields = ArrayList(getAllFields())
            val classEntries = ArrayList(
                pluginClass.getMethod("getConfigurableClasses").invoke(pluginInstance) as List<Any>
            )
            classEntries.add(entryCtor.newInstance(className))

            for (f in cls.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(f.modifiers) && !java.lang.reflect.Modifier.isFinal(f.modifiers)) {
                    val gf = gfCtor.newInstance(className, f)
                    jvmFields.add(gf)
                    allFields.add(genericFieldClass.getMethod("getToJsonType").invoke(gf)!!)
                }
            }
            globalClass.getMethod("setJvmFields", List::class.java).invoke(globalInstance, jvmFields)
            pluginClass.getMethod("setAllFields", List::class.java).invoke(pluginInstance, allFields)
            pluginClass.getMethod("setConfigurableClasses", List::class.java).invoke(pluginInstance, classEntries)
            val initialMap = pluginClass.getMethod("getAllFieldsMap").invoke(pluginInstance) as Map<*, *>
            pluginClass.getMethod("setInitialAFieldsMap", Map::class.java).invoke(pluginInstance, initialMap)
        }

        fun compileHotGeneration(genName: String, sources: Map<String, String>): ChildFirstTestClassLoader {
            val outDir = File(rootDir, genName).apply { mkdirs() }
            if (sources.isNotEmpty()) {
                compileJavaSources(sources, outDir, classpath = listOf(baseOutDir))
            }
            return ChildFirstTestClassLoader(outDir, baseClassLoader, listOf("$TEAM_PKG."))
        }

        @Suppress("UNCHECKED_CAST")
        fun getJvmFields(): List<Any> =
            globalClass.getMethod("getJvmFields").invoke(globalInstance) as List<Any>

        @Suppress("UNCHECKED_CAST")
        fun getFieldsMap(): Map<String, Any> =
            globalClass.getMethod("getFieldsMap").invoke(globalInstance) as Map<String, Any>

        @Suppress("UNCHECKED_CAST")
        fun getAllFields(): List<Any> =
            pluginClass.getMethod("getAllFields").invoke(pluginInstance) as List<Any>

        @Suppress("UNCHECKED_CAST")
        fun getConfigurableClassNames(): List<String> {
            val list = pluginClass.getMethod("getConfigurableClasses").invoke(pluginInstance) as List<Any>
            val m = classEntryClass.getMethod("getClassName")
            return list.map { m.invoke(it) as String }
        }

        fun getAllFieldsMapAsStrings(): Map<String, Map<String, String>> {
            val raw = pluginClass.getMethod("getAllFieldsMap").invoke(pluginInstance) as Map<*, *>
            return extractJsonMap(raw)
        }

        fun getInitialFieldsMapAsStrings(): Map<String, Map<String, String>> {
            val raw = pluginClass.getMethod("getInitialAFieldsMap").invoke(pluginInstance) as Map<*, *>
            return extractJsonMap(raw)
        }

        @Suppress("UNCHECKED_CAST")
        fun getSentMessages(): List<Pair<String, Any?>> {
            val list = pluginClass.getField("sentMessages").get(pluginInstance) as List<Array<Any?>>
            return synchronized(list) { list.map { (it[0] as String) to it[1] } }
        }

        @Suppress("UNCHECKED_CAST")
        fun clearSentMessages() {
            val list = pluginClass.getField("sentMessages").get(pluginInstance) as MutableList<Array<Any?>>
            list.clear()
        }

        fun simulateUiEdit(className: String, fieldName: String, newValue: String) {
            val jsonList = getAllFields()
            val match = jsonList.firstOrNull { json ->
                json.javaClass.getMethod("getClassName").invoke(json) == className &&
                    json.javaClass.getMethod("getFieldName").invoke(json) == fieldName
            }
            assertNotNull(match, "Expected Panels GenericTypeJson for $className.$fieldName")
            val id = match!!.javaClass.getMethod("getId").invoke(match) as String
            val myField = getFieldsMap()[id]
            assertNotNull(myField, "Expected MyField in GlobalConfigurables.fieldsMap for id=$id")
            val ok = myField!!.javaClass.getMethod("setValue", String::class.java).invoke(myField, newValue) as Boolean
            assertTrue(ok, "Simulated Panels UI setValue($newValue) failed for $className.$fieldName")
        }

        fun gfClassName(gf: Any): String =
            genericFieldClass.getMethod("getClassName").invoke(gf) as String

        fun gfField(gf: Any): Field =
            genericFieldClass.getMethod("getReference").invoke(gf) as Field

        fun assertNoClassLoaderReferences(evictedCl: ClassLoader) {
            for (gf in getJvmFields()) {
                val field = gfField(gf)
                assertTrue(
                    field.declaringClass.classLoader !== evictedCl,
                    "LEAK in GlobalConfigurables.jvmFields: ${field.declaringClass.name}.${field.name}",
                )
            }
            for ((id, myField) in getFieldsMap()) {
                val ref = myField.javaClass.getMethod("getRef").invoke(myField) as? Field
                if (ref != null) {
                    assertTrue(
                        ref.declaringClass.classLoader !== evictedCl,
                        "LEAK in GlobalConfigurables.fieldsMap[$id]: ref=${ref.declaringClass.name}.${ref.name}",
                    )
                }
                val type = myField.javaClass.getMethod("getType").invoke(myField) as? Class<*>
                if (type != null) {
                    assertTrue(
                        type.classLoader !== evictedCl,
                        "LEAK in GlobalConfigurables.fieldsMap[$id]: type=${type.name}",
                    )
                }
            }
        }

        private fun extractJsonMap(raw: Map<*, *>): Map<String, Map<String, String>> {
            val out = LinkedHashMap<String, Map<String, String>>()
            for ((k, v) in raw) {
                val list = v as List<*>
                val inner = LinkedHashMap<String, String>()
                for (item in list) {
                    if (item == null) continue
                    val fName = item.javaClass.getMethod("getFieldName").invoke(item) as String
                    val fVal = item.javaClass.getMethod("getValue").invoke(item) as String
                    inner[fName] = fVal
                }
                out[k as String] = inner
            }
            return out
        }
    }

    private class ChildFirstTestClassLoader(
        dir: File,
        parent: ClassLoader,
        private val childFirstPrefixes: List<String>,
    ) : URLClassLoader(arrayOf(dir.toURI().toURL()), parent) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            synchronized(this) {
                findLoadedClass(name)?.let {
                    if (resolve) resolveClass(it)
                    return it
                }
                if (childFirstPrefixes.any { name.startsWith(it) }) {
                    val found = try {
                        findClass(name)
                    } catch (_: ClassNotFoundException) {
                        null
                    }
                    if (found != null) {
                        if (resolve) resolveClass(found)
                        return found
                    }
                }
                return super.loadClass(name, resolve)
            }
        }
    }

    companion object {
        private const val TEAM_PKG = "org.firstinspires.ftc.teamcode"
        private const val LIB_PKG = "com.thirdparty.library"

        private fun compileJavaSources(
            sources: Map<String, String>,
            outputDir: File,
            classpath: List<File>,
        ) {
            val javaHomeProp = System.getProperty("java.home") ?: error("java.home system property not set")
            val javaHome = File(javaHomeProp)
            val javacBin = listOf(
                File(javaHome, "bin/javac"),
                File(javaHome.parentFile ?: javaHome, "bin/javac"),
            ).firstOrNull { it.isFile } ?: error("JDK javac not found under $javaHome")

            val srcRoot = File(outputDir.parentFile, "${outputDir.name}-src").apply { mkdirs() }
            val files = ArrayList<File>(sources.size)
            for ((fqcn, content) in sources) {
                val relPath = fqcn.replace('.', File.separatorChar) + ".java"
                val file = File(srcRoot, relPath)
                file.parentFile?.mkdirs()
                file.writeText(content)
                files.add(file)
            }

            val cmd = mutableListOf(
                javacBin.absolutePath,
                "-d", outputDir.absolutePath,
                "-source", "8",
                "-target", "8",
                "-Xlint:-options",
            )
            if (classpath.isNotEmpty()) {
                cmd.add("-cp")
                cmd.add(classpath.joinToString(File.pathSeparator) { it.absolutePath })
            }
            for (file in files) {
                cmd.add(file.absolutePath)
            }

            val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val output = proc.inputStream.bufferedReader().readText()
            val exitCode = proc.waitFor()
            assertEquals(0, exitCode, "Dynamic javac failed for ${sources.keys}:\n$output")
        }
    }
}
