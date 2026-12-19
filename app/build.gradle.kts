plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.kanzz.editor"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.kanzz.editor"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"

        // CUPCAKE is currently built for the user's ARM64 Android device.
        // Avoid bundling unused 32-bit and x86 native libraries.
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }


    // GitHub Actions can sign every debug APK with one persistent upload key.
    // Without the four environment values, local/PR builds keep the standard debug key.
    val stableStoreFile = System.getenv("CAPCAKE_SIGNING_STORE_FILE")
    val stableStorePassword = System.getenv("CAPCAKE_SIGNING_STORE_PASSWORD")
    val stableKeyAlias = System.getenv("CAPCAKE_SIGNING_KEY_ALIAS")
    val stableKeyPassword = System.getenv("CAPCAKE_SIGNING_KEY_PASSWORD")
    val hasStableSigning = !stableStoreFile.isNullOrBlank() &&
        !stableStorePassword.isNullOrBlank() &&
        !stableKeyAlias.isNullOrBlank() &&
        !stableKeyPassword.isNullOrBlank() &&
        file(stableStoreFile).exists()

    if (hasStableSigning) {
        signingConfigs.create("stable") {
            storeFile = file(stableStoreFile!!)
            storePassword = stableStorePassword
            keyAlias = stableKeyAlias
            keyPassword = stableKeyPassword
        }
        buildTypes.getByName("debug") {
            signingConfig = signingConfigs.getByName("stable")
        }
    }

    // Sherpa ONNX's AAR also contains desktop Windows/macOS binaries as
    // Java resources. They are never used by Android and must not ship in the APK.
    packaging {
        resources {
            excludes += "sherpa-onnx/native/**"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.media3:media3-exoplayer:1.12.0-beta01")
    implementation("androidx.media3:media3-ui:1.12.0-beta01")
    implementation("androidx.media3:media3-transformer:1.12.0-beta01")
    implementation("androidx.media3:media3-effect:1.12.0-beta01")
    implementation("org.tensorflow:tensorflow-lite:2.17.0")
    // OpenCV native vision engine for ACTION CUT feature matching.
    implementation("org.opencv:opencv:4.10.0")
    // On-device Latin OCR for ACTION CUT HUD points and player-name evidence.
    implementation("com.google.mlkit:text-recognition:16.0.1")

    // Offline Indonesian Whisper; model weights are downloaded/imported separately, not bundled in APK.
    implementation("com.github.k2-fsa:sherpa-onnx:v2.0.1") {
        exclude(group = "com.github.k2-fsa.sherpa-onnx", module = "sherpa-onnx-jvm")
    }

    testImplementation("junit:junit:4.13.2")
}
