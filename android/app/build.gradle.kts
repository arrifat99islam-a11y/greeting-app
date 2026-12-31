plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

fun prop(name: String, default: String = ""): String =
    (project.findProperty(name) as String?)?.takeIf { it.isNotBlank() } ?: default

val jvmVersion = libs.versions.jvm.get().toInt()

android {
    namespace = "app.jannat"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "app.jannat"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = 1
        versionName = "1.0.0"

        // Real phones only (arm64 / arm32) plus x86_64 for emulators: keeps the APK small.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }

        buildConfigField("String", "SERVER_URL", "\"${prop("jannat.serverUrl", "https://greeting-app-tqi2.vercel.app")}\"")
        buildConfigField("String", "WS_URL", "\"${prop("jannat.wsUrl", "wss://greeting-app-tqi2.vercel.app/api/signaling/stream")}\"")
        buildConfigField("String", "TURN_URL", "\"${prop("jannat.turnUrl")}\"")
        buildConfigField("String", "TURN_USER", "\"${prop("jannat.turnUser")}\"")
        buildConfigField("String", "TURN_PASS", "\"${prop("jannat.turnPass")}\"")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.toVersion(jvmVersion)
        targetCompatibility = JavaVersion.toVersion(jvmVersion)
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "/META-INF/INDEX.LIST", "/META-INF/DEPENDENCIES")
        jniLibs.useLegacyPackaging = false
    }
}

kotlin {
    jvmToolchain(jvmVersion)
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.animation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    implementation(libs.stream.webrtc.android)
}
