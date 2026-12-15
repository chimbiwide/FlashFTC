package com.flashftc.adb

import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * Discovers the local `adb` binary across Linux, macOS, and Windows and ensures
 * the ADB server daemon is running on `host:port`.
 */
object AdbExecutable {
    private val isWindows: Boolean =
        System.getProperty("os.name", "").lowercase().contains("win")

    private val exeName: String = if (isWindows) "adb.exe" else "adb"

    fun find(explicitPath: String? = null): File? {
        if (!explicitPath.isNullOrBlank()) {
            val f = File(explicitPath)
            if (f.isFile && f.canExecute()) return f
        }

        val candidates = ArrayList<File>()
        fun addSdk(sdkDir: String?) {
            if (!sdkDir.isNullOrBlank()) {
                candidates.add(File(sdkDir, "platform-tools/$exeName"))
            }
        }

        addSdk(System.getenv("ANDROID_HOME"))
        addSdk(System.getenv("ANDROID_SDK_ROOT"))

        val pathEnv = System.getenv("PATH").orEmpty()
        for (entry in pathEnv.split(File.pathSeparatorChar)) {
            if (entry.isNotBlank()) {
                candidates.add(File(entry, exeName))
            }
        }

        val home = System.getProperty("user.home", "")
        if (isWindows) {
            val localAppData = System.getenv("LOCALAPPDATA")
            if (!localAppData.isNullOrBlank()) {
                candidates.add(File(localAppData, "Android/Sdk/platform-tools/$exeName"))
            }
            if (home.isNotBlank()) {
                candidates.add(File(home, "AppData/Local/Android/Sdk/platform-tools/$exeName"))
            }
        } else {
            if (home.isNotBlank()) {
                candidates.add(File(home, "Android/Sdk/platform-tools/$exeName"))
                candidates.add(File(home, "Library/Android/sdk/platform-tools/$exeName"))
            }
            candidates.add(File("/usr/lib/android-sdk/platform-tools/$exeName"))
            candidates.add(File("/usr/bin/$exeName"))
            candidates.add(File("/usr/local/bin/$exeName"))
            candidates.add(File("/opt/homebrew/bin/$exeName"))
        }

        return candidates.firstOrNull { it.isFile && it.canExecute() }
    }

    fun isServerReachable(host: String = "127.0.0.1", port: Int = 5037, timeoutMs: Int = 500): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private val startLock = Any()

    fun ensureServerRunning(
        host: String = "127.0.0.1",
        port: Int = 5037,
        explicitPath: String? = null,
    ) {
        synchronized(startLock) {
            if (isServerReachable(host, port, timeoutMs = 200)) return

            // Only auto-start when talking to localhost
            if (host != "127.0.0.1" && host != "localhost" && host != "::1") {
                throw AdbConnectionException(
                    "ADB server at $host:$port is unreachable and cannot be auto-started remotely."
                )
            }

            val adbBinary = find(explicitPath)
                ?: throw AdbConnectionException(
                    "ADB server is not running on $host:$port and 'adb' executable could not be found. " +
                        "Install Android platform-tools or set ANDROID_HOME / flashFtc.adbPath."
                )

            val process = ProcessBuilder(adbBinary.absolutePath, "-P", port.toString(), "start-server")
                .redirectErrorStream(true)
                .start()

            val finished = process.waitFor(15, TimeUnit.SECONDS)
            val output = process.inputStream.bufferedReader().readText().trim()
            if (!finished) {
                process.destroyForcibly()
                throw AdbConnectionException("Timed out starting ADB server via ${adbBinary.absolutePath}")
            }
            if (process.exitValue() != 0 && !isServerReachable(host, port)) {
                throw AdbConnectionException(
                    "Failed to start ADB server (exit=${process.exitValue()}): $output"
                )
            }
            if (!isServerReachable(host, port, timeoutMs = 2000)) {
                throw AdbConnectionException(
                    "ADB server did not become reachable on $host:$port after start-server. Output: $output"
                )
            }
        }
    }
}
