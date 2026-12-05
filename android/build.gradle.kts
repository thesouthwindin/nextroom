// One module on purpose: the app lives at the root of android/.
plugins {
    id("com.android.application") version "9.5.3"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21"
}

android {
    namespace = "app.nextroom.android"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = "app.nextroom.android"
        minSdk = 29 // Android 10: first with TLS 1.3 on by default
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += "arm64-v8a" } // WebRTC's native library is ~10 MB per CPU type; every recent phone is arm64
    }
    buildFeatures { compose = true }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("io.github.webrtc-sdk:android:150.7871.09") // voice: the same libwebrtc line as the Mac's LiveKit build
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20260814") // android.jar's org.json is a stub in JVM tests
}
