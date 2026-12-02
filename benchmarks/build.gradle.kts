// Benchmarks. `gradlew :benchmarks:run` measures and rewrites docs/BENCHMARKS.md.
plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

kotlin {
    jvmToolchain(17)
}

application {
    mainClass.set("dev.weft.benchmarks.MainKt")
    applicationDefaultJvmArgs = listOf("-Xms2g", "-Xmx4g", "-XX:+UseParallelGC", "-Djava.net.preferIPv4Stack=true")
}

dependencies {
    implementation(project(":weft-core"))
    implementation(project(":weft-engine"))
    implementation(project(":weft-testing"))
    implementation(project(":weft-room"))
    implementation(project(":weft-server"))
    implementation(project(":weft-transport-ktor"))
    implementation(project(":demo"))
    implementation(libs.sqlite.bundled)
    implementation(libs.kotlinx.coroutines.core)
}

tasks.named<JavaExec>("run") {
    args(rootProject.layout.projectDirectory.file("docs/BENCHMARKS.md").asFile.absolutePath)
    // WEFT_BENCH_QUICK=1 runs a small smoke version (used by CI to keep the code compiling and running).
    environment("WEFT_BENCH_TMP", layout.buildDirectory.dir("tmp/bench").get().asFile.absolutePath)
}
