import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.xesious.live"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.xesious.live"
        minSdk = 30
        targetSdk = 35
        versionCode = 7
        versionName = "0.7"
        // Phones of the last several years are all 64-bit ARM; the wake-word engine
        // (Vosk) brings ~9 MB per processor type, so the others are left out.
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
        // The address your /live links are on, so a link tapped in Telegram can open in
        // the app. Set it in ~/.gradle/gradle.properties (xesious.liveHost=live.example.com),
        // not here: this file is public. Without it, share or paste the link instead.
        manifestPlaceholders["liveHost"] =
            (project.findProperty("xesious.liveHost") as String?) ?: "live.example.invalid"
    }

    // The hearing on the phone, once asr-setup.sh has put it there (without it the app
    // builds and works, and the server hears the call).
    sourceSets["main"].assets.srcDir("asr/assets")
    sourceSets["main"].jniLibs.srcDir("asr/jniLibs")

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    lint {
        // Report, don't stop the build: the results are read by hand.
        abortOnError = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.webkit:webkit:1.12.1")
    // The wake word: Vosk, the same engine and model the /live page uses in a browser.
    implementation("net.java.dev.jna:jna:5.13.0@aar")
    implementation("com.alphacephei:vosk-android:0.3.47@aar")
    // JNA also calls the hearing's library (PhoneAsr). Its test runs that on a computer.
    testImplementation("junit:junit:4.13.2")
    testImplementation("net.java.dev.jna:jna:5.13.0")
}
