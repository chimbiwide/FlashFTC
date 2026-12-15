package com.flashftc.runtime

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ClassDelegationPolicyTest {
    @Test
    fun `delegates SDK, Android, Kotlin, R, BuildConfig, and Pinned classes parent-first`() {
        val policy = ClassDelegationPolicy(
            hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
            pinnedClasses = listOf("org.firstinspires.ftc.teamcode.game.PoseStorage"),
            pinnedPackages = listOf("org.firstinspires.ftc.teamcode.pinned"),
        )

        // TeamCode classes load child-first
        assertTrue(policy.shouldLoadChildFirst("org.firstinspires.ftc.teamcode.teleOp.QualTeleRed"))
        assertTrue(policy.shouldLoadChildFirst("org.firstinspires.ftc.teamcode.RobotConstants"))
        assertTrue(policy.shouldLoadChildFirst("org.firstinspires.ftc.teamcode.tools.Shooter\$Companion"))

        // Pinned classes, their inner classes, and pinned packages stay parent-first
        assertFalse(policy.shouldLoadChildFirst("org.firstinspires.ftc.teamcode.game.PoseStorage"))
        assertFalse(policy.shouldLoadChildFirst("org.firstinspires.ftc.teamcode.game.PoseStorage\$Companion"))
        assertFalse(policy.shouldLoadChildFirst("org.firstinspires.ftc.teamcode.pinned.NativeHandle"))

        // Generated R / BuildConfig always stay parent-first
        assertFalse(policy.shouldLoadChildFirst("org.firstinspires.ftc.teamcode.R"))
        assertFalse(policy.shouldLoadChildFirst("org.firstinspires.ftc.teamcode.R\$raw"))
        assertFalse(policy.shouldLoadChildFirst("org.firstinspires.ftc.teamcode.BuildConfig"))

        // FTC SDK, Android, Kotlin, FlashFTC, and third-party libraries always stay parent-first
        assertFalse(policy.shouldLoadChildFirst("com.qualcomm.robotcore.eventloop.opmode.OpMode"))
        assertFalse(policy.shouldLoadChildFirst("org.firstinspires.ftc.robotcore.internal.opmode.RegisteredOpModes"))
        assertFalse(policy.shouldLoadChildFirst("com.flashftc.runtime.FlashRuntime"))
        assertFalse(policy.shouldLoadChildFirst("com.pedropathing.follower.Follower"))
        assertFalse(policy.shouldLoadChildFirst("com.bylazar.panels.PanelsConfig"))
        assertFalse(policy.shouldLoadChildFirst("kotlin.jvm.internal.Intrinsics"))
        assertFalse(policy.shouldLoadChildFirst("java.lang.String"))
    }
}
