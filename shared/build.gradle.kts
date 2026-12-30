import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.Remapper
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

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

// 0.4.36：盒子内核 ExoPlayer2 2.13.3 与它用的 Guava 一起重定位（com.google.common → com.linas.zxys.shaded.guava）。
// 根因：天猫魔盒 ROM 启动类路径上带一份旧 Guava（实测缺 Splitter.splitToList 等），父加载器优先，盖住 APK 里的
// com.google.common → Exo2GuavaProbe 自检不过、盒子内核用不了、回落 libVLC 又撞 adaptive 断言。
// 重定位后 ExoPlayer2 只认 APK 里这份改了包名的 Guava，系统那份碰不到。Media3（手机/其它电视）照旧用原包名 Guava，不受影响。
// 做法：打包期从 Maven 取 exoplayer-common/extractor/core/hls 2.13.3 的 aar（只取 classes.jar）+ guava + failureaccess，
// 用 ASM ClassRemapper 改写全部类名引用和 "com.google.common." 字符串常量，合成一个本地 jar 给 androidMain 用。
object Exo2Shade {
    const val FROM = "com/google/common/"
    const val TO = "com/linas/zxys/shaded/guava/"
    const val FROM_TP = "com/google/thirdparty/"
    const val TO_TP = "com/linas/zxys/shaded/guavatp/"

    fun mapName(n: String): String = when {
        n.startsWith(FROM) -> TO + n.substring(FROM.length)
        n.startsWith(FROM_TP) -> TO_TP + n.substring(FROM_TP.length)
        else -> n
    }

    fun mapString(s: String): String = s
        .replace(FROM, TO).replace(FROM.replace('/', '.'), TO.replace('/', '.'))
        .replace(FROM_TP, TO_TP).replace(FROM_TP.replace('/', '.'), TO_TP.replace('/', '.'))

    private class R : Remapper() {
        override fun map(internalName: String): String = mapName(internalName)
        override fun mapValue(value: Any?): Any? = if (value is String) mapString(value) else super.mapValue(value)
    }

    private fun keep(name: String): Boolean =
        name.endsWith(".class") && !name.startsWith("META-INF/") && name != "module-info.class"

    fun run(inputs: Collection<File>, out: File) {
        out.parentFile.mkdirs()
        val seen = HashSet<String>()
        ZipOutputStream(out.outputStream().buffered()).use { zos ->
            fun put(name: String, bytes: ByteArray) {
                if (!seen.add(name)) return
                val e = ZipEntry(name)
                e.time = 315532800000L // 1980-01-01：可复现输出（构建缓存）
                zos.putNextEntry(e); zos.write(bytes); zos.closeEntry()
            }
            fun eachClass(zis: ZipInputStream) {
                while (true) {
                    val e = zis.nextEntry ?: break
                    if (e.isDirectory || !keep(e.name)) continue
                    val bytes = zis.readBytes()
                    val cw = ClassWriter(0)
                    ClassReader(bytes).accept(ClassRemapper(cw, R()), 0)
                    put(mapName(e.name.removeSuffix(".class")) + ".class", cw.toByteArray())
                }
            }
            for (f in inputs.sortedBy { it.name }) {
                ZipInputStream(f.inputStream().buffered()).use { z ->
                    if (f.name.endsWith(".aar")) {
                        while (true) {
                            val e = z.nextEntry ?: break
                            if (e.name == "classes.jar") eachClass(ZipInputStream(z.readBytes().inputStream()))
                        }
                    } else eachClass(z)
                }
            }
        }
    }
}

val exo2ShadeInput: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}
dependencies {
    val exo = libs.versions.exoplayer2.get()
    for (m in listOf("exoplayer-common", "exoplayer-extractor", "exoplayer-core", "exoplayer-hls"))
        exo2ShadeInput("com.google.android.exoplayer:$m:$exo@aar")
    exo2ShadeInput("com.google.guava:guava:${libs.versions.exo2guava.get()}")
    exo2ShadeInput("com.google.guava:failureaccess:${libs.versions.exo2failureaccess.get()}")
}
val exo2ShadedJar = layout.buildDirectory.file("exo2shaded/exoplayer2-${libs.versions.exoplayer2.get()}-shaded.jar")
val exo2Shade = tasks.register("exo2ShadeJar") {
    inputs.files(exo2ShadeInput)
    inputs.property("rules", Exo2Shade.TO + Exo2Shade.TO_TP + "v1")
    outputs.file(exo2ShadedJar)
    doLast { Exo2Shade.run(exo2ShadeInput.files, exo2ShadedJar.get().asFile) }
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
            // 0.4.37：洛雪音乐 / MusicFree 插件的 JS 运行时（QuickJS）
            implementation(libs.quickjs.kt)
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
                // 盒子专用内核 ExoPlayer2 2.13.3（Media3 撞旧 Guava 的老盒子才启用，见 Exo2PlayerEngine）。
                // 0.4.36：改用上面 exo2ShadeJar 重定位过 Guava 的本地 jar（不再直接依赖 Maven 上的 exoplayer-core/hls）。
                implementation(files(exo2ShadedJar).builtBy(exo2Shade))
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
