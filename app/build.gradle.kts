import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// One version number for Gradle, scripts/build-apk.sh and the release docs.
val versionProps = Properties().apply {
    rootProject.file("version.properties").inputStream().use { load(it) }
}
val appVersionCode = versionProps.getProperty("versionCode").trim().toInt()
val appVersionName = versionProps.getProperty("versionName").trim()

// The official signing key lives outside build/ and is never committed. Every
// published APK must use this same key: Android refuses an update signed with
// another one, and the only way forward is uninstall + fresh install, which
// deletes files/ (runtime, workspace and the guest home).
val officialKeystore = rootProject.file("signing/debug.keystore")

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
        versionCode = appVersionCode
        versionName = appVersionName

        // Only arm64 for the MVP: the bundled rootfs and proot are arm64.
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    signingConfigs {
        if (officialKeystore.isFile) {
            create("official") {
                storeFile = officialKeystore
                storePassword = System.getenv("OPENCODE_KEYSTORE_PASSWORD") ?: "android"
                keyAlias = System.getenv("OPENCODE_KEY_ALIAS") ?: "androiddebugkey"
                keyPassword = System.getenv("OPENCODE_KEY_PASSWORD") ?: "android"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // A distributed build must never expose run-as or chrome://inspect
            // access to the UI password and the model API keys.
            isDebuggable = false
            if (officialKeystore.isFile) signingConfig = signingConfigs.getByName("official")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            // Keep the same key as release so a debug build can be installed
            // over the published one without wiping app data.
            if (officialKeystore.isFile) signingConfig = signingConfigs.getByName("official")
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
