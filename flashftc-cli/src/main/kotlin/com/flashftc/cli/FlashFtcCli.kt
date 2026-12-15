package com.flashftc.cli

import com.flashftc.adb.AdbDevice
import com.flashftc.adb.AdbException
import com.flashftc.adb.ConnectionConfig
import com.flashftc.adb.ConnectionManager
import com.flashftc.adb.ConnectionMode
import com.flashftc.adb.FlashServerUnreachableException
import com.flashftc.adb.FlashTransportClient
import com.flashftc.adb.PersistentFlashSession
import com.flashftc.protocol.DeployResult
import com.flashftc.protocol.DeployStatus
import com.flashftc.protocol.DexClassNameReader
import com.flashftc.protocol.FlashConstants
import com.flashftc.protocol.FlashManifest
import com.flashftc.protocol.RuntimeStatus
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import kotlin.system.exitProcess

private val BOOLEAN_FLAGS = setOf(
    "force",
    "force-stop",
    "compress",
    "no-compress",
    "no-auto-wifi",
    "prefer-wifi",
    "disconnect",
    "bootstrap",
    "no-initial",
    "no-toast",
    "staged",
    "verbose",
)

private val WATCH_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

fun main(args: Array<String>) {
    if (args.isEmpty() || args[0] in setOf("-h", "--help", "help")) {
        printUsage()
        return
    }

    val command = args[0].lowercase()
    val parsed = parseFlags(args.drop(1))

    try {
        when (command) {
            "devices" -> cmdDevices(parsed)
            "status" -> cmdStatus(parsed)
            "wifi" -> cmdWifi(parsed)
            "deploy" -> cmdDeploy(parsed)
            "watch" -> cmdWatch(parsed)
            "bench" -> cmdBench(parsed)
            "clear" -> cmdClear(parsed)
            "logs" -> cmdLogs(parsed)
            else -> {
                System.err.println("Unknown command: $command")
                printUsage()
                exitProcess(1)
            }
        }
    } catch (e: Exception) {
        System.err.println("Error: ${e.message ?: e.javaClass.simpleName}")
        if (parsed.flags.containsKey("verbose")) {
            e.printStackTrace(System.err)
        }
        exitProcess(1)
    }
}

internal data class ParsedArgs(
    val positionals: List<String>,
    val flags: Map<String, String>,
)

internal fun parseFlags(args: List<String>): ParsedArgs {
    val positionals = ArrayList<String>()
    val flags = LinkedHashMap<String, String>()
    var i = 0
    while (i < args.size) {
        val arg = args[i]
        if (arg.startsWith("--")) {
            val eq = arg.indexOf('=')
            if (eq > 0) {
                flags[arg.substring(2, eq)] = arg.substring(eq + 1)
            } else {
                val key = arg.substring(2)
                if (key !in BOOLEAN_FLAGS && i + 1 < args.size && !args[i + 1].startsWith("--")) {
                    flags[key] = args[++i]
                } else {
                    flags[key] = "true"
                }
            }
        } else {
            positionals.add(arg)
        }
        i++
    }
    return ParsedArgs(positionals, flags)
}

private fun configFrom(parsed: ParsedArgs): ConnectionConfig {
    return ConnectionConfig(
        mode = ConnectionMode.parse(parsed.flags["mode"] ?: "AUTO"),
        serial = parsed.flags["serial"],
        wifiHost = parsed.flags["host"] ?: FlashConstants.DEFAULT_WIFI_HOST,
        wifiPort = parsed.flags["port"]?.toInt() ?: FlashConstants.DEFAULT_WIFI_ADB_PORT,
        autoConnectWifi = parsed.flags["no-auto-wifi"] == null,
        preferUsb = parsed.flags["prefer-wifi"] == null,
        serverPort = parsed.flags["server-port"]?.toInt() ?: FlashConstants.DEFAULT_SERVER_PORT,
        adbPath = parsed.flags["adb"],
    )
}

private fun compressionOverrideFrom(parsed: ParsedArgs): Boolean? = when {
    parsed.flags.containsKey("compress") -> true
    parsed.flags.containsKey("no-compress") -> false
    else -> null
}

