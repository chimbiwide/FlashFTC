package com.flashftc.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.UntrackedTask
import java.io.File

/**
 * Generates one-click IntelliJ IDEA / Android Studio Run Configurations under
 * `<rootProjectDir>/.run/` so FTC students can deploy, watch, inspect status, and clear
 * hot-loaded bundles directly from the IDE Play button (`Shift+F10`).
 *
 * 100% Gradle 9.1 Configuration Cache compatible (zero `Project` references at execution time).
 */
@UntrackedTask(because = "Creates and updates FlashFTC IDE run configurations in <rootProjectDir>/.run/ without modifying user-managed files")
abstract class FlashInitIdeTask : DefaultTask() {
    @get:Input
    abstract val rootProjectDirPath: Property<String>

    @get:Input
    abstract val modulePath: Property<String>

    @get:Input
    abstract val overwriteExisting: Property<Boolean>

    @TaskAction
    fun generateRunConfigurations() {
        val rootDir = File(rootProjectDirPath.get())
        val runDir = File(rootDir, ".run").apply { mkdirs() }
        val modPath = modulePath.get()
        val overwrite = overwriteExisting.get()

        val configs = buildRunConfigurations(modPath)
        val created = ArrayList<String>()
        val updated = ArrayList<String>()
        val unchanged = ArrayList<String>()
        val skipped = ArrayList<String>()

        for (spec in configs) {
            val targetFile = File(runDir, spec.fileName)
            if (!targetFile.exists()) {
                DeltaStateStore.writeAtomically(targetFile, spec.xml.toByteArray(Charsets.UTF_8))
                created.add(spec.fileName)
                continue
            }

            val existingText = runCatching { targetFile.readText(Charsets.UTF_8) }.getOrNull().orEmpty()
            val isManaged = existingText.contains(MANAGED_MARKER_PREFIX)
            if (!isManaged && !overwrite) {
                skipped.add(spec.fileName)
                continue
            }

            if (existingText == spec.xml) {
                unchanged.add(spec.fileName)
            } else {
                DeltaStateStore.writeAtomically(targetFile, spec.xml.toByteArray(Charsets.UTF_8))
                updated.add(spec.fileName)
            }
        }

        logger.lifecycle("")
        logger.lifecycle("FlashFTC Android Studio Run Configurations -> {}", runDir.absolutePath)
        if (created.isNotEmpty()) {
            logger.lifecycle("   Created ({}):    {}", created.size, created.joinToString(", "))
        }
        if (updated.isNotEmpty()) {
            logger.lifecycle("   Updated ({}):    {}", updated.size, updated.joinToString(", "))
        }
        if (unchanged.isNotEmpty()) {
            logger.lifecycle("   Up-to-date ({}): {}", unchanged.size, unchanged.joinToString(", "))
        }
        if (skipped.isNotEmpty()) {
            logger.warn(
                "   Skipped ({}) user-customized file(s): {} (pass -Pflash.overwriteIde=true to overwrite)",
                skipped.size,
                skipped.joinToString(", "),
            )
        }
        logger.lifecycle("")
        logger.lifecycle("   Next steps in Android Studio:")
        logger.lifecycle("     1. Open the Run Configurations dropdown in the top toolbar (next to the green Run button).")
        logger.lifecycle("     2. Select 'FlashFTC Deploy (Gradle)' -- or 'FlashFTC Deploy (Native Fast)' if the `flash` CLI is installed.")
        logger.lifecycle("     3. Click Run (or press Shift+F10 / Ctrl+R) for instant sub-second hot-loading.")
        logger.lifecycle("     4. Before competition matches, run 'FlashFTC Clear (Pre-Competition)' to restore the base APK.")
        logger.lifecycle("")
    }

    internal data class RunConfigSpec(
        val name: String,
        val fileName: String,
        val xml: String,
    )

