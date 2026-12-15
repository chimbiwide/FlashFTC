package com.flashftc.daemon

import com.flashftc.adb.AdbDevice
import com.flashftc.adb.ConnectionConfig
import com.flashftc.adb.ConnectionManager
import com.flashftc.adb.FlashServerUnreachableException
import com.flashftc.adb.FlashTransportClient
import com.flashftc.protocol.DeployResult
import com.flashftc.protocol.DeployStatus
import com.flashftc.protocol.FlashManifest
import com.flashftc.protocol.RuntimeStatus

data class TransportDeployOutcome(
    val result: DeployResult,
    val appliedManifest: FlashManifest,
    val wireDexBytes: Int,
    val usedDelta: Boolean,
    val deltaFallback: Boolean,
    val usedGzip: Boolean,
    val stagedOffline: Boolean = false,
)

/**
 * Abstraction over Control Hub ADB transport so `WarmProjectSession` uses persistent HTTP/1.1
 * Keep-Alive sessions in production ([AdbDeployTransport]) and deterministic mocks in JUnit tests.
 */
interface DeployTransport {
    fun resolveDevice(config: ConnectionConfig): AdbDevice

    fun getStatus(device: AdbDevice, config: ConnectionConfig): RuntimeStatus?

    fun deploy(
        device: AdbDevice,
        config: ConnectionConfig,
        manifest: FlashManifest,
        dexBytes: ByteArray,
        fullPayloadProvider: () -> Pair<FlashManifest, ByteArray>,
        forceStop: Boolean,
        forceReload: Boolean,
        compress: Boolean?,
        autoLaunchRobotController: Boolean,
        toast: Boolean = true,
    ): TransportDeployOutcome

    fun clear(device: AdbDevice, config: ConnectionConfig, toast: Boolean = true): DeployResult

    fun closeAll() {}
}

/**
 * Production ADB transport backed by `flashftc-adb`'s thread-safe warm [PersistentFlashSession]
 * pool (`Connection: keep-alive`), giving 0 ms tunnel setup overhead across consecutive deploys.
 */
class AdbDeployTransport : DeployTransport {
    override fun resolveDevice(config: ConnectionConfig): AdbDevice {
        val manager = ConnectionManager(config)
        return manager.resolveTarget(config)
    }

    override fun getStatus(device: AdbDevice, config: ConnectionConfig): RuntimeStatus? {
        val manager = ConnectionManager(config)
        val client = FlashTransportClient(manager.protocol, config.serverPort, usePersistentPool = true)
        return try {
            client.getStatus(device.serial)
        } catch (_: FlashServerUnreachableException) {
            null
        }
    }

    override fun deploy(
        device: AdbDevice,
        config: ConnectionConfig,
        manifest: FlashManifest,
        dexBytes: ByteArray,
        fullPayloadProvider: () -> Pair<FlashManifest, ByteArray>,
        forceStop: Boolean,
        forceReload: Boolean,
        compress: Boolean?,
        autoLaunchRobotController: Boolean,
        toast: Boolean,
    ): TransportDeployOutcome {
        val manager = ConnectionManager(config)
        val client = FlashTransportClient(manager.protocol, config.serverPort, usePersistentPool = true)

        var usedDelta = manifest.isDelta
        var deltaFallback = false
        var finalManifest = manifest
        var finalDexBytes = dexBytes

        val trackedFullProvider: () -> Pair<FlashManifest, ByteArray> = {
            val (fm, fd) = fullPayloadProvider()
            usedDelta = false
            deltaFallback = true
            finalManifest = fm
            finalDexBytes = fd
            fm to fd
        }

        fun sendOnce(): DeployResult {
            return if (manifest.isDelta) {
                client.deployDeltaOrFull(
                    device = device,
                    manifest = manifest,
                    dexBytes = dexBytes,
                    fullPayloadProvider = trackedFullProvider,
                    forceStop = forceStop,
                    forceReload = forceReload,
                    compress = compress,
                    toast = toast,
                )
            } else {
                client.deployDirect(
                    device = device,
                    manifest = manifest,
                    dexBytes = dexBytes,
                    forceStop = forceStop,
                    forceReload = forceReload,
                    compress = compress,
                    toast = toast,
                )
            }
        }

        val result = try {
            sendOnce()
        } catch (_: FlashServerUnreachableException) {
            var serverReady = false
            if (autoLaunchRobotController) {
                val started = runCatching { manager.ensureRobotControllerRunning(device) }.getOrDefault(false)
                if (started) {
                    val deadline = System.currentTimeMillis() + 12_000L
                    while (System.currentTimeMillis() < deadline) {
                        Thread.sleep(250)
                        if (client.ping(device.serial)) {
                            serverReady = true
                            break
                        }
                    }
                }
            }

            if (!serverReady) {
                // Offline staged push MUST always push a full standalone DEX, never a delta!
                val (stagedManifest, stagedDex) = if (manifest.isDelta) {
                    val (fm, fd) = fullPayloadProvider()
                    usedDelta = false
                    deltaFallback = true
                    finalManifest = fm
                    finalDexBytes = fd
                    fm to fd
                } else {
                    manifest to dexBytes
                }
                client.pushStaged(device.serial, stagedManifest, stagedDex)
                val stagedResult = DeployResult(
                    status = DeployStatus.QUEUED,
                    message = "FlashFTC runtime offline; pushed full staged payload to /sdcard/FIRST/flashftc/staged",
                    generationId = stagedManifest.generationId,
                    sha256 = stagedManifest.sha256,
                )
                return TransportDeployOutcome(
                    result = stagedResult,
                    appliedManifest = stagedManifest,
                    wireDexBytes = stagedDex.size,
                    usedDelta = false,
                    deltaFallback = deltaFallback,
                    usedGzip = false,
                    stagedOffline = true,
                )
            }

            // Reset tracking before retry after Robot Controller boot (new process has empty hub state)
            usedDelta = manifest.isDelta
            deltaFallback = false
            finalManifest = manifest
            finalDexBytes = dexBytes
            sendOnce()
        }

        val usedGzip = compress ?: FlashTransportClient.shouldAutoCompress(device.transport, finalDexBytes.size)
        return TransportDeployOutcome(
            result = result,
            appliedManifest = finalManifest,
            wireDexBytes = finalDexBytes.size,
            usedDelta = usedDelta,
            deltaFallback = deltaFallback,
            usedGzip = usedGzip,
            stagedOffline = false,
        )
    }

    override fun clear(device: AdbDevice, config: ConnectionConfig, toast: Boolean): DeployResult {
        val manager = ConnectionManager(config)
        val client = FlashTransportClient(manager.protocol, config.serverPort, usePersistentPool = true)
        runCatching { client.clearStaged(device.serial) }
        return try {
            client.clear(device.serial, toast = toast)
        } catch (_: FlashServerUnreachableException) {
            DeployResult(
                status = DeployStatus.CLEARED,
                message = "Cleared staged sdcard payload (Robot Controller runtime not running)",
            )
        }
    }

    override fun closeAll() {
        FlashTransportClient.closeAllWarmSessions()
    }
}
