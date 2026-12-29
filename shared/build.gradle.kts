import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.serialization)
}


// 0.4.3：生成 TEST_RES_DIR 常量（commonTest/resources 的绝对路径），各端测试共用
val genTestResDir = tasks.register("genTestResDir") {
    val out = layout.buildDirectory.dir("generated/testResDir/kotlin")
    val abs = file("src/commonTest/resources").absolutePath.replace("\\", "/")
    inputs.property("dir", abs)
    outputs.dir(out)
    doLast {
        val f = out.get().file("com/linas/zxys/data/TestResDir.kt").asFile
        f.parentFile.mkdirs()
        f.writeText("package com.linas.zxys.data\n\ninternal const val TEST_RES_DIR = \"" + abs + "\"\n")
    }
}

kotlin {
    androidTarget {
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }

    jvm("desktop") {
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }

    listOf(iosX64(), iosArm64(), iosSimulatorArm64()).forEach { target ->
        target.binaries.framework {
            baseName = "Shared"
            isStatic = true
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.materialIconsExtended)
            implementation(compose.ui)
            // 2b：内置字体（Noto Sans SC 子集）走 compose resources；海报 Coil 3
            implementation(compose.components.resources)
            implementation(libs.coil.compose)
            implementation(libs.coil.network.ktor3)
            // 0.4.20：海报请求带片源给的 Referer / UA（ImageRequest.httpHeaders）
            implementation(libs.coil.network.core)
            implementation(libs.kotlinx.coroutines.core)
            // 2a 数据层：org.json→kotlinx.serialization，HttpURLConnection→Ktor，文件→okio
            api(libs.kotlinx.serialization.json)
            api(libs.ktor.client.core)
            // 4期：ZXYS Cast（WebSocket 自己实现）与电视工具箱（ADB 协议）都走 ktor-network 原生套接字，四端共用
            implementation(libs.ktor.network)
            // 4期：ADB 的 RSA（iOS 上生成密钥 / 签名；JVM 走 java.math 更快）
            implementation(libs.bignum)
            api(libs.okio)
            api(libs.multiplatform.settings)
            implementation(libs.kotlinx.datetime)
            implementation(libs.atomicfu)
        }
        commonTest {
            // 0.4.3：测试夹具（fty.json）用绝对路径读——iOS 模拟器跑测试时工作目录不是模块目录，相对路径读不到
            kotlin.srcDir(genTestResDir)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.client.mock)
            implementation(libs.okio.fakefilesystem)
        }
        androidMain {
            // 安卓与桌面共用的 JVM 实现（字符集 GBK、网络异常文案、文件系统）
            kotlin.srcDir("src/jvmShared/kotlin")
            dependencies {
                implementation(libs.androidx.activity.compose)
                implementation(libs.kotlinx.coroutines.android)
                implementation(libs.ktor.client.okhttp)
                // 播放内核：libVLC 3.6（旧版 12.38 起唯一播放器）
                implementation(libs.libvlc.all)
                // 0.4.9：默认内核改系统原生 Media3 / ExoPlayer（HLS、DASH、按源带请求头走 OkHttp）；libVLC 留作备用内核
                implementation(libs.media3.exoplayer)
                implementation(libs.media3.ui)
                implementation(libs.media3.exoplayer.hls)
                implementation(libs.media3.exoplayer.dash)
                implementation(libs.media3.datasource.okhttp)
                // 盒子专用内核 ExoPlayer2 2.13.3（Media3 撞旧 Guava 的老盒子才启用，见 Exo2PlayerEngine）
                implementation(libs.exoplayer2.core)
                implementation(libs.exoplayer2.hls)
                // 安全存储（SecretStore → SecureStore actual）
                implementation(libs.androidx.security.crypto)
                // jar 爬虫的宿主依赖：jar 自身不带、宿主必须提供（旧版 12.9 依赖表原样）
                api(libs.gson)
                api(libs.okhttp)
                implementation(libs.re2j)
                implementation(libs.slf4j.api)
                implementation(libs.smbj)
                implementation(libs.sardine.android)
                // 扫码推送导入的二维码（旧版 ScanPushScreen 同款）
                implementation(libs.zxing.core)
            }
        }
        val desktopMain by getting {
            kotlin.srcDir("src/jvmShared/kotlin")
            dependencies {
                implementation(compose.desktop.common)
                implementation(libs.kotlinx.coroutines.swing)
                implementation(libs.ktor.client.okhttp)
                implementation(libs.zxing.core)
                // 3期：桌面播放内核 vlcj 4.8（配 VLC 3.0.x，运行库随安装包带）
                implementation(libs.vlcj)
                // 4期：投屏发现 mDNS _zxys._tcp
                implementation(libs.jmdns)
                // 0.4.34 资源库 SMB（安卓早已带 smbj 给 jar 爬虫用；桌面补上）
                implementation(libs.smbj)
                implementation(libs.slf4j.api)
            }
        }
        iosMain.dependencies {
            implementation(libs.ktor.client.darwin)
        }
    }
}

compose.resources {
    publicResClass = true
    packageOfResClass = "com.linas.zxys.res"
    generateResClass = always
}

android {
    namespace = "com.linas.zxys.shared"
    compileSdk = 34
    // 0.4.12：minSdk 21（同 fix16，安卓 5.x 盒子能装）
    defaultConfig { minSdk = 21 }
    lint {
        checkOnly += setOf("NewApi", "InlinedApi")
        fatal += "NewApi"
        abortOnError = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }
    }
}
