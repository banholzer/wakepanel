// SPDX-License-Identifier: AGPL-3.0-only
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Release builds are left unsigned: tools/release.sh signs them afterwards, so the
// key is only needed for that step (and F-Droid can rebuild the same bytes).

// Versions. Release builds use versionCode/versionName from defaultConfig below,
// written there by tools/release.sh (F-Droid reads them from this file):
// versionCode = major * 10000 + minor * 100 + patch.
// Debug builds must grow with every build a test panel should update to: minutes
// between 2026-01-01 and the last commit, so a commit always builds the same code.
// tools/updates.sh passes -Pwakepanel.versionCode (and versionName) for builds of
// uncommitted work; that wins for every build type.
val versionEpochSec = 1_767_225_600L // 2026-01-01T00:00:00Z
val commitTimeSec: Long? = providers.exec {
    commandLine("git", "log", "-1", "--format=%ct")
    isIgnoreExitValue = true
}.standardOutput.asText.orNull?.trim()?.toLongOrNull()
val versionCodeOverride: Int? = providers.gradleProperty("wakepanel.versionCode").orNull?.toInt()
val versionNameOverride: String? = providers.gradleProperty("wakepanel.versionName").orNull
val debugVersionCode: Int = versionCodeOverride
    ?: commitTimeSec?.let { ((it - versionEpochSec) / 60).toInt().coerceAtLeast(1) }
    ?: 1
// Set by tools/updates.sh and tools/release.sh: a published github build knows where its updates come from,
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
        versionCode = 100
        versionName = "0.1.0"
        buildConfigField("boolean", "DEV_UPDATES", devUpdates.toString())
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // LiteRT (wake word) ships native code; 32-bit x86 has no wall tablets worth the 6 MB.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
    }

    // Where the build is distributed. Self-update (update/Updater) only in "github":
    // Google Play does not allow apps that update themselves, and F-Droid updates
    // its builds itself. The install permissions are in src/github/AndroidManifest.xml.
    flavorDimensions += "store"
    productFlavors {
        create("github") {
            dimension = "store"
            isDefault = true
            buildConfigField("boolean", "SELF_UPDATE", "true")
            buildConfigField("boolean", "BATTERY_PROMPT", "true")
            buildConfigField("String", "DEFAULT_UPDATE_URL", "\"${defaultUpdateUrl.replace("\"", "")}\"")
        }
        create("fdroid") {
            dimension = "store"
            buildConfigField("boolean", "SELF_UPDATE", "false")
            buildConfigField("boolean", "BATTERY_PROMPT", "true")
            buildConfigField("String", "DEFAULT_UPDATE_URL", "\"\"")
        }
        create("play") {
            dimension = "store"
            buildConfigField("boolean", "SELF_UPDATE", "false")
            // Play allows REQUEST_IGNORE_BATTERY_OPTIMIZATIONS only for a few kinds of
            // apps: the play build opens the battery settings list instead (src/play).
            buildConfigField("boolean", "BATTERY_PROMPT", "false")
            buildConfigField("String", "DEFAULT_UPDATE_URL", "\"\"")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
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

    // The dependency metadata block is encrypted for Google; F-Droid refuses APKs
    // with it. Bundles keep it (Play reads it).
    dependenciesInfo {
        includeInApk = false
        includeInBundle = true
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

androidComponents {
    onVariants { variant ->
        val code = if (variant.buildType == "debug") debugVersionCode else versionCodeOverride
        variant.outputs.forEach { output ->
            code?.let { output.versionCode.set(it) }
            // Set directly, the build type's versionNameSuffix is not added: add it here.
            versionNameOverride?.let { output.versionName.set(if (variant.buildType == "debug") "$it-debug" else it) }
        }
    }
}

dependencies {
    implementation(project(":motion"))
    implementation(project(":esphome"))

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
