package com.flashftc.runtime

import android.content.Context
import com.flashftc.protocol.OpModeInfo
import com.qualcomm.ftccommon.FtcEventLoop
import com.qualcomm.robotcore.eventloop.opmode.OpMode
import com.qualcomm.robotcore.eventloop.opmode.OpModeManager
import com.qualcomm.robotcore.hardware.configuration.ConfigurationTypeManager
import com.qualcomm.robotcore.robocol.Command
import com.qualcomm.robotcore.util.RobotLog
import org.firstinspires.ftc.robotcore.internal.collections.SimpleGson
import org.firstinspires.ftc.robotcore.internal.network.NetworkConnectionHandler
import org.firstinspires.ftc.robotcore.internal.opmode.OpModeMeta
import org.firstinspires.ftc.robotcore.internal.opmode.OpModeMetaAndClass
import org.firstinspires.ftc.robotcore.internal.opmode.OpModeMetaAndInstance
import org.firstinspires.ftc.robotcore.internal.opmode.RegisteredOpModes
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal data class SwapOutcome(
    val opModes: List<OpModeInfo>,
    val swapMs: Long,
    val notifyMs: Long,
)

/**
 * Atomically hot-swaps OpModes inside FTC SDK's [RegisteredOpModes] singleton and immediately
 * pushes the updated OpMode list to connected Driver Stations without restarting the app.
 *
 * Snapshots original base-APK OpModes in the hot-reloadable packages on first swap so
 * [restoreBaseApkOpModes] can cleanly roll back in-memory (e.g. on `flashClear`).
 */
