package com.flashftc.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.File

class ClassfileAnnotationScannerTest {
    @Test
    fun `detects Pinned, transitive subclasses, HotReloadExclude, and R classes`(@TempDir tmp: File) {
        val classes = listOf(
            emitClass(tmp, "org/firstinspires/ftc/teamcode/teleOp/QualTeleRed"),
            emitClass(tmp, "org/firstinspires/ftc/teamcode/game/PoseStorage", pinned = true, includeSubclasses = true),
            emitClass(
                tmp,
                "org/firstinspires/ftc/teamcode/game/ExtendedPoseStorage",
                superName = "org/firstinspires/ftc/teamcode/game/PoseStorage",
            ),
            emitClass(tmp, "org/firstinspires/ftc/teamcode/game/PoseStorage\$Companion"),
            emitClass(tmp, "org/firstinspires/ftc/teamcode/OnlySelfPinned", pinned = true, includeSubclasses = false),
            emitClass(
                tmp,
                "org/firstinspires/ftc/teamcode/ChildOfSelfPinned",
                superName = "org/firstinspires/ftc/teamcode/OnlySelfPinned",
            ),
            emitClass(tmp, "org/firstinspires/ftc/teamcode/ExcludedHelper", excluded = true),
            emitClass(tmp, "org/firstinspires/ftc/teamcode/R\$raw"),
            emitClass(tmp, "org/firstinspires/ftc/teamcode/BuildConfig"),
            emitClass(tmp, "com/other/library/ExternalThing"),
        )

        val outcome = ClassfileAnnotationScanner.scanAndFilter(
            classFiles = classes,
            hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
            configuredPinnedClasses = emptySet(),
            configuredPinnedPackages = emptyList(),
        )

        val included = outcome.includedClasses.map { it.binaryName }.toSet()
        assertEquals(
            setOf(
                "org.firstinspires.ftc.teamcode.teleOp.QualTeleRed",
                "org.firstinspires.ftc.teamcode.ChildOfSelfPinned",
            ),
            included,
        )

        assertTrue("org.firstinspires.ftc.teamcode.game.PoseStorage" in outcome.pinnedClassNames)
        assertTrue("org.firstinspires.ftc.teamcode.game.ExtendedPoseStorage" in outcome.pinnedClassNames)
        assertTrue("org.firstinspires.ftc.teamcode.game.PoseStorage\$Companion" in outcome.pinnedClassNames)
        assertTrue("org.firstinspires.ftc.teamcode.OnlySelfPinned" in outcome.pinnedClassNames)
        assertFalse("org.firstinspires.ftc.teamcode.ChildOfSelfPinned" in outcome.pinnedClassNames)
        assertTrue("org.firstinspires.ftc.teamcode.ExcludedHelper" in outcome.excludedClassNames)
        assertTrue("org.firstinspires.ftc.teamcode.R\$raw" in outcome.excludedClassNames)
        assertTrue("org.firstinspires.ftc.teamcode.BuildConfig" in outcome.excludedClassNames)
    }