    companion object {
        internal const val MANAGED_MARKER_PREFIX = "<!-- Managed by FlashFTC"

        internal const val FILE_DEPLOY_GRADLE = "FlashFTC Deploy (Gradle).run.xml"
        internal const val FILE_DEPLOY_NATIVE = "FlashFTC Deploy (Native Fast).run.xml"
        internal const val FILE_WATCH_NATIVE = "FlashFTC Watch (Auto-Deploy).run.xml"
        internal const val FILE_STATUS = "FlashFTC Status.run.xml"
        internal const val FILE_CLEAR = "FlashFTC Clear (Pre-Competition).run.xml"

        internal fun buildRunConfigurations(modulePath: String): List<RunConfigSpec> {
            val normalizedPrefix = if (modulePath == ":" || modulePath.isBlank()) "" else modulePath.removeSuffix(":")
            val deployTask = "$normalizedPrefix:flashDeploy"
            val statusTask = "$normalizedPrefix:flashStatus"
            val clearTask = "$normalizedPrefix:flashClear"
            val initTask = "$normalizedPrefix:flashInitIde"

            return listOf(
                RunConfigSpec(
                    name = "FlashFTC Deploy (Gradle)",
                    fileName = FILE_DEPLOY_GRADLE,
                    xml = renderGradleConfig(
                        name = "FlashFTC Deploy (Gradle)",
                        taskPath = deployTask,
                        scriptParameters = "--configuration-cache",
                        initTask = initTask,
                    ),
                ),
                RunConfigSpec(
                    name = "FlashFTC Deploy (Native Fast)",
                    fileName = FILE_DEPLOY_NATIVE,
                    xml = renderShellConfig(
                        name = "FlashFTC Deploy (Native Fast)",
                        scriptText =
                            "if command -v flash >/dev/null 2>&1; then flash; else " +
                                "echo \"FlashFTC native CLI 'flash' is not installed or not on PATH. " +
                                "Install flashftc-native (or run 'FlashFTC Deploy (Gradle)' instead).\" >&2; exit 1; fi",
                        initTask = initTask,
                    ),
                ),
                RunConfigSpec(
                    name = "FlashFTC Watch (Auto-Deploy)",
                    fileName = FILE_WATCH_NATIVE,
                    xml = renderShellConfig(
                        name = "FlashFTC Watch (Auto-Deploy)",
                        scriptText =
                            "if command -v flash >/dev/null 2>&1; then flash watch; else " +
                                "echo \"FlashFTC native CLI 'flash' is not installed or not on PATH. " +
                                "Install flashftc-native (or run 'FlashFTC Deploy (Gradle)' instead).\" >&2; exit 1; fi",
                        initTask = initTask,
                    ),
                ),
                RunConfigSpec(
                    name = "FlashFTC Status",
                    fileName = FILE_STATUS,
                    xml = renderGradleConfig(
                        name = "FlashFTC Status",
                        taskPath = statusTask,
                        scriptParameters = "",
                        initTask = initTask,
                    ),
                ),
                RunConfigSpec(
                    name = "FlashFTC Clear (Pre-Competition)",
                    fileName = FILE_CLEAR,
                    xml = renderGradleConfig(
                        name = "FlashFTC Clear (Pre-Competition)",
                        taskPath = clearTask,
                        scriptParameters = "",
                        initTask = initTask,
                    ),
                ),
            )
        }

        private fun renderGradleConfig(
            name: String,
            taskPath: String,
            scriptParameters: String,
            initTask: String,
        ): String {
            val safeName = escapeXmlAttr(name)
            val safeTask = escapeXmlAttr(taskPath)
            val safeParams = escapeXmlAttr(scriptParameters)
            val safeInit = initTask.replace("--", "")
            return buildString {
                appendLine("<component name=\"ProjectRunConfigurationManager\">")
                appendLine("  $MANAGED_MARKER_PREFIX ($safeInit) -->")
                appendLine("  <configuration default=\"false\" name=\"$safeName\" type=\"GradleRunConfiguration\" factoryName=\"Gradle\">")
                appendLine("    <ExternalSystemSettings>")
                appendLine("      <option name=\"executionName\" />")
                appendLine("      <option name=\"externalProjectPath\" value=\"\$PROJECT_DIR\$\" />")
                appendLine("      <option name=\"externalSystemIdString\" value=\"GRADLE\" />")
                appendLine("      <option name=\"scriptParameters\" value=\"$safeParams\" />")
                appendLine("      <option name=\"taskDescriptions\">")
                appendLine("        <list />")
                appendLine("      </option>")
                appendLine("      <option name=\"taskNames\">")
                appendLine("        <list>")
                appendLine("          <option value=\"$safeTask\" />")
                appendLine("        </list>")
                appendLine("      </option>")
                appendLine("      <option name=\"vmOptions\" />")
                appendLine("    </ExternalSystemSettings>")
                appendLine("    <ExternalSystemDebugServerProcess>true</ExternalSystemDebugServerProcess>")
                appendLine("    <ExternalSystemReattachDebugProcess>true</ExternalSystemReattachDebugProcess>")
                appendLine("    <DebugAllEnabled>false</DebugAllEnabled>")
                appendLine("    <RunAsTest>false</RunAsTest>")
                appendLine("    <method v=\"2\" />")
                appendLine("  </configuration>")
                appendLine("</component>")
            }
        }

        private fun renderShellConfig(
            name: String,
            scriptText: String,
            initTask: String,
        ): String {
            val safeName = escapeXmlAttr(name)
            val safeScript = escapeXmlAttr(scriptText)
            val safeInit = initTask.replace("--", "")
            return buildString {
                appendLine("<component name=\"ProjectRunConfigurationManager\">")
                appendLine("  $MANAGED_MARKER_PREFIX ($safeInit) -->")
                appendLine("  <configuration default=\"false\" name=\"$safeName\" type=\"ShConfigurationType\">")
                appendLine("    <option name=\"SCRIPT_TEXT\" value=\"$safeScript\" />")
                appendLine("    <option name=\"INDEPENDENT_SCRIPT_PATH\" value=\"true\" />")
                appendLine("    <option name=\"SCRIPT_PATH\" value=\"\" />")
                appendLine("    <option name=\"SCRIPT_OPTIONS\" value=\"\" />")
                appendLine("    <option name=\"INDEPENDENT_SCRIPT_WORKING_DIRECTORY\" value=\"true\" />")
                appendLine("    <option name=\"SCRIPT_WORKING_DIRECTORY\" value=\"\$PROJECT_DIR\$\" />")
                appendLine("    <option name=\"INDEPENDENT_INTERPRETER_PATH\" value=\"true\" />")
                appendLine("    <option name=\"INTERPRETER_PATH\" value=\"\" />")
                appendLine("    <option name=\"INTERPRETER_OPTIONS\" value=\"\" />")
                appendLine("    <option name=\"EXECUTE_IN_TERMINAL\" value=\"true\" />")
                appendLine("    <option name=\"EXECUTE_SCRIPT_FILE\" value=\"false\" />")
                appendLine("    <envs />")
                appendLine("    <method v=\"2\" />")
                appendLine("  </configuration>")
                appendLine("</component>")
            }
        }

        internal fun escapeXmlAttr(value: String): String {
            val sb = StringBuilder(value.length + 16)
            for (ch in value) {
                when (ch) {
                    '&' -> sb.append("&amp;")
                    '<' -> sb.append("&lt;")
                    '>' -> sb.append("&gt;")
                    '"' -> sb.append("&quot;")
                    '\'' -> sb.append("&apos;")
                    else -> sb.append(ch)
                }
            }
            return sb.toString()
        }
    }
}
