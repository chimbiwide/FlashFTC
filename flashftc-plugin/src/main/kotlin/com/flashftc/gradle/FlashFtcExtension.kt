package com.flashftc.gradle

import com.flashftc.protocol.FlashConstants
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import javax.inject.Inject

/**
 * Gradle DSL configuration extension (`flashFtc { ... }`) for FTC `:TeamCode` modules.
 */
abstract class FlashFtcExtension @Inject constructor(objects: ObjectFactory) {
    /** Package prefixes eligible for child-first hot-reloading. Defaults to `org.firstinspires.ftc.teamcode`. */
    val hotReloadPackages: ListProperty<String> = objects.listProperty(String::class.java)
        .convention(listOf(FlashConstants.DEFAULT_HOT_RELOAD_PACKAGE))

    /** Additional package prefixes that must stay pinned in the base APK ClassLoader. */
    val pinnedPackages: ListProperty<String> = objects.listProperty(String::class.java)
        .convention(emptyList())

    /** Additional fully-qualified class names that must stay pinned in the base APK ClassLoader. */
    val pinnedClasses: ListProperty<String> = objects.listProperty(String::class.java)
        .convention(emptyList())

    /** Connection mode: `AUTO` (default), `USB`, `WIFI`, or `SERIAL`. */
    val connectionMode: Property<String> = objects.property(String::class.java)
        .convention("AUTO")

    /** Explicit ADB serial when `connectionMode = "SERIAL"` (e.g. `de55d91bca8a7af5` or `192.168.43.1:5555`). */
    val serial: Property<String> = objects.property(String::class.java)
        .convention("")

    /** Default Control Hub Wi-Fi ADB host. */
    val wifiHost: Property<String> = objects.property(String::class.java)
        .convention(FlashConstants.DEFAULT_WIFI_HOST)

    /** Default Control Hub Wi-Fi ADB port. */
    val wifiPort: Property<Int> = objects.property(Int::class.java)
        .convention(FlashConstants.DEFAULT_WIFI_ADB_PORT)

    /** Automatically try `adb connect <wifiHost>:<wifiPort>` in AUTO mode if no USB hub is attached. */
    val autoConnectWifi: Property<Boolean> = objects.property(Boolean::class.java)
        .convention(true)

    /** Prefer wired USB over Wi-Fi when both are connected in AUTO mode. */
    val preferUsb: Property<Boolean> = objects.property(Boolean::class.java)
        .convention(true)

    /** Loopback TCP port of FlashFTC's embedded HotReloadServer on the Control Hub. */
    val serverPort: Property<Int> = objects.property(Int::class.java)
        .convention(FlashConstants.DEFAULT_SERVER_PORT)

    /** Android min-api passed to D8 desugaring (24 matches FTC SDK 12 & Control Hub API 25). */
    val minApi: Property<Int> = objects.property(Int::class.java)
        .convention(24)

    /** Android build variant to compile for hot-loading (defaults to `debug`). */
    val variant: Property<String> = objects.property(String::class.java)
        .convention("debug")

    /** If true, force-stop an actively running OpMode during deploy instead of queuing until STOP. */
    val forceStopActiveOpMode: Property<Boolean> = objects.property(Boolean::class.java)
        .convention(false)

    /** Optional explicit path to the `adb` binary; auto-detected when blank. */
    val adbPath: Property<String> = objects.property(String::class.java)
        .convention("")

    /** Automatically launch FtcRobotControllerActivity if it is stopped when deploying. */
    val autoLaunchRobotController: Property<Boolean> = objects.property(Boolean::class.java)
        .convention(true)

    /**
     * Controls gzip compression of the deploy payload: `"AUTO"` (default), `"TRUE"`, or `"FALSE"`.
     * - `"AUTO"`: automatically enables gzip over Wi-Fi when payload > 4 KB, and keeps raw
     *   uncompressed streaming over wired USB where USB 2.0 throughput beats CPU gzip latency.
     * - `"TRUE"`: always gzip-compress deploy payloads.
     * - `"FALSE"`: never gzip-compress deploy payloads.
     */
    val compressPayload: Property<String> = objects.property(String::class.java)
        .convention("AUTO")

    /**
     * Enables persistent per-class intermediate D8 dexing + fast merge in
     * `build/intermediates/flashftc/dex-cache/` so 1-file edits only re-dex modified classes.
     * Defaults to `true`.
     */
    val incrementalDex: Property<Boolean> = objects.property(Boolean::class.java)
        .convention(true)

    /**
     * Enables compact delta DEX fast-path payloads (`delta.dex` + `delta-manifest.json`) when
     * only a small number of classes changed since the last deployed generation and no classes
     * were deleted. Falls back automatically to a full merged DEX on `DELTA_BASE_MISMATCH`.
     * Defaults to `true`.
     */
    val deltaDex: Property<Boolean> = objects.property(Boolean::class.java)
        .convention(true)

    /**
     * Stabilizes `:FtcRobotController`'s `APP_BUILD_TIME` BuildConfig field during flash-only
     * invocations (`flashDex`, `flashDeploy`, `flashLoad`, etc.) so `:FtcRobotController` stays
     * UP-TO-DATE instead of recompiling on every hot-reload due to `new Date()` in stock FTC
     * `FtcRobotController/build.gradle`. Normal APK builds (`assembleDebug`, `installDebug`)
     * are completely untouched. Defaults to `true`.
     */
    val stabilizeFtcBuildTime: Property<Boolean> = objects.property(Boolean::class.java)
        .convention(true)

    /**
     * Automatically adds `debugImplementation(runtimeCoordinate)` when neither `implementation`,
     * `debugImplementation`, nor `api` already declares `flashftc-runtime`.
     *
     * Because it injects into `debugImplementation`, competition `release` APKs never bundle
     * `flashftc-runtime`, while new FTC teams only need a single `id 'com.flashftc'` line.
     * Defaults to `true`.
     */
    val autoAddRuntime: Property<Boolean> = objects.property(Boolean::class.java)
        .convention(true)

    /**
     * Maven coordinate injected into `debugImplementation` when [autoAddRuntime] is `true`.
     * Defaults to `"<pluginGroup>:flashftc-runtime:<pluginVersion>"`
     * (e.g. `"com.flashftc:flashftc-runtime:0.5.0"`).
     */
    val runtimeCoordinate: Property<String> = objects.property(String::class.java)
        .convention("${FlashFtcPlugin.resolvePluginGroup()}:flashftc-runtime:${FlashFtcPlugin.resolvePluginVersion()}")

    /**
     * Controls whether the Robot Controller sends a live non-blocking toast notification to the
     * Driver Station when `flashDeploy` or `flashClear` completes. When `false`, appends
     * `?toast=false` to the runtime HTTP request. Defaults to `true`.
     */
    val notifyDriverStation: Property<Boolean> = objects.property(Boolean::class.java)
        .convention(true)
}
