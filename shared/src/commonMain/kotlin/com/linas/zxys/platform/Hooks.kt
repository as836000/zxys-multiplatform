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
    const val VERSION_NAME = "0.4.38"
    const val VERSION_CODE = 51
}

/**
 * 0.4.16：spider parse=1 / CMS 解析页的网页嗅探（fix16 WebSniffScreen）。安卓在 ZxysAndroid.init 注入：
 * 一个不挂到界面上的 WebView 打开 [pageUrl]，拦到第一条媒体地址（SniffMatch.isSniffMediaUrl）回调 onUrl（主线程、只回一次由调用方把关）；
 * WebView 建不出来回调 onError（原因文字）。离开组合时自己停干净、延后销毁、清 cookie。
 * 没注入（iOS / 桌面）时详情页走 ParseResolver.resolvePage 静态解析队列（四端同一逻辑，见 ParseResolver）。
 */
object WebSniff {
    var host: (@androidx.compose.runtime.Composable (pageUrl: String, onUrl: (String) -> Unit, onError: (String) -> Unit) -> Unit)? = null
}

/** 播放器工厂：live=true 用直播档（安卓 VlcProfile.LIVE）。没注入就用 [createPlayerEngine]。 */
object PlayerEngines {
    var factory: ((live: Boolean) -> PlayerEngine)? = null
    /** 备用内核（原来的 VLC / MPV）。 */
    fun createBackup(live: Boolean): PlayerEngine = factory?.invoke(live) ?: createPlayerEngine()
    /** 平台有系统原生播放器就给双内核（先播哪个由 NativePlayers.preferred 定，首选播不了自动换另一个）；没有就是备用。 */
    fun create(live: Boolean): PlayerEngine {
        val nf = NativePlayers.factory ?: return createBackup(live)
        return SwitchingPlayerEngine(live, nf, { createBackup(it) }, NativePlayers.preferred)
    }
}

/** 手机手势用的亮度/音量（0..1）与播放时常亮。 */
object DeviceControls {
    var getBrightness: (() -> Float)? = null
    var setBrightness: ((Float) -> Unit)? = null
    var getVolume: (() -> Float)? = null
    var setVolume: ((Float) -> Unit)? = null
    /** 离开播放页时恢复进播放页前保存的系统亮度（0.4.27 手势修复；没保存过为空操作）。 */
    var restoreBrightness: (() -> Unit)? = null
    /** 一次亮度手势拖动结束（安卓没拿到系统亮度权限时跳系统设置申请，由平台端自己节制只问一次）。 */
    var onBrightnessDragEnd: (() -> Unit)? = null
    var keepScreenOn: ((Boolean) -> Unit)? = null
    /** 播放页全屏：手机横屏 + 隐藏系统栏；退出播放页恢复。 */
    var fullscreen: ((Boolean) -> Unit)? = null
    /** 3期：桌面播放页 F / F11 / 「全屏」胶囊切换窗口全屏（安卓/iOS 不注入，胶囊不显示）。 */
    var toggleFullscreen: (() -> Unit)? = null
}

/** 锁屏 / 控制中心正在播放信息（音乐专用；影视直播不写）。 */
data class NowPlayingInfo(
    val title: String,
    val artist: String = "",
    val album: String = "",
    val coverUrl: String = "",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playing: Boolean = false,
    val rate: Float = 1f,
    val hasNext: Boolean = false,
    val hasPrevious: Boolean = false,
)

/**
 * 音乐后台播放钩子（照本文件既有注入模式，不走 expect/actual）：
 * - iOS 在 MainViewController 注入 Swift 实现（NowPlayingCenter：MPNowPlayingInfoCenter + MPRemoteCommandCenter
 *   + AVAudioSession 会话切换），并把远程命令回调到下面 onPlay 等字段；
 * - 安卓 / 桌面不注入，update/clear/activateSession 为空实现（音乐进后台不被共享层 stop，但无锁屏信息；
 *   安卓缺前台服务/媒体会话，见交付说明）。
 * 远程命令回调由 PlayerController 在音乐会话 start 时登记、dispose 时按身份清掉；返回 false = 命令不适用。
 */
object NowPlaying {
    var update: ((NowPlayingInfo) -> Unit)? = null
    var clear: (() -> Unit)? = null
    /** 起播时切音频会话：music=true 用 .playback/.default，false 用 .playback/.moviePlayback（iOS 实现，两者都重新 setActive）。 */
    var activateSession: ((music: Boolean) -> Unit)? = null
    var onPlay: (() -> Boolean)? = null
    var onPause: (() -> Boolean)? = null
    var onToggle: (() -> Boolean)? = null
    var onNext: (() -> Boolean)? = null
    var onPrevious: (() -> Boolean)? = null
    var onSeek: ((positionMs: Long) -> Boolean)? = null
}

/** 前后台（安卓 onStart/onStop 写）：播放页进后台存断点+停流，回前台从原进度重起（旧版审查第 1 条）。 */
object BackBridge {
    /** 0.4.2：App 根部登记的返回分发（桌面窗口级 Esc / 鼠标后退键调它）；返回 false = 已经没有可返回的了。 */
    var dispatch: (() -> Boolean)? = null
}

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
    /** 局域网同步接收的 6 位配对码（Lin 定别二维码了、直接配对码）；非同步句柄为空。 */
    val pairCode: String get() = ""
    /** 手动填的地址文字 IP:端口/令牌；非同步句柄为空。 */
    val addressText: String get() = ""
}

