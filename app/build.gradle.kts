plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.myassistant.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.myassistant.app"
        minSdk = 30
        targetSdk = 34
        versionCode = 2
        versionName = "2.0"
    }

    // A fixed key so every new APK installs over the old one
    // (no uninstall, and your permissions stay switched on).
    signingConfigs {
        getByName("debug") {
            storeFile = file("teju-debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
            // v1 + v2: some phone installers (MIUI, older file managers) reject v2-only APKs
            enableV1Signing = true
            enableV2Signing = true
        }
    }

    packaging {
        jniLibs {
            // JNA ships libraries for CPUs no modern phone uses
            excludes += setOf("lib/mips/**", "lib/mips64/**", "lib/armeabi/**")
        }
    }

    buildTypes {
        getByName("debug") { signingConfig = signingConfigs.getByName("debug") }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.lifecycle:lifecycle-service:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Camera (silent photo / video capture from the assistant)
    val camerax = "1.3.4"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-video:$camerax")
    implementation("androidx.camera:camera-view:$camerax")

    // Offline "Hey Teju" wake word
    implementation("net.java.dev.jna:jna:5.13.0@aar")
    implementation("com.alphacephei:vosk-android:0.3.47@aar")
}
