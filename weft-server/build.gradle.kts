plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.maven.publish)
    application
}

group = providers.gradleProperty("GROUP").get()
version = providers.gradleProperty("VERSION_NAME").get()

kotlin {
    explicitApi()
    jvmToolchain(17)
}

application {
    mainClass.set("dev.weft.server.MainKt")
    applicationName = "weft-server"
}

dependencies {
    api(project(":weft-core"))
    // Ktor types appear in the public API (weftModule, startWeftServer).
    api(libs.ktor.server.core)
    api(libs.ktor.server.netty)
    implementation(libs.ktor.server.websockets)
    implementation(libs.ktor.server.cors)
    implementation(libs.sqlite.jdbc)
    implementation(libs.logback)
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(kotlin("test"))
    testImplementation(project(":weft-engine"))
    testImplementation(project(":weft-testing"))
    testImplementation(project(":weft-transport-ktor"))
    testImplementation(libs.ktor.client.cio)
    testImplementation(libs.ktor.client.websockets)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    systemProperty("java.net.preferIPv4Stack", "true")
}

mavenPublishing {
    publishToMavenCentral()
    if (providers.gradleProperty("signingInMemoryKey").isPresent) signAllPublications()
}
