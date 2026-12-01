// SPDX-License-Identifier: AGPL-3.0-only
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Release signing comes from keystore.properties (local) or environment variables (CI).
// Neither is in the repository; without them the release build is left unsigned.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun signingValue(key: String, env: String): String? = keystoreProps.getProperty(key) ?: System.getenv(env)

// versionCode must grow with every build a panel should update to. Default: minutes
// between 2026-01-01 and the last commit, so a commit always builds the same code.
// tools/updates.sh passes -Pwakepanel.versionCode for builds of uncommitted work.
val versionEpochSec = 1_767_225_600L // 2026-01-01T00:00:00Z
val commitTimeSec: Long? = providers.exec {
    commandLine("git", "log", "-1", "--format=%ct")
    isIgnoreExitValue = true
}.standardOutput.asText.orNull?.trim()?.toLongOrNull()
val wakepanelVersionCode: Int = providers.gradleProperty("wakepanel.versionCode").orNull?.toInt()
    ?: commitTimeSec?.let { ((it - versionEpochSec) / 60).toInt().coerceAtLeast(1) }
    ?: 1
// Self-update from a URL the user sets. Store builds must turn it off: Play does not
// allow apps that update themselves, and F-Droid signs with its own key.
val selfUpdate: Boolean = providers.gradleProperty("wakepanel.selfUpdate").orNull?.toBoolean() ?: true
// Set by tools/updates.sh: a published build knows where its updates come from,
// and development builds check every 5 minutes, also while the display is on.
val defaultUpdateUrl: String = providers.gradleProperty("wakepanel.updateUrl").orNull ?: ""
val devUpdates: Boolean = providers.gradleProperty("wakepanel.devUpdates").orNull?.toBoolean() ?: false

android {
    namespace = "de.patrick_banholzer.wakepanel"
    // Current AndroidX/Compose releases need the 37.2 SDK to compile against;
    // runtime behaviour is governed by targetSdk below.
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "de.patrick_banholzer.wakepanel"
        minSdk = 26
        targetSdk = 36
        versionCode = wakepanelVersionCode
        versionName = providers.gradleProperty("wakepanel.versionName").orNull ?: "0.1.0"
        buildConfigField("boolean", "SELF_UPDATE", selfUpdate.toString())
        buildConfigField("String", "DEFAULT_UPDATE_URL", "\"${defaultUpdateUrl.replace("\"", "")}\"")
        buildConfigField("boolean", "DEV_UPDATES", devUpdates.toString())
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // LiteRT (wake word) ships native code; 32-bit x86 has no wall tablets worth the 6 MB.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
    }

    signingConfigs {
        val storeFile = signingValue("storeFile", "WAKEPANEL_KEYSTORE")
        if (storeFile != null) {
            create("release") {
                this.storeFile = file(storeFile)
                storePassword = signingValue("storePassword", "WAKEPANEL_KEYSTORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "WAKEPANEL_KEY_ALIAS")
                keyPassword = signingValue("keyPassword", "WAKEPANEL_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        animationsDisabled = true
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
        checkDependencies = true
    }
}

dependencies {
    implementation(project(":motion"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.webkit)
    implementation(libs.androidx.swiperefreshlayout)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.litert)
    implementation(libs.kotlinx.coroutines.android)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.org.json)
    testImplementation(libs.kotlinx.coroutines.test)

    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.uiautomator)
    androidTestImplementation(libs.kotlinx.coroutines.test)
}
