plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "gr.patatasmc.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "gr.patatasmc.app"
        minSdk = 28
        // W^X: apps targeting SDK 29+ may not exec files from their data
        // folder on Android 10+ (real-phone test 2026-12-24: Permission
        // denied exec'ing downloaded bin/java). Targeting 28 keeps direct
        // exec working (the Termux route) for sideload/GitHub installs.
        // Play Store requires a recent targetSdk, so a Play build would
        // need the jniLibs launcher route only; see docs/ARM64.md.
        targetSdk = 28
        versionCode = 32
        versionName = "0.3.5"
        // ARM64 first: every supported phone runs the same native server stack.
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    signingConfigs {
        getByName("debug") {
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { viewBinding = true }
    androidResources {
        // Bundled Patatas Java/Leaf are already compressed; store raw.
        noCompress += listOf("xz", "jar")
    }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        // Extract jniLibs .so launchers to nativeLibraryDir (executable
        // under W^X) instead of loading them straight from the APK.
        jniLibs.useLegacyPackaging = true
    }
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    // SAF folder picking (import world/map folder) -- DocumentFile tree walk
    implementation("androidx.documentfile:documentfile:1.0.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // tar.xz extraction for the downloaded Android OpenJDK runtime
    implementation("org.apache.commons:commons-compress:1.26.2")
    implementation("org.tukaani:xz:1.10")
}

tasks.withType<JavaCompile>().configureEach {
    options.isFork = false
    options.isIncremental = false
}
