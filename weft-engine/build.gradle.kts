plugins {
    id("weft.kmp-library")
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(project(":weft-core"))
            api(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.core)
        }
        commonTest.dependencies {
            implementation(project(":weft-testing"))
            implementation(libs.kotest.property)
            implementation(libs.kotlinx.coroutines.test)
        }
        androidMain.dependencies {
            implementation(libs.androidx.work)
        }
        // Code for both JVM platforms that needs java.io. The same directory is compiled into each
        // target, which avoids a shared source set that would have to resolve JDK types on its own.
        jvmMain { kotlin.srcDir("src/jvmShared/kotlin") }
        androidMain { kotlin.srcDir("src/jvmShared/kotlin") }
    }
}
