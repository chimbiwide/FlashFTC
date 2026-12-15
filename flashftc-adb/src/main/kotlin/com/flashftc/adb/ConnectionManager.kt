package com.flashftc.adb

import com.flashftc.protocol.FlashConstants

/**
 * Manages wired USB and Wi-Fi ADB connections to FTC Control Hubs and Robot Controller phones.
 */
class ConnectionManager(
    val protocol: AdbProtocol = AdbProtocol(),
) {
    constructor(config: ConnectionConfig) : this(
        AdbProtocol(
            host = config.adbHost,
            port = config.adbPort,
            connectTimeoutMs = config.connectTimeoutMs,
            readTimeoutMs = config.readTimeoutMs,
            explicitAdbPath = config.adbPath,
        )
    )

    fun listDevices(): List<AdbDevice> = protocol.listDevices()

    /**
     * Resolves the best target FTC Control Hub / Robot Controller according to [config].
     *
     * Resolution rules:
     * - [ConnectionMode.SERIAL]: targets `config.serial` (auto-connects over Wi-Fi if serial is `host:port`)
     * - [ConnectionMode.USB]: strictly selects an online wired USB device (preferring Control Hubs)
     * - [ConnectionMode.WIFI]: connects to `wifiHost:wifiPort` if not already online and selects it
     * - [ConnectionMode.AUTO]: prefers wired USB (when `preferUsb=true`) -> existing Wi-Fi device ->
     *   auto-connects `wifiHost:wifiPort` when `autoConnectWifi=true`
     */
    fun resolveTarget(config: ConnectionConfig = ConnectionConfig()): AdbDevice {
        return when (config.mode) {
            ConnectionMode.SERIAL -> resolveExplicitSerial(config)
            ConnectionMode.USB -> resolveUsb(config)
            ConnectionMode.WIFI -> resolveWifi(config)
            ConnectionMode.AUTO -> resolveAuto(config)
        }
    }

    private fun resolveExplicitSerial(config: ConnectionConfig): AdbDevice {
        val targetSerial = config.serial?.trim().orEmpty()
        if (targetSerial.isEmpty()) {
            throw AdbConnectionException("ConnectionMode.SERIAL requires a non-empty 'serial'.")
        }
        var devices = protocol.listDevices()
        var match = devices.firstOrNull { it.serial == targetSerial }
        if ((match == null || !match.isOnline) && targetSerial.contains(':')) {
            protocol.connectWifi(targetSerial)
            devices = protocol.listDevices()
            match = devices.firstOrNull { it.serial == targetSerial }
        }
        if (match == null) {
            throw AdbConnectionException(
                "Target ADB serial '$targetSerial' not found. Connected devices: ${formatDevices(devices)}"
            )
        }
        if (!match.isOnline) {
            throw AdbConnectionException(
                "Target ADB device '${match.serial}' is not online (state=${match.state})."
            )
        }
        return match
    }

    private fun resolveUsb(config: ConnectionConfig): AdbDevice {
        val devices = protocol.listDevices()
        val usbDevices = devices.filter { it.transport == TransportType.USB && it.isOnline }
        if (usbDevices.isEmpty()) {
            val offlineUsb = devices.filter { it.transport == TransportType.USB }
            val hint = if (offlineUsb.isNotEmpty()) {
                " Found offline/unauthorized USB devices: ${formatDevices(offlineUsb)}."
            } else {
                " Check USB cable and Linux udev rules (REV Control Hub VID:PID 2207:0011)."
            }
            throw AdbConnectionException("No online wired USB FTC device found.$hint")
        }
        return pickBestFtcDevice(usbDevices)
    }

    private fun resolveWifi(
        config: ConnectionConfig,
        cachedDevices: List<AdbDevice>? = null,
    ): AdbDevice {
        val address = config.wifiAddress
        var devices = cachedDevices ?: protocol.listDevices()
        val existing = devices.firstOrNull { it.serial == address && it.isOnline }
        if (existing != null) return existing

        // Clean stale offline TCP entry before reconnecting
        if (devices.any { it.serial == address && !it.isOnline }) {
            runCatching { protocol.disconnectWifi(address) }
        }

        protocol.connectWifi(address)
        devices = protocol.listDevices()
        val connected = devices.firstOrNull { it.serial == address && it.isOnline }
            ?: throw AdbConnectionException(
                "Connected to $address, but device did not come online. Devices: ${formatDevices(devices)}"
            )
        return connected
    }

    private fun resolveAuto(config: ConnectionConfig): AdbDevice {
        val devices = protocol.listDevices()
        val onlineUsb = devices.filter { it.transport == TransportType.USB && it.isOnline }
        val onlineWifi = devices.filter { it.transport == TransportType.WIFI && it.isOnline }
        val usbHubs = onlineUsb.filter { it.isControlHub }
        val wifiHubs = onlineWifi.filter { it.isControlHub }

        // Fast path: Control Hub directly identified via `host:devices-l` (zero shell calls)
        if (config.preferUsb) {
            if (usbHubs.isNotEmpty()) return usbHubs.first()
            if (onlineUsb.isNotEmpty() && wifiHubs.isEmpty()) return pickBestFtcDevice(onlineUsb)
            if (wifiHubs.isNotEmpty()) return wifiHubs.first()
            if (onlineUsb.isNotEmpty()) return pickBestFtcDevice(onlineUsb)
            if (onlineWifi.isNotEmpty()) return pickBestFtcDevice(onlineWifi)
        } else {
            if (wifiHubs.isNotEmpty()) return wifiHubs.first()
            if (onlineWifi.isNotEmpty() && usbHubs.isEmpty()) return pickBestFtcDevice(onlineWifi)
            if (usbHubs.isNotEmpty()) return usbHubs.first()
            if (onlineWifi.isNotEmpty()) return pickBestFtcDevice(onlineWifi)
            if (onlineUsb.isNotEmpty()) return pickBestFtcDevice(onlineUsb)
        }

        if (config.autoConnectWifi) {
            return try {
                resolveWifi(config, cachedDevices = devices)
            } catch (wifiErr: Exception) {
                throw AdbConnectionException(
                    "No wired USB device found and automatic Wi-Fi ADB connect to ${config.wifiAddress} failed: ${wifiErr.message}",
                    wifiErr
                )
            }
        }

        throw AdbConnectionException(
            "No online ADB devices found. Plug in the Control Hub over USB or enable Wi-Fi ADB (${config.wifiAddress})."
        )
    }

    /**
     * Picks the best FTC Robot Controller candidate when multiple devices are attached:
     * 1. Single online device (zero shell calls)
     * 2. Known Control Hub model/product from `host:devices-l` metadata (zero shell calls)
     * 3. Single physical device alongside emulator(s) (zero shell calls)
     * 4. Device with `com.qualcomm.ftcrobotcontroller` installed (only if ambiguous across multiple phones)
     * 5. First available online device
     */
    private fun pickBestFtcDevice(candidates: List<AdbDevice>): AdbDevice {
        if (candidates.size == 1) return candidates.first()

        candidates.firstOrNull { it.isControlHub }?.let { return it }

        val physical = candidates.filterNot { it.isEmulator }
        if (physical.size == 1) return physical.first()

        val searchOrder = if (physical.isNotEmpty()) physical else candidates
        for (candidate in searchOrder) {
            val hasRc = runCatching {
                protocol.shell(candidate.serial, "pm path ${FlashConstants.ROBOT_CONTROLLER_PACKAGE}")
                    .contains("package:")
            }.getOrDefault(false)
            if (hasRc) return candidate
        }
        return searchOrder.first()
    }

    /**
     * Connects to a Control Hub over Wi-Fi ADB.
     */
    fun connectWifi(
        host: String = FlashConstants.DEFAULT_WIFI_HOST,
        port: Int = FlashConstants.DEFAULT_WIFI_ADB_PORT,
    ): AdbDevice {
        return resolveWifi(ConnectionConfig(mode = ConnectionMode.WIFI, wifiHost = host, wifiPort = port))
    }

    /**
     * Bootstraps Wi-Fi ADB from an existing wired USB connection:
     * 1. Queries `wlan0` IP on the Control Hub (defaults to `192.168.43.1`)
     * 2. Enables `adbd` TCP/IP listener on [port] (default 5555)
     * 3. Connects ADB over Wi-Fi to `<ip>:<port>`
     */
    fun enableWifiAdbFromUsb(
        usbSerial: String? = null,
        port: Int = FlashConstants.DEFAULT_WIFI_ADB_PORT,
        connectImmediately: Boolean = true,
    ): Pair<String, AdbDevice?> {
        val usbDevice = if (usbSerial != null) {
            resolveExplicitSerial(ConnectionConfig(mode = ConnectionMode.SERIAL, serial = usbSerial))
        } else {
            resolveUsb(ConnectionConfig(mode = ConnectionMode.USB))
        }

        val info = inspectHub(usbDevice)
        val ip = info.wlanIp ?: FlashConstants.DEFAULT_WIFI_HOST

        if (info.adbTcpPort != port) {
            protocol.enableTcpIp(usbDevice.serial, port)
            Thread.sleep(1_200)
        }

        val address = "$ip:$port"
        val wifiDevice = if (connectImmediately) {
            runCatching { connectWifi(ip, port) }.getOrNull()
        } else {
            null
        }
        return address to wifiDevice
    }

    /** Queries detailed Control Hub / Robot Controller metadata over ADB shell. */
    fun inspectHub(device: AdbDevice): HubInfo {
        val script = listOf(
            "echo RELEASE=$(getprop ro.build.version.release)",
            "echo SDK=$(getprop ro.build.version.sdk)",
            "echo ABI=$(getprop ro.product.cpu.abi)",
            "echo TCPPORT=$(getprop persist.adb.tcp.port)",
            "echo SERVPORT=$(getprop service.adb.tcp.port)",
            "echo WLAN=$(ip -f inet addr show wlan0 2>/dev/null | grep -oE 'inet [0-9.]+' | head -n1 | cut -d' ' -f2)",
            "echo RCPKG=$(pm path ${FlashConstants.ROBOT_CONTROLLER_PACKAGE} 2>/dev/null | head -n1)",
            "echo RCPID=$(pidof ${FlashConstants.ROBOT_CONTROLLER_PACKAGE} 2>/dev/null || ps | grep ${FlashConstants.ROBOT_CONTROLLER_PACKAGE} | grep -v grep | head -n1 | awk '{print $2}')",
        ).joinToString("; ")

        val output = protocol.shell(device.serial, script)
        val props = HashMap<String, String>()
        for (line in output.lineSequence()) {
            val eq = line.indexOf('=')
            if (eq > 0) {
                props[line.substring(0, eq).trim()] = line.substring(eq + 1).trim()
            }
        }

        val tcpPort = props["SERVPORT"]?.toIntOrNull()?.takeIf { it > 0 }
            ?: props["TCPPORT"]?.toIntOrNull()?.takeIf { it > 0 }
        val rcPid = props["RCPID"]?.split(Regex("\\s+"))?.firstOrNull()?.toIntOrNull()

        return HubInfo(
            device = device,
            androidRelease = props["RELEASE"].orEmpty(),
            sdkInt = props["SDK"]?.toIntOrNull() ?: 0,
            cpuAbi = props["ABI"].orEmpty(),
            wlanIp = props["WLAN"]?.takeIf { it.isNotBlank() },
            adbTcpPort = tcpPort,
            robotControllerInstalled = props["RCPKG"].orEmpty().startsWith("package:"),
            robotControllerRunning = rcPid != null && rcPid > 0,
            robotControllerPid = rcPid,
        )
    }

    /**
     * Starts the FTC Robot Controller activity if it is not currently running (single fast shell call).
     *
     * Launches `PermissionValidatorWrapper` first (the real `MAIN/LAUNCHER` entry point on FTC SDK 12.0+,
     * avoiding a double-activity redirect through `FtcRobotControllerActivity`) and falls back to
     * [FlashConstants.ROBOT_CONTROLLER_ACTIVITY] on older SDKs where the wrapper does not exist.
     */
    fun ensureRobotControllerRunning(device: AdbDevice): Boolean {
        val pkg = FlashConstants.ROBOT_CONTROLLER_PACKAGE
        val launcherActivity = ROBOT_CONTROLLER_LAUNCHER_ACTIVITY
        val fallbackActivity = FlashConstants.ROBOT_CONTROLLER_ACTIVITY
        val script =
            "PID=\$(pidof $pkg 2>/dev/null || ps | grep $pkg | grep -v grep | head -n1 | awk '{print \$2}'); " +
                "if [ -n \"\$PID\" ]; then echo RUNNING:\$PID; " +
                "else OUT=\$(am start -n $pkg/$launcherActivity 2>&1); " +
                "case \"\$OUT\" in *\"Error type 3\"*|*\"does not exist\"*) " +
                "am start -n $pkg/$fallbackActivity 2>&1 ;; " +
                "*) printf '%s\\n' \"\$OUT\" ;; esac; fi"
        val output = protocol.shell(device.serial, script)
        if (output.lineSequence().any { it.startsWith("RUNNING:") }) {
            return false
        }
        if (output.contains("does not exist", ignoreCase = true) ||
            output.contains("Error type 3", ignoreCase = true)
        ) {
            throw AdbConnectionException(
                "FTC Robot Controller ($pkg) is not installed on ${device.displayName}."
            )
        }
        return true
    }

    private fun formatDevices(devices: List<AdbDevice>): String {
        if (devices.isEmpty()) return "<none>"
        return devices.joinToString(", ") { "${it.serial}[${it.transport}/${it.state}]" }
    }

    companion object {
        internal const val ROBOT_CONTROLLER_LAUNCHER_ACTIVITY =
            "org.firstinspires.ftc.robotcontroller.internal.PermissionValidatorWrapper"
    }
}
