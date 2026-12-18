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
