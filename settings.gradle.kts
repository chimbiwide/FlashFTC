pluginManagement {
    repositories {
        gradlePluginPortal()
        google()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "FlashFTC"

include(":flashftc-annotations")
include(":flashftc-adb")
include(":flashftc-runtime")
include(":flashftc-plugin")
include(":flashftc-cli")
include(":flashftc-daemon")
