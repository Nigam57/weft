import org.jetbrains.kotlin.gradle.targets.js.nodejs.NodeJsEnvSpec
import org.jetbrains.kotlin.gradle.targets.js.nodejs.NodeJsPlugin
import org.jetbrains.kotlin.gradle.targets.js.nodejs.NodeJsRootPlugin
import org.jetbrains.kotlin.gradle.targets.js.npm.LockFileMismatchReport
import org.jetbrains.kotlin.gradle.targets.js.npm.NpmExtension
import org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNodeJsRootPlugin
import org.jetbrains.kotlin.gradle.targets.wasm.npm.WasmNpmExtension
import org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNodeJsEnvSpec
import org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNodeJsPlugin

plugins {
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.android.kmp.library) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.compose) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.room) apply false
}

// Kotlin/JS and Kotlin/Wasm run their tests on Node.js. Use the Node.js that is already on the
// PATH (Node 22 or newer) instead of letting the Kotlin plugin download its own copy.
allprojects {
    plugins.withType<NodeJsPlugin> { the<NodeJsEnvSpec>().download.set(false) }
    plugins.withType<WasmNodeJsPlugin> { the<WasmNodeJsEnvSpec>().download.set(false) }
}

// The npm lock files under kotlin-js-store/ change whenever a module gains a web target.
// Rewrite them in place instead of failing the build; the diff still shows up in review.
plugins.withType<NodeJsRootPlugin> {
    the<NpmExtension>().apply {
        packageLockMismatchReport.set(LockFileMismatchReport.WARNING)
        packageLockAutoReplace.set(true)
    }
}
plugins.withType<WasmNodeJsRootPlugin> {
    the<WasmNpmExtension>().apply {
        packageLockMismatchReport.set(LockFileMismatchReport.WARNING)
        packageLockAutoReplace.set(true)
    }
}
