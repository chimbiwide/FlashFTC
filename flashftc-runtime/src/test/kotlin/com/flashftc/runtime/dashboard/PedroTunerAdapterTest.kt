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
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.Collections
import java.util.IdentityHashMap

class PedroTunerAdapterTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `isAvailable returns false when Pedro is absent and true when present`() {
        val adapter = PedroTunerAdapter()
        assertEquals("Pedro", adapter.name)

        // Default test classpath does NOT contain com.pedropathing.tuning.autotune.*
        val defaultCl = requireNotNull(this::class.java.classLoader)
        assertFalse(adapter.isAvailable(defaultCl))

        // Graceful no-op when absent
        val ctx = refreshContext(
            classLoader = defaultCl,
            pedroTunerClasses = emptyList(),
        )
        val result = adapter.onHotReload(ctx)
        assertEquals("Pedro", result.adapterName)
        assertEquals(0, result.refreshedCount)
        adapter.onClear(ctx.appContext, defaultCl, HOT_PACKAGES)

        // Partial classpath (only Procedure, missing TunerRegistrar) -> false
        val partialDir = tempDir.resolve("partial").toFile()
        compileJava(
            outputDir = partialDir,
            sources = mapOf(
                "com/pedropathing/tuning/autotune/Procedure.java" to PROCEDURE_SOURCE,
            ),
        )
        URLClassLoader(arrayOf(partialDir.toURI().toURL()), null).use { partialCl ->
            assertFalse(adapter.isAvailable(partialCl))
        }

