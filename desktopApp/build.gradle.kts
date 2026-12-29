import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.compose.multiplatform)
}

java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    implementation(project(":shared"))
    implementation(compose.desktop.currentOs)
    implementation(libs.vlcj)
    // 0.4.4：check044 截图要直接配 Coil（shared 里本来就带，包体不变）
    implementation(libs.coil.compose)
    implementation(libs.coil.network.ktor3)
}

compose.desktop {
    application {
        mainClass = "com.linas.zxys.desktop.MainKt"
        // 0.4.3：发布包（createReleaseDistributable / packageRelease*）走 ProGuard 保守裁剪：不混淆、不优化，
        // 只删没用到的 Compose 类（material 图标占 jar 的 40%），其余（vlcj/JNA、ktor、serialization…）全保留。
        buildTypes.release.proguard {
            obfuscate.set(false)
            optimize.set(false)
            configurationFiles.from(project.file("proguard-desktop.pro"))
        }
        // 0.4.3：同旧绿色版 .vbs 的启动参数（jpackage 的 ZXYS.exe / mac 启动器都会带上）
        jvmArgs += listOf("-Xms64m", "-Xmx1024m", "-Dfile.encoding=UTF-8",
            // 0.4.9：JVM 原生崩溃日志写到程序目录（写不进去 JVM 自己退到临时目录），下次启动由 CrashLog 读出来弹窗
            "-XX:ErrorFile=\$APPDIR/hs_err_pid%p.log")
        nativeDistributions {
            // 0.4.3：Windows 改由 CI（windows.yml，windows-latest）createDistributable → 真正的 ZXYS.exe 启动器 + jlink 运行时，
            // 另出 msi；不再在沙箱 Linux 上拼 JRE + .vbs/.bat。macOS：dmg
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi)
            // 3期：libVLC 随包带（CI 下载到 resources/windows/vlc、resources/macos/vlc，不进仓库），
            // 运行时在 compose.application.resources.dir/vlc 下找（VlcjRuntime）
            appResourcesRootDir.set(project.layout.projectDirectory.dir("resources"))
            // jlink 精简 JRE（Compose 默认已带 java.base / java.desktop / java.logging / jdk.crypto.ec）：
            // GBK 解码要 jdk.charsets，HTTPS 的 EC 证书要 jdk.crypto.ec。0.4.3 起 Windows 也用它（不再带完整 JRE）。
            modules("java.naming", "java.management", "jdk.unsupported", "jdk.charsets", "jdk.crypto.ec", "java.security.jgss")
            // 0.4.8：显示名改「壳」，但 packageName 决定 exe 文件名 / 安装目录 / .app 包名，保持 ASCII（Windows 中文路径问题）
            packageName = "ZXYS"
            packageVersion = "1.4.35" // dmg/msi 要求 MAJOR>0 的三段版本号（对应应用版本 0.4.35）
            description = "壳 影视播放器"
            vendor = "linas"
            macOS {
                bundleID = "com.linas.tvplayer.next"
                // 0.4.8：统一图标；Dock / 启动台显示名「壳」（包名仍 ZXYS.app）
                iconFile.set(project.file("icons/app_icon.icns"))
                infoPlist {
                    extraKeysRawXml = "  <key>CFBundleDisplayName</key>\n  <string>壳</string>\n" +
                        // 0.4.9：系统原生内核 AVPlayer 走 http（本机代理 127.0.0.1 + 片源 http），要放开 ATS
                        "  <key>NSAppTransportSecurity</key>\n  <dict>\n    <key>NSAllowsArbitraryLoads</key>\n    <true/>\n    <key>NSAllowsLocalNetworking</key>\n    <true/>\n  </dict>\n"
                }
            }
            linux { iconFile.set(project.file("icons/app_icon.png")) }
            windows {
                menuGroup = "ZXYS"
                shortcut = true          // msi：桌面快捷方式
                dirChooser = true        // msi：可选安装目录
                perUserInstall = true    // msi：装到当前用户，不要管理员权限
                upgradeUuid = "6c2f3f0e-1b0a-4d49-9a3e-6f1a2b9c7d11"
                iconFile.set(project.file("icons/app_icon.ico")) // 0.4.8：统一图标（exe / msi / 快捷方式）
            }
        }
    }
}

