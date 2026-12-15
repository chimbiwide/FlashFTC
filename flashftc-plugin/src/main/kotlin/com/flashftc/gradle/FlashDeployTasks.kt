package com.flashftc.gradle

import com.flashftc.adb.AdbConnectionException
import com.flashftc.adb.ConnectionConfig
import com.flashftc.adb.ConnectionManager
import com.flashftc.adb.ConnectionMode
import com.flashftc.adb.FlashServerUnreachableException
import com.flashftc.adb.FlashTransportClient
import com.flashftc.protocol.DeployStatus
import com.flashftc.protocol.FlashManifest
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.UntrackedTask
import java.io.File

internal fun buildConnectionConfig(
    mode: String,
    serial: String?,
    wifiHost: String,
    wifiPort: Int,
    autoConnectWifi: Boolean,
    preferUsb: Boolean,
    serverPort: Int,
    adbPath: String?,
): ConnectionConfig = ConnectionConfig(
    mode = ConnectionMode.parse(mode),
    serial = serial?.takeIf { it.isNotBlank() },
    wifiHost = wifiHost,
    wifiPort = wifiPort,
    autoConnectWifi = autoConnectWifi,
    preferUsb = preferUsb,
    serverPort = serverPort,
    adbPath = adbPath?.takeIf { it.isNotBlank() },
)

internal fun parseCompressOption(raw: String?): Boolean? {
    val normalized = raw?.trim()?.lowercase().orEmpty()
    return when (normalized) {
        "", "auto" -> null
        "true", "yes", "1", "on", "gzip" -> true
        "false", "no", "0", "off", "none", "raw" -> false
        else -> throw IllegalArgumentException(
            "Invalid flashFtc.compressPayload value '$raw'. Expected AUTO, TRUE, or FALSE."
        )
    }
}

/**
 * Deploys the compiled `payload.dex` + `manifest.json` to a REV Control Hub or Robot Controller
 * over wired USB ADB or Wi-Fi ADB and hot-swaps TeamCode live without restarting the app.
 */
@UntrackedTask(because = "Deploys hot-load payload directly to an external FTC Control Hub over ADB")
abstract class FlashDeployTask : DefaultTask() {
    @get:InputDirectory
    abstract val payloadDirectory: DirectoryProperty

    @get:Input
    abstract val connectionMode: Property<String>

    @get:Input
    @get:Optional
    abstract val serial: Property<String>

    @get:Input
    abstract val wifiHost: Property<String>

    @get:Input
    abstract val wifiPort: Property<Int>

    @get:Input
    abstract val autoConnectWifi: Property<Boolean>

    @get:Input
    abstract val preferUsb: Property<Boolean>

    @get:Input
    abstract val serverPort: Property<Int>

    @get:Input
    abstract val forceStopActiveOpMode: Property<Boolean>

    @get:Input
    abstract val forceReload: Property<Boolean>

    @get:Input
    @get:Optional
    abstract val adbPath: Property<String>

    @get:Input
    abstract val autoLaunchRobotController: Property<Boolean>

    @get:Input
    @get:Optional
    abstract val compressPayload: Property<String>

