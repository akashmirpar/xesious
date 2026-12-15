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
        versionCode = 1
        versionName = "0.1"
        // The address your /live links are on, so a link tapped in Telegram can open in
        // the app. Set it in ~/.gradle/gradle.properties (xesious.liveHost=live.example.com),
        // not here: this file is public. Without it, share or paste the link instead.
        manifestPlaceholders["liveHost"] =
            (project.findProperty("xesious.liveHost") as String?) ?: "live.example.invalid"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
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
}
