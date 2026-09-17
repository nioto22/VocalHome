import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Backend defaults can be overridden without committing them (the token is a secret):
// `vocalhome.wsUrl` / `vocalhome.wsToken` in local.properties, or -P on the command line.
val localProperties = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}

fun backendSetting(key: String, default: String): String {
    val value = (findProperty(key) as String?) ?: localProperties.getProperty(key) ?: default
    return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}

android {
    namespace = "com.aprouxdev.vocalhome"
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "com.aprouxdev.vocalhome"
        minSdk = 30
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"

        // Default backend endpoint; overridable at runtime from the watch settings screen.
        // 127.0.0.1 reaches a backend on the dev machine through `adb reverse tcp:8080 tcp:8080`,
        // on an emulator as well as on a real watch.
        buildConfigField("String", "DEFAULT_WS_URL", backendSetting("vocalhome.wsUrl", "ws://127.0.0.1:8080/ws/audio"))
        buildConfigField("String", "DEFAULT_WS_TOKEN", backendSetting("vocalhome.wsToken", ""))
    }

    buildTypes {
        debug {
            // Allows plain ws:// to a local dev backend; release builds require wss://.
            manifestPlaceholders["usesCleartextTraffic"] = "true"
        }
        release {
            manifestPlaceholders["usesCleartextTraffic"] = "false"
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    useLibrary("wear-sdk")
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(libs.play.services.wearable)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.compose.ui.tooling)
    implementation(libs.androidx.wear.tooling.preview)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.tiles)
    implementation(libs.androidx.protolayout)
    implementation(libs.androidx.protolayout.material3)
    implementation(libs.guava)
    implementation(libs.androidx.tiles.tooling.preview)
    implementation(libs.androidx.watchface.complications.data.source.ktx)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.wear.ongoing)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.coroutines.android)
    // play-services-wearable drags fragment 1.0.0 onto the compile classpath; registerForActivityResult
    // needs >= 1.3.0 (lint InvalidFragmentVersionForActivityResult). 1.5.4 is what runtime resolves anyway.
    implementation(libs.androidx.fragment)
    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.kotlinx.coroutines.test)
    // Real org.json implementation: android.jar only ships throwing stubs for JVM unit tests.
    testImplementation(libs.org.json)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.tiles.renderer)
    debugImplementation(libs.androidx.tiles.tooling)
}