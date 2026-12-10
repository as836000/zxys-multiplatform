plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
    // py 爬虫引擎（Chaquopy 15.0.1 + Python 3.10），沿用旧版 app 配置。
    // Chaquopy 只能挂在 application 模块，所以 PyEngine 放 androidApp，启动时注册进 shared。
    alias(libs.plugins.chaquopy)
}

android {
    // 暂用 .next 包名，和现有 com.linas.tvplayer 并存安装、互不覆盖
    namespace = "com.linas.tvplayer.next"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.linas.tvplayer.next"
        minSdk = 23
        targetSdk = 34
        versionCode = 2
        versionName = "0.2.0-data"
        // 旧版 12.18：只留 ARM 两个 ABI（Guard .so 只有 ARM；蓝叠上整进程走 Houdini 变 ARM）。
        // Chaquopy 也要求显式声明 ABI。
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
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
    packaging {
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }
    }
}

chaquopy {
    defaultConfig {
        version = "3.10"
        // 构建机上的 Python 3.10（沙箱：/workspace/sdk/py310/bin 已在 PATH；CI 用 setup-python 3.10）
        buildPython("python3.10")
        pip {
            install("requests")
            install("beautifulsoup4")
            // lxml 不装：见旧版 app/build.gradle.kts 注释（minSdk/轮子 tag 不匹配）
        }
    }
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.androidx.activity.compose)
    implementation(libs.kotlinx.coroutines.android)
}
