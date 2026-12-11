package com.linas.zxys.platform

import com.linas.zxys.data.VodSource
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * 2b：平台在启动时注入的小能力（不走 expect/actual，iOS 侧不用跟着改；没注入时界面自动降级）。
 * - 安卓：ZxysAndroid.init 注入播放器工厂 / 扫码推送；MainActivity 注入亮度、音量、常亮、前后台。
 * - 桌面：ZxysDesktop.init 注入 vlcj 播放器工厂 / 扫码推送 / 音量；desktopApp Main 注入全屏。
 * - iOS：Swift 启动时把 MPV 播放器工厂交给 IosPlayers.nativeFactory（MainViewController 里接成 PlayerEngines.factory）。
 */
object AppInfo {
    const val VERSION_NAME = "0.3.0"
    const val VERSION_CODE = 11
}

/** 播放器工厂：live=true 用直播档（安卓 VlcProfile.LIVE）。没注入就用 [createPlayerEngine]。 */
object PlayerEngines {
    var factory: ((live: Boolean) -> PlayerEngine)? = null
    fun create(live: Boolean): PlayerEngine = factory?.invoke(live) ?: createPlayerEngine()
}

/** 手机手势用的亮度/音量（0..1）与播放时常亮。 */
object DeviceControls {
    var getBrightness: (() -> Float)? = null
    var setBrightness: ((Float) -> Unit)? = null
    var getVolume: (() -> Float)? = null
    var setVolume: ((Float) -> Unit)? = null
    var keepScreenOn: ((Boolean) -> Unit)? = null
    /** 播放页全屏：手机横屏 + 隐藏系统栏；退出播放页恢复。 */
    var fullscreen: ((Boolean) -> Unit)? = null
    /** 3期：桌面播放页 F / F11 / 「全屏」胶囊切换窗口全屏（安卓/iOS 不注入，胶囊不显示）。 */
    var toggleFullscreen: (() -> Unit)? = null
}

/** 前后台（安卓 onStart/onStop 写）：播放页进后台存断点+停流，回前台从原进度重起（旧版审查第 1 条）。 */
object AppLifecycle {
    val foreground = MutableStateFlow(true)
}

/** 扫码推送导入（旧版 ScanPushServer）：手机扫码打开网页粘贴配置 → 回调导入，返回给网页的结果文字。 */
interface ScanPushHandle {
    /** 二维码内容（http://局域网IP:端口/token/）；拿不到局域网 IP 时为空。 */
    val url: String
    /** 二维码点阵（true=黑）。 */
    fun qrMatrix(): Array<BooleanArray>?
    fun stop()
}

object ScanPush {
    var start: ((onText: suspend (String) -> String) -> ScanPushHandle?)? = null
}

/** 删配置后清引擎缓存（安卓：py → PyEngine.deleteScript(api)；jar → JarEngine.deleteJarCache(jarUrl)）。 */
object EngineCache {
    var cleaner: (suspend (List<VodSource>) -> Unit)? = null
}