    @Test
    fun `pre-indexes OpModes, Disabled exclusions, registrars, reload hooks, and all hardware annotations`(@TempDir tmp: File) {
        val classes = listOf(
            // Valid concrete public OpModes
            emitClass(
                tmp,
                "org/firstinspires/ftc/teamcode/ActiveTele",
                classAnnotations = listOf(TELEOP_DESC),
            ),
            emitClass(
                tmp,
                "org/firstinspires/ftc/teamcode/ActiveAuto",
                classAnnotations = listOf(AUTONOMOUS_DESC),
            ),
            // Disabled / non-concrete / non-public / pinned / excluded OpModes must NOT be indexed
            emitClass(
                tmp,
                "org/firstinspires/ftc/teamcode/DisabledTele",
                classAnnotations = listOf(TELEOP_DESC, DISABLED_DESC),
            ),
            emitClass(
                tmp,
                "org/firstinspires/ftc/teamcode/DisabledAuto",
                classAnnotations = listOf(AUTONOMOUS_DESC, DISABLED_DESC),
            ),
            emitClass(
                tmp,
                "org/firstinspires/ftc/teamcode/AbstractBaseTele",
                access = Opcodes.ACC_PUBLIC or Opcodes.ACC_ABSTRACT,
                classAnnotations = listOf(TELEOP_DESC),
            ),
            emitClass(
                tmp,
                "org/firstinspires/ftc/teamcode/PackagePrivateTele",
                access = 0,
                classAnnotations = listOf(TELEOP_DESC),
            ),
            emitClass(
                tmp,
                "org/firstinspires/ftc/teamcode/PinnedTele",
                pinned = true,
                classAnnotations = listOf(TELEOP_DESC),
            ),
            emitClass(
                tmp,
                "org/firstinspires/ftc/teamcode/ExcludedTele",
                excluded = true,
                classAnnotations = listOf(TELEOP_DESC),
            ),
            // Registrar method
            emitClass(
                tmp,
                "org/firstinspires/ftc/teamcode/CustomRegistrar",
                methods = listOf(MethodSpec("registerOpModes", Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, listOf(REGISTRAR_DESC))),
            ),
            // Lifecycle hooks (static Java method, Kotlin object instance method, combined, and @Disabled class with hook)
            emitClass(
                tmp,
                "org/firstinspires/ftc/teamcode/StaticBeforeHook",
                methods = listOf(MethodSpec("onBefore", Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, listOf(BEFORE_DESC))),
            ),
            emitClass(
                tmp,
                "org/firstinspires/ftc/teamcode/KotlinObjectAfterHook",
                methods = listOf(MethodSpec("onAfter", Opcodes.ACC_PUBLIC, listOf(AFTER_DESC))),
            ),
            emitClass(
                tmp,
                "org/firstinspires/ftc/teamcode/BothHooksAndDisabled",
                classAnnotations = listOf(TELEOP_DESC, DISABLED_DESC),
                methods = listOf(
                    MethodSpec("before", Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, listOf(BEFORE_DESC)),
                    MethodSpec("after", Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, listOf(AFTER_DESC)),
                ),
            ),
            // All 7 FTC hardware device annotations
            emitClass(tmp, "org/firstinspires/ftc/teamcode/hw/MyI2c", classAnnotations = listOf("$HW_PKG/I2cDeviceType;")),
            emitClass(tmp, "org/firstinspires/ftc/teamcode/hw/MyMotor", classAnnotations = listOf("$HW_PKG/MotorType;")),
            emitClass(tmp, "org/firstinspires/ftc/teamcode/hw/MyServo", classAnnotations = listOf("$HW_PKG/ServoType;")),
            emitClass(tmp, "org/firstinspires/ftc/teamcode/hw/MyAnalog", classAnnotations = listOf("$HW_PKG/AnalogSensorType;")),
            emitClass(tmp, "org/firstinspires/ftc/teamcode/hw/MyDigital", classAnnotations = listOf("$HW_PKG/DigitalIoDeviceType;")),
            emitClass(tmp, "org/firstinspires/ftc/teamcode/hw/MyDeviceProps", classAnnotations = listOf("$HW_PKG/DeviceProperties;")),
            emitClass(tmp, "org/firstinspires/ftc/teamcode/hw/MyDevicesProps", classAnnotations = listOf("$HW_PKG/DevicesProperties;")),
            // Pinned hardware class should NOT appear in hardwareClasses
            emitClass(tmp, "org/firstinspires/ftc/teamcode/hw/PinnedMotor", pinned = true, classAnnotations = listOf("$HW_PKG/MotorType;")),
            // Regular helper class
            emitClass(tmp, "org/firstinspires/ftc/teamcode/PlainHelper"),
            // Interface flag check
            emitClass(tmp, "org/firstinspires/ftc/teamcode/MyInterface", access = Opcodes.ACC_PUBLIC or Opcodes.ACC_INTERFACE or Opcodes.ACC_ABSTRACT),
        )

        val outcome = ClassfileAnnotationScanner.scanAndFilter(
            classFiles = classes,
            hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
            configuredPinnedClasses = emptySet(),
            configuredPinnedPackages = emptyList(),
        )

        assertEquals(
            listOf(
                "org.firstinspires.ftc.teamcode.ActiveAuto",
                "org.firstinspires.ftc.teamcode.ActiveTele",
            ),
            outcome.opModeClasses,
        )
        assertEquals(
            listOf("org.firstinspires.ftc.teamcode.CustomRegistrar"),
            outcome.registrarClasses,
        )
        assertEquals(
            listOf(
                "org.firstinspires.ftc.teamcode.BothHooksAndDisabled",
                "org.firstinspires.ftc.teamcode.StaticBeforeHook",
            ),
            outcome.beforeReloadClasses,
        )
        assertEquals(
            listOf(
                "org.firstinspires.ftc.teamcode.BothHooksAndDisabled",
                "org.firstinspires.ftc.teamcode.KotlinObjectAfterHook",
            ),
            outcome.afterReloadClasses,
        )
        assertEquals(
            listOf(
                "org.firstinspires.ftc.teamcode.hw.MyAnalog",
                "org.firstinspires.ftc.teamcode.hw.MyDeviceProps",
                "org.firstinspires.ftc.teamcode.hw.MyDevicesProps",
                "org.firstinspires.ftc.teamcode.hw.MyDigital",
                "org.firstinspires.ftc.teamcode.hw.MyI2c",
                "org.firstinspires.ftc.teamcode.hw.MyMotor",
                "org.firstinspires.ftc.teamcode.hw.MyServo",
            ),
            outcome.hardwareClasses,
        )

        val iface = outcome.includedClasses.first { it.binaryName == "org.firstinspires.ftc.teamcode.MyInterface" }
        assertTrue(iface.isInterface)
        val helper = outcome.includedClasses.first { it.binaryName == "org.firstinspires.ftc.teamcode.PlainHelper" }
        assertFalse(helper.isInterface)
        assertEquals(64, helper.contentSha256.length)
    }

