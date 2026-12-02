// Convention for every Weft multiplatform library module.
// Targets: Android, JVM (Desktop), and by default the browser (js + wasmJs).
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.targets.js.nodejs.NodeJsEnvSpec
import org.jetbrains.kotlin.gradle.targets.js.nodejs.NodeJsPlugin
import org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNodeJsEnvSpec
import org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNodeJsPlugin

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.kotlin.multiplatform.library")
}

group = providers.gradleProperty("GROUP").get()
version = providers.gradleProperty("VERSION_NAME").get()

/** Set `weft.web=false` in a module's gradle.properties to leave out the browser targets. */
val webEnabled = providers.gradleProperty("weft.web").map { it.toBoolean() }.getOrElse(true)

kotlin {
    explicitApi()
    jvmToolchain(17)

    jvm()

    android {
        namespace = "dev.weft." + project.name.removePrefix("weft-").replace('-', '.')
        compileSdk = 36
        minSdk = 24
        withHostTest {}
    }

    if (webEnabled) {
        js {
            // Property tests run hundreds of simulated syncs; Mocha's default is two seconds.
            nodejs { testTask { useMocha { timeout = "120s" } } }
            browser { testTask { enabled = false } }
        }
        @OptIn(ExperimentalWasmDsl::class)
        wasmJs {
            nodejs()
            browser { testTask { enabled = false } }
        }
    }

    sourceSets {
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }

    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }
}

// Use the Node.js already installed on the machine instead of downloading one.
plugins.withType<NodeJsPlugin> { the<NodeJsEnvSpec>().download.set(false) }
plugins.withType<WasmNodeJsPlugin> { the<WasmNodeJsEnvSpec>().download.set(false) }

tasks.withType<Test>().configureEach {
    systemProperty("java.net.preferIPv4Stack", "true")
}
