plugins {
    id("weft.kmp-library")
    alias(libs.plugins.compose)
    alias(libs.plugins.kotlin.compose)
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(project(":weft-core"))
            api(project(":weft-engine"))
            api(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.material3)
            implementation(libs.compose.ui)
        }
    }
}

// This module has no UI tests. The Compose plugin's check for browser UI-test bundling would
// otherwise fail `allTests` on the web targets (https://youtrack.jetbrains.com/issue/CMP-4906).
tasks.matching { it.name.startsWith("checkComposeUiTestConfiguration") }.configureEach { enabled = false }