    @TaskAction
    fun deploy() {
        val totalStart = System.nanoTime()
        val payloadDir = payloadDirectory.get().asFile
        val dexFile = File(payloadDir, "payload.dex")
        val manifestFile = File(payloadDir, "manifest.json")
        require(dexFile.isFile && manifestFile.isFile) {
            "FlashFTC payload missing in ${payloadDir.absolutePath}. Run flashDex first."
        }

        val manifest = FlashManifest.fromJson(manifestFile.readText(Charsets.UTF_8))
        val dexBytes = dexFile.readBytes()
        val compressOpt = parseCompressOption(compressPayload.orNull)

        val config = buildConnectionConfig(
            mode = connectionMode.get(),
            serial = serial.orNull,
            wifiHost = wifiHost.get(),
            wifiPort = wifiPort.get(),
            autoConnectWifi = autoConnectWifi.get(),
            preferUsb = preferUsb.get(),
            serverPort = serverPort.get(),
            adbPath = adbPath.orNull,
        )

        val manager = ConnectionManager(config)
        val device = manager.resolveTarget(config)
        val transport = FlashTransportClient(manager.protocol, config.serverPort)
        val forceStop = forceStopActiveOpMode.get()
        val force = forceReload.get()

        // Single-shot zero-copy direct deploy: skips ping() round-trip on the happy path!
        var transferStart = System.nanoTime()
        val result = try {
            transport.deployDirect(
                device = device,
                manifest = manifest,
                dexBytes = dexBytes,
                forceStop = forceStop,
                forceReload = force,
                compress = compressOpt,
            )
        } catch (_: FlashServerUnreachableException) {
            var serverReady = false
            if (autoLaunchRobotController.get()) {
                val started = runCatching { manager.ensureRobotControllerRunning(device) }.getOrDefault(false)
                if (started) {
                    logger.lifecycle("FlashFTC: Launching FTC Robot Controller on ${device.displayName}...")
                    val deadline = System.currentTimeMillis() + 12_000L
                    while (System.currentTimeMillis() < deadline) {
                        Thread.sleep(250)
                        if (transport.ping(device.serial)) {
                            serverReady = true
                            break
                        }
                    }
                }
            }

            if (!serverReady) {
                logger.warn(
                    "FlashFTC runtime server (127.0.0.1:${config.serverPort}) is not responding on ${device.displayName}. " +
                        "Pushing staged payload via ADB sync instead. Ensure a base APK containing flashftc-runtime is installed!"
                )
                transport.pushStaged(device.serial, manifest, dexBytes)
                logger.lifecycle(
                    "FlashFTC Staged Push Complete [${device.displayName}] -> ${manifest.generationId} (${"%.1f".format(dexBytes.size / 1024.0)} KB). " +
                        "Payload will load automatically when the Robot Controller with flashftc-runtime starts."
                )
                return
            }

            transferStart = System.nanoTime()
            transport.deployDirect(
                device = device,
                manifest = manifest,
                dexBytes = dexBytes,
                forceStop = forceStop,
                forceReload = force,
                compress = compressOpt,
            )
        }

        val roundTripMs = (System.nanoTime() - transferStart) / 1_000_000L
        val totalMs = (System.nanoTime() - totalStart) / 1_000_000L

        val teleOpCount = result.opModes.count { it.flavor.equals("TELEOP", ignoreCase = true) }
        val autoCount = result.opModes.count { it.flavor.equals("AUTONOMOUS", ignoreCase = true) }
        val usedGzip = compressOpt ?: FlashTransportClient.shouldAutoCompress(device.transport, dexBytes.size)
        val wireMode = if (usedGzip) "gzip" else "raw"
        val breakdown = if (
            result.dexWriteMs > 0L || result.classLoaderMs > 0L || result.scanMs > 0L ||
            result.swapMs > 0L || result.notifyMs > 0L
        ) {
            " [write=${result.dexWriteMs}ms, load=${result.classLoaderMs}ms, scan=${result.scanMs}ms, swap=${result.swapMs}ms, notify=${result.notifyMs}ms]"
        } else {
            ""
        }

        logger.lifecycle("")
        logger.lifecycle("⚡ FlashFTC Hot-Load [${device.displayName}]")
        logger.lifecycle("   Status:   ${result.status} — ${result.message}")
        logger.lifecycle(
            "   Payload:  ${"%.1f".format(dexBytes.size / 1024.0)} KB (${manifest.classCount} classes, preIndexed=${manifest.preIndexed}, sha256=${manifest.sha256.take(12)})"
        )
        if (result.opModes.isNotEmpty()) {
            logger.lifecycle("   OpModes:  ${result.opModes.size} registered ($teleOpCount TeleOp, $autoCount Autonomous)")
        }
        logger.lifecycle(
            "   Timing:   transfer+swap ${roundTripMs}ms ($wireMode, on-hub ${result.reloadTimeMs}ms$breakdown) | deploy total ${totalMs}ms"
        )
        logger.lifecycle("")

        if (result.status == DeployStatus.ERROR) {
            val details = result.errorDetails?.let { "\n$it" }.orEmpty()
            throw AdbConnectionException("FlashFTC hot-load failed on ${device.displayName}: ${result.message}$details")
        }
    }
}

