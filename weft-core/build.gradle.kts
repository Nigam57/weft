plugins {
    id("weft.kmp-library")
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(libs.kotlinx.serialization.core)
            // Both appear in WeftCodec's public API.
            api(libs.kotlinx.serialization.json)
            api(libs.kotlinx.serialization.cbor)
        }
        commonTest.dependencies {
            implementation(libs.kotest.property)
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
