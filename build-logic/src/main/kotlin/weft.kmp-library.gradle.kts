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
    id("com.vanniktech.maven.publish")
}

group = providers.gradleProperty("GROUP").get()
version = providers.gradleProperty("VERSION_NAME").get()

/** Set `weft.web=false` in a module's gradle.properties to leave out the browser targets. */
val webEnabled = (findProperty("weft.web") as String?)?.toBoolean() ?: true

kotlin {
    explicitApi()
    jvmToolchain(17)

    jvm()

    android {
        namespace = "dev.weft." + project.name.removePrefix("weft-").replace('-', '.')
        // Current OkHttp and Compose Android artifacts require compiling against API 37.
        compileSdk = 37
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

// Maven Central publishing. Coordinates and POM metadata come from gradle.properties.
// Artifacts are signed only when a key is supplied, so local publishing needs no setup.
mavenPublishing {
    publishToMavenCentral()
    if (providers.gradleProperty("signingInMemoryKey").isPresent) signAllPublications()
}

// Use the Node.js already installed on the machine instead of downloading one.
plugins.withType<NodeJsPlugin> { the<NodeJsEnvSpec>().download.set(false) }
plugins.withType<WasmNodeJsPlugin> { the<WasmNodeJsEnvSpec>().download.set(false) }

tasks.withType<Test>().configureEach {
    systemProperty("java.net.preferIPv4Stack", "true")
}
