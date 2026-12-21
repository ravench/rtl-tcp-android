// SPDX-License-Identifier: GPL-2.0-or-later
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Release signing (see RELEASING.md). Each value comes from the environment or else from
// keystore.properties in the repository root, which git ignores. With none of them set the
// release build stays unsigned, as F-Droid and CI need it.
val signingValues: Map<String, String> = run {
    val file = rootProject.file("keystore.properties")
    val props = Properties()
    if (file.isFile) file.inputStream().use { props.load(it) }
    val names = mapOf(
        "storeFile" to "RTLTCP_STORE_FILE",
        "storePassword" to "RTLTCP_STORE_PASSWORD",
        "keyAlias" to "RTLTCP_KEY_ALIAS",
        "keyPassword" to "RTLTCP_KEY_PASSWORD",
    )
    val found = names.mapNotNull { (key, env) ->
        (System.getenv(env) ?: props.getProperty(key))?.takeIf { it.isNotBlank() }?.let { key to it }
    }.toMap()
    // half a configuration must not end in an unsigned APK that looks like a release
    val missing = names.filterKeys { it !in found }
    require(found.isEmpty() || missing.isEmpty()) {
        "Release signing is incomplete, missing: " + missing.map { (key, env) -> "$key ($env)" }.joinToString()
    }
    found
}

android {
    namespace = "live.blackwings.rtltcpserver"
    compileSdk = 36
    ndkVersion = "27.0.12077973"

    defaultConfig {
        applicationId = "live.blackwings.rtltcpserver"
        minSdk = 24
        targetSdk = 36
        // Literals on purpose: F-Droid reads them from this file with regular expressions.
        versionCode = 1
        versionName = "0.1.0"
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
        externalNativeBuild {
            cmake {
                // 16 KB aligned LOAD segments (Android 15+ devices with 16 KB pages)
                arguments += "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        if (signingValues.isNotEmpty()) {
            create("release") {
                storeFile = rootProject.file(signingValues.getValue("storeFile"))
                storePassword = signingValues.getValue("storePassword")
                keyAlias = signingValues.getValue("keyAlias")
                keyPassword = signingValues.getValue("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            // librtlsdr and libusb optimised in debug builds too: streaming needs the speed
            externalNativeBuild { cmake { arguments += "-DCMAKE_BUILD_TYPE=Release" } }
        }
        release {
            isMinifyEnabled = true
            // null (unsigned) without signing values
            signingConfig = signingConfigs.findByName("release")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    // No encrypted dependency metadata block in the APK or bundle (F-Droid flags it).
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.09.03")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    testImplementation("junit:junit:4.13.2")
}
