import java.util.Base64

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Decoded ARM32 .so files land here (see decodeJniLibsB64 below),
// never in src/main/jniLibs: declaring the source jniLibs dir as a
// task output overlaps the checked-in ARM64 .so files and the
// mergeJniLibFolders inputs (app CI red since ARM32 commit 84efa2b,
// last green 49a52d2).
val generatedJniLibs = layout.buildDirectory.dir("generated/jniLibs-b64")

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
        versionCode = 49
        versionName = "0.3.22"
        // ARM64 + ARM32 (armeabi-v7a, 64-bit CPU locked to a
        // 32-bit OS). Universal APK for now: ARM32 phones also
        // download the bundled ARM64 JRE asset they never use
        // (~38 MB); ABI splits are a later optimisation.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    // Permanent signing key (docs/SIGNING.md): CI decodes the
    // keystore from GitHub secrets into RUNNER_TEMP and passes
    // these env vars; the private key is NEVER in the repo
    // (.gitignore blocks *.jks/*.keystore). With the env set,
    // debug AND release use the same permanent key, so every
    // CI/local APK installs over the previous one and app data
    // (world/plugins) survives. Without it (fork PR, local dev
    // without the key) builds fall back to the machine debug
    // key and CI prints a warning -- such APKs may not install
    // over a permanent-key install.
    val patatasKeystore = System.getenv("PATATAS_KEYSTORE")
        ?.takeIf { it.isNotBlank() && file(it).isFile }
    signingConfigs {
        getByName("debug") {
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
            if (patatasKeystore != null) {
                storeFile = file(patatasKeystore)
                storePassword = System.getenv("PATATAS_STORE_PASSWORD")
                keyAlias = System.getenv("PATATAS_KEY_ALIAS")
                keyPassword = System.getenv("PATATAS_KEY_PASSWORD")
            }
        }
        create("patatas") {
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
            if (patatasKeystore != null) {
                storeFile = file(patatasKeystore)
                storePassword = System.getenv("PATATAS_STORE_PASSWORD")
                keyAlias = System.getenv("PATATAS_KEY_ALIAS")
                keyPassword = System.getenv("PATATAS_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        release {
            if (patatasKeystore != null) {
                signingConfig = signingConfigs.getByName("patatas")
            }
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
    sourceSets {
        getByName("main") {
            // Decoded ARM32 binaries (decodeJniLibsB64 output).
            jniLibs.srcDir(generatedJniLibs)
        }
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

// ARM32 native binaries (libjvmlauncher/libc++_shared/
// libjnidispatch) are committed as .b64 text under
// src/main/jniLibs-b64/<abi>/ because the GitHub push path is
// UTF-8-only; decode them into the generated jniLibs dir above
// before packaging. ARM64 binaries are already real files in
// src/main/jniLibs. No-op when the b64 folder is absent
// (ARM64-only checkout still builds).
val decodeJniLibsB64 = tasks.register("decodeJniLibsB64") {
    val b64Root = layout.projectDirectory.dir("src/main/jniLibs-b64")
    inputs.dir(b64Root).withPropertyName("jniLibsB64").optional(true)
    outputs.dir(generatedJniLibs)
    doLast {
        val src = b64Root.asFile
        val dst = generatedJniLibs.get().asFile
        // Start clean so a removed/renamed .b64 cannot leave a
        // stale .so in the APK.
        dst.deleteRecursively()
        dst.mkdirs()
        if (!src.isDirectory) return@doLast
        src.walkTopDown().filter { it.isFile && it.name.endsWith(".b64") }
            .forEach { f ->
                val rel = f.relativeTo(src).path.removeSuffix(".b64")
                val out = File(dst, rel)
                // Imported above: bare java.util.* does not resolve
                // in a Gradle Kotlin script (java = extension).
                val bytes = Base64.getMimeDecoder()
                    .decode(f.readText())
                out.parentFile.mkdirs()
                out.writeBytes(bytes)
                logger.lifecycle(
                    "decodeJniLibsB64: $rel (${bytes.size} bytes)")
            }
    }
}
tasks.matching {
    it.name == "preBuild" ||
        (it.name.startsWith("merge") && it.name.contains("JniLib"))
}.configureEach { dependsOn(decodeJniLibsB64) }
