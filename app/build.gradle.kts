import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Stable release signing: CI writes signing.properties from the shared keystore. When the
// file is missing (local builds, forks, pull requests) the release build falls back to the
// debug key so the build still succeeds.
val signingProps = Properties()
val signingFile = rootProject.file("signing.properties")
val hasStableKey = signingFile.exists()
if (hasStableKey) {
    signingFile.inputStream().use { signingProps.load(it) }
}

android {
    namespace = "io.github.jason081112.opencode.notify"
    compileSdk = 34

    defaultConfig {
        applicationId = "io.github.jason081112.opencode.notify"
        minSdk = 24
        targetSdk = 34
        versionCode = 11
        versionName = "0.4.4"
    }

    signingConfigs {
        if (hasStableKey) {
            create("stable") {
                storeFile = rootProject.file(signingProps.getProperty("storeFile"))
                storePassword = signingProps.getProperty("storePassword")
                keyAlias = signingProps.getProperty("keyAlias")
                keyPassword = signingProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (hasStableKey) {
                signingConfigs.getByName("stable")
            } else {
                signingConfigs.getByName("debug")
            }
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
        viewBinding = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("com.google.android.material:material:1.12.0")
}