    @Test
    fun `contentSha256 detects bytecode changes`(@TempDir tmp: File) {
        val f1 = emitClass(tmp, "org/firstinspires/ftc/teamcode/Sample", version = Opcodes.V1_8)
        val scan1 = ClassfileAnnotationScanner.scanAndFilter(
            listOf(f1), listOf("org.firstinspires.ftc.teamcode"), emptySet(), emptyList()
        )
        val hash1 = scan1.includedClasses.single().contentSha256

        // Rewrite with an extra method -> different SHA-256
        val f2 = emitClass(
            tmp,
            "org/firstinspires/ftc/teamcode/Sample",
            methods = listOf(MethodSpec("extra", Opcodes.ACC_PUBLIC, emptyList())),
        )
        val scan2 = ClassfileAnnotationScanner.scanAndFilter(
            listOf(f2), listOf("org.firstinspires.ftc.teamcode"), emptySet(), emptyList()
        )
        val hash2 = scan2.includedClasses.single().contentSha256

        assertNotEquals(hash1, hash2)
    }

    @Test
    fun `scans real Shogun-BioBuzz compiled classes when present`() {
        val repoRoot = listOf(
            File("/home/user/develop/FlashFTC/Test-FTC-Repos/Shogun-BioBuzz"),
            File("/home/user/develop/FlashFTC/Shogun-BioBuzz"),
        ).firstOrNull { it.isDirectory }
        val ktDir = repoRoot?.let { File(it, "TeamCode/build/tmp/kotlin-classes/debug") }
        val jvDir = repoRoot?.let { File(it, "TeamCode/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes") }
        assumeTrue(ktDir != null && ktDir.isDirectory && jvDir != null && jvDir.isDirectory, "Shogun-BioBuzz compiled classes not present")

        val files = (ktDir!!.walkTopDown() + jvDir!!.walkTopDown())
            .filter { it.isFile && it.name.endsWith(".class") }
            .toList()
        assumeTrue(files.isNotEmpty())

        val outcome = ClassfileAnnotationScanner.scanAndFilter(
            classFiles = files,
            hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
            configuredPinnedClasses = setOf(
                "org.firstinspires.ftc.teamcode.PanelsSwitch",
                "org.firstinspires.ftc.teamcode.LimelightProxySwitch",
                "org.firstinspires.ftc.teamcode.game.PoseStorage",
            ),
            configuredPinnedPackages = emptyList(),
        )

        assertTrue(outcome.includedClasses.size >= 100, "Expected >=100 hot classes, got ${outcome.includedClasses.size}")
        assertTrue(outcome.opModeClasses.size in 8..30, "Expected ~12 OpModes, got ${outcome.opModeClasses}")
        assertTrue(outcome.opModeClasses.size < outcome.includedClasses.size / 4)
        assertTrue(
            "org.firstinspires.ftc.teamcode.pedro.Tuning" in outcome.pedroTunerClasses,
            "Expected Shogun-BioBuzz pedro.Tuning to be pre-indexed, got ${outcome.pedroTunerClasses}",
        )
    }

