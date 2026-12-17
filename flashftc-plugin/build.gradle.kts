import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    `java-gradle-plugin`
    `maven-publish`
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    api(project(":flashftc-annotations"))
    api(project(":flashftc-adb"))
    implementation("org.ow2.asm:asm:9.7.1")

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
}

gradlePlugin {
    plugins {
        create("flashFtc") {
            id = "com.flashftc"
            implementationClass = "com.flashftc.gradle.FlashFtcPlugin"
            displayName = "FlashFTC Hot-Loading Plugin"
            description = "Sub-second Kotlin and Java hot-loading for FIRST Tech Challenge (FTC) Control Hubs over wired USB and Wi-Fi ADB, with Panels, Pedro Pathing, and FTC Dashboard live reload."
        }
    }
}

tasks.named<ProcessResources>("processResources") {
    val pluginGroup = project.group.toString()
    val pluginVersion = project.version.toString()
    inputs.property("pluginGroup", pluginGroup)
    inputs.property("pluginVersion", pluginVersion)
    filesMatching("META-INF/flashftc/plugin.properties") {
        expand(
            "group" to pluginGroup,
            "version" to pluginVersion,
        )
    }
}

tasks.named<Jar>("jar") {
    val pluginVersion = project.version.toString()
    manifest {
        attributes(
            "Implementation-Title" to "FlashFTC Gradle Plugin",
            "Implementation-Version" to pluginVersion,
        )
    }
}

tasks.test {
    useJUnitPlatform()
}
