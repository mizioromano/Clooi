plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.mizio.clooi"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.mizio.clooi"
        minSdk = 33          // Android 13+: Bluetooth moderno; Gemini Nano c'è solo su telefoni recenti
        targetSdk = 35
        versionCode = 64
        versionName = "0.64"
        // solo telefoni a 64 bit moderni (come l'S25): l'APK pesa molto meno
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    signingConfigs {
        create("looi") {
            // Chiave fissa nel repository: così gli aggiornamenti si installano sopra senza disinstallare
            storeFile = file("looi.keystore")
            storePassword = "looisveglio"
            keyAlias = "looi"
            keyPassword = "looisveglio"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("looi")
        }
        debug {
            signingConfig = signingConfigs.getByName("looi")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    androidResources {
        noCompress += listOf("tflite", "task")
    }
    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.16.0")
    // ARCore: posizione del robot dalla retrocamera (prova della nuova mappa)
    implementation("com.google.ar:core:1.48.0")
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    // Gemini Nano sul telefono (gratis, offline)
    implementation("com.google.mlkit:genai-prompt:1.0.0-beta5")

    // Parola di attivazione offline (Vosk)
    implementation("net.java.dev.jna:jna:5.13.0@aar")
    implementation("com.alphacephei:vosk-android:0.3.47@aar")

    // Riconoscimento dei visi sul telefono (gratis, offline)
    implementation("com.google.mlkit:face-detection:16.1.7")
    implementation("com.google.mlkit:barcode-scanning:17.3.0")

    // Gesti della mano e suoni dell'ambiente (MediaPipe, sul telefono)
    implementation("com.google.mediapipe:tasks-vision:0.10.20")
    implementation("org.tensorflow:tensorflow-lite:2.16.1")

    // Fotocamera (per "cosa vedi?")
    val camerax = "1.4.2"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
}
