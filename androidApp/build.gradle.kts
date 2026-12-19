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
        // 0.4.12：minSdk 23 → 21（同 fix16）：天猫魔盒等安卓 5.x 盒子「系统不到 6.0 装不了」。高版本 API 一律 SDK_INT 守卫，lint NewApi 0 错误。
        minSdk = 21
        targetSdk = 34
        versionCode = 37
        versionName = "0.4.24"
        // 旧版 12.18：只留 ARM 两个 ABI（Guard .so 只有 ARM；蓝叠上整进程走 Houdini 变 ARM）。
        // Chaquopy 也要求显式声明 ABI。
        // 0.4.3：分 ABI 出包（-PzxysAbi=armeabi-v7a 或 arm64-v8a，各出一个 apk，versionCode 相同）；不传 = 两个都带（通用包）。
        ndk {
            val one = (project.findProperty("zxysAbi") as String?)?.takeIf { it.isNotBlank() }
            abiFilters += if (one != null) listOf(one) else listOf("armeabi-v7a", "arm64-v8a")
        }
    }
    signingConfigs {
        create("release") {
            // 正式签名（Lin 2026-12-17 定这批换）：密钥库与口令只从环境变量读，CI 由 GitHub Secrets 注入，
            // 绝不提交进仓库。本地没设环境变量时此配置为空，release 退回 debug 签（见下）。
            val ksPath = System.getenv("ZXYS_KEYSTORE_PATH")
            if (!ksPath.isNullOrBlank()) {
                storeFile = file(ksPath)
                storePassword = System.getenv("ZXYS_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ZXYS_KEY_ALIAS")
                keyPassword = System.getenv("ZXYS_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        release {
            // 0.4.3：发布包走 release + R8 保守裁剪（不混淆不优化，只删没用到的 Compose 类，见 proguard-rules.pro）。
            // 2026-12-17 起正式证书签名（旧 debug 签包不能覆盖装，须卸载重装、源重导）；无密钥环境时退 debug。
            isMinifyEnabled = true
            isShrinkResources = false
            signingConfig = if (!System.getenv("ZXYS_KEYSTORE_PATH").isNullOrBlank())
                signingConfigs.getByName("release") else signingConfigs.getByName("debug")
            proguardFiles(getDefaultProguardFile("proguard-android.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        // 0.2.4：kotlinx-datetime 在 JVM 上走 java.time，安卓 8.0（API 26）以下没有 → 一碰时间就
        // NoClassDefFoundError 闪退（7.1 上起播 / 直播加载必崩，崩溃日志也因为要写时间而写不出来）。打开 desugaring 补上。
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    // 0.4.12：minSdk 21 后只查 NewApi/InlinedApi（高版本 API 未加守卫 = 老盒子闪退），release 构建的 lintVital 碰到就失败
    lint {
        checkOnly += setOf("NewApi", "InlinedApi")
        fatal += "NewApi"
        abortOnError = true
        checkDependencies = true
    }
    packaging {
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }
        // 0.2.5：minSdk 23 起 AGP 默认把 .so 不压缩直接塞进 APK（libvlc.so 每份 ABI 40~50MB 原样存），
        // 包从老版 ~75MB 涨到 131MB。改回老版（minSdk 21）的压缩打包，安装时解压到 lib 目录。
        jniLibs { useLegacyPackaging = true }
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
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.4")
}
