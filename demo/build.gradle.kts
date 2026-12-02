import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

// The demo: a collaborative task board shared by Desktop, Android (via :demo-android) and the browser.
plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.compose)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

kotlin {
    jvmToolchain(17)

    jvm()

    android {
        namespace = "dev.weft.demo"
        compileSdk = 37
        minSdk = 24
    }

    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        outputModuleName = "weft-demo"
        browser {
            commonWebpackConfig { outputFileName = "weft-demo.js" }
            testTask { enabled = false }
        }
        binaries.executable()
    }

    sourceSets {
        commonMain.dependencies {
            implementation(project(":weft-core"))
            implementation(project(":weft-engine"))
            implementation(project(":weft-compose"))
            implementation(project(":weft-transport-ktor"))
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.material3)
            implementation(libs.compose.ui)
            implementation(libs.kotlinx.coroutines.core)
        }
        // Code shared by the two platforms that store data in Room. The browser build uses the
        // in-memory store instead, so nothing here is compiled for it.
        val roomMain by creating {
            dependsOn(commonMain.get())
            dependencies {
                api(project(":weft-room"))
                implementation(libs.sqlite.bundled)
            }
        }
        jvmMain {
            dependsOn(roomMain)
            dependencies {
                implementation(compose.desktop.currentOs)
                implementation(libs.kotlinx.coroutines.swing)
            }
        }
        androidMain {
            dependsOn(roomMain)
        }
        jvmTest.dependencies {
            implementation(kotlin("test"))
            implementation(project(":weft-server"))
            implementation(project(":weft-testing"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.compose.ui.test)
        }
    }

    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }
}

dependencies {
    // Room and Weft each generate code per target; neither can generate into common code.
    add("kspJvm", libs.room.compiler)
    add("kspJvm", project(":weft-ksp"))
    add("kspAndroid", libs.room.compiler)
    add("kspAndroid", project(":weft-ksp"))
}

compose.desktop {
    application {
        mainClass = "dev.weft.demo.MainKt"
        jvmArgs += "-Djava.net.preferIPv4Stack=true"
    }
}

tasks.withType<Test>().configureEach {
    systemProperty("java.net.preferIPv4Stack", "true")
    systemProperty("weft.demo.assets", rootProject.layout.projectDirectory.dir("docs/assets").asFile.absolutePath)
}
