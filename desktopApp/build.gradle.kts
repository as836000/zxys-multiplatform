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
