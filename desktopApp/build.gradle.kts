import org.jetbrains.compose.desktop.application.dsl.TargetFormat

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
}

compose.desktop {
    application {
        mainClass = "com.linas.zxys.desktop.MainKt"
        nativeDistributions {
            // Windows：createDistributable 出带 JRE 的文件夹，CI 里压成 zip；macOS：dmg
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi)
            packageName = "ZXYS"
            packageVersion = "1.0.0" // dmg/msi 要求 MAJOR>0 的三段版本号
            description = "ZXYS 影视播放器（统一版骨架）"
            vendor = "linas"
            macOS {
                bundleID = "com.linas.tvplayer.next"
            }
            windows {
                menuGroup = "ZXYS"
                upgradeUuid = "6c2f3f0e-1b0a-4d49-9a3e-6f1a2b9c7d11"
            }
        }
    }
}

// headless 截图（沙箱核对用）：gradle :desktopApp:shots -PshotsDir=<输出目录> -PmockImg=<效果图素材目录>
tasks.register<JavaExec>("shots") {
    mainClass.set("com.linas.zxys.desktop.ShotsKt")
    classpath = sourceSets["main"].runtimeClasspath
    args(
        (project.findProperty("shotsDir") ?: "shots").toString(),
        (project.findProperty("mockImg") ?: "img").toString()
    )
    jvmArgs("-Djava.awt.headless=true")
}

// 0.2.1 热修复现：gradle :desktopApp:repro -PreproCfg=<配置 json> -PreproOut=<截图目录>
tasks.register<JavaExec>("repro") {
    mainClass.set("com.linas.zxys.desktop.ReproKt")
    classpath = sourceSets["main"].runtimeClasspath
    args((project.findProperty("reproCfg") ?: "cfg.json").toString(), (project.findProperty("reproOut") ?: "repro").toString())
    jvmArgs("-Djava.awt.headless=true", "-Xmx900m")
    project.findProperty("reproTabs")?.let { systemProperty("repro.tabs", it.toString()) }
}
