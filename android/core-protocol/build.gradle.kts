plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.wire)
}

kotlin {
    jvmToolchain(21)
}

wire {
    sourcePath {
        srcDir("../../proto")
    }
    kotlin {
    }
}

dependencies {
    api(libs.wire.runtime)
    api(libs.kotlinx.coroutines.core)
    testImplementation(libs.junit.jupiter)
}

tasks.test {
    useJUnitPlatform()
}

tasks.register<JavaExec>("runHarness") {
    group = "verification"
    description = "Runs the JVM DeskBridge client simulator against the Rust bridge-daemon."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("dev.deskbridge.protocol.HarnessMainKt")
}
