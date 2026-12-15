package com.flashftc.runtime

/**
 * Pure-Kotlin delegation decision engine shared by [ChildFirstDexClassLoader] and
 * [ChildFirstFilterClassLoader] so every child-first vs. parent-first rule can be
 * exhaustively verified in standard JVM unit tests.
 */
internal class ClassDelegationPolicy(
    hotReloadPackages: Collection<String>,
    pinnedClasses: Collection<String> = emptyList(),
    pinnedPackages: Collection<String> = emptyList(),
) {
    private val normalizedHotPackages: Array<String> = hotReloadPackages
        .map { it.trim().removeSuffix(".") }
        .filter { it.isNotEmpty() }
        .map { "$it." }
        .toTypedArray()

    private val normalizedPinnedPackages: Array<String> = pinnedPackages
        .map { it.trim().removeSuffix(".") }
        .filter { it.isNotEmpty() }
        .map { "$it." }
        .toTypedArray()

    private val pinnedClassSet: Set<String> = pinnedClasses
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .toHashSet()

    private val pinnedInnerPrefixes: Array<String> = pinnedClassSet
        .map { "$it$" }
        .toTypedArray()

    fun shouldLoadChildFirst(name: String): Boolean {
        // Fast reject: almost all classes loaded during runtime (JDK, Android, Kotlin, FTC SDK,
        // third-party libs) are outside hotReloadPackages and reject in 1 prefix check.
        var matchesHot = false
        for (i in normalizedHotPackages.indices) {
            if (name.startsWith(normalizedHotPackages[i])) {
                matchesHot = true
                break
            }
        }
        if (!matchesHot) return false

        // Safety overrides: even if a broad package prefix (e.g. "org.firstinspires.ftc") is
        // configured, system/SDK/FlashFTC/R/BuildConfig/pinned types MUST remain parent-first.
        for (i in ALWAYS_PARENT_PREFIXES.indices) {
            if (name.startsWith(ALWAYS_PARENT_PREFIXES[i])) return false
        }
        if (name.endsWith(".R") || name.contains(".R$") || name.endsWith(".BuildConfig")) {
            return false
        }
        if (pinnedClassSet.isNotEmpty()) {
            if (name in pinnedClassSet) return false
            for (i in pinnedInnerPrefixes.indices) {
                if (name.startsWith(pinnedInnerPrefixes[i])) return false
            }
        }
        for (i in normalizedPinnedPackages.indices) {
            if (name.startsWith(normalizedPinnedPackages[i])) return false
        }
        return true
    }

    companion object {
        private val ALWAYS_PARENT_PREFIXES = arrayOf(
            "java.",
            "javax.",
            "sun.",
            "dalvik.",
            "android.",
            "androidx.",
            "kotlin.",
            "kotlinx.",
            "com.qualcomm.",
            "org.firstinspires.ftc.robotcore.",
            "org.firstinspires.ftc.ftccommon.",
            "org.firstinspires.ftc.robotserver.",
            "org.firstinspires.ftc.vision.",
            "org.firstinspires.ftc.inspection.",
            "org.firstinspires.ftc.blocks.",
            "org.firstinspires.ftc.onbotjava.",
            "com.flashftc.",
        )
    }
}