private fun cmdDevices(parsed: ParsedArgs) {
    val config = configFrom(parsed)
    val manager = ConnectionManager(config)
    val devices = manager.listDevices()
    if (devices.isEmpty()) {
        println("No ADB devices connected.")
        return
    }
    println("Connected ADB devices (${devices.size}):")
    for (d in devices) {
        val hubTag = if (d.isControlHub) " [Control Hub]" else ""
        println("  ${d.displayName}  state=${d.state}$hubTag")
    }
}

private fun cmdStatus(parsed: ParsedArgs) {
    val config = configFrom(parsed)
    val manager = ConnectionManager(config)
    val target = manager.resolveTarget(config)
    val hub = manager.inspectHub(target)
    println("Target:       ${target.displayName}")
    println("Android:      ${hub.androidRelease} (API ${hub.sdkInt}, ${hub.cpuAbi})")
    println("Wi-Fi ADB:    ${hub.wlanIp ?: "n/a"}:${hub.adbTcpPort ?: config.wifiPort}")
    println("RC App:       installed=${hub.robotControllerInstalled}, running=${hub.robotControllerRunning} (pid=${hub.robotControllerPid ?: "none"})")

    val client = FlashTransportClient(manager.protocol, config.serverPort)
    val status = try {
        client.getStatus(target.serial)
    } catch (_: FlashServerUnreachableException) {
        println("FlashFTC:     NOT REACHABLE on loopback:${config.serverPort}")
        return
    }
    println("FlashFTC:     ONLINE (v${status.runtimeVersion}, uptime=${status.uptimeMs / 1000}s)")
    println("Base APK:     fp=${status.baseApkFingerprint?.take(12) ?: "n/a"}")
    println("Hot-Loaded:   ${status.hotLoaded} (gen=${status.generationId ?: "base-apk"}, sha=${status.sha256?.take(12) ?: "-"})")
    println("OpMode:       active=${status.activeOpMode ?: "none"} (running=${status.opModeRunning}, pending=${status.pendingGenerationId ?: "none"})")
    if (status.detectedDashboards.isNotEmpty()) {
        println("Dashboards:   ${status.detectedDashboards.joinToString(", ")}")
    }
    formatStatusWarningLine(status)?.let { println(it) }
    if (status.loadedOpModes.isNotEmpty()) {
        println("Loaded OpModes (${status.loadedOpModes.size}):")
        for (op in status.loadedOpModes) {
            val trans = op.autoTransition?.let { " -> $it" }.orEmpty()
            println("  [${op.flavor}] ${op.name} (${op.group})$trans")
        }
    }
}

private fun cmdWifi(parsed: ParsedArgs) {
    val config = configFrom(parsed)
    val manager = ConnectionManager(config)
    if (parsed.flags.containsKey("disconnect")) {
        val msg = manager.protocol.disconnectWifi(config.wifiAddress)
        println(msg)
        return
    }
    if (parsed.flags.containsKey("bootstrap")) {
        val (addr, dev) = manager.enableWifiAdbFromUsb(
            usbSerial = config.serial,
            port = config.wifiPort,
            connectImmediately = true,
        )
        if (dev != null) {
            println("Wi-Fi ADB bootstrapped and connected: ${dev.displayName}")
        } else {
            println("TCP/IP ADB enabled on $addr via USB. Join the Control Hub Wi-Fi and run 'flashftc wifi'.")
        }
        return
    }
    val dev = manager.connectWifi(config.wifiHost, config.wifiPort)
    println("Connected over Wi-Fi ADB: ${dev.displayName}")
}

private fun loadPayloadAndManifest(
    dexFile: File,
    explicitManifestFile: File?,
    packagesFlag: String?,
): Pair<FlashManifest, ByteArray> {
    val dexBytes = dexFile.readBytes()
    val manifestFile = explicitManifestFile
        ?: File(dexFile.parentFile, "manifest.json").takeIf { it.isFile }

    val manifest = if (manifestFile != null && manifestFile.isFile) {
        FlashManifest.fromJson(manifestFile.readText(Charsets.UTF_8))
    } else {
        val packages = packagesFlag
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?: listOf(FlashConstants.DEFAULT_HOT_RELOAD_PACKAGE)
        val sha = FlashConstants.sha256Hex(dexBytes)
        val classes = DexClassNameReader.readClassNames(dexBytes)
        FlashManifest(
            generationId = "cli-${System.currentTimeMillis()}-${sha.take(8)}",
            sha256 = sha,
            dexSizeBytes = dexBytes.size.toLong(),
            classCount = classes.size,
            buildTimestampMs = System.currentTimeMillis(),
            hotReloadPackages = packages,
        )
    }
    return manifest to dexBytes
}

