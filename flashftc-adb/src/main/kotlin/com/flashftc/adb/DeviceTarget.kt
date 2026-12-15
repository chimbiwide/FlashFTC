package com.flashftc.adb

import com.flashftc.protocol.FlashConstants

enum class TransportType {
    USB,
    WIFI,
}

enum class ConnectionMode {
    /** Prefer wired USB Control Hub if attached; fall back to Wi-Fi ADB (auto-connecting if configured). */
    AUTO,
    /** Strictly use a wired USB ADB connection. */
    USB,
    /** Strictly use a Wi-Fi (TCP/IP) ADB connection. */
    WIFI,
    /** Target an explicit ADB serial (either a USB serial or `host:port`). */
    SERIAL,
    ;

    companion object {
        fun parse(value: String): ConnectionMode = when (value.trim().uppercase()) {
            "AUTO", "" -> AUTO
            "USB", "WIRED" -> USB
            "WIFI", "WI-FI", "TCP", "WIRELESS" -> WIFI
            "SERIAL" -> SERIAL
            else -> throw IllegalArgumentException(
                "Unsupported connection mode '$value'. Expected one of: AUTO, USB, WIFI, SERIAL"
            )
        }
    }
}

data class AdbDevice(
    val serial: String,
    val state: String,
    val transport: TransportType,
    val model: String? = null,
    val product: String? = null,
    val device: String? = null,
    val usbPort: String? = null,
    val transportId: String? = null,
) {
    val isOnline: Boolean get() = state == "device"

    val isEmulator: Boolean get() = serial.startsWith("emulator-")

    val isControlHub: Boolean
        get() {
            val combined = listOfNotNull(model, product, device).joinToString(" ").lowercase()
            return combined.contains("control_hub") ||
                combined.contains("control hub") ||
                combined.contains("controlhub") ||
                combined.contains("rev_control") ||
                combined.contains("ch_v1") ||
                combined.contains("ch_v2") ||
                combined.contains("rk3328") ||
                combined.contains("dragonboard") ||
                serial == "${FlashConstants.DEFAULT_WIFI_HOST}:${FlashConstants.DEFAULT_WIFI_ADB_PORT}"
        }

    val displayName: String
        get() {
            val cleanModel = model?.replace('_', ' ') ?: device ?: "Android Device"
            return "${transport.name}: $serial ($cleanModel)"
        }
}

data class HubInfo(
    val device: AdbDevice,
    val androidRelease: String,
    val sdkInt: Int,
    val cpuAbi: String,
    val wlanIp: String?,
    val adbTcpPort: Int?,
    val robotControllerInstalled: Boolean,
    val robotControllerRunning: Boolean,
    val robotControllerPid: Int?,
)

data class ConnectionConfig(
    val mode: ConnectionMode = ConnectionMode.AUTO,
    val serial: String? = null,
    val wifiHost: String = FlashConstants.DEFAULT_WIFI_HOST,
    val wifiPort: Int = FlashConstants.DEFAULT_WIFI_ADB_PORT,
    val autoConnectWifi: Boolean = true,
    val preferUsb: Boolean = true,
    val serverPort: Int = FlashConstants.DEFAULT_SERVER_PORT,
    val connectTimeoutMs: Int = 5_000,
    val readTimeoutMs: Int = 30_000,
    val adbHost: String = "127.0.0.1",
    val adbPort: Int = 5037,
    val adbPath: String? = null,
) {
    val wifiAddress: String get() = "$wifiHost:$wifiPort"
}

open class AdbException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

open class AdbProtocolException(message: String, cause: Throwable? = null) : AdbException(message, cause)

/**
 * Thrown when `host:transport:<serial>` succeeded (ADB server is up and device is online)
 * but opening a `tcp:<remotePort>` loopback tunnel on the device failed or closed immediately.
 */
class AdbDeviceTcpException(
    val serial: String,
    val remotePort: Int,
    message: String,
    cause: Throwable? = null,
) : AdbProtocolException(message, cause)

open class AdbConnectionException(message: String, cause: Throwable? = null) : AdbException(message, cause)

/**
 * Thrown by [FlashTransportClient] when the Control Hub is reachable via ADB, but the embedded
 * FlashFTC `HotReloadServer` on `127.0.0.1:<serverPort>` refused or immediately closed the TCP tunnel.
 *
 * Distinct from ADB daemon failures ([AdbConnectionException]), offline/missing devices
 * ([AdbProtocolException]), timeouts, and HTTP/runtime deploy errors so callers can skip `ping()`
 * on the happy path and only launch the Robot Controller or push a staged payload on this exception.
 */
class FlashServerUnreachableException(
    val serial: String,
    val serverPort: Int,
    message: String = "FlashFTC runtime server (127.0.0.1:$serverPort) is not reachable on $serial",
    cause: Throwable? = null,
) : AdbConnectionException(message, cause)
