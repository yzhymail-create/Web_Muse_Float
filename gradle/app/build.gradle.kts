plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.ian.musefloat"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.ian.musefloat"
        // 最低 Android 8.0：悬浮窗 TYPE_APPLICATION_OVERLAY 需要 API 26+
        minSdk = 26
        targetSdk = 34
        versionCode = 21
        versionName = "1.5.15"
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
}

// 无第三方依赖（2026-12-20 单一源码合并）：不用 AndroidX，
// Gradle 与 manual-build 共用同一份源码。
