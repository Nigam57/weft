pluginManagement {
    includeBuild("build-logic")
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.PREFER_SETTINGS
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "weft"

include(":weft-core")
include(":weft-engine")
include(":weft-testing")
include(":weft-ksp")
include(":weft-room")
include(":weft-transport-ktor")
include(":weft-server")
include(":weft-compose")
include(":demo")
include(":demo-android")
include(":benchmarks")
