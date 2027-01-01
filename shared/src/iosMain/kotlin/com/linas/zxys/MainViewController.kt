package com.linas.zxys

import kotlinx.coroutines.launch

import androidx.compose.ui.window.ComposeUIViewController
import com.linas.zxys.platform.AppLifecycle
import com.linas.zxys.platform.DeviceControls
import com.linas.zxys.platform.IosNowPlaying
import com.linas.zxys.platform.IosNowPlayingListener
import com.linas.zxys.platform.IosPlayers
import com.linas.zxys.platform.NativeVideoPlayerFactory
import com.linas.zxys.platform.NowPlaying
import com.linas.zxys.platform.PlayerEngines
import com.linas.zxys.platform.createIosEngine
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSNotificationCenter
import platform.MediaPlayer.MPVolumeView
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.UIKit.UIScreen
import platform.UIKit.UISlider
import platform.UIKit.UIView
import platform.UIKit.UIViewController

private var lifecycleHooked = false
private var crashHooked = false

// 0.4.27 手势修复：iOS 系统音量靠 MPVolumeView 的系统滑杆写（公开做法），亮度仍走 UIScreen，
// 但进播放页第一次改亮度前保存原值，离开播放页 restoreBrightness 恢复。
private var iosRootView: UIView? = null
private var iosVolumeView: MPVolumeView? = null
private var iosSavedBrightness: Double? = null
private var iosLastVolume: Float = 0.5f

@OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
private fun iosEnsureVolumeView(): MPVolumeView? {
    iosVolumeView?.let { return it }
    val parent = iosRootView ?: return null
    // 放到屏幕外但仍挂在视图层级里：滑杆要进层级后由系统创建，layoutIfNeeded 触发一次布局
    val vv = MPVolumeView(CGRectMake(-1000.0, -1000.0, 16.0, 16.0))
    parent.addSubview(vv)
    vv.layoutIfNeeded()
    iosVolumeView = vv
    return vv
}

private fun iosVolumeSlider(): UISlider? =
    iosEnsureVolumeView()?.subviews?.filterIsInstance<UISlider>()?.firstOrNull()

/**
 * Swift 侧调用：`MainViewControllerKt.MainViewController(factory: MPVPlayerFactory(), nowPlaying: NowPlayingCenter.shared)`。
 * 3期：注入 MPV 播放器工厂、前后台（进后台 → 播放页存断点并停流，回前台从原进度重起；音乐不停流）、常亮、亮度。
 */
