plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.chaquo.python")
}

chaquopy {
    defaultConfig {
        version = "3.12"
        pip {
            install("flask")        // bundled so Flask apps work out of the box; add more pure-Python packages here
        }
    }
}

android {
    namespace = "com.iqbalhub.serverkit"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.iqbalhub.serverkit"
        minSdk = 26
        targetSdk = 35
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = System.getenv("SERVERKIT_VERSION_NAME")?.takeIf { it.isNotBlank() } ?: "1.0.0"
    }

    // Separate APKs per ABI so phones don't download both Python + FFmpeg + QuickJS runtimes.
    // Note: do not combine splits.abi with defaultConfig.ndk.abiFilters.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "x86_64")
            isUniversalApk = false
        }
    }

    // Optional release signing: provide these environment variables (for example as CI secrets).
    // Without them the release build is produced unsigned.
    val ksFile = System.getenv("SERVERKIT_KEYSTORE")
    val hasKeystore = !ksFile.isNullOrBlank() && file(ksFile).exists()
    if (hasKeystore) {
        signingConfigs {
            create("release") {
                storeFile = file(ksFile!!)
                storePassword = System.getenv("SERVERKIT_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("SERVERKIT_KEY_ALIAS")
                keyPassword = System.getenv("SERVERKIT_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (hasKeystore) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    lint {
        abortOnError = false
    }

    packaging {
        jniLibs {
            // libqjs.so is really an executable (QuickJS, built by scripts/build-qjs.sh). Android only runs
            // it if the installer extracts it into the native library directory instead of mapping it
            // straight out of the APK.
            useLegacyPackaging = true
            keepDebugSymbols += "**/libqjs.so"    // already stripped by the build script
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")   // bottom sheet for the in-app browser
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    implementation("org.nanohttpd:nanohttpd:2.3.1")                  // the embedded HTTP server
    implementation("com.google.zxing:core:3.5.3")                    // QR codes for the Wi-Fi address
    // Maintained Android FFmpegKit fork; the Python bridge calls this API in-process.
    implementation("dev.ffmpegkit-maintained:ffmpeg-kit-full:8.1.7")
    implementation("com.arthenica:smart-exception-java:0.2.1")
}
