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
        versionCode = 20
        versionName = "1.5.14"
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

dependencies {
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.core:core-ktx:1.12.0")
    // registerForActivityResult（权限申请）需要
    implementation("androidx.activity:activity-ktx:1.8.2")
}
