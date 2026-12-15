import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    application
    `maven-publish`
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

application {
    mainClass.set("com.flashftc.daemon.FlashDaemonMainKt")
    applicationName = "flashd"
    applicationDefaultJvmArgs = listOf(
        "-Xms256m",
        "-Xmx2048m",
        "-XX:+UseG1GC",
    )
}

dependencies {
    implementation(project(":flashftc-annotations"))
    implementation(project(":flashftc-adb"))
    implementation("org.ow2.asm:asm:9.7.1")
    implementation("org.jetbrains.kotlin:kotlin-compiler-embeddable:2.4.10")

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
}

tasks.test {
    useJUnitPlatform()
}
