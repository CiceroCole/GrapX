plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.cicerocole.xgrab.nativeapp"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.cicerocole.xgrab"
        testInstrumentationRunner = "com.cicerocole.xgrab.nativeapp.RegressionInstrumentation"
        minSdk = 26
        targetSdk = 36
        versionCode = 200
        versionName = "2.0.0-native"
    }

    signingConfigs {
        create("release") {
            storeFile = file("xgrab-release.keystore")
            storePassword = "580fd33907e79874b15eb902024b669496f69bac"
            keyAlias = "xgrab"
            keyPassword = "580fd33907e79874b15eb902024b669496f69bac"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            applicationIdSuffix = ".native"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
}

dependencies {
    implementation("androidx.compose.ui:ui:1.12.1")
    implementation("androidx.compose.foundation:foundation:1.12.1")
    implementation("androidx.compose.material3:material3:1.5.0-beta01")
    implementation("androidx.activity:activity-compose:1.8.2")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.media3:media3-exoplayer:1.9.1")
    implementation("androidx.media3:media3-ui:1.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}
