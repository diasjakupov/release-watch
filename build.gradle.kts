plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

group = "io.github.diasjakupov"
version = "0.1.0"

kotlin {
    jvmToolchain(21)
}

application {
    mainClass.set("io.github.diasjakupov.releasewatch.MainKt")
    applicationName = "release-watch"
}

dependencies {
    implementation(libs.mcp.server)
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.json)
    implementation(libs.serialization.json)
    implementation(libs.coroutines.core)
    implementation(libs.kaml)
    implementation(libs.sqlite.jdbc)
    implementation(libs.google.auth)
    runtimeOnly(libs.slf4j.simple)

    testImplementation(kotlin("test"))
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.coroutines.test)
}

tasks.test {
    useJUnitPlatform()
}

// Simulated release benchmark: replays synthetic releases through the real watcher.
// Writes build/benchmark/RESULTS.md. Pass -Pseed=N to change the random seed.
tasks.register<JavaExec>("benchmark") {
    group = "verification"
    description = "Replays simulated releases through the watcher and writes build/benchmark/RESULTS.md"
    dependsOn("testClasses")
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("io.github.diasjakupov.releasewatch.bench.ReleaseBenchmarkKt")
    jvmArgs("-Dorg.slf4j.simpleLogger.defaultLogLevel=error", "-Dorg.slf4j.simpleLogger.log.io.github.diasjakupov=error", "-Dkotlin-logging.logStartupMessage=false")
    args((project.findProperty("seed") ?: "42").toString(), layout.buildDirectory.file("benchmark/RESULTS.md").get().asFile.path)
}

// Transcript of one simulated bad release, used to render docs/demo.gif.
tasks.register<JavaExec>("demoTranscript") {
    group = "verification"
    dependsOn("testClasses")
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("io.github.diasjakupov.releasewatch.bench.DemoTranscript")
    jvmArgs("-Dorg.slf4j.simpleLogger.defaultLogLevel=error", "-Dorg.slf4j.simpleLogger.log.io.github.diasjakupov=error", "-Dkotlin-logging.logStartupMessage=false")
    args("4242", layout.buildDirectory.file("benchmark/demo.txt").get().asFile.path)
}