// 3期 headless 冒烟：gradle :desktopApp:smoke -PsmokeUrl=<流地址> [-PsmokeLive=true] [-PvlcDir=<libvlc 目录>]
tasks.register<JavaExec>("smoke") {
    mainClass.set("com.linas.zxys.desktop.SmokeKt")
    classpath = sourceSets["main"].runtimeClasspath
    args(
        (project.findProperty("smokeUrl") ?: "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8").toString(),
        (project.findProperty("smokeLive") ?: "false").toString(),
        (project.findProperty("smokeHeaders") ?: "false").toString()
    )
    jvmArgs("-Djava.awt.headless=true")
    project.findProperty("vlcDir")?.let { systemProperty("zxys.vlc.dir", it.toString()); environment("LD_LIBRARY_PATH", it.toString()) }
    isIgnoreExitValue = true
}

// headless 截图（沙箱核对用）：gradle :desktopApp:shots -PshotsDir=<输出目录> -PmockImg=<效果图素材目录>
tasks.register<JavaExec>("shots") {
    mainClass.set("com.linas.zxys.desktop.ShotsKt")
    classpath = sourceSets["main"].runtimeClasspath
    args(
        (project.findProperty("shotsDir") ?: "shots").toString(),
        (project.findProperty("mockImg") ?: "img").toString(),
        (project.findProperty("shotsOnly") ?: "").toString()
    )
    jvmArgs("-Djava.awt.headless=true")
    environment("A045_SKIP", (project.findProperty("a045Skip") ?: "").toString())
}

// 0.4.4 自查截图（背景图不放大 / 大剧照不糊）：gradle :desktopApp:check044 -Pc044Dir=<目录，内含 poster.jpg>
tasks.register<JavaExec>("check044") {
    mainClass.set("com.linas.zxys.desktop.Check044Kt")
    classpath = sourceSets["main"].runtimeClasspath
    args((project.findProperty("c044Dir") ?: "c044").toString())
    jvmArgs("-Djava.awt.headless=true", "-Xmx1g")
}

// 0.2.1 热修复现：gradle :desktopApp:repro -PreproCfg=<配置 json> -PreproOut=<截图目录>
tasks.register<JavaExec>("repro") {
    mainClass.set("com.linas.zxys.desktop.ReproKt")
    classpath = sourceSets["main"].runtimeClasspath
    args((project.findProperty("reproCfg") ?: "cfg.json").toString(), (project.findProperty("reproOut") ?: "repro").toString())
    jvmArgs("-Djava.awt.headless=true", "-Xmx900m")
    project.findProperty("reproTabs")?.let { systemProperty("repro.tabs", it.toString()) }
}

// 3期：Windows 绿色版在沙箱（Linux）本地打 → 这里出「Windows x64 uber jar」（skiko 换成 windows-x64 运行库），
// JRE / VLC / 启动器由 scripts/pack-windows.sh 组装成 ZXYS-Next-<版本>-windows.zip。
// gradle :desktopApp:winUberJar → desktopApp/build/win/ZXYS.jar
val winRuntime: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    extendsFrom(configurations.implementation.get(), configurations.runtimeOnly.get())
    val src = configurations.runtimeClasspath.get().attributes
    attributes {
        src.keySet().forEach { k ->
            @Suppress("UNCHECKED_CAST")
            attribute(k as Attribute<Any>, src.getAttribute(k)!!)
        }
    }
}
dependencies {
    winRuntime(compose.desktop.windows_x64)
}