    @Test
    fun `pre-indexes Panels Configurable, Pedro Tuner, and FTC Dashboard Config with exclusions`(@TempDir tmp: File) {
        val classes = listOf(
            // Panels @Configurable (included)
            emitClass(
                tmp,
                "org/firstinspires/ftc/teamcode/dash/PanelsSettings",
                classAnnotations = listOf(PANELS_CONFIGURABLE_DESC),
            ),
            // Panels @Configurable + @IgnoreConfigurable (MUST be excluded!)
            emitClass(
                tmp,
                "org/firstinspires/ftc/teamcode/dash/IgnoredPanelsSettings",
                classAnnotations = listOf(PANELS_CONFIGURABLE_DESC, PANELS_IGNORE_DESC),
            ),
            // Panels @Configurable + @Pinned (MUST be excluded!)
            emitClass(
                tmp,
                "org/firstinspires/ftc/teamcode/dash/PinnedPanelsSettings",
                pinned = true,
                classAnnotations = listOf(PANELS_CONFIGURABLE_DESC),
            ),
            // Pedro @Tuner static method (included)
            emitClass(
                tmp,
                "org/firstinspires/ftc/teamcode/pedro/Tuning",
                methods = listOf(
                    MethodSpec("mecanum", Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, listOf(PEDRO_TUNER_DESC)),
                ),
            ),
            // Pedro @Tuner non-runtime annotation (MUST be excluded!)
            emitClass(
                tmp,
                "org/firstinspires/ftc/teamcode/pedro/InvisibleTuner",
                methods = listOf(
                    MethodSpec("hidden", Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, listOf(PEDRO_TUNER_DESC), visible = false),
                ),
            ),
            // FTC Dashboard @Config (included)
            emitClass(
                tmp,
                "org/firstinspires/ftc/teamcode/dash/DriveConstants",
                classAnnotations = listOf(FTC_DASHBOARD_CONFIG_DESC),
            ),
            // FTC Dashboard @Config + @Disabled (MUST be excluded!)
            emitClass(
                tmp,
                "org/firstinspires/ftc/teamcode/dash/DisabledDashConfig",
                classAnnotations = listOf(FTC_DASHBOARD_CONFIG_DESC, DISABLED_DESC),
            ),
            // Combined @TeleOp + @Config + @Configurable + @Tuner (included in ALL 4 lists!)
            emitClass(
                tmp,
                "org/firstinspires/ftc/teamcode/dash/ComboOpMode",
                classAnnotations = listOf(TELEOP_DESC, FTC_DASHBOARD_CONFIG_DESC, PANELS_CONFIGURABLE_DESC),
                methods = listOf(
                    MethodSpec("tunerFactory", Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, listOf(PEDRO_TUNER_DESC)),
                ),
            ),
            // Regular class with no dashboard annotations
            emitClass(tmp, "org/firstinspires/ftc/teamcode/dash/PlainClass"),
        )

        val outcome = ClassfileAnnotationScanner.scanAndFilter(
            classFiles = classes,
            hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
            configuredPinnedClasses = emptySet(),
            configuredPinnedPackages = emptyList(),
        )

        assertEquals(
            listOf(
                "org.firstinspires.ftc.teamcode.dash.ComboOpMode",
                "org.firstinspires.ftc.teamcode.dash.PanelsSettings",
            ),
            outcome.panelsConfigClasses,
        )
        assertEquals(
            listOf(
                "org.firstinspires.ftc.teamcode.dash.ComboOpMode",
                "org.firstinspires.ftc.teamcode.pedro.Tuning",
            ),
            outcome.pedroTunerClasses,
        )
        assertEquals(
            listOf(
                "org.firstinspires.ftc.teamcode.dash.ComboOpMode",
                "org.firstinspires.ftc.teamcode.dash.DriveConstants",
            ),
            outcome.ftcDashboardConfigClasses,
        )
        assertEquals(
            listOf("org.firstinspires.ftc.teamcode.dash.ComboOpMode"),
            outcome.opModeClasses,
        )
    }

