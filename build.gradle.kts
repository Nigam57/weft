import org.jetbrains.kotlin.gradle.targets.js.nodejs.NodeJsEnvSpec
import org.jetbrains.kotlin.gradle.targets.js.nodejs.NodeJsPlugin
import org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNodeJsEnvSpec
import org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNodeJsPlugin

plugins {
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.android.kmp.library) apply false
}

// Kotlin/JS and Kotlin/Wasm run their tests on Node.js. Use the Node.js that is already on the
// PATH (Node 22 or newer) instead of letting the Kotlin plugin download its own copy.
allprojects {
    plugins.withType<NodeJsPlugin> { the<NodeJsEnvSpec>().download.set(false) }
    plugins.withType<WasmNodeJsPlugin> { the<WasmNodeJsEnvSpec>().download.set(false) }
}
