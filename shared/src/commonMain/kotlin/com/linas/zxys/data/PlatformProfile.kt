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

    /** jar / py / js 爬虫源只有安卓能跑；其他端（旧 iOS 不跑、旧 WPF 导入时就跳过）一律不显示、不导入。 */
    val showsEngineSources: Boolean get() = flavor == Flavor.Android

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

/** 本端可见的点播源：非安卓去掉 jar/py/js 爬虫源。 */
fun List<VodSource>.forThisPlatform(): List<VodSource> =
    if (PlatformProfile.showsEngineSources) this else filterNot { it.isEngineKind }