/**
 * Inspects attached wired USB & Wi-Fi ADB Control Hubs and live FlashFTC runtime status.
 */
@UntrackedTask(because = "Queries live device and runtime status over ADB")
abstract class FlashStatusTask : DefaultTask() {
    @get:Input
    abstract val connectionMode: Property<String>

    @get:Input
    @get:Optional
    abstract val serial: Property<String>

    @get:Input
    abstract val wifiHost: Property<String>

    @get:Input
    abstract val wifiPort: Property<Int>

    @get:Input
    abstract val autoConnectWifi: Property<Boolean>

    @get:Input
    abstract val preferUsb: Property<Boolean>

    @get:Input
    abstract val serverPort: Property<Int>

    @get:Input
    @get:Optional
    abstract val adbPath: Property<String>

    @TaskAction
    fun checkStatus() {
        val config = buildConnectionConfig(
            mode = connectionMode.get(),
            serial = serial.orNull,
            wifiHost = wifiHost.get(),
            wifiPort = wifiPort.get(),
            autoConnectWifi = autoConnectWifi.get(),
            preferUsb = preferUsb.get(),
            serverPort = serverPort.get(),
            adbPath = adbPath.orNull,
        )
        val manager = ConnectionManager(config)
        val devices = manager.listDevices()

        logger.lifecycle("FlashFTC ADB Devices (${devices.size}):")
        if (devices.isEmpty()) {
            logger.lifecycle("  <none connected>")
        } else {
            for (d in devices) {
                logger.lifecycle("  - ${d.displayName} [state=${d.state}, controlHub=${d.isControlHub}]")
            }
        }

        val target = manager.resolveTarget(config)
        val hub = manager.inspectHub(target)
        logger.lifecycle("")
        logger.lifecycle("Active Target: ${target.displayName}")
        logger.lifecycle("  Android:     ${hub.androidRelease} (API ${hub.sdkInt}, ${hub.cpuAbi})")
        logger.lifecycle("  Wi-Fi ADB:   ${hub.wlanIp ?: "n/a"}:${hub.adbTcpPort ?: config.wifiPort}")
        logger.lifecycle(
            "  RC App:      installed=${hub.robotControllerInstalled}, running=${hub.robotControllerRunning} (pid=${hub.robotControllerPid ?: "none"})"
        )

        val transport = FlashTransportClient(manager.protocol, config.serverPort)
        val status = try {
            transport.getStatus(target.serial)
        } catch (_: FlashServerUnreachableException) {
            logger.lifecycle("  FlashFTC:    NOT REACHABLE on loopback:${config.serverPort} (install a base APK with flashftc-runtime)")
            return
        }

        logger.lifecycle("  FlashFTC:    ONLINE (v${status.runtimeVersion}, uptime=${status.uptimeMs / 1000}s)")
        logger.lifecycle("  Base APK:    fp=${status.baseApkFingerprint?.take(12) ?: "n/a"}")
        logger.lifecycle("  Hot-Loaded:  ${status.hotLoaded} (gen=${status.generationId ?: "base-apk"}, sha=${status.sha256?.take(12) ?: "-"})")
        logger.lifecycle("  OpMode:      active=${status.activeOpMode ?: "none"} (running=${status.opModeRunning}, pending=${status.pendingGenerationId ?: "none"})")
        if (status.loadedOpModes.isNotEmpty()) {
            logger.lifecycle("  Loaded OpModes (${status.loadedOpModes.size}):")
            for (op in status.loadedOpModes) {
                val trans = op.autoTransition?.let { " -> $it" }.orEmpty()
                logger.lifecycle("    [${op.flavor}] ${op.name} (${op.group})$trans")
            }
        }
    }
}

