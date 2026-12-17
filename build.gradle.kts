plugins {
    id("org.jetbrains.kotlin.jvm") version "2.4.10" apply false
    id("org.jetbrains.kotlin.android") version "2.4.10" apply false
    id("com.android.library") version "8.13.2" apply false
}

allprojects {
    group = "com.flashftc"
    version = findProperty("flashftc.version")?.toString() ?: "0.5.0"
}

val localMavenRepoDir = layout.buildDirectory.dir("maven-repo")

subprojects {
    pluginManager.withPlugin("maven-publish") {
        extensions.configure<PublishingExtension> {
            repositories {
                maven {
                    name = "LocalRepo"
                    url = uri(localMavenRepoDir)
                }
            }
        }
    }
}
