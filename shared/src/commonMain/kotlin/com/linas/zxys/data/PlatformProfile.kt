package com.linas.zxys.data

/**
 * 0.4.1：「只有界面统一，功能逻辑照搬各端旧版」——数据层按端走各自旧版的行为。
 * - Android：fix16 / 现有（jar/py 本机跑）；
 * - Apple（iOS、macOS）：旧 SwiftUI 版（VodDirect.swift / VodSourceManagerView / LiveView）；
 * - Windows（以及其他桌面）：旧 WPF 版（ConfigImporter.cs / VodClient.cs / Live.cs / PlayerView）。
 * 测试可直接改 [flavor]。
 */
enum class Flavor { Android, Apple, Windows }

object PlatformProfile {
    var flavor: Flavor = defaultFlavor()

    val isAndroid: Boolean get() = flavor == Flavor.Android

    /** jar 爬虫源只有安卓能跑（Guard .so 只有 ARM）；其他端不显示、不导入。 */
    val showsEngineSources: Boolean get() = flavor == Flavor.Android

    /** py 爬虫源：安卓 Chaquopy、Windows 随包嵌入式 Python、Mac 系统 python3 都能跑；iOS 不显示。 */
    val showsPySources: Boolean get() = flavor != Flavor.Apple || !platformIsIos()

    /** 默认 UA（请求采集接口 / 配置 / 台单）。 */
    val userAgent: String
        get() = when (flavor) {
            Flavor.Android -> ANDROID_UA
            Flavor.Apple -> appleUa()
            Flavor.Windows -> WINDOWS_UA
        }

    /** 直播订阅拉取超时：旧 iOS liveListFetch 120 秒（上万行慢站）；旧 WPF 60 秒；安卓 fix16 30 秒。 */
    val liveFetchTimeoutMs: Long
        get() = when (flavor) {
            Flavor.Android -> 30_000
            Flavor.Apple -> 120_000
            Flavor.Windows -> 60_000
        }

    /** 采集接口单次请求超时：旧 iOS / WPF 都是 15 秒；安卓 30 秒。 */
    val cmsTimeoutMs: Long
        get() = if (flavor == Flavor.Android) 30_000 else 15_000

    const val ANDROID_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
    /** 旧 WPF Http.BrowserUa。 */
    const val WINDOWS_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    /** 旧 SwiftUI NetworkConfig.HTTPClient.userAgent（iOS / macOS 两条）。 */
    const val IOS_UA =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"
    const val MAC_UA =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 14_0) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Safari/605.1.15"

    /** iOS 端返回 iPhone UA，macOS 桌面返回 Mac UA。 */
    var appleUa: () -> String = { if (platformIsIos()) IOS_UA else MAC_UA }
}

/** 本端默认风格（安卓 / 苹果 / Windows）。 */
expect fun defaultFlavor(): Flavor

/** 是不是 iOS（macOS 桌面也是 Apple 风格，但 UA 用 Mac 那条）。 */
expect fun platformIsIos(): Boolean

/** 本端可见的点播源：jar 源非安卓去掉；py 源 iOS 去掉、桌面保留（本机能跑）。 */
fun List<VodSource>.forThisPlatform(): List<VodSource> = filterNot {
    (it.kind == "jar" && !PlatformProfile.showsEngineSources) ||
        (it.kind == "spider" && !PlatformProfile.showsPySources)
}

/** 0.4.2：给用户看的端名（提示文案用）。 */
fun platformSideName(): String = when (PlatformProfile.flavor) {
    Flavor.Android -> "安卓端"
    Flavor.Apple -> if (platformIsIos()) "苹果端" else "Mac 端"
    Flavor.Windows -> "电脑端"
}

/**
 * 0.4.2：本端一个能用的点播源都没有时的说明。
 * - 存了源、但全是本端跑不了的 jar/py/js 爬虫源（只导了 fty.json 这类配置）→ 说清楚要导采集接口；
 * - 导过配置但没有点播源 / 从没导过 → 提示去导入。
 * 有可用源时调用方不调这里。
 */
fun noVodSourceHint(all: List<VodSource>, importedBefore: Boolean, engineSkipped: Int = 0): String {
    // 0.4.4：非安卓端不再提示「全是爬虫源 / 请导入采集接口」——本端跑不了的源静默不显示，按「没有点播源」说
    val visible = all.forThisPlatform()
    return when {
        visible.any { it.kind == "api" && !it.enabled } -> "点播源都停用了：去「设置 → 点播 → 🏠」点一个源启用"
        importedBefore && !PlatformProfile.showsEngineSources -> "还没有点播源，去「设置 → 源与导入 → 点播」导入"
        importedBefore -> "当前配置里没有点播源（只有直播订阅），请导入采集接口或点播配置"
        else -> "还没有点播源，去「设置 → 源与导入 → 点播」导入"
    }
}
