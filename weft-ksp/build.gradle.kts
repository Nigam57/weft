plugins {
    alias(libs.plugins.kotlin.jvm)
}

group = providers.gradleProperty("GROUP").get()
version = providers.gradleProperty("VERSION_NAME").get()

kotlin {
    explicitApi()
    jvmToolchain(17)
}

dependencies {
    implementation(libs.ksp.api)
    testImplementation(kotlin("test"))
}