private fun cmdDeploy(parsed: ParsedArgs) {
    val dexPath = parsed.positionals.firstOrNull()
        ?: throw IllegalArgumentException("Missing <payload.dex> path. Usage: flashftc deploy <payload.dex>")
    val dexFile = File(dexPath)
    require(dexFile.isFile) { "DEX file not found: ${dexFile.absolutePath}" }

    val explicitManifest = parsed.flags["manifest"]?.let(::File)
    val (manifest, dexBytes) = loadPayloadAndManifest(dexFile, explicitManifest, parsed.flags["packages"])

    val config = configFrom(parsed)
    val manager = ConnectionManager(config)
    val target = manager.resolveTarget(config)
    val client = FlashTransportClient(manager.protocol, config.serverPort)
    val compressOverride = compressionOverrideFrom(parsed)
    val effectiveCompress = compressOverride ?: FlashTransportClient.shouldAutoCompress(target.transport, dexBytes.size)

    val t0 = System.nanoTime()
    val toastEnabled = !parsed.flags.containsKey("no-toast")
    val result = try {
        client.deployDirect(
            device = target,
            manifest = manifest,
            dexBytes = dexBytes,
            forceStop = parsed.flags.containsKey("force-stop"),
            forceReload = parsed.flags.containsKey("force"),
            compress = compressOverride,
            toast = toastEnabled,
        )
    } catch (e: FlashServerUnreachableException) {
        if (parsed.flags.containsKey("staged")) {
            client.pushStaged(target.serial, manifest, dexBytes)
            println(
                "FlashFTC Staged Push [${target.displayName}] -> ${manifest.generationId} " +
                    "(${String.format(Locale.US, "%.1f", dexBytes.size / 1024.0)} KB)"
            )
            return
        }
        throw e
    }
    val ms = (System.nanoTime() - t0) / 1_000_000L

    printDeployResult(target, result, dexBytes.size, effectiveCompress, ms)
    if (result.status == DeployStatus.ERROR) {
        result.errorDetails?.let { System.err.println(it) }
        exitProcess(1)
    }
}