tasks.register<Jar>("winUberJar") {
    group = "distribution"
    description = "Windows x64 uber jar（JRE/VLC 另外组装）"
    dependsOn(tasks.named("jar"))
    archiveFileName.set("ZXYS.jar")
    destinationDirectory.set(layout.buildDirectory.dir("win"))
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    isZip64 = true
    manifest { attributes("Main-Class" to "com.linas.zxys.desktop.MainKt", "Implementation-Version" to "0.4.35") }
    val svcDir = layout.buildDirectory.dir("win-services")
    // 只要 Windows 的 skiko 原生库（宿主 linux/mac 的那份排除掉）
    fun keep(f: File) = !(f.name.startsWith("skiko-awt-runtime-") && !f.name.contains("windows"))
    val jars = winRuntime.incoming.artifactView { }.files
    inputs.files(jars)
    from(tasks.named<Jar>("jar").map { zipTree(it.archiveFile) })
    from(svcDir)
    from(provider { jars.files.filter { f: File -> keep(f) }.map { f: File -> if (f.isDirectory) f else zipTree(f) } }) {
        exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/*.EC", "META-INF/INDEX.LIST", "META-INF/services/**", "module-info.class", "META-INF/versions/*/module-info.class")
    }
    // META-INF/services 合并（协程 Swing 主调度器、ktor 引擎等靠它；EXCLUDE 会丢条目）
    doFirst {
        val out = svcDir.get().asFile.resolve("META-INF/services")
        out.deleteRecursively(); out.mkdirs()
        val merged = LinkedHashMap<String, LinkedHashSet<String>>()
        fun add(name: String, text: String) { merged.getOrPut(name) { LinkedHashSet() }.addAll(text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }) }
        jars.files.filter { keep(it) && it.isFile && it.name.endsWith(".jar") }.forEach { f ->
            ZipFile(f).use { z ->
                z.entries().asSequence().filter { !it.isDirectory && it.name.startsWith("META-INF/services/") && it.name.count { c -> c == '/' } == 2 }
                    .forEach { e -> add(e.name.removePrefix("META-INF/services/"), z.getInputStream(e).readBytes().decodeToString()) }
            }
        }
        merged.forEach { (k, v) -> out.resolve(k).writeText(v.joinToString("\n", postfix = "\n")) }
    }
}

// 0.4.1 诊断（真网络）：gradle :desktopApp:check041 -PcheckFlavor=Apple|Windows [-PcheckPlay=true] [-PvlcDir=<libvlc 目录>]
tasks.register<JavaExec>("check041") {
    mainClass.set("com.linas.zxys.desktop.Check041Kt")
    classpath = sourceSets["main"].runtimeClasspath
    args((project.findProperty("checkFlavor") ?: "Windows").toString(), (project.findProperty("checkPlay") ?: "false").toString())
    jvmArgs("-Djava.awt.headless=true", "-Xmx900m")
    project.findProperty("vlcDir")?.let { systemProperty("zxys.vlc.dir", it.toString()); environment("LD_LIBRARY_PATH", it.toString()) }
    isIgnoreExitValue = true
}

// 0.4.2 诊断（真网络，iOS 苹果风格数据层）：gradle :desktopApp:check042 [-PcheckFlavor=Apple|Windows]
tasks.register<JavaExec>("check042") {
    mainClass.set("com.linas.zxys.desktop.Check042Kt")
    classpath = sourceSets["main"].runtimeClasspath
    args((project.findProperty("checkFlavor") ?: "Apple").toString())
    jvmArgs("-Djava.awt.headless=true", "-Xmx700m")
    isIgnoreExitValue = true
}

// 0.4.8 横向行滚动帧时 + 背景图 / 工具箱截图：gradle :desktopApp:scrollbench -PbenchDir=<目录> -PmockImg=<海报目录>
tasks.register<JavaExec>("scrollbench") {
    mainClass.set("com.linas.zxys.desktop.ScrollBenchKt")
    classpath = sourceSets["main"].runtimeClasspath
    args((project.findProperty("benchDir") ?: "bench").toString(), (project.findProperty("mockImg") ?: "img").toString())
    jvmArgs("-Djava.awt.headless=true", "-Xmx1200m")
    System.getenv("ZX_JFR")?.let { jvmArgs("-XX:StartFlightRecording=filename=$it,settings=profile") }
}
