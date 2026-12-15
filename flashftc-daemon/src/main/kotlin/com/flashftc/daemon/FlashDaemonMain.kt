package com.flashftc.daemon

import java.io.File
import java.nio.file.Path
import kotlin.system.exitProcess

/**
 * Entry point for the `flashd` background warm compiler & deploy daemon.
 *
 * Usage:
 *   flashd [--home DIR] [--socket PATH] [--tcp-port PORT] [--no-unix] [--idle-timeout-ms MS]
 */
fun main(args: Array<String>) {
    var homeDir = DaemonConfig.defaultHomeDir()
    var customSocket: Path? = null
    var tcpPort = 0
    var enableUnix = true
    var idleTimeoutMs = DaemonConfig.DEFAULT_IDLE_TIMEOUT_MS

    var i = 0
    while (i < args.size) {
        when (val arg = args[i]) {
            "--help", "-h" -> {
                printUsage()
                return
            }
            "--version", "-V" -> {
                println("flashd ${DaemonConfig.DAEMON_VERSION}")
                return
            }
            "--home" -> {
                homeDir = File(args.getOrNull(++i) ?: error("--home requires a directory path"))
            }
            "--socket" -> {
                customSocket = Path.of(args.getOrNull(++i) ?: error("--socket requires a file path"))
            }
            "--tcp-port" -> {
                tcpPort = (args.getOrNull(++i) ?: error("--tcp-port requires an integer port")).toInt()
            }
            "--no-unix" -> {
                enableUnix = false
            }
            "--idle-timeout-ms" -> {
                idleTimeoutMs = (args.getOrNull(++i) ?: error("--idle-timeout-ms requires milliseconds")).toLong()
            }
            else -> {
                System.err.println("Unknown option: $arg")
                printUsage()
                exitProcess(2)
            }
        }
        i++
    }

    val socketPath = customSocket ?: DaemonConfig.defaultSocketPath(homeDir)
    val config = DaemonConfig(
        homeDir = homeDir,
        socketPath = socketPath,
        stateFile = File(homeDir, "flashd.json"),
        tcpPort = tcpPort,
        enableUnixSocket = enableUnix,
        idleTimeoutMs = idleTimeoutMs,
    )

    val server = DaemonServer(config = config)
    try {
        server.start()
    } catch (e: DaemonAlreadyRunningException) {
        System.err.println("flashd: ${e.message}")
        exitProcess(0)
    } catch (t: Throwable) {
        System.err.println("flashd: failed to start: ${t.message}")
        t.printStackTrace(System.err)
        exitProcess(1)
    }

    server.awaitTermination()
}

private fun printUsage() {
    println(
        """
        flashd ${DaemonConfig.DAEMON_VERSION} — FlashFTC Warm Compiler & Deploy Daemon

        Usage:
          flashd [options]

        Options:
          --home <dir>            Daemon state directory (default: ${'$'}FLASHFTC_HOME or ~/.flashftc)
          --socket <path>         Unix domain socket path (default: ${'$'}FLASHFTC_SOCKET or <home>/flashd.sock)
          --tcp-port <port>       Optional loopback TCP port on 127.0.0.1 (default: 0 / disabled)
          --no-unix               Disable Unix domain socket (bind loopback TCP instead)
          --idle-timeout-ms <ms>  Auto-shutdown idle timeout in ms (default: 1800000 = 30 min; 0 = never)
          -V, --version           Print daemon version
          -h, --help              Print this help message
        """.trimIndent()
    )
}