/**
 * Connects ADB to the Control Hub over Wi-Fi (`192.168.43.1:5555` by default), optionally
 * bootstrapping `adb tcpip 5555` from a wired USB connection first (`-Pflash.bootstrap=true`).
 */
@UntrackedTask(because = "Mutates live ADB Wi-Fi connection state")
abstract class FlashConnectWifiTask : DefaultTask() {
    @get:Input
    abstract val wifiHost: Property<String>

    @get:Input
    abstract val wifiPort: Property<Int>

    @get:Input
    abstract val bootstrapFromUsb: Property<Boolean>

    @get:Input
    @get:Optional
    abstract val serial: Property<String>

    @get:Input
    @get:Optional
    abstract val adbPath: Property<String>

    @TaskAction
    fun connectWifi() {
        val config = buildConnectionConfig(
            mode = "WIFI",
            serial = serial.orNull,
            wifiHost = wifiHost.get(),
            wifiPort = wifiPort.get(),
            autoConnectWifi = true,
            preferUsb = false,
            serverPort = 18345,
            adbPath = adbPath.orNull,
        )
        val manager = ConnectionManager(config)

        if (bootstrapFromUsb.get()) {
            val (address, connected) = manager.enableWifiAdbFromUsb(
                usbSerial = serial.orNull?.takeIf { it.isNotBlank() },
                port = wifiPort.get(),
                connectImmediately = true,
            )
            if (connected != null) {
                logger.lifecycle("⚡ FlashFTC Wi-Fi ADB enabled and connected: ${connected.displayName}")
            } else {
                logger.lifecycle(
                    "⚡ FlashFTC enabled TCP/IP ADB on $address via USB. Connect your PC to the Control Hub Wi-Fi and run flashConnectWifi again."
                )
            }
            return
        }

        val device = manager.connectWifi(wifiHost.get(), wifiPort.get())
        logger.lifecycle("⚡ FlashFTC connected over Wi-Fi ADB: ${device.displayName}")
    }
}

/**
 * Clears any persisted hot-loaded bundle on the Control Hub and restores base-APK OpModes live.
 */
@UntrackedTask(because = "Clears live and staged hot-load bundles on an external FTC Control Hub over ADB")
abstract class FlashClearTask : DefaultTask() {
    @get:Input
    abstract val connectionMode: Property<String>

    @get:Input
    @get:Optional
    abstract val serial: Property<String>

    @get:Input
    abstract val wifiHost: Property<String>

    @get:Input
    abstract val wifiPort: Property<Int>

    @get:Input
    abstract val autoConnectWifi: Property<Boolean>

    @get:Input
    abstract val preferUsb: Property<Boolean>

    @get:Input
    abstract val serverPort: Property<Int>

    @get:Input
    @get:Optional
    abstract val adbPath: Property<String>

    @TaskAction
    fun clearHub() {
        val config = buildConnectionConfig(
            mode = connectionMode.get(),
            serial = serial.orNull,
            wifiHost = wifiHost.get(),
            wifiPort = wifiPort.get(),
            autoConnectWifi = autoConnectWifi.get(),
            preferUsb = preferUsb.get(),
            serverPort = serverPort.get(),
            adbPath = adbPath.orNull,
        )
        val manager = ConnectionManager(config)
        val device = manager.resolveTarget(config)
        val transport = FlashTransportClient(manager.protocol, config.serverPort)

        transport.clearStaged(device.serial)
        try {
            val result = transport.clear(device.serial)
            logger.lifecycle("⚡ FlashFTC Clear [${device.displayName}]: ${result.status} — ${result.message}")
        } catch (_: FlashServerUnreachableException) {
            logger.lifecycle("⚡ FlashFTC Clear [${device.displayName}]: Cleared staged sdcard payload (RC runtime not currently running).")
        }
    }
}