    private data class MethodSpec(
        val name: String,
        val access: Int,
        val annotations: List<String>,
        val visible: Boolean = true,
    )

    private fun emitClass(
        root: File,
        internalName: String,
        superName: String = "java/lang/Object",
        access: Int = Opcodes.ACC_PUBLIC,
        version: Int = Opcodes.V1_8,
        pinned: Boolean = false,
        includeSubclasses: Boolean = true,
        excluded: Boolean = false,
        classAnnotations: List<String> = emptyList(),
        methods: List<MethodSpec> = emptyList(),
    ): File {
        val cw = ClassWriter(0)
        cw.visit(version, access, internalName, null, superName, null)
        if (pinned) {
            val av = cw.visitAnnotation("Lcom/flashftc/annotations/Pinned;", true)
            av.visit("includeSubclasses", includeSubclasses)
            av.visitEnd()
        }
        if (excluded) {
            cw.visitAnnotation("Lcom/flashftc/annotations/HotReloadExclude;", true).visitEnd()
        }
        for (desc in classAnnotations) {
            cw.visitAnnotation(desc, true).visitEnd()
        }
        for (m in methods) {
            val mv = cw.visitMethod(m.access, m.name, "()V", null, null)
            for (ann in m.annotations) {
                mv.visitAnnotation(ann, m.visible).visitEnd()
            }
            if ((access and Opcodes.ACC_ABSTRACT) == 0 && (m.access and Opcodes.ACC_ABSTRACT) == 0) {
                mv.visitCode()
                mv.visitInsn(Opcodes.RETURN)
                mv.visitMaxs(0, 1)
            }
            mv.visitEnd()
        }
        cw.visitEnd()

        val outFile = File(root, "$internalName.class")
        outFile.parentFile.mkdirs()
        outFile.writeBytes(cw.toByteArray())
        return outFile
    }

    companion object {
        private const val TELEOP_DESC = "Lcom/qualcomm/robotcore/eventloop/opmode/TeleOp;"
        private const val AUTONOMOUS_DESC = "Lcom/qualcomm/robotcore/eventloop/opmode/Autonomous;"
        private const val DISABLED_DESC = "Lcom/qualcomm/robotcore/eventloop/opmode/Disabled;"
        private const val REGISTRAR_DESC = "Lcom/qualcomm/robotcore/eventloop/opmode/OpModeRegistrar;"
        private const val BEFORE_DESC = "Lcom/flashftc/annotations/OnBeforeHotReload;"
        private const val AFTER_DESC = "Lcom/flashftc/annotations/OnAfterHotReload;"
        private const val HW_PKG = "Lcom/qualcomm/robotcore/hardware/configuration/annotations"
        private const val PANELS_CONFIGURABLE_DESC = "Lcom/bylazar/configurables/annotations/Configurable;"
        private const val PANELS_IGNORE_DESC = "Lcom/bylazar/configurables/annotations/IgnoreConfigurable;"
        private const val PEDRO_TUNER_DESC = "Lcom/pedropathing/tuning/autotune/Tuner;"
        private const val FTC_DASHBOARD_CONFIG_DESC = "Lcom/acmerobotics/dashboard/config/Config;"
    }
}