internal class OpModeHotSwapper(private val context: Context) {
    private val lock = Any()
    private val trackedHotLoadedNames = LinkedHashSet<String>()
    private var baseSnapshotCaptured = false
    private val baseClassSnapshot = LinkedHashMap<String, OpModeMetaAndClass>()
    private val baseInstanceSnapshot = LinkedHashMap<String, OpModeMetaAndInstance>()
    private val notifyEpoch = AtomicLong(0L)
    private val notifyExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FlashFTC-NotifyDS").apply { isDaemon = true }
    }

    @Volatile
    private var lastRegisteredOpModes: List<OpModeInfo> = emptyList()

    @Volatile
    private var cachedSendOpModeListClass: Class<*>? = null

    @Volatile
    private var cachedSendOpModeListMethod: Method? = null

    private val opModeClassesField: Field by lazy(LazyThreadSafetyMode.PUBLICATION) {
        RegisteredOpModes::class.java.getDeclaredField("opModeClasses").apply {
            isAccessible = true
        }
    }

    private val opModeInstancesField: Field by lazy(LazyThreadSafetyMode.PUBLICATION) {
        RegisteredOpModes::class.java.getDeclaredField("opModeInstances").apply {
            isAccessible = true
        }
    }

    fun getLastRegisteredOpModes(): List<OpModeInfo> = lastRegisteredOpModes

    @Suppress("UNCHECKED_CAST")
    fun applySwap(
        scanResult: ScanResult,
        hotReloadPackages: List<String>,
        eventLoop: FtcEventLoop?,
    ): SwapOutcome {
        val tSwap0 = System.nanoTime()
        val registered = RegisteredOpModes.getInstance()
        registered.waitOpModesRegistered()

        val normalizedPrefixes = hotReloadPackages
            .map { it.trim().removeSuffix(".") }
            .filter { it.isNotEmpty() }
            .map { "$it." }

        val newClassEntries = LinkedHashMap<String, OpModeMetaAndClass>(scanResult.opModes.size * 2)
        val newInstanceEntries = LinkedHashMap<String, OpModeMetaAndInstance>()
        val registeredInfos = ArrayList<OpModeInfo>(scanResult.opModes.size)

        // 1. Collect annotated @TeleOp / @Autonomous OpModes
        for (discovered in scanResult.opModes) {
            val meta = discovered.meta
            @Suppress("UNCHECKED_CAST")
            val entry = OpModeMetaAndClass(meta, discovered.opModeClass as Class<OpMode>)
            newClassEntries[meta.name] = entry
            registeredInfos.add(meta.toInfo(discovered.opModeClass.name))
        }

        // 2. Collect @OpModeRegistrar manually-registered OpModes via a capturing OpModeManager proxy
        if (scanResult.registrarMethods.isNotEmpty()) {
            val capturingManager = CapturingOpModeManager(newClassEntries, newInstanceEntries, registeredInfos)
            for (method in scanResult.registrarMethods) {
                try {
                    method.isAccessible = true
                    when (method.parameterTypes.size) {
                        1 -> method.invoke(null, capturingManager)
                        2 -> method.invoke(null, context, capturingManager)
                    }
                } catch (t: Throwable) {
                    RobotLog.ee(TAG, t, "Error invoking hot-loaded @OpModeRegistrar %s", method)
                }
            }
        }

        // 3. Atomically replace entries in RegisteredOpModes under its internal lock
        synchronized(lock) {
            val classesMap = getOpModeClassesMap(registered)
            val instancesMap = getOpModeInstancesMap(registered)

            registered.lockOpModesWhile {
                if (!baseSnapshotCaptured) {
                    snapshotBaseEntries(classesMap, instancesMap, normalizedPrefixes)
                    baseSnapshotCaptured = true
                }

                // Remove previously tracked hot-loaded names
                for (name in trackedHotLoadedNames) {
                    classesMap.remove(name)
                    instancesMap.remove(name)
                }
                trackedHotLoadedNames.clear()

                // Remove any remaining base-APK entries belonging to hot-reloadable packages
                val staleClassKeys = classesMap.entries
                    .filter { (_, v) -> matchesAnyPrefix(v.clazz.name, normalizedPrefixes) }
                    .map { it.key }
                for (key in staleClassKeys) {
                    classesMap.remove(key)
                }

                val staleInstanceKeys = instancesMap.entries
                    .filter { (_, v) -> matchesAnyPrefix(v.instance.javaClass.name, normalizedPrefixes) }
                    .map { it.key }
                for (key in staleInstanceKeys) {
                    instancesMap.remove(key)
                }

                // Insert newly hot-loaded OpModes
                for ((name, entry) in newClassEntries) {
                    instancesMap.remove(name)
                    classesMap[name] = entry
                    trackedHotLoadedNames.add(name)
                }
                for ((name, entry) in newInstanceEntries) {
                    classesMap.remove(name)
                    instancesMap[name] = entry
                    trackedHotLoadedNames.add(name)
                }
            }
        }

        // 4. Refresh custom hardware device types if any were found
        if (scanResult.hardwareConfigClasses.isNotEmpty()) {
            refreshHardwareTypes(scanResult.hardwareConfigClasses)
        }
        val swapMs = (System.nanoTime() - tSwap0) / 1_000_000L

        // 5. Notify Driver Station asynchronously on a serial executor so the HTTP deploy response
        // returns immediately while preserving strict ordering & coalescing bursts.
        val tNotify0 = System.nanoTime()
        scheduleNotifyDriverStation(eventLoop, registered)
        val notifyMs = (System.nanoTime() - tNotify0) / 1_000_000L

        val sortedInfos = registeredInfos.sortedWith(compareBy({ it.flavor }, { it.group }, { it.name }))
        lastRegisteredOpModes = sortedInfos
        RobotLog.ii(
            TAG,
            "Hot-swapped %d OpModes (%d TeleOp, %d Autonomous)",
            sortedInfos.size,
            sortedInfos.count { it.flavor == OpModeMeta.Flavor.TELEOP.name },
            sortedInfos.count { it.flavor == OpModeMeta.Flavor.AUTONOMOUS.name },
        )
        return SwapOutcome(
            opModes = sortedInfos,
            swapMs = swapMs,
            notifyMs = notifyMs,
        )
    }

    /**
     * Removes all hot-loaded OpModes and restores the original base-APK OpModes snapshotted before
     * the first hot-reload, then pushes the restored list to the Driver Station.
     */
    fun restoreBaseApkOpModes(eventLoop: FtcEventLoop?): List<OpModeInfo> {
        val registered = RegisteredOpModes.getInstance()
        registered.waitOpModesRegistered()

        val restoredInfos = ArrayList<OpModeInfo>()
        synchronized(lock) {
            val classesMap = getOpModeClassesMap(registered)
            val instancesMap = getOpModeInstancesMap(registered)

            registered.lockOpModesWhile {
                for (name in trackedHotLoadedNames) {
                    classesMap.remove(name)
                    instancesMap.remove(name)
                }
                trackedHotLoadedNames.clear()

                for ((name, entry) in baseClassSnapshot) {
                    classesMap[name] = entry
                    restoredInfos.add(entry.meta.toInfo(entry.clazz.name))
                }
                for ((name, entry) in baseInstanceSnapshot) {
                    instancesMap[name] = entry
                    restoredInfos.add(entry.meta.toInfo(entry.instance.javaClass.name))
                }
            }
        }

        scheduleNotifyDriverStation(eventLoop, registered)
        lastRegisteredOpModes = emptyList()

        // If a custom RegisteredOpModes subclass (e.g. SinisterRegisteredOpModes) held base-APK OpModes
        // in its own backing map, report the actual active non-system OpModes now visible to the Driver Station.
        val effectiveRestored = if (restoredInfos.isNotEmpty()) {
            restoredInfos
        } else {
            registered.opModes
                .filter { it.flavor == OpModeMeta.Flavor.TELEOP || it.flavor == OpModeMeta.Flavor.AUTONOMOUS }
                .map { it.toInfo("") }
        }
        RobotLog.ii(TAG, "Restored %d base-APK OpModes", effectiveRestored.size)
        return effectiveRestored.sortedWith(compareBy({ it.flavor }, { it.group }, { it.name }))
    }

    private fun snapshotBaseEntries(
        classesMap: MutableMap<String, OpModeMetaAndClass>,
        instancesMap: MutableMap<String, OpModeMetaAndInstance>,
        prefixes: List<String>,
    ) {
        baseClassSnapshot.clear()
        baseInstanceSnapshot.clear()
        for ((key, value) in classesMap) {
            if (matchesAnyPrefix(value.clazz.name, prefixes)) {
                baseClassSnapshot[key] = value
            }
        }
        for ((key, value) in instancesMap) {
            if (matchesAnyPrefix(value.instance.javaClass.name, prefixes)) {
                baseInstanceSnapshot[key] = value
            }
        }
    }

    private fun matchesAnyPrefix(className: String, prefixes: List<String>): Boolean {
        return prefixes.any { className.startsWith(it) }
    }

    private fun refreshHardwareTypes(hardwareClasses: List<Class<*>>) {
        try {
            val manager = ConfigurationTypeManager.getInstance()
            for (clazz in hardwareClasses) {
                manager.filterOnBotJavaClass(clazz)
            }
            manager.sendUserDeviceTypes()
        } catch (t: Throwable) {
            RobotLog.ww(TAG, t, "Failed to refresh custom hardware configuration types")
        }
    }

    fun shutdown() {
        notifyExecutor.shutdown()
        runCatching { notifyExecutor.awaitTermination(200, TimeUnit.MILLISECONDS) }
    }

    private fun scheduleNotifyDriverStation(eventLoop: FtcEventLoop?, registered: RegisteredOpModes) {
        val epoch = notifyEpoch.incrementAndGet()
        val submitted = runCatching {
            notifyExecutor.execute {
                if (notifyEpoch.get() != epoch) return@execute
                notifyDriverStation(eventLoop, registered)
            }
        }.isSuccess
        if (!submitted) {
            notifyDriverStation(eventLoop, registered)
        }
    }

    private fun notifyDriverStation(eventLoop: FtcEventLoop?, registered: RegisteredOpModes) {
        var sentViaEventLoop = false
        if (eventLoop != null) {
            try {
                val method = resolveSendOpModeListMethod(eventLoop.javaClass)
                if (method != null) {
                    method.invoke(eventLoop)
                    sentViaEventLoop = true
                }
            } catch (t: Throwable) {
                RobotLog.ww(TAG, t, "FtcEventLoop.sendOpModeList() invocation failed; using direct fallback")
            }
        }

        if (!sentViaEventLoop) {
            try {
                val json = SimpleGson.getInstance().toJson(registered.opModes)
                NetworkConnectionHandler.getInstance()
                    .sendCommand(Command("CMD_NOTIFY_OP_MODE_LIST", json))
            } catch (t: Throwable) {
                RobotLog.ww(TAG, t, "Fallback CMD_NOTIFY_OP_MODE_LIST send failed")
            }
        }
    }

    private fun resolveSendOpModeListMethod(clazz: Class<*>): Method? {
        if (cachedSendOpModeListClass === clazz) {
            return cachedSendOpModeListMethod
        }
        val method = findDeclaredMethod(clazz, "sendOpModeList")?.apply {
            isAccessible = true
        }
        cachedSendOpModeListMethod = method
        cachedSendOpModeListClass = clazz
        return method
    }

    private fun findDeclaredMethod(startClass: Class<*>, name: String): Method? {
        var c: Class<*>? = startClass
        while (c != null) {
            try {
                return c.getDeclaredMethod(name)
            } catch (_: NoSuchMethodException) {
                c = c.superclass
            }
        }
        return null
    }

    @Suppress("UNCHECKED_CAST")
    private fun getOpModeClassesMap(registered: RegisteredOpModes): MutableMap<String, OpModeMetaAndClass> {
        return opModeClassesField.get(registered) as MutableMap<String, OpModeMetaAndClass>
    }

    @Suppress("UNCHECKED_CAST")
    private fun getOpModeInstancesMap(registered: RegisteredOpModes): MutableMap<String, OpModeMetaAndInstance> {
        return opModeInstancesField.get(registered) as MutableMap<String, OpModeMetaAndInstance>
    }

    private class CapturingOpModeManager(
        private val classesOut: MutableMap<String, OpModeMetaAndClass>,
        private val instancesOut: MutableMap<String, OpModeMetaAndInstance>,
        private val infosOut: MutableList<OpModeInfo>,
    ) : OpModeManager {
        override fun register(name: String, opMode: Class<out OpMode>) {
            val meta = OpModeMeta.Builder().setName(name).build()
            register(meta, opMode)
        }

        @Suppress("UNCHECKED_CAST")
        override fun register(meta: OpModeMeta, opMode: Class<out OpMode>) {
            classesOut[meta.name] = OpModeMetaAndClass(meta, opMode as Class<OpMode>)
            infosOut.add(meta.toInfo(opMode.name))
        }

        override fun register(name: String, opModeInstance: OpMode) {
            val meta = OpModeMeta.Builder().setName(name).build()
            register(meta, opModeInstance)
        }

        override fun register(meta: OpModeMeta, opModeInstance: OpMode) {
            instancesOut[meta.name] = OpModeMetaAndInstance(meta, opModeInstance, null)
            infosOut.add(meta.toInfo(opModeInstance.javaClass.name))
        }
    }

    companion object {
        private const val TAG = "FlashFTC:Swapper"

        private fun OpModeMeta.toInfo(className: String): OpModeInfo = OpModeInfo(
            name = name,
            group = group ?: OpModeMeta.DefaultGroup,
            flavor = flavor.name,
            className = className,
            autoTransition = autoTransition,
        )
    }
}
