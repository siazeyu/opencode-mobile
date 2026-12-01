plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.opencode.mobile"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.opencode.mobile"
        minSdk = 26
        // Android 10+ forbids execve() of files in the app's home directory for
        // targetSdk >= 29 (SELinux, keyed to the target SDK). The guest rootfs
        // lives in filesDir and is executed through proot, so the app must stay
        // on 28 — the same approach Termux uses. See docs/ARCHITECTURE.md.
        targetSdk = 28
        versionCode = 1
        versionName = "0.1.0"

        // Only arm64 for the MVP: the bundled rootfs and proot are arm64.
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        buildConfig = true
    }

    androidResources {
        // The runtime archive is already compressed; keeping it uncompressed lets
        // the app stream it from assets without a second deflate pass.
        noCompress += listOf("xz", "tar", "7z")
    }

    packaging {
        jniLibs {
            // proot and its loader are executed from nativeLibraryDir, so the
            // libraries must be extracted at install time.
            useLegacyPackaging = true
        }
    }
}

dependencies {
    // No AndroidX: the UI is a single WebView, so the framework is enough and
    // the APK stays small. Only the tar.xz decoder is needed.
    implementation("org.apache.commons:commons-compress:1.25.0")
    implementation("org.tukaani:xz:1.10")
}
