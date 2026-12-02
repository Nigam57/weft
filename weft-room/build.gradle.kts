plugins {
    id("weft.kmp-library")
    alias(libs.plugins.ksp)
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(project(":weft-core"))
            api(project(":weft-engine"))
            api(libs.room.runtime)
            api(libs.sqlite)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
        }
        jvmTest.dependencies {
            implementation(project(":weft-testing"))
            implementation(libs.sqlite.bundled)
            implementation(libs.kotest.property)
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

dependencies {
    add("kspJvmTest", libs.room.compiler)
    add("kspJvmTest", project(":weft-ksp"))
}