private fun cmdWatch(parsed: ParsedArgs) {
    val dexPath = parsed.positionals.firstOrNull()
        ?: throw IllegalArgumentException("Missing <payload.dex> path. Usage: flashftc watch <payload.dex>")
    val dexFile = File(dexPath).absoluteFile
    val watchDir = dexFile.parentFile
        ?: throw IllegalArgumentException("Cannot watch root path: ${dexFile.absolutePath}")
    require(watchDir.isDirectory) {
        "Parent directory does not exist: ${watchDir.absolutePath}. Run a build once before watching."
    }

    val explicitManifest = parsed.flags["manifest"]?.let { File(it).absoluteFile }
    val manifestFile = explicitManifest ?: File(watchDir, "manifest.json")
    val debounceMs = (parsed.flags["debounce-ms"]?.toLongOrNull() ?: 80L).coerceAtLeast(10L)
    val forceStop = parsed.flags.containsKey("force-stop")
    val forceReload = parsed.flags.containsKey("force")
    val toastEnabled = !parsed.flags.containsKey("no-toast")
    val compressOverride = compressionOverrideFrom(parsed)
    val packagesFlag = parsed.flags["packages"]

    val config = configFrom(parsed)
    val manager = ConnectionManager(config)
    val client = FlashTransportClient(manager.protocol, config.serverPort)

    var cachedTarget: AdbDevice? = runCatching { manager.resolveTarget(config) }.getOrNull()
    var activeSession: PersistentFlashSession? = null
    var lastDeployedSha: String? = null

    fun sessionFor(target: AdbDevice): PersistentFlashSession {
        val existing = activeSession
        if (existing != null && existing.serial == target.serial && !existing.isClosed) {
            return existing
        }
        runCatching { existing?.close() }
        return client.openSession(target.serial).also { activeSession = it }
    }

    fun deployOnce(reason: String) {
        val loaded = readConsistentPayload(dexFile, explicitManifest, manifestFile, packagesFlag)
        if (loaded == null) {
            System.err.println("[${nowStamp()}] Skipped ($reason): ${dexFile.name} not ready or empty")
            return
        }
        val (manifest, dexBytes) = loaded
        val sha = manifest.sha256.ifBlank { FlashConstants.sha256Hex(dexBytes) }
        if (!forceReload && sha == lastDeployedSha) {
            return
        }

        val target = cachedTarget ?: try {
            manager.resolveTarget(config).also { cachedTarget = it }
        } catch (e: Exception) {
            System.err.println("[${nowStamp()}] Waiting for Control Hub: ${e.message}")
            return
        }

        val effectiveCompress = compressOverride ?: FlashTransportClient.shouldAutoCompress(target.transport, dexBytes.size)
        val t0 = System.nanoTime()
        try {
            val session = sessionFor(target)
            val result = session.deployDirect(
                device = target,
                manifest = manifest,
                dexBytes = dexBytes,
                forceStop = forceStop,
                forceReload = forceReload,
                compress = compressOverride,
                toast = toastEnabled,
            )
            val ms = (System.nanoTime() - t0) / 1_000_000L
            if (result.status != DeployStatus.ERROR) {
                lastDeployedSha = sha
            }
            val encodingTag = if (effectiveCompress) "gzip" else "raw"
            val timingSuffix = formatOnHubTimingLine(result, ms)?.let { " | $it" }.orEmpty()
            println(
                "[${nowStamp()}] ${result.status} (${ms}ms, " +
                    "${String.format(Locale.US, "%.1f", dexBytes.size / 1024.0)} KB $encodingTag, " +
                    "sha=${sha.take(8)})$timingSuffix"
            )
            if (result.status == DeployStatus.ERROR) {
                System.err.println("   Error: ${result.message}")
                result.errorDetails?.let { System.err.println(it) }
            }
        } catch (e: FlashServerUnreachableException) {
            System.err.println("[${nowStamp()}] FlashFTC runtime unreachable on ${target.displayName}: ${e.message}")
        } catch (e: AdbException) {
            // Device may have unplugged/reconnected — drop persistent session & re-resolve on next change
            runCatching { activeSession?.close() }
            activeSession = null
            cachedTarget = null
            System.err.println("[${nowStamp()}] ADB error (will re-resolve on next change): ${e.message}")
        } catch (e: Exception) {
            System.err.println("[${nowStamp()}] Deploy failed: ${e.message}")
        }
    }

    val targetLabel = cachedTarget?.displayName ?: "auto (${config.mode})"
    println("FlashFTC Watch active -> $targetLabel (persistent keep-alive)")
    println("   Watching: ${dexFile.absolutePath} (debounce=${debounceMs}ms, Ctrl+C to stop)")

    try {
        if (!parsed.flags.containsKey("no-initial") && dexFile.isFile && dexFile.length() > 0L) {
            deployOnce("initial")
        }

        val watchedNames = buildSet {
            add(dexFile.name)
            if (manifestFile.parentFile == watchDir) {
                add(manifestFile.name)
            }
        }

        FileSystems.getDefault().newWatchService().use { watchService ->
            watchDir.toPath().register(
                watchService,
                StandardWatchEventKinds.ENTRY_CREATE,
                StandardWatchEventKinds.ENTRY_MODIFY,
            )

            while (!Thread.currentThread().isInterrupted) {
                val key = try {
                    watchService.take()
                } catch (_: InterruptedException) {
                    break
                }

                var triggered = false
                for (event in key.pollEvents()) {
                    val kind = event.kind()
                    if (kind == StandardWatchEventKinds.OVERFLOW) {
                        triggered = true
                        continue
                    }
                    val changed = (event.context() as? Path)?.fileName?.toString()
                    if (changed != null && changed in watchedNames) {
                        triggered = true
                    }
                }
                if (!key.reset()) {
                    System.err.println("[${nowStamp()}] Watched directory is no longer valid: ${watchDir.absolutePath}")
                    break
                }
                if (!triggered) continue

                // Debounce burst writes (e.g., payload.dex + manifest.json written back-to-back)
                val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(debounceMs)
                while (true) {
                    val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
                    if (remainingMs <= 0L) break
                    val extraKey = try {
                        watchService.poll(remainingMs, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return
                    } ?: break
                    extraKey.pollEvents()
                    if (!extraKey.reset()) break
                }

                deployOnce("change")
            }
        }
    } finally {
        runCatching { activeSession?.close() }
    }
}

/**
 * Reads `payload.dex` and optional `manifest.json`, retrying briefly if the two files are mid-update
 * (e.g., `payload.dex` just replaced while `manifest.json` is being flushed a few milliseconds later).
 */
private fun readConsistentPayload(
    dexFile: File,
    explicitManifest: File?,
    manifestFile: File,
    packagesFlag: String?,
): Pair<FlashManifest, ByteArray>? {
    val maxAttempts = 15
    for (attempt in 1..maxAttempts) {
        if (!dexFile.isFile || dexFile.length() == 0L) {
            if (attempt == maxAttempts) return null
            Thread.sleep(20)
            continue
        }
        val dexBytes = runCatching { dexFile.readBytes() }.getOrNull()
        if (dexBytes == null || dexBytes.isEmpty()) {
            if (attempt == maxAttempts) return null
            Thread.sleep(20)
            continue
        }

        val hasManifest = manifestFile.isFile && manifestFile.length() > 0L
        if (hasManifest) {
            val manifest = runCatching {
                FlashManifest.fromJson(manifestFile.readText(Charsets.UTF_8))
            }.getOrNull()
            if (manifest == null || (manifest.dexSizeBytes > 0L && manifest.dexSizeBytes != dexBytes.size.toLong())) {
                if (attempt < maxAttempts) {
                    Thread.sleep(20)
                    continue
                }
                if (manifest == null) {
                    // Fall back to generating a manifest directly from the DEX bytes
                    return loadPayloadAndManifest(dexFile, null, packagesFlag)
                }
            }
            return manifest to dexBytes
        }
        return loadPayloadAndManifest(dexFile, explicitManifest, packagesFlag)
    }
    return null
}

private fun cmdBench(parsed: ParsedArgs) {
    val iterations = (parsed.flags["iterations"]?.toIntOrNull() ?: 10).coerceAtLeast(1)
    val warmup = (parsed.flags["warmup"]?.toIntOrNull() ?: 2).coerceAtLeast(0)
    val config = configFrom(parsed)
    val manager = ConnectionManager(config)
    val target = manager.resolveTarget(config)
    val client = FlashTransportClient(manager.protocol, config.serverPort)

    println("FlashFTC Transport Benchmark [${target.displayName}]")
    println("   Iterations: $iterations (warmup: $warmup, serverPort: ${config.serverPort})")
    println()
    println(
        String.format(
            Locale.US,
            "  %-28s %8s %8s %8s %8s %8s",
            "Operation",
            "min",
            "p50",
            "p95",
            "max",
            "avg",
        )
    )
    println("  " + "-".repeat(72))

    fun runBench(label: String, block: () -> Unit) {
        try {
            repeat(warmup) { block() }
            val samplesMs = DoubleArray(iterations)
            for (i in 0 until iterations) {
                val t0 = System.nanoTime()
                block()
                samplesMs[i] = (System.nanoTime() - t0) / 1_000_000.0
            }
            val stats = computeLatencyStats(samplesMs)
            println(formatLatencyRow(label, stats))
        } catch (e: FlashServerUnreachableException) {
            println(String.format(Locale.US, "  %-28s UNREACHABLE (%s)", label, e.message ?: "server offline"))
        } catch (e: Exception) {
            println(String.format(Locale.US, "  %-28s ERROR (%s)", label, e.message ?: e.javaClass.simpleName))
        }
    }

    runBench("ADB host:version") {
        manager.protocol.serverVersion()
    }
    runBench("ADB host:devices-l") {
        manager.protocol.listDevices()
    }
    runBench("ADB shell:true") {
        manager.protocol.shell(target.serial, "true")
    }

    var serverOnline = false
    client.openSession(target.serial).use { session ->
        runBench("FlashFTC GET /flash/ping") {
            val ok = session.ping()
            if (!ok) throw FlashServerUnreachableException(target.serial, config.serverPort)
            serverOnline = true
        }

        if (serverOnline) {
            runBench("FlashFTC GET /flash/status") {
                session.getStatus()
            }
        }

        val payloadPath = parsed.flags["payload"] ?: parsed.positionals.firstOrNull()
        if (serverOnline && payloadPath != null) {
            val dexFile = File(payloadPath)
            require(dexFile.isFile) { "Benchmark payload DEX not found: ${dexFile.absolutePath}" }
            val explicitManifest = parsed.flags["manifest"]?.let(::File)
            val (manifest, dexBytes) = loadPayloadAndManifest(dexFile, explicitManifest, parsed.flags["packages"])
            val compressOverride = compressionOverrideFrom(parsed)
            val useGzip = compressOverride ?: FlashTransportClient.shouldAutoCompress(target.transport, dexBytes.size)
            val enc = if (useGzip) "gzip" else "raw"
            val forceReload = parsed.flags.containsKey("force")
            var lastResult: DeployResult? = null
            runBench("POST /flash/deploy ($enc)") {
                lastResult = session.deployDirect(
                    device = target,
                    manifest = manifest,
                    dexBytes = dexBytes,
                    forceStop = parsed.flags.containsKey("force-stop"),
                    forceReload = forceReload,
                    compress = compressOverride,
                )
            }
            lastResult?.let { res ->
                formatOnHubTimingLine(res, res.reloadTimeMs)?.let { breakdown ->
                    println()
                    println("  Last deploy (${res.status}): $breakdown")
                }
            }
        }

        if (serverOnline) {
            println()
            println("  Keep-Alive tunnels opened: ${session.connectCount}")
        }
    }
    println()
}

internal data class LatencyStats(
    val minMs: Double,
    val p50Ms: Double,
    val p95Ms: Double,
    val maxMs: Double,
    val avgMs: Double,
)

internal fun computeLatencyStats(samplesMs: DoubleArray): LatencyStats {
    require(samplesMs.isNotEmpty()) { "samplesMs must not be empty" }
    val sorted = samplesMs.sortedArray()
    val n = sorted.size
    val min = sorted.first()
    val max = sorted.last()
    val avg = sorted.sum() / n.toDouble()
    val p50 = if (n % 2 == 1) {
        sorted[n / 2]
    } else {
        (sorted[n / 2 - 1] + sorted[n / 2]) / 2.0
    }
    val p95Index = (ceil(0.95 * n).toInt() - 1).coerceIn(0, n - 1)
    val p95 = sorted[p95Index]
    return LatencyStats(minMs = min, p50Ms = p50, p95Ms = p95, maxMs = max, avgMs = avg)
}

internal fun formatLatencyRow(label: String, stats: LatencyStats): String =
    String.format(
        Locale.US,
        "  %-28s %6.2fms %6.2fms %6.2fms %6.2fms %6.2fms",
        label,
        stats.minMs,
        stats.p50Ms,
        stats.p95Ms,
        stats.maxMs,
        stats.avgMs,
    )

internal fun formatStatusWarningLine(status: RuntimeStatus): String? {
    val warning = status.activeWarning?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return "Warning:      $warning"
}

internal fun formatDashboardRefreshSummary(result: DeployResult): String? {
    if (result.refreshedDashboards.isEmpty() && result.dashboardRefreshMs <= 0L) return null
    return if (result.refreshedDashboards.isNotEmpty()) {
        "dash ${result.dashboardRefreshMs}ms [${result.refreshedDashboards.joinToString(", ")}]"
    } else {
        "dash ${result.dashboardRefreshMs}ms"
    }
}

internal fun formatOnHubTimingLine(result: DeployResult, roundTripMs: Long): String? {
    val hasGranular = result.dexWriteMs > 0L ||
        result.classLoaderMs > 0L ||
        result.scanMs > 0L ||
        result.swapMs > 0L ||
        result.notifyMs > 0L ||
        result.dashboardRefreshMs > 0L
    val dashSummary = formatDashboardRefreshSummary(result)
    if (!hasGranular && result.reloadTimeMs <= 0L && dashSummary == null) return null

    val transportMs = (roundTripMs - result.reloadTimeMs).coerceAtLeast(0L)
    return buildString {
        append("on-hub ").append(result.reloadTimeMs).append("ms")
        if (hasGranular) {
            append(" [dexWrite=").append(result.dexWriteMs)
            append("ms, classLoader=").append(result.classLoaderMs)
            append("ms, scan=").append(result.scanMs)
            append("ms, swap=").append(result.swapMs)
            append("ms, notify=").append(result.notifyMs)
            if (result.dashboardRefreshMs > 0L || result.refreshedDashboards.isNotEmpty()) {
                append("ms, dash=").append(result.dashboardRefreshMs)
            }
            append("ms]")
        }
        if (dashSummary != null) {
            append(" | ").append(dashSummary)
        }
        append(" | transport ").append(transportMs).append("ms")
    }
}

private fun printDeployResult(
    target: AdbDevice,
    result: DeployResult,
    dexSizeBytes: Int,
    compressed: Boolean,
    roundTripMs: Long,
) {
    val enc = if (compressed) "gzip" else "raw"
    val kb = String.format(Locale.US, "%.1f", dexSizeBytes / 1024.0)
    println("FlashFTC Deploy [${target.displayName}] -> ${result.status} (${roundTripMs}ms, $kb KB $enc)")
    println("   ${result.message}")
    formatOnHubTimingLine(result, roundTripMs)?.let { timing ->
        println("   Timing: $timing")
    }
}

private fun cmdClear(parsed: ParsedArgs) {
    val config = configFrom(parsed)
    val manager = ConnectionManager(config)
    val target = manager.resolveTarget(config)
    val client = FlashTransportClient(manager.protocol, config.serverPort)

    client.clearStaged(target.serial)
    val toastEnabled = !parsed.flags.containsKey("no-toast")
    try {
        val result = client.clear(target.serial, toast = toastEnabled)
        println("FlashFTC Clear [${target.displayName}] -> ${result.status}: ${result.message}")
    } catch (_: FlashServerUnreachableException) {
        println("FlashFTC Clear [${target.displayName}] -> Cleared staged payload (runtime server not running).")
    }
}

private fun cmdLogs(parsed: ParsedArgs) {
    val config = configFrom(parsed)
    val manager = ConnectionManager(config)
    val target = manager.resolveTarget(config)
    val tagFilter = parsed.flags["filter"] ?: "FlashFTC:I OpmodeRegistration:I RobotCore:W *:S"
    println("Streaming logcat from ${target.displayName} (filter: $tagFilter)...")
    manager.protocol.streamLogcat(target.serial, "-v time $tagFilter") { line ->
        println(line)
        true
    }
}

private fun nowStamp(): String = LocalTime.now().format(WATCH_TIME_FMT)

private fun printUsage() {
    println(
        """
        FlashFTC CLI — Fast FTC Hot-Loading over Wired USB & Wi-Fi ADB

        Usage:
          flashftc <command> [options]

        Commands:
          devices                     List all connected USB and Wi-Fi ADB devices
          status                      Inspect Control Hub & live FlashFTC runtime status
          wifi [--bootstrap]          Connect Wi-Fi ADB (or enable tcpip 5555 via USB)
          deploy <payload.dex>        Push & hot-load a DEX payload immediately
          watch <payload.dex>         Watch DEX file and stream changes instantly (zero Gradle overhead)
          bench [--iterations N]      Benchmark ADB transport + Control Hub server round-trip latency
          clear                       Clear persisted hot-load & restore base-APK OpModes
          logs [--filter "..."]       Stream filtered FlashFTC/RobotCore logcat

        Common Options:
          --mode AUTO|USB|WIFI|SERIAL Transport selection (default: AUTO)
          --serial <serial>           Explicit ADB device serial
          --host <ip>                 Wi-Fi ADB host (default: 192.168.43.1)
          --port <port>               Wi-Fi ADB port (default: 5555)
          --server-port <port>        FlashFTC loopback port (default: 18345)
          --compress / --no-compress  Override payload gzip (default: auto gzip on Wi-Fi > 4KB, raw on USB)
          --force-stop                Force-stop active OpMode instead of queuing
          --force                     Force reload even if SHA-256 is unchanged
          --no-toast                  Suppress Driver Station toast notification
          --staged                    Fall back to ADB sync staged push if runtime server is offline
          --debounce-ms <ms>          Watch debounce window in milliseconds (default: 80)
          --iterations <N>            Benchmark iterations (default: 10, warmup: --warmup 2)
          --payload <payload.dex>     Optional DEX payload to include in 'bench'
          --verbose                   Print full stack traces on error
        """.trimIndent()
    )
}
