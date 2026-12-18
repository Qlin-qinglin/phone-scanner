pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "phone-scanner-android"

include(":core-model")
include(":core-routing")
include(":core-clipboard")
include(":core-settings")
include(":core-storage")
include(":core-overlay")
include(":core-scanner")
include(":core-camera")
include(":transport-hid")
include(":transport-ble")
include(":app")
