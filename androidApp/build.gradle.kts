plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
}

android {
    // 暂用 .next 包名，和现有 com.linas.tvplayer 并存安装、互不覆盖
    namespace = "com.linas.tvplayer.next"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.linas.tvplayer.next"
        minSdk = 23
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0-skeleton"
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
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.androidx.activity.compose)
}
