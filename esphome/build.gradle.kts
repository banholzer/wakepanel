// SPDX-License-Identifier: AGPL-3.0-only
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // X25519 and ChaCha20-Poly1305 for the Noise handshake: Android has neither before API 28/33.
    implementation(libs.bcprov)
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.junit)
    testImplementation(libs.org.json)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// A device on 127.0.0.1:6053 for checks with the real client (tools/esphome-check): not part of the app.
tasks.register<JavaExec>("runTestDevice") {
    group = "verification"
    description = "Runs a WakePanel ESPHome API device for tools/esphome-check"
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("de.patrick_banholzer.wakepanel.esphome.TestDeviceKt")
    args = listOfNotNull(project.findProperty("port")?.toString(), project.findProperty("keyFile")?.toString())
}