/** 配对码在广播/查询里的标识（FNV-1a 哈希，广播里不露明文码；各端算法一致）。 */
fun syncPairCodeId(code: String): String {
    var h = 0x811c9dc5.toInt()
    for (ch in "zxys-sync:$code") {
        h = h xor ch.code
        h *= 0x01000193
    }
    return (h.toLong() and 0xffffffffL).toString(16).padStart(8, '0')
}

object ScanPush {
    var start: ((onText: suspend (String) -> String) -> ScanPushHandle?)? = null
}

/**
 * 局域网直连同步接收（0.4.20）：电视/电脑端开本机 HTTP 服务，手机直连 POST 同步包，
 * 回调合并导入并返回结果 JSON。句柄复用 ScanPushHandle。
 * 安卓/桌面注入接收端；iOS 只注入发送端发现（当不了接收端）。
 *
 * 配对码（Lin 实测后定：别二维码了，直接配对码）：接收端打开「接收同步」显示 6 位配对码，
 * 只在这页开着时 UDP 广播自己（设备名+接收端口+配对码标识，端口 9961，
 * 安卓 5.1 魔盒可用，不靠 mDNS），关掉页面就停，不常驻广播；
 * 手机（含 iPhone）「同步到电视」输入配对码，广播查询只匹配这个码的接收端，找到直连推送。
 * 首次推接收端弹窗确认，确认后记住这台手机免确认；手动填地址保留作兜底。
 */
data class SyncTvDevice(val name: String, val host: String, val port: Int)

object LanSync {
    /** 令牌接收：一次性令牌服务（手动填地址兜底用）。 */
    var start: ((onPayload: suspend (String) -> String) -> ScanPushHandle?)? = null
    /**
     * 接收页服务（打开接收页时起、关页停）：同一服务同时给令牌路（onPayload，手动填地址兜底）
     * 和配对码直推路（onPushPayload，无令牌，靠接收端弹窗确认/记住设备把关），并 UDP 广播自己。
     * 句柄 pairCode = 这次的 6 位配对码，addressText = 手动填的地址文字。
     */
    var startReceiver: ((
        onPayload: suspend (String) -> String,
        onPushPayload: suspend (String) -> String
    ) -> ScanPushHandle?)? = null
    /** 手机端按配对码发现接收端（UDP 广播查询只匹配这个码，约 2.5 秒）。安卓/桌面/iOS 都注入。 */
    var discover: (suspend (pairCode: String) -> List<SyncTvDevice>)? = null
}

/** 删配置后清引擎缓存（安卓：py → PyEngine.deleteScript(api)；jar → JarEngine.deleteJarCache(jarUrl)）。 */
object EngineCache {
    var cleaner: (suspend (List<VodSource>) -> Unit)? = null
}

/** 4期：设备名（电视端在投屏列表里显示的名字；安卓 Build.MODEL、桌面主机名、iOS 设备名）。 */
object DeviceInfo {
    var name: String = ""
}

/** 4期 / 0.4.9：电视工具箱「安装本机 APK」（安卓系统文件选择器 / iOS 文件 App 选择器 / 桌面文件对话框 + 拖进窗口）。 */
/** 本期：系统文件选择器选中的文件（uri/path 不透明、显示名）。 */
data class PickedFile(val uri: String, val name: String = "")

/**
 * 音源脚本文件（本地文件导入）：文件名 + 已读出的文本。
 * 读不出来 / 太大 / 扩展名不对时 [error] 写原因、[text] 为空，调用方逐条回显、不中断其余文件。
 */
data class PickedScriptFile(val name: String, val text: String = "", val error: String = "")

object FilePicker {
    var pickApk: (suspend () -> com.linas.zxys.adb.ApkSource?)? = null
    /** 0.4.29：选壁纸文件（图片或 mp4）推到电视桌面壁纸目录；未注入 = 该平台本期不支持。 */
    var pickWallpaperFile: (suspend () -> com.linas.zxys.adb.ApkSource?)? = null
    /** 本期：选外挂字幕文件（srt/ass/vtt 等；安卓系统选择器，未注入 = 该平台本期不支持）。 */
    var pickSubtitleFile: (suspend () -> PickedFile?)? = null
    /**
     * 本地文件导入音源脚本：多选 .js / .json，逐个读成文本回（扩展名由平台端先验一遍、
     * 调用方按洛雪 / MusicFree 再验）。取消回 null（与上面单选钩子一致）；
     * 未注入 = 该平台不支持；盒子没有系统选择器时平台端抛带文案的异常，调用方显示。
     */
    var pickScriptFiles: (suspend () -> List<PickedScriptFile>?)? = null
    /** 0.4.9：桌面把 .apk / .zip 拖进窗口 → 工具箱页登记的接收者（不在工具箱页时为 null，拖进来不处理）。 */
    var onDropped: ((suspend () -> com.linas.zxys.adb.ApkSource?) -> Unit)? = null
}

/** 4期：存截图，返回给用户看的保存位置（安卓 相册/Pictures/ZXYS，桌面 图片/ZXYS）；不注入时存到 app 数据目录。 */
object ImageSaver {
    var save: ((ByteArray, String) -> String?)? = null
}

/** 4期：zxys://connect?h=IP&p=9958&a=5555&n=名字（电视「扫码连接」的二维码，手机系统相机扫了打开本 app）。 */
object DeepLinks {
    val pending = MutableStateFlow<String?>(null)
    fun handle(url: String) { pending.value = url }
}

