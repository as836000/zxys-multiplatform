rootProject.name = "zxys"

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        // jar 爬虫宿主依赖 Sardine-Android 只在 JitPack 上（沿用旧版 app 的依赖表）
        maven { url = uri("https://jitpack.io") }
    }
}

include(":shared", ":androidApp", ":desktopApp")