        // Complete Pedro AutoTune 1.0.1 mirror classpath -> true
        val sandbox = createPedroSandbox("avail")
        sandbox.use {
            assertTrue(adapter.isAvailable(it.parentClassLoader))
        }
    }

    @Test
    fun `hot-reload swaps modified added renamed and deleted tuners while preserving library tuners`() {
        createPedroSandbox("lifecycle").use { sandbox ->
            val adapter = PedroTunerAdapter()
            assertTrue(adapter.isAvailable(sandbox.parentClassLoader))

            // Cold boot: 1 library tuner (outside hotReloadPackages) + 2 base-APK teamcode tuners
            sandbox.registerLibraryProcedure("SDK Builtin Tuner", "lib-builtin")
            sandbox.scanBaseTeamCodeTuners()

            val initialEntries = sandbox.snapshotRegisteredProcedures()
            assertEquals(3, initialEntries.size)
            val initialLibEntry = initialEntries.first { it.name == "SDK Builtin Tuner" }

            // Gen 1: modify MecanumTuner + Constants.GAIN, rename Pinpoint, add Foresight
            val gen1Cl = sandbox.compileHotGeneration(
                name = "gen1",
                sources = mapOf(
                    "org/firstinspires/ftc/teamcode/pedro/Constants.java" to """
                        package org.firstinspires.ftc.teamcode.pedro;
                        public class Constants {
                            public static double GAIN = 2.5;
                        }
                    """.trimIndent(),
                    "org/firstinspires/ftc/teamcode/pedro/procedures/MecanumTuner.java" to """
                        package org.firstinspires.ftc.teamcode.pedro.procedures;
                        import com.pedropathing.tuning.autotune.Procedure;
                        import org.firstinspires.ftc.teamcode.pedro.Constants;
                        public class MecanumTuner extends Procedure {
                            public String lastRunResult = "";
                            public MecanumTuner() {
                                super("Mecanum Tuner", "v1-desc-gain=" + Constants.GAIN);
                            }
                            @Override public void run() {
                                lastRunResult = "ran-v1-" + Constants.GAIN;
                            }
                        }
                    """.trimIndent(),
                    "org/firstinspires/ftc/teamcode/pedro/procedures/PinpointTuner.java" to """
                        package org.firstinspires.ftc.teamcode.pedro.procedures;
                        import com.pedropathing.tuning.autotune.Procedure;
                        public class PinpointTuner extends Procedure {
                            public PinpointTuner() { super("Pinpoint Tuner", "v1-pinpoint"); }
                            @Override public void run() {}
                        }
                    """.trimIndent(),
                    "org/firstinspires/ftc/teamcode/pedro/procedures/ForesightTuner.java" to """
                        package org.firstinspires.ftc.teamcode.pedro.procedures;
                        import com.pedropathing.tuning.autotune.Procedure;
                        public class ForesightTuner extends Procedure {
                            public ForesightTuner() { super("Foresight Tuner", "v1-foresight"); }
                            @Override public void run() {}
                        }
                    """.trimIndent(),
                    "org/firstinspires/ftc/teamcode/pedro/Tuning.java" to """
                        package org.firstinspires.ftc.teamcode.pedro;
                        import com.pedropathing.tuning.autotune.Procedure;
                        import com.pedropathing.tuning.autotune.Tuner;
                        import org.firstinspires.ftc.teamcode.pedro.procedures.ForesightTuner;
                        import org.firstinspires.ftc.teamcode.pedro.procedures.MecanumTuner;
                        import org.firstinspires.ftc.teamcode.pedro.procedures.PinpointTuner;
                        public class Tuning {
                            @Tuner
                            public static Procedure mecanumTuner() { return new MecanumTuner(); }
                            @Tuner(name = "Pinpoint V1")
                            public static Procedure pinpointTuner() { return new PinpointTuner(); }
                            @Tuner(name = "Foresight V1")
                            public static Procedure foresightTuner() { return new ForesightTuner(); }
                        }
                    """.trimIndent(),
                ),
            )

            gen1Cl.use { clV1 ->
                val tuningV1 = clV1.loadClass("org.firstinspires.ftc.teamcode.pedro.Tuning")
                val res1 = adapter.onHotReload(
                    refreshContext(
                        classLoader = clV1,
                        pedroTunerClasses = listOf(tuningV1),
                    )
                )
                assertEquals("Pedro", res1.adapterName)
                assertEquals(3, res1.refreshedCount)
                assertTrue(res1.elapsedMs >= 0L)

                val afterGen1 = sandbox.snapshotRegisteredProcedures()
                assertEquals(
                    listOf("SDK Builtin Tuner", "Foresight V1", "Mecanum Tuner", "Pinpoint V1"),
                    afterGen1.map { it.name },
                )

                // Library entry untouched (exact same RegisteredProcedure object & id)
                val libAfter1 = afterGen1.first { it.name == "SDK Builtin Tuner" }
                assertSame(initialLibEntry.rawEntry, libAfter1.rawEntry)
                assertEquals(initialLibEntry.id, libAfter1.id)

                // Old Pinpoint Custom Name was evicted
                assertFalse(afterGen1.any { it.name == "Pinpoint Custom Name" })

                // Hot-loaded procedures come from clV1 and execute v1 logic reading new Constants.GAIN
                val mecV1 = afterGen1.first { it.name == "Mecanum Tuner" }
                assertSame(clV1, mecV1.procedure.javaClass.classLoader)
                assertEquals("v1-desc-gain=2.5", mecV1.description)
                mecV1.procedure.javaClass.getMethod("run").invoke(mecV1.procedure)
                assertEquals("ran-v1-2.5", mecV1.procedure.javaClass.getField("lastRunResult").get(mecV1.procedure))

                // Lookup by live ID via TunerRegistrar.getProcedure(id) works
                val lookedUp = sandbox.getProcedureById(mecV1.id)
                assertNotNull(lookedUp)
                assertSame(mecV1.rawEntry, lookedUp)

                // Gen 2: delete Foresight & Pinpoint, update Mecanum, add Tests
                val gen2Cl = sandbox.compileHotGeneration(
                    name = "gen2",
                    sources = mapOf(
                        "org/firstinspires/ftc/teamcode/pedro/Constants.java" to """
                            package org.firstinspires.ftc.teamcode.pedro;
                            public class Constants {
                                public static double GAIN = 9.0;
                            }
                        """.trimIndent(),
                        "org/firstinspires/ftc/teamcode/pedro/procedures/MecanumTuner.java" to """
                            package org.firstinspires.ftc.teamcode.pedro.procedures;
                            import com.pedropathing.tuning.autotune.Procedure;
                            import org.firstinspires.ftc.teamcode.pedro.Constants;
                            public class MecanumTuner extends Procedure {
                                public String lastRunResult = "";
                                public MecanumTuner() {
                                    super("Mecanum Tuner", "v2-desc-gain=" + Constants.GAIN);
                                }
                                @Override public void run() {
                                    lastRunResult = "ran-v2-" + Constants.GAIN;
                                }
                            }
                        """.trimIndent(),
                        "org/firstinspires/ftc/teamcode/pedro/procedures/TestsTuner.java" to """
                            package org.firstinspires.ftc.teamcode.pedro.procedures;
                            import com.pedropathing.tuning.autotune.Procedure;
                            public class TestsTuner extends Procedure {
                                public TestsTuner() { super("Tests V2", "v2-tests"); }
                                @Override public void run() {}
                            }
                        """.trimIndent(),
                        "org/firstinspires/ftc/teamcode/pedro/Tuning.java" to """
                            package org.firstinspires.ftc.teamcode.pedro;
                            import com.pedropathing.tuning.autotune.Procedure;
                            import com.pedropathing.tuning.autotune.Tuner;
                            import org.firstinspires.ftc.teamcode.pedro.procedures.MecanumTuner;
                            import org.firstinspires.ftc.teamcode.pedro.procedures.TestsTuner;
                            public class Tuning {
                                @Tuner
                                public static Procedure mecanumTuner() { return new MecanumTuner(); }
                                @Tuner
                                public static Procedure tests() { return new TestsTuner(); }
                            }
                        """.trimIndent(),
                    ),
                )

                gen2Cl.use { clV2 ->
                    val tuningV2 = clV2.loadClass("org.firstinspires.ftc.teamcode.pedro.Tuning")
                    val res2 = adapter.onHotReload(
                        refreshContext(
                            classLoader = clV2,
                            pedroTunerClasses = listOf(tuningV2),
                        )
                    )
                    assertEquals(2, res2.refreshedCount)

                    val afterGen2 = sandbox.snapshotRegisteredProcedures()
                    assertEquals(
                        listOf("SDK Builtin Tuner", "Mecanum Tuner", "Tests V2"),
                        afterGen2.map { it.name },
                    )
                    val mecV2 = afterGen2.first { it.name == "Mecanum Tuner" }
                    assertSame(clV2, mecV2.procedure.javaClass.classLoader)
                    assertEquals("v2-desc-gain=9.0", mecV2.description)
                    assertNotEquals(mecV1.id, mecV2.id)

                    // Zero references to clV1 in TunerRegistrar or PedroTunerAdapter strong fields!
                    assertFalse(afterGen2.any { it.procedure.javaClass.classLoader === clV1 })
                    assertAdapterHoldsNoStrongReferenceToClassLoader(adapter, clV1)

                    // Gen 3: all @Tuner methods deleted (empty pedroTunerClasses)
                    val res3 = adapter.onHotReload(
                        refreshContext(
                            classLoader = clV2,
                            pedroTunerClasses = emptyList(),
                        )
                    )
                    assertEquals(0, res3.refreshedCount)
                    val afterGen3 = sandbox.snapshotRegisteredProcedures()
                    assertEquals(listOf("SDK Builtin Tuner"), afterGen3.map { it.name })
                    assertSame(initialLibEntry.rawEntry, afterGen3.single().rawEntry)
                }
            }
        }
    }

    @Test
    fun `onClear restores original base-APK tuners with original IDs and is idempotent across cycles`() {
        createPedroSandbox("clear-rollback").use { sandbox ->
            val adapter = PedroTunerAdapter()
            sandbox.registerLibraryProcedure("SDK Builtin Tuner", "lib-builtin")
            sandbox.scanBaseTeamCodeTuners()

            val baseEntries = sandbox.snapshotRegisteredProcedures()
            assertEquals(3, baseEntries.size)
            val baseLib = baseEntries.first { it.name == "SDK Builtin Tuner" }
            val baseMec = baseEntries.first { it.name == "Mecanum Tuner" }
            val basePin = baseEntries.first { it.name == "Pinpoint Custom Name" }

            // onClear BEFORE any hot-reload must be a clean no-op
            adapter.onClear(allocateStubContext(), sandbox.parentClassLoader, HOT_PACKAGES)
            assertEquals(baseEntries.map { it.id }, sandbox.snapshotRegisteredProcedures().map { it.id })

            // Hot-reload v1
            val gen1Cl = sandbox.compileHotGeneration(
                name = "clear_v1",
                sources = mapOf(
                    "org/firstinspires/ftc/teamcode/pedro/procedures/OnlyNewTuner.java" to """
                        package org.firstinspires.ftc.teamcode.pedro.procedures;
                        import com.pedropathing.tuning.autotune.Procedure;
                        public class OnlyNewTuner extends Procedure {
                            public OnlyNewTuner() { super("Only New", "hot-v1"); }
                            @Override public void run() {}
                        }
                    """.trimIndent(),
                    "org/firstinspires/ftc/teamcode/pedro/Tuning.java" to """
                        package org.firstinspires.ftc.teamcode.pedro;
                        import com.pedropathing.tuning.autotune.Procedure;
                        import com.pedropathing.tuning.autotune.Tuner;
                        import org.firstinspires.ftc.teamcode.pedro.procedures.OnlyNewTuner;
                        public class Tuning {
                            @Tuner public static Procedure onlyNew() { return new OnlyNewTuner(); }
                        }
                    """.trimIndent(),
                ),
            )
            gen1Cl.use { clV1 ->
                val res = adapter.onHotReload(
                    refreshContext(
                        classLoader = clV1,
                        pedroTunerClasses = listOf(clV1.loadClass("org.firstinspires.ftc.teamcode.pedro.Tuning")),
                    )
                )
                assertEquals(1, res.refreshedCount)
                assertEquals(
                    listOf("SDK Builtin Tuner", "Only New"),
                    sandbox.snapshotRegisteredProcedures().map { it.name },
                )

                // Clear -> restores exact original base-APK entries + original IDs
                adapter.onClear(allocateStubContext(), sandbox.parentClassLoader, HOT_PACKAGES)
                val restored1 = sandbox.snapshotRegisteredProcedures()
                assertEquals(3, restored1.size)
                assertSame(baseLib.rawEntry, restored1.first { it.name == "SDK Builtin Tuner" }.rawEntry)
                assertSame(baseMec.rawEntry, restored1.first { it.name == "Mecanum Tuner" }.rawEntry)
                assertSame(basePin.rawEntry, restored1.first { it.name == "Pinpoint Custom Name" }.rawEntry)
                assertEquals(baseMec.id, restored1.first { it.name == "Mecanum Tuner" }.id)
                assertSame(sandbox.parentClassLoader, restored1.first { it.name == "Mecanum Tuner" }.procedure.javaClass.classLoader)
                assertAdapterHoldsNoStrongReferenceToClassLoader(adapter, clV1)

                // Idempotent second onClear -> zero duplicates
                adapter.onClear(allocateStubContext(), sandbox.parentClassLoader, HOT_PACKAGES)
                assertEquals(3, sandbox.snapshotRegisteredProcedures().size)

                // Second cycle: hot-reload again AFTER clear -> evicts restored base-APK entries -> clear restores again
                val res2 = adapter.onHotReload(
                    refreshContext(
                        classLoader = clV1,
                        pedroTunerClasses = listOf(clV1.loadClass("org.firstinspires.ftc.teamcode.pedro.Tuning")),
                    )
                )
                assertEquals(1, res2.refreshedCount)
                assertEquals(
                    listOf("SDK Builtin Tuner", "Only New"),
                    sandbox.snapshotRegisteredProcedures().map { it.name },
                )

                adapter.onClear(allocateStubContext(), sandbox.parentClassLoader, HOT_PACKAGES)
                val restored2 = sandbox.snapshotRegisteredProcedures()
                assertEquals(3, restored2.size)
                assertSame(baseMec.rawEntry, restored2.first { it.name == "Mecanum Tuner" }.rawEntry)
                assertSame(basePin.rawEntry, restored2.first { it.name == "Pinpoint Custom Name" }.rawEntry)
            }
        }
    }

    @Test
    fun `handles invalid throwing null-returning private and subclass-returning tuner methods safely`() {
        createPedroSandbox("edge-methods").use { sandbox ->
            val warnings = mutableListOf<String>()
            val adapter = PedroTunerAdapter(
                logInfo = {},
                logWarn = { msg, _ -> warnings.add(msg) },
            )
            sandbox.scanBaseTeamCodeTuners()

            val genCl = sandbox.compileHotGeneration(
                name = "edge_v1",
                sources = mapOf(
                    "org/firstinspires/ftc/teamcode/pedro/procedures/SubProc.java" to """
                        package org.firstinspires.ftc.teamcode.pedro.procedures;
                        import com.pedropathing.tuning.autotune.Procedure;
                        public class SubProc extends Procedure {
                            public SubProc(String name) { super(name, "sub-desc"); }
                            @Override public void run() {}
                        }
                    """.trimIndent(),
                    "org/firstinspires/ftc/teamcode/pedro/EdgeTuning.java" to """
                        package org.firstinspires.ftc.teamcode.pedro;
                        import com.pedropathing.tuning.autotune.Procedure;
                        import com.pedropathing.tuning.autotune.Tuner;
                        import org.firstinspires.ftc.teamcode.pedro.procedures.SubProc;
                        public class EdgeTuning {
                            @Tuner
                            public Procedure nonStaticTuner() { return new SubProc("BadNonStatic"); }

                            @Tuner
                            public static Procedure parameterizedTuner(int x) { return new SubProc("BadParam"); }

                            @Tuner
                            public static String wrongReturnType() { return "nope"; }

                            @Tuner
                            public static Procedure throwingTuner() { throw new IllegalStateException("factory boom"); }

                            @Tuner
                            public static Procedure nullReturningTuner() { return null; }

                            @Tuner(name = "Private Subclass Tuner")
                            private static SubProc privateSubclassTuner() { return new SubProc("IgnoredDefault"); }

                            @Tuner
                            public static Procedure validPublicTuner() { return new SubProc("Valid Public"); }
                        }
                    """.trimIndent(),
                ),
            )

            genCl.use { cl ->
                val edgeClass = cl.loadClass("org.firstinspires.ftc.teamcode.pedro.EdgeTuning")
                // Pass edgeClass TWICE to also verify class deduplication
                val result = adapter.onHotReload(
                    refreshContext(
                        classLoader = cl,
                        pedroTunerClasses = listOf(edgeClass, edgeClass),
                    )
                )
                assertEquals(2, result.refreshedCount)
                val details = requireNotNull(result.details)
                assertTrue(details.contains("skippedInvalid=3"))
                assertTrue(details.contains("failed=2"))
                assertTrue(warnings.size >= 5)

                val registered = sandbox.snapshotRegisteredProcedures()
                assertEquals(
                    listOf("Private Subclass Tuner", "Valid Public"),
                    registered.map { it.name },
                )
            }
        }
    }

    @Test
    fun `aborts active TuningSession when its procedure is evicted but preserves non-evicted library session`() {
        createPedroSandbox("session-abort").use { sandbox ->
            val adapter = PedroTunerAdapter()
            sandbox.registerLibraryProcedure("SDK Builtin Tuner", "lib-builtin")
            sandbox.scanBaseTeamCodeTuners()

            val baseMec = sandbox.snapshotRegisteredProcedures().first { it.name == "Mecanum Tuner" }
            val baseLib = sandbox.snapshotRegisteredProcedures().first { it.name == "SDK Builtin Tuner" }

            // 1. Start session on base-APK Mecanum Tuner -> hot-reload must abort it!
            sandbox.startSession(baseMec.procedure)
            assertFalse(sandbox.isSessionAborted())

            val genCl = sandbox.compileHotGeneration(
                name = "sess_v1",
                sources = mapOf(
                    "org/firstinspires/ftc/teamcode/pedro/procedures/NewTuner.java" to """
                        package org.firstinspires.ftc.teamcode.pedro.procedures;
                        import com.pedropathing.tuning.autotune.Procedure;
                        public class NewTuner extends Procedure {
                            public NewTuner() { super("New Tuner", "v1"); }
                            @Override public void run() {}
                        }
                    """.trimIndent(),
                    "org/firstinspires/ftc/teamcode/pedro/Tuning.java" to """
                        package org.firstinspires.ftc.teamcode.pedro;
                        import com.pedropathing.tuning.autotune.Procedure;
                        import com.pedropathing.tuning.autotune.Tuner;
                        import org.firstinspires.ftc.teamcode.pedro.procedures.NewTuner;
                        public class Tuning {
                            @Tuner public static Procedure t() { return new NewTuner(); }
                        }
                    """.trimIndent(),
                ),
            )
            genCl.use { cl ->
                val tuningClass = cl.loadClass("org.firstinspires.ftc.teamcode.pedro.Tuning")
                adapter.onHotReload(refreshContext(cl, listOf(tuningClass)))
                assertTrue(sandbox.isSessionAborted(), "Stale base-APK TuningSession must be aborted on hot-reload")

                // 2. Start session on untouched library tuner -> hot-reload must NOT abort it!
                sandbox.startSession(baseLib.procedure)
                adapter.onHotReload(refreshContext(cl, listOf(tuningClass)))
                assertFalse(sandbox.isSessionAborted(), "Library TuningSession outside hotReloadPackages must not be aborted")

                // 3. Start session on hot-loaded procedure -> onClear must abort it!
                val hotEntry = sandbox.snapshotRegisteredProcedures().first { it.name == "New Tuner" }
                sandbox.startSession(hotEntry.procedure)
                adapter.onClear(allocateStubContext(), sandbox.parentClassLoader, HOT_PACKAGES)
                assertTrue(sandbox.isSessionAborted(), "Hot-loaded TuningSession must be aborted on onClear")
            }
        }
    }

    @Test
    fun `evicts stale ImageRegistrar entries across reloads and restores base-APK images on clear`() {
        createPedroSandbox("images").use { sandbox ->
            val adapter = PedroTunerAdapter()
            // Library image (outside hotReloadPackages) + base-APK teamcode lambda image
            val libImgKey = sandbox.registerLibraryAssetImage("pedro/library.png")
            val baseTeamImgKey = sandbox.registerBaseTeamCodeImage()
            assertEquals(setOf(libImgKey, baseTeamImgKey), sandbox.imageKeys())

            // Gen 1 registers both a teamcode lambda PNG and an asset PNG inside @Tuner factory
            val gen1Cl = sandbox.compileHotGeneration(
                name = "img_v1",
                sources = mapOf(
                    "org/firstinspires/ftc/teamcode/pedro/procedures/ImgTunerV1.java" to """
                        package org.firstinspires.ftc.teamcode.pedro.procedures;
                        import com.pedropathing.tuning.autotune.ImageRegistrar;
                        import com.pedropathing.tuning.autotune.Procedure;
                        import java.io.ByteArrayInputStream;
                        public class ImgTunerV1 extends Procedure {
                            public final String lambdaKey;
                            public final String assetKey;
                            public ImgTunerV1() {
                                super("Img V1", "v1");
                                this.lambdaKey = ImageRegistrar.registerPNG(() -> new ByteArrayInputStream(new byte[]{1}));
                                this.assetKey = ImageRegistrar.registerAssetPNG("v1.png");
                            }
                            @Override public void run() {}
                        }
                    """.trimIndent(),
                    "org/firstinspires/ftc/teamcode/pedro/Tuning.java" to """
                        package org.firstinspires.ftc.teamcode.pedro;
                        import com.pedropathing.tuning.autotune.Procedure;
                        import com.pedropathing.tuning.autotune.Tuner;
                        import org.firstinspires.ftc.teamcode.pedro.procedures.ImgTunerV1;
                        public class Tuning {
                            @Tuner public static Procedure img() { return new ImgTunerV1(); }
                        }
                    """.trimIndent(),
                ),
            )
            gen1Cl.use { clV1 ->
                adapter.onHotReload(
                    refreshContext(clV1, listOf(clV1.loadClass("org.firstinspires.ftc.teamcode.pedro.Tuning")))
                )
                val v1Proc = sandbox.snapshotRegisteredProcedures().single().procedure
                val v1LambdaKey = v1Proc.javaClass.getField("lambdaKey").get(v1Proc) as String
                val v1AssetKey = v1Proc.javaClass.getField("assetKey").get(v1Proc) as String
                assertEquals(setOf(libImgKey, v1LambdaKey, v1AssetKey), sandbox.imageKeys())

                // Gen 2 registers a single new image -> BOTH v1 keys must be evicted (no leak!), lib kept
                val gen2Cl = sandbox.compileHotGeneration(
                    name = "img_v2",
                    sources = mapOf(
                        "org/firstinspires/ftc/teamcode/pedro/procedures/ImgTunerV2.java" to """
                            package org.firstinspires.ftc.teamcode.pedro.procedures;
                            import com.pedropathing.tuning.autotune.ImageRegistrar;
                            import com.pedropathing.tuning.autotune.Procedure;
                            import java.io.ByteArrayInputStream;
                            public class ImgTunerV2 extends Procedure {
                                public final String lambdaKey;
                                public ImgTunerV2() {
                                    super("Img V2", "v2");
                                    this.lambdaKey = ImageRegistrar.registerPNG(() -> new ByteArrayInputStream(new byte[]{2}));
                                }
                                @Override public void run() {}
                            }
                        """.trimIndent(),
                        "org/firstinspires/ftc/teamcode/pedro/Tuning.java" to """
                            package org.firstinspires.ftc.teamcode.pedro;
                            import com.pedropathing.tuning.autotune.Procedure;
                            import com.pedropathing.tuning.autotune.Tuner;
                            import org.firstinspires.ftc.teamcode.pedro.procedures.ImgTunerV2;
                            public class Tuning {
                                @Tuner public static Procedure img() { return new ImgTunerV2(); }
                            }
                        """.trimIndent(),
                    ),
                )
                gen2Cl.use { clV2 ->
                    adapter.onHotReload(
                        refreshContext(clV2, listOf(clV2.loadClass("org.firstinspires.ftc.teamcode.pedro.Tuning")))
                    )
                    val v2Proc = sandbox.snapshotRegisteredProcedures().single().procedure
                    val v2LambdaKey = v2Proc.javaClass.getField("lambdaKey").get(v2Proc) as String
                    assertEquals(setOf(libImgKey, v2LambdaKey), sandbox.imageKeys())

                    // Clear -> v2 image evicted, base-APK teamcode image restored, library image untouched
                    adapter.onClear(allocateStubContext(), sandbox.parentClassLoader, HOT_PACKAGES)
                    assertEquals(setOf(libImgKey, baseTeamImgKey), sandbox.imageKeys())
                }
            }
        }
    }

    @Test
    fun `handles external library Procedure returned by teamcode Tuner without duplicating or evicting unrelated library tuners`() {
        createPedroSandbox("external-proc").use { sandbox ->
            val adapter = PedroTunerAdapter()

            // Unrelated library tuner AND a library tuner that happens to share the name "Mecanum Tuner"
            sandbox.registerLibraryProcedure("SDK Builtin Tuner", "lib-builtin")
            sandbox.registerLibraryProcedure("Mecanum Tuner", "lib-same-name")
            // Base-APK teamcode tuners including one that returns SharedExternalProcedure (outside hotReloadPackages!)
            sandbox.scanBaseTeamCodeTuners()
            sandbox.registerSharedExternalProcedure("External Builtin")

            val before = sandbox.snapshotRegisteredProcedures()
            assertEquals(5, before.size)
            val libSameNameEntry = before.first { it.name == "Mecanum Tuner" && it.description == "lib-same-name" }
            val baseExternalEntry = before.first { it.name == "External Builtin" }

            // Gen 1: hot-loaded Tuning returns MecanumTuner (hot package) + SharedExternalProcedure (external package)
            val gen1Cl = sandbox.compileHotGeneration(
                name = "ext_v1",
                sources = mapOf(
                    "org/firstinspires/ftc/teamcode/pedro/procedures/MecanumTuner.java" to """
                        package org.firstinspires.ftc.teamcode.pedro.procedures;
                        import com.pedropathing.tuning.autotune.Procedure;
                        public class MecanumTuner extends Procedure {
                            public MecanumTuner() { super("Mecanum Tuner", "hot-mecanum"); }
                            @Override public void run() {}
                        }
                    """.trimIndent(),
                    "org/firstinspires/ftc/teamcode/pedro/Tuning.java" to """
                        package org.firstinspires.ftc.teamcode.pedro;
                        import com.pedropathing.tuning.autotune.Procedure;
                        import com.pedropathing.tuning.autotune.Tuner;
                        import com.thirdparty.lib.SharedExternalProcedure;
                        import org.firstinspires.ftc.teamcode.pedro.procedures.MecanumTuner;
                        public class Tuning {
                            @Tuner public static Procedure mecanum() { return new MecanumTuner(); }
                            @Tuner(name = "External Builtin")
                            public static Procedure external() { return new SharedExternalProcedure("hot-ext"); }
                        }
                    """.trimIndent(),
                ),
            )
            gen1Cl.use { clV1 ->
                val res1 = adapter.onHotReload(
                    refreshContext(clV1, listOf(clV1.loadClass("org.firstinspires.ftc.teamcode.pedro.Tuning")))
                )
                assertEquals(2, res1.refreshedCount)

                val after1 = sandbox.snapshotRegisteredProcedures()
                // Expect: SDK Builtin Tuner, library Mecanum Tuner, hot External Builtin (NO duplicate!), hot Mecanum Tuner
                assertEquals(4, after1.size)
                assertTrue(after1.any { it.rawEntry === libSameNameEntry.rawEntry })
                assertEquals(1, after1.count { it.name == "External Builtin" })
                assertEquals("hot-ext", after1.first { it.name == "External Builtin" }.description)

                // Gen 2: remove External Builtin -> only hot Mecanum + 2 library tuners remain
                val gen2Cl = sandbox.compileHotGeneration(
                    name = "ext_v2",
                    sources = mapOf(
                        "org/firstinspires/ftc/teamcode/pedro/procedures/MecanumTuner.java" to """
                            package org.firstinspires.ftc.teamcode.pedro.procedures;
                            import com.pedropathing.tuning.autotune.Procedure;
                            public class MecanumTuner extends Procedure {
                                public MecanumTuner() { super("Mecanum Tuner", "hot-mecanum-v2"); }
                                @Override public void run() {}
                            }
                        """.trimIndent(),
                        "org/firstinspires/ftc/teamcode/pedro/Tuning.java" to """
                            package org.firstinspires.ftc.teamcode.pedro;
                            import com.pedropathing.tuning.autotune.Procedure;
                            import com.pedropathing.tuning.autotune.Tuner;
                            import org.firstinspires.ftc.teamcode.pedro.procedures.MecanumTuner;
                            public class Tuning {
                                @Tuner public static Procedure mecanum() { return new MecanumTuner(); }
                            }
                        """.trimIndent(),
                    ),
                )
                gen2Cl.use { clV2 ->
                    adapter.onHotReload(
                        refreshContext(clV2, listOf(clV2.loadClass("org.firstinspires.ftc.teamcode.pedro.Tuning")))
                    )
                    val after2 = sandbox.snapshotRegisteredProcedures()
                    assertEquals(3, after2.size)
                    assertFalse(after2.any { it.name == "External Builtin" })
                    assertTrue(after2.any { it.rawEntry === libSameNameEntry.rawEntry })

                    // onClear restores original base-APK External Builtin + base Mecanum + base Pinpoint
                    adapter.onClear(allocateStubContext(), sandbox.parentClassLoader, HOT_PACKAGES)
                    val afterClear = sandbox.snapshotRegisteredProcedures()
                    assertEquals(5, afterClear.size)
                    assertTrue(afterClear.any { it.rawEntry === baseExternalEntry.rawEntry })
                    assertTrue(afterClear.any { it.rawEntry === libSameNameEntry.rawEntry })
                }
            }
        }
    }

    @Test
    fun `delta pedroTunerUnchanged skips redundant tuner invocation soundly and preserves base-APK rollback IDs`() {
        createPedroSandbox("delta-skip-soundness").use { sandbox ->
            val adapter = PedroTunerAdapter()
            sandbox.registerLibraryProcedure("SDK Builtin Tuner", "lib-builtin")
            sandbox.scanBaseTeamCodeTuners()

            val baseEntries = sandbox.snapshotRegisteredProcedures()
            val baseLib = baseEntries.first { it.name == "SDK Builtin Tuner" }
            val baseMec = baseEntries.first { it.name == "Mecanum Tuner" }
            val basePin = baseEntries.first { it.name == "Pinpoint Custom Name" }

            fun compileCountingGeneration(genName: String, tag: String): ChildFirstTestClassLoader =
                sandbox.compileHotGeneration(
                    name = genName,
                    sources = mapOf(
                        "org/firstinspires/ftc/teamcode/pedro/procedures/MecanumTuner.java" to """
                            package org.firstinspires.ftc.teamcode.pedro.procedures;
                            import com.pedropathing.tuning.autotune.Procedure;
                            public class MecanumTuner extends Procedure {
                                public MecanumTuner() { super("Mecanum Tuner", "$tag-mec"); }
                                @Override public void run() {}
                            }
                        """.trimIndent(),
                        "org/firstinspires/ftc/teamcode/pedro/procedures/PinpointTuner.java" to """
                            package org.firstinspires.ftc.teamcode.pedro.procedures;
                            import com.pedropathing.tuning.autotune.Procedure;
                            public class PinpointTuner extends Procedure {
                                public PinpointTuner() { super("Pinpoint Tuner", "$tag-pin"); }
                                @Override public void run() {}
                            }
                        """.trimIndent(),
                        "org/firstinspires/ftc/teamcode/pedro/Tuning.java" to """
                            package org.firstinspires.ftc.teamcode.pedro;
                            import com.pedropathing.tuning.autotune.Procedure;
                            import com.pedropathing.tuning.autotune.Tuner;
                            import org.firstinspires.ftc.teamcode.pedro.procedures.MecanumTuner;
                            import org.firstinspires.ftc.teamcode.pedro.procedures.PinpointTuner;
                            public class Tuning {
                                public static int invokeCount = 0;
                                public static void helperNotAnnotated() { invokeCount += 100; }
                                @Tuner
                                public static Procedure mecanumTuner() { invokeCount++; return new MecanumTuner(); }
                                @Tuner(name = "Pinpoint Hot")
                                public static Procedure pinpointTuner() { invokeCount++; return new PinpointTuner(); }
                            }
                        """.trimIndent(),
                    ),
                )

            compileCountingGeneration("g0", "v0").use { cl0 ->
                compileCountingGeneration("g1", "v1").use { cl1 ->
                    compileCountingGeneration("g2", "v2").use { cl2 ->
                        val tuning0 = cl0.loadClass("org.firstinspires.ftc.teamcode.pedro.Tuning")
                        val tuning1 = cl1.loadClass("org.firstinspires.ftc.teamcode.pedro.Tuning")
                        val tuning2 = cl2.loadClass("org.firstinspires.ftc.teamcode.pedro.Tuning")

                        // 1. Even if a first deploy claims pedroTunerUnchanged=true on a delta, MUST NOT skip before base snapshot!
                        val r0 = adapter.onHotReload(
                            refreshContext(
                                classLoader = cl0,
                                pedroTunerClasses = listOf(tuning0),
                                isDelta = false,
                                pedroTunerUnchanged = true,
                            )
                        )
                        assertEquals(2, r0.refreshedCount)
                        assertEquals(2, tuning0.getField("invokeCount").getInt(null))
                        val afterG0 = sandbox.snapshotRegisteredProcedures()
                        val hotMec0 = afterG0.first { it.name == "Mecanum Tuner" }
                        val hotPin0 = afterG0.first { it.name == "Pinpoint Hot" }
                        assertSame(cl0, hotMec0.procedure.javaClass.classLoader)

                        // 2. Unchanged delta (e.g., unrelated TeleOp edit) -> skips factory invocation cleanly!
                        val rSkip = adapter.onHotReload(
                            refreshContext(
                                classLoader = cl1,
                                pedroTunerClasses = listOf(tuning1),
                                isDelta = true,
                                pedroTunerUnchanged = true,
                            )
                        )
                        assertEquals(0, rSkip.refreshedCount)
                        assertTrue(rSkip.details?.contains("delta skipped") == true, "Expected delta skip details: ${rSkip.details}")
                        assertEquals(0, tuning1.getField("invokeCount").getInt(null), "Skipped delta must not invoke @Tuner factories")
                        val afterSkip = sandbox.snapshotRegisteredProcedures()
                        assertSame(hotMec0.rawEntry, afterSkip.first { it.name == "Mecanum Tuner" }.rawEntry)
                        assertSame(hotPin0.rawEntry, afterSkip.first { it.name == "Pinpoint Hot" }.rawEntry)
                        assertSame(baseLib.rawEntry, afterSkip.first { it.name == "SDK Builtin Tuner" }.rawEntry)

                        // 3. forceReload=true MUST override delta skip and refresh from cl1!
                        val rForce = adapter.onHotReload(
                            refreshContext(
                                classLoader = cl1,
                                pedroTunerClasses = listOf(tuning1),
                                isDelta = true,
                                pedroTunerUnchanged = true,
                                forceReload = true,
                            )
                        )
                        assertEquals(2, rForce.refreshedCount)
                        assertEquals(2, tuning1.getField("invokeCount").getInt(null))
                        val afterForce = sandbox.snapshotRegisteredProcedures()
                        assertSame(cl1, afterForce.first { it.name == "Mecanum Tuner" }.procedure.javaClass.classLoader)
                        assertEquals("v1-mec", afterForce.first { it.name == "Mecanum Tuner" }.description)
                        assertAdapterHoldsNoStrongReferenceToClassLoader(adapter, cl0)

                        // 4. Delta with pedroTunerUnchanged=false (e.g., helper/Constants changed) -> MUST refresh from cl2!
                        val rChanged = adapter.onHotReload(
                            refreshContext(
                                classLoader = cl2,
                                pedroTunerClasses = listOf(tuning2),
                                isDelta = true,
                                pedroTunerUnchanged = false,
                            )
                        )
                        assertEquals(2, rChanged.refreshedCount)
                        assertEquals(2, tuning2.getField("invokeCount").getInt(null))
                        val afterChanged = sandbox.snapshotRegisteredProcedures()
                        assertSame(cl2, afterChanged.first { it.name == "Mecanum Tuner" }.procedure.javaClass.classLoader)
                        assertEquals("v2-mec", afterChanged.first { it.name == "Mecanum Tuner" }.description)
                        assertAdapterHoldsNoStrongReferenceToClassLoader(adapter, cl1)

                        // 5. External TunerRegistrar.deregisterAll() invalidates live entries -> MUST NOT skip!
                        sandbox.deregisterAllProcedures()
                        val rRecovered = adapter.onHotReload(
                            refreshContext(
                                classLoader = cl2,
                                pedroTunerClasses = listOf(tuning2),
                                isDelta = true,
                                pedroTunerUnchanged = true,
                            )
                        )
                        assertEquals(2, rRecovered.refreshedCount)
                        assertEquals(4, tuning2.getField("invokeCount").getInt(null))
                        assertEquals(2, sandbox.snapshotRegisteredProcedures().size)

                        // 6. Another unchanged delta skip followed by onClear() -> MUST restore EXACT base-APK entries & IDs!
                        val rSkipBeforeClear = adapter.onHotReload(
                            refreshContext(
                                classLoader = cl1,
                                pedroTunerClasses = listOf(tuning1),
                                isDelta = true,
                                pedroTunerUnchanged = true,
                            )
                        )
                        assertEquals(0, rSkipBeforeClear.refreshedCount)

                        adapter.onClear(allocateStubContext(), sandbox.parentClassLoader, HOT_PACKAGES)
                        val restored = sandbox.snapshotRegisteredProcedures()
                        assertSame(baseMec.rawEntry, restored.first { it.name == "Mecanum Tuner" }.rawEntry)
                        assertEquals(baseMec.id, restored.first { it.name == "Mecanum Tuner" }.id)
                        assertSame(basePin.rawEntry, restored.first { it.name == "Pinpoint Custom Name" }.rawEntry)
                        assertEquals(basePin.id, restored.first { it.name == "Pinpoint Custom Name" }.id)
                        assertAdapterHoldsNoStrongReferenceToClassLoader(adapter, cl2)

                        // 7. After onClear(), a delta with pedroTunerUnchanged=true MUST NOT skip (hasCompletedHotReload=false)!
                        val rAfterClear = adapter.onHotReload(
                            refreshContext(
                                classLoader = cl1,
                                pedroTunerClasses = listOf(tuning1),
                                isDelta = true,
                                pedroTunerUnchanged = true,
                            )
                        )
                        assertEquals(2, rAfterClear.refreshedCount)
                        assertEquals(4, tuning1.getField("invokeCount").getInt(null))
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Sandbox & Helpers
    // -------------------------------------------------------------------------

    private data class RegisteredEntryView(
        val rawEntry: Any,
        val id: String,
        val name: String,
        val description: String,
        val procedure: Any,
    )

    private class PedroSandbox(
        private val rootDir: File,
        private val baseClassesDir: File,
        val parentClassLoader: URLClassLoader,
    ) : AutoCloseable {

        fun registerLibraryProcedure(name: String, description: String) {
            val libProcClass = parentClassLoader.loadClass("com.thirdparty.lib.BuiltinLibraryProcedure")
            val proc = libProcClass.getConstructor(String::class.java, String::class.java)
                .newInstance(name, description)
            registerInTunerRegistrar("", proc)
        }

        fun registerSharedExternalProcedure(name: String) {
            val extClass = parentClassLoader.loadClass("com.thirdparty.lib.SharedExternalProcedure")
            val proc = extClass.getConstructor(String::class.java).newInstance("base-ext")
            registerInTunerRegistrar(name, proc)
        }

        fun scanBaseTeamCodeTuners() {
            val scannerClass = parentClassLoader.loadClass("com.pedropathing.tuning.autotune.TunerScanner")
            val instance = scannerClass.getField("INSTANCE").get(null)
            val tuningClass = parentClassLoader.loadClass("org.firstinspires.ftc.teamcode.pedro.Tuning")
            scannerClass.getMethod("scan", ClassLoader::class.java, Class::class.java)
                .invoke(instance, parentClassLoader, tuningClass)
        }

        fun registerInTunerRegistrar(name: String, proc: Any) {
            val registrar = parentClassLoader.loadClass("com.pedropathing.tuning.autotune.TunerRegistrar")
            val procedureClass = parentClassLoader.loadClass("com.pedropathing.tuning.autotune.Procedure")
            registrar.getMethod("register", String::class.java, procedureClass).invoke(null, name, proc)
        }

        fun snapshotRegisteredProcedures(): List<RegisteredEntryView> {
            val registrar = parentClassLoader.loadClass("com.pedropathing.tuning.autotune.TunerRegistrar")
            val regClass = parentClassLoader.loadClass("com.pedropathing.tuning.autotune.TunerRegistrar\$RegisteredProcedure")
            val procClass = parentClassLoader.loadClass("com.pedropathing.tuning.autotune.Procedure")
            val list = registrar.getMethod("getProcedures").invoke(null) as List<*>
            val idField = regClass.getField("id")
            val nameField = regClass.getField("name")
            val procField = regClass.getField("procedure")
            val descField = procClass.getField("description")
            return list.map { entry ->
                val raw = entry!!
                val proc = procField.get(raw)!!
                RegisteredEntryView(
                    rawEntry = raw,
                    id = idField.get(raw) as String,
                    name = nameField.get(raw) as String,
                    description = descField.get(proc) as String,
                    procedure = proc,
                )
            }
        }

        fun getProcedureById(id: String): Any? {
            val registrar = parentClassLoader.loadClass("com.pedropathing.tuning.autotune.TunerRegistrar")
            return registrar.getMethod("getProcedure", String::class.java).invoke(null, id)
        }

        fun deregisterAllProcedures() {
            val registrar = parentClassLoader.loadClass("com.pedropathing.tuning.autotune.TunerRegistrar")
            registrar.getMethod("deregisterAll").invoke(null)
        }

        fun startSession(procedure: Any) {
            val sessionClass = parentClassLoader.loadClass("com.pedropathing.tuning.autotune.TuningSession")
            val procClass = parentClassLoader.loadClass("com.pedropathing.tuning.autotune.Procedure")
            sessionClass.getMethod("startTestSession", procClass).invoke(null, procedure)
        }

        fun isSessionAborted(): Boolean {
            val sessionClass = parentClassLoader.loadClass("com.pedropathing.tuning.autotune.TuningSession")
            return sessionClass.getMethod("wasAborted").invoke(null) as Boolean
        }

        fun registerLibraryAssetImage(path: String): String {
            val imgRegistrar = parentClassLoader.loadClass("com.pedropathing.tuning.autotune.ImageRegistrar")
            return imgRegistrar.getMethod("registerAssetPNG", String::class.java).invoke(null, path) as String
        }

        fun registerBaseTeamCodeImage(): String {
            val helper = parentClassLoader.loadClass("org.firstinspires.ftc.teamcode.pedro.BaseImageHelper")
            return helper.getMethod("registerTeamImage").invoke(null) as String
        }

        fun imageKeys(): Set<String> {
            val imgRegistrar = parentClassLoader.loadClass("com.pedropathing.tuning.autotune.ImageRegistrar")
            val map = imgRegistrar.getDeclaredMethod("getImages").apply { isAccessible = true }.invoke(null) as Map<*, *>
            return map.keys.map { it.toString() }.toSet()
        }

        fun compileHotGeneration(name: String, sources: Map<String, String>): ChildFirstTestClassLoader {
            val genDir = File(rootDir, "gen_$name")
            compileJava(
                outputDir = genDir,
                sources = sources,
                classpath = listOf(baseClassesDir),
            )
            return ChildFirstTestClassLoader(
                urls = arrayOf(genDir.toURI().toURL()),
                parent = parentClassLoader,
                hotPackages = HOT_PACKAGES,
            )
        }

        override fun close() {
            parentClassLoader.close()
        }
    }

    private class ChildFirstTestClassLoader(
        urls: Array<URL>,
        parent: ClassLoader,
        hotPackages: List<String>,
    ) : URLClassLoader(urls, parent) {
        private val prefixes = hotPackages.map { "${it.trim().removeSuffix(".")}." }

        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            synchronized(this) {
                findLoadedClass(name)?.let { loaded ->
                    if (resolve) resolveClass(loaded)
                    return loaded
                }
                if (prefixes.any { name.startsWith(it) }) {
                    try {
                        val c = findClass(name)
                        if (resolve) resolveClass(c)
                        return c
                    } catch (_: ClassNotFoundException) {
                        // Fall through to parent if not present in this generation
                    }
                }
                return super.loadClass(name, resolve)
            }
        }
    }

    private fun createPedroSandbox(name: String): PedroSandbox {
        val rootDir = tempDir.resolve(name).toFile()
        val baseDir = File(rootDir, "base")
        compileJava(
            outputDir = baseDir,
            sources = mapOf(
                "com/pedropathing/tuning/autotune/Tuner.java" to TUNER_ANNOTATION_SOURCE,
                "com/pedropathing/tuning/autotune/Procedure.java" to PROCEDURE_SOURCE,
                "com/pedropathing/tuning/autotune/TunerRegistrar.java" to TUNER_REGISTRAR_SOURCE,
                "com/pedropathing/tuning/autotune/TunerScanner.java" to TUNER_SCANNER_SOURCE,
                "com/pedropathing/tuning/autotune/TuningSession.java" to TUNING_SESSION_SOURCE,
                "com/pedropathing/tuning/autotune/ImageRegistrar.java" to IMAGE_REGISTRAR_SOURCE,
                "com/thirdparty/lib/BuiltinLibraryProcedure.java" to """
                    package com.thirdparty.lib;
                    import com.pedropathing.tuning.autotune.Procedure;
                    public class BuiltinLibraryProcedure extends Procedure {
                        public BuiltinLibraryProcedure(String name, String desc) { super(name, desc); }
                        @Override public void run() {}
                    }
                """.trimIndent(),
                "com/thirdparty/lib/SharedExternalProcedure.java" to """
                    package com.thirdparty.lib;
                    import com.pedropathing.tuning.autotune.Procedure;
                    public class SharedExternalProcedure extends Procedure {
                        public SharedExternalProcedure(String desc) { super("Shared External", desc); }
                        @Override public void run() {}
                    }
                """.trimIndent(),
                "org/firstinspires/ftc/teamcode/pedro/Constants.java" to """
                    package org.firstinspires.ftc.teamcode.pedro;
                    public class Constants {
                        public static double GAIN = 1.0;
                    }
                """.trimIndent(),
                "org/firstinspires/ftc/teamcode/pedro/procedures/MecanumTuner.java" to """
                    package org.firstinspires.ftc.teamcode.pedro.procedures;
                    import com.pedropathing.tuning.autotune.Procedure;
                    public class MecanumTuner extends Procedure {
                        public MecanumTuner() { super("Mecanum Tuner", "base-desc"); }
                        @Override public void run() {}
                    }
                """.trimIndent(),
                "org/firstinspires/ftc/teamcode/pedro/procedures/PinpointTuner.java" to """
                    package org.firstinspires.ftc.teamcode.pedro.procedures;
                    import com.pedropathing.tuning.autotune.Procedure;
                    public class PinpointTuner extends Procedure {
                        public PinpointTuner() { super("Pinpoint Tuner", "base-pinpoint"); }
                        @Override public void run() {}
                    }
                """.trimIndent(),
                "org/firstinspires/ftc/teamcode/pedro/Tuning.java" to """
                    package org.firstinspires.ftc.teamcode.pedro;
                    import com.pedropathing.tuning.autotune.Procedure;
                    import com.pedropathing.tuning.autotune.Tuner;
                    import org.firstinspires.ftc.teamcode.pedro.procedures.MecanumTuner;
                    import org.firstinspires.ftc.teamcode.pedro.procedures.PinpointTuner;
                    public class Tuning {
                        @Tuner
                        public static Procedure mecanumTuner() { return new MecanumTuner(); }
                        @Tuner(name = "Pinpoint Custom Name")
                        public static Procedure pinpointTuner() { return new PinpointTuner(); }
                    }
                """.trimIndent(),
                "org/firstinspires/ftc/teamcode/pedro/BaseImageHelper.java" to """
                    package org.firstinspires.ftc.teamcode.pedro;
                    import com.pedropathing.tuning.autotune.ImageRegistrar;
                    import java.io.ByteArrayInputStream;
                    public class BaseImageHelper {
                        public static String registerTeamImage() {
                            return ImageRegistrar.registerPNG(() -> new ByteArrayInputStream(new byte[]{0}));
                        }
                    }
                """.trimIndent(),
            ),
        )
        // Parent=null (bootstrap CL only) guarantees 100% isolation from shared test classpath
        val parentCl = URLClassLoader(arrayOf(baseDir.toURI().toURL()), null)
        return PedroSandbox(rootDir, baseDir, parentCl)
    }

    private fun refreshContext(
        classLoader: ClassLoader,
        pedroTunerClasses: List<Class<*>>,
        isDelta: Boolean = false,
        pedroTunerUnchanged: Boolean = false,
        forceReload: Boolean = false,
    ): DashboardRefreshContext = DashboardRefreshContext(
        appContext = allocateStubContext(),
        classLoader = classLoader,
        manifest = FlashManifest(
            generationId = "gen-pedro-test",
            sha256 = "0123456789abcdef",
            dexSizeBytes = 1024L,
            classCount = pedroTunerClasses.size,
            buildTimestampMs = 1_765_000_000_000L,
            hotReloadPackages = HOT_PACKAGES,
            deltaBaseGenerationId = if (isDelta) "gen-pedro-base" else null,
            deltaBaseSha256 = if (isDelta) "fedcba9876543210" else null,
            deltaDepth = if (isDelta) 1 else 0,
            deltaClassCount = if (isDelta) 1 else 0,
            pedroTunerClasses = pedroTunerClasses.map { it.name },
            pedroTunerUnchanged = pedroTunerUnchanged,
            preIndexed = true,
        ),
        hotReloadPackages = HOT_PACKAGES,
        loadedClassesByName = pedroTunerClasses.associateBy { it.name },
        panelsClasses = emptyList(),
        pedroTunerClasses = pedroTunerClasses,
        ftcDashboardClasses = emptyList(),
        forceReload = forceReload,
    )

    private fun allocateStubContext(): Context {
        val unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe")
        unsafeField.isAccessible = true
        val unsafe = unsafeField.get(null)
        val allocateMethod = unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
        return allocateMethod.invoke(unsafe, android.content.ContextWrapper::class.java) as Context
    }

    private fun assertAdapterHoldsNoStrongReferenceToClassLoader(
        adapter: PedroTunerAdapter,
        staleLoader: ClassLoader,
    ) {
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        val queue = ArrayDeque<Any>()
        queue.add(adapter)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (!visited.add(current)) continue
            assertFalse(current === staleLoader, "PedroTunerAdapter strongly retains stale ClassLoader")
            if (current is Class<*>) {
                assertFalse(current.classLoader === staleLoader, "PedroTunerAdapter strongly retains Class from stale ClassLoader: ${current.name}")
                continue
            }
            if (current is java.lang.ref.Reference<*>) {
                // WeakReference / SoftReference are non-strong references; do not traverse referent
                continue
            }
            when (current) {
                is Iterable<*> -> current.forEach { if (it != null) queue.add(it) }
                is Map<*, *> -> current.forEach { (k, v) ->
                    if (k != null) queue.add(k)
                    if (v != null) queue.add(v)
                }
                is Array<*> -> current.forEach { if (it != null) queue.add(it) }
                else -> {
                    val clazz = current.javaClass
                    assertFalse(clazz.classLoader === staleLoader, "PedroTunerAdapter strongly retains object from stale ClassLoader: ${clazz.name}")
                    if (clazz.name.startsWith("com.flashftc.")) {
                        var c: Class<*>? = clazz
                        while (c != null && c != Any::class.java) {
                            for (f in c.declaredFields) {
                                if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                                f.isAccessible = true
                                val v = f.get(current)
                                if (v != null) queue.add(v)
                            }
                            c = c.superclass
                        }
                    }
                }
            }
        }
    }

    companion object {
        private val HOT_PACKAGES = listOf("org.firstinspires.ftc.teamcode")

        private fun compileJava(
            outputDir: File,
            sources: Map<String, String>,
            classpath: List<File> = emptyList(),
        ) {
            val toolProvider = Class.forName("javax.tools.ToolProvider")
            val compiler = toolProvider.getMethod("getSystemJavaCompiler").invoke(null)
                ?: error("JDK ToolProvider.getSystemJavaCompiler() unavailable")
            val srcRoot = File(outputDir.parentFile, "${outputDir.name}_src").apply { mkdirs() }
            outputDir.mkdirs()

            val javaFiles = sources.map { (relPath, code) ->
                File(srcRoot, relPath).apply {
                    parentFile?.mkdirs()
                    writeText(code)
                }
            }

            val args = mutableListOf("-d", outputDir.absolutePath)
            if (classpath.isNotEmpty()) {
                args.add("-cp")
                args.add(classpath.joinToString(File.pathSeparator) { it.absolutePath })
            }
            javaFiles.forEach { args.add(it.absolutePath) }

            val err = ByteArrayOutputStream()
            val toolInterface = Class.forName("javax.tools.Tool")
            val runMethod = toolInterface.getMethod(
                "run",
                InputStream::class.java,
                OutputStream::class.java,
                OutputStream::class.java,
                Array<String>::class.java,
            )
            val exitCode = runMethod.invoke(compiler, null, null, err, args.toTypedArray()) as Int
            assertEquals(0, exitCode) {
                "Compilation failed (exit=$exitCode):\n${err.toString("UTF-8")}"
            }
        }

        // Exact bytecode-verified mirrors of com.pedropathing:tuning:1.0.1 classes (from javap -p -c)
        private val TUNER_ANNOTATION_SOURCE = """
            package com.pedropathing.tuning.autotune;
            import java.lang.annotation.ElementType;
            import java.lang.annotation.Retention;
            import java.lang.annotation.RetentionPolicy;
            import java.lang.annotation.Target;
            @Retention(RetentionPolicy.RUNTIME)
            @Target(ElementType.METHOD)
            public @interface Tuner {
                String name() default "";
            }
        """.trimIndent()

        private val PROCEDURE_SOURCE = """
            package com.pedropathing.tuning.autotune;
            public abstract class Procedure {
                public final String name;
                public final String description;
                public Procedure(String name, String description) {
                    this.name = name;
                    this.description = description;
                }
                public abstract void run() throws InterruptedException;
            }
        """.trimIndent()

        private val TUNER_REGISTRAR_SOURCE = """
            package com.pedropathing.tuning.autotune;
            import java.util.ArrayList;
            import java.util.Collections;
            import java.util.List;
            import java.util.concurrent.atomic.AtomicInteger;
            public class TunerRegistrar {
                private static final List<RegisteredProcedure> procedures = new ArrayList<>();
                private static final AtomicInteger NEXT_ID = new AtomicInteger(1);

                public static void register(String name, Procedure procedure) {
                    procedures.add(new RegisteredProcedure(name.isEmpty() ? procedure.name : name, procedure));
                }

                public static void deregisterAll() {
                    procedures.clear();
                }

                public static List<RegisteredProcedure> getProcedures() {
                    return Collections.unmodifiableList(procedures);
                }

                public static RegisteredProcedure getProcedure(String id) {
                    return procedures.stream()
                        .filter(p -> p.id.equals(id))
                        .findFirst()
                        .orElse(null);
                }

                public static class RegisteredProcedure {
                    public final String name;
                    public final String id;
                    public final Procedure procedure;
                    public RegisteredProcedure(String name, Procedure procedure) {
                        this.name = name;
                        this.procedure = procedure;
                        this.id = "nid-" + NEXT_ID.getAndIncrement();
                    }
                }
            }
        """.trimIndent()

        private val TUNER_SCANNER_SOURCE = """
            package com.pedropathing.tuning.autotune;
            import java.lang.reflect.Method;
            import java.lang.reflect.Modifier;
            import java.util.Arrays;
            import java.util.List;
            import java.util.stream.Collectors;
            public class TunerScanner {
                public static final TunerScanner INSTANCE = new TunerScanner();
                public void scan(ClassLoader loader, Class<?> clazz) {
                    List<Method> factories = Arrays.stream(clazz.getDeclaredMethods())
                        .filter(m -> m.isAnnotationPresent(Tuner.class))
                        .collect(Collectors.toList());
                    for (Method factory : factories) {
                        if (!Modifier.isStatic(factory.getModifiers())) {
                            throw new IllegalArgumentException("Not static");
                        }
                        if (factory.getParameterTypes().length != 0) {
                            throw new IllegalArgumentException("Has params");
                        }
                        if (factory.getReturnType() != Procedure.class) {
                            throw new IllegalArgumentException("Wrong return type");
                        }
                        factory.setAccessible(true);
                        try {
                            Procedure p = (Procedure) factory.invoke(null);
                            Tuner t = factory.getAnnotation(Tuner.class);
                            TunerRegistrar.register(t.name(), p);
                        } catch (ReflectiveOperationException e) {
                            throw new RuntimeException(e);
                        }
                    }
                }
                public void unload(ClassLoader loader, Class<?> clazz) {
                    TunerRegistrar.deregisterAll();
                }
            }
        """.trimIndent()

        private val TUNING_SESSION_SOURCE = """
            package com.pedropathing.tuning.autotune;
            public final class TuningSession {
                private static final Object sessionLock = new Object();
                private static TuningSession currentSession;
                private static volatile boolean lastAborted = false;
                private final Procedure procedure;

                private TuningSession(Procedure procedure) {
                    this.procedure = procedure;
                }

                public static void startTestSession(Procedure procedure) {
                    synchronized (sessionLock) {
                        lastAborted = false;
                        currentSession = new TuningSession(procedure);
                    }
                }

                public static boolean wasAborted() {
                    return lastAborted;
                }

                static void abort() {
                    synchronized (sessionLock) {
                        if (currentSession != null) {
                            lastAborted = true;
                            currentSession = null;
                        }
                    }
                }
            }
        """.trimIndent()

        private val IMAGE_REGISTRAR_SOURCE = """
            package com.pedropathing.tuning.autotune;
            import java.io.ByteArrayInputStream;
            import java.io.InputStream;
            import java.util.HashMap;
            import java.util.Map;
            import java.util.concurrent.Callable;
            import java.util.concurrent.atomic.AtomicInteger;
            public final class ImageRegistrar {
                private static final Map<String, Image> images = new HashMap<>();
                private static final AtomicInteger NEXT_ID = new AtomicInteger(1);

                static final class Image {
                    public final Callable<InputStream> data;
                    public final String mimeType;
                    Image(Callable<InputStream> data, String mimeType) {
                        this.data = data;
                        this.mimeType = mimeType;
                    }
                }

                static Map<String, Image> getImages() {
                    return new HashMap<>(images);
                }

                public static String registerPNG(Callable<InputStream> data) {
                    String id = "img-" + NEXT_ID.getAndIncrement();
                    images.put(id, new Image(data, "image/png"));
                    return id;
                }

                public static String registerAssetPNG(String assetPath) {
                    return registerPNG(() -> new ByteArrayInputStream(assetPath.getBytes()));
                }
            }
        """.trimIndent()
    }
}