@OptIn(kotlin.experimental.ExperimentalNativeApi::class)
fun MainViewController(factory: NativeVideoPlayerFactory?, nowPlaying: IosNowPlaying?): UIViewController {
    // 12-31：iOS 补未捕获异常钩子（对齐 JVM CrashHandler）——Kotlin 异常闪退时先把堆栈写进 CrashLog，
    // 重开 App 根部弹日志窗（AppModel.takeUnseen 现成）；以前 iOS 闪退什么都不留，只能猜
    if (!crashHooked) {
        crashHooked = true
        kotlin.native.setUnhandledExceptionHook { t ->
            try { com.linas.zxys.data.CrashLog.recordFatal(t, "iOS 未捕获异常") } catch (_: Throwable) { }
        }
        try { com.linas.zxys.data.CrashLog.sessionForeground() } catch (_: Throwable) { }
    }
    IosPlayers.nativeFactory = factory
    // 音乐后台播放：Swift 锁屏实现接到共享层 NowPlaying 钩子，远程命令回调到 PlayerController 登记的回调
    if (nowPlaying != null) {
        NowPlaying.update = { info ->
            nowPlaying.update(
                info.title, info.artist, info.album, info.coverUrl,
                info.positionMs / 1000.0, info.durationMs / 1000.0,
                info.playing, info.rate.toDouble(), info.hasNext, info.hasPrevious,
            )
        }
        NowPlaying.clear = { nowPlaying.clear() }
        NowPlaying.activateSession = { music -> nowPlaying.activateSession(music) }
        nowPlaying.attachListener(object : IosNowPlayingListener {
            override fun onCommand(kind: String, value: Double): Boolean = when (kind) {
                "play" -> NowPlaying.onPlay?.invoke() ?: false
                "pause" -> NowPlaying.onPause?.invoke() ?: false
                "toggle" -> NowPlaying.onToggle?.invoke() ?: false
                "next" -> NowPlaying.onNext?.invoke() ?: false
                "previous" -> NowPlaying.onPrevious?.invoke() ?: false
                "seek" -> NowPlaying.onSeek?.invoke((value * 1000).toLong()) ?: false
                else -> false
            }
        })
    }
    // 4期：投屏列表里显示的设备名
    com.linas.zxys.platform.DeviceInfo.name = platform.UIKit.UIDevice.currentDevice.name
    PlayerEngines.factory = { live -> createIosEngine(live) }
    // 0.4.9：默认内核 = 系统原生 AVPlayer；MPV 留作备用（出错 / 超时自动换，播放页可手动切）。AVPlayer 不认的容器直接走 MPV。
    com.linas.zxys.platform.NativePlayers.factory = { live -> com.linas.zxys.engine.AvPlayerEngine(live) }
    com.linas.zxys.platform.NativePlayers.canPlay = com.linas.zxys.platform.NativePlayers.httpOrFileWithout(setOf("flv", "f4v", "mkv", "avi", "wmv", "rm", "rmvb", "webm", "ts", "mpg", "mpeg", "vob"))
    com.linas.zxys.platform.NativePlayers.nativeName = "AVPlayer"
    com.linas.zxys.platform.NativePlayers.backupName = "MPV"
    // 2027-01-01：照旧 iOS 版（点播 MPVFileView、直播 MPVLiveView，视频全走 MPV）——默认 MPV 先播，
    // AVPlayer 留作 MPV 失败时的自动兜底 / 播放页手动切。以前默认 AVPlayer、直播 2.5 秒没画面就翻 MPV，每次都先弹「已换备用内核」。
    com.linas.zxys.platform.NativePlayers.defaultKernel = com.linas.zxys.platform.PlayerKernel.Backup
    // 0.4.11：屏幕 HDR / 广色域能力；下集预载 = 去广告预处理 + AVURLAsset 预热（AVPlayer 的 HLS 接不了磁盘缓存）
    com.linas.zxys.engine.AvPlayerEngine.refreshDisplayCaps()
    com.linas.zxys.data.MediaPrefetch.impl = { r ->
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
            val headers = LinkedHashMap<String, String>()
            r.headers.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) headers[k] = v }
            if (r.ua.isNotBlank() && headers.keys.none { it.equals("User-Agent", true) }) headers["User-Agent"] = r.ua
            if (r.referer.isNotBlank() && headers.keys.none { it.equals("Referer", true) }) headers["Referer"] = r.referer
            val u = if (r.adFilter) com.linas.zxys.data.AdFilter.preparePrefetch(r.url, r.ua, r.referer) else r.url
            com.linas.zxys.engine.AvPlayerEngine.warm(u, headers)
        }
    }
    // 0.4.9：工具箱「安装本机 APK」用「文件」App 选择器
    com.linas.zxys.platform.IosFilePicker.install()
    // 0.4.20：多端同步发送端发现（输配对码广播查询接收端）；iOS 当不了接收端，不注入 startReceiver
    com.linas.zxys.platform.LanSync.discover = { pairCode -> com.linas.zxys.platform.discoverSyncTvsIos(pairCode) }
    DeviceControls.keepScreenOn = { on -> UIApplication.sharedApplication.idleTimerDisabled = on }
    DeviceControls.getBrightness = { UIScreen.mainScreen.brightness.toFloat() }
    DeviceControls.setBrightness = { v ->
        if (iosSavedBrightness == null) iosSavedBrightness = UIScreen.mainScreen.brightness
        UIScreen.mainScreen.brightness = v.coerceIn(0f, 1f).toDouble()
    }
    DeviceControls.restoreBrightness = {
        iosSavedBrightness?.let { UIScreen.mainScreen.brightness = it }
        iosSavedBrightness = null
    }
    // 系统输出音量：读数取系统音量滑杆本身（写后立即同步）；滑杆还没建出来时用上次写入的值兜底
    DeviceControls.getVolume = { iosVolumeSlider()?.value?.toFloat() ?: iosLastVolume }
    DeviceControls.setVolume = { v ->
        val vv = v.coerceIn(0f, 1f)
        iosLastVolume = vv
        iosVolumeSlider()?.setValue(vv, false)
    }
    if (!lifecycleHooked) {
        lifecycleHooked = true
        val nc = NSNotificationCenter.defaultCenter
        val q = NSOperationQueue.mainQueue
        nc.addObserverForName(UIApplicationDidEnterBackgroundNotification, null, q) { _ -> AppLifecycle.foreground.value = false }
        nc.addObserverForName(UIApplicationWillEnterForegroundNotification, null, q) { _ -> AppLifecycle.foreground.value = true }
    }
    // 0.4.4：键盘弹出时不再整页上推（默认 FocusableAboveKeyboard 只保证输入框露出，下面的「确定」仍被键盘盖住），
    // 改由界面自己 imePadding（导入等底部抽屉整体垫在键盘上方）
    val vc = ComposeUIViewController(configure = { onFocusBehavior = androidx.compose.ui.uikit.OnFocusBehavior.DoNothing }) { App(isTv = false) }
    iosRootView = vc.view
    return vc
}

/** 4期：Swift onOpenURL 调（zxys://connect?h=IP&p=9958&a=5555，电视「扫码连接」的二维码）。 */
fun handleOpenUrl(url: String) {
    com.linas.zxys.platform.DeepLinks.handle(url)
}

/** 0.4.7：模拟器版面探针（Swift LayoutProbe，仅在 -zxysLayoutProbe 启动参数下调用）。 */
fun setLayoutProbeDensityFix(on: Boolean) {
    com.linas.zxys.platform.IosLayoutProbe.densityFix = on
}

/** 0.4.7：探针起播：直接进直播播放页播这个地址。 */
fun startLayoutProbePlayback(url: String) {
    // 0.4.9：探针量的是 MPV 画面视图，固定用备用内核（MPV）
    com.linas.zxys.platform.NativePlayers.preferred = com.linas.zxys.platform.PlayerKernel.Backup
    com.linas.zxys.platform.DeepLinks.handle("zxys-probe:play?u=$url")
}
