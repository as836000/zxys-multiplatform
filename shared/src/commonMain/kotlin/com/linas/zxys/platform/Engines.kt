package com.linas.zxys.platform

import com.linas.zxys.data.SpiderEngineApi
import com.linas.zxys.data.VodSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/* ---------- 平台能力接口 ---------- */

enum class PlayState { Idle, Loading, Playing, Paused, Ended, Error }

/** 引擎事件（播放页据此走兜底链；2a 由 VlcEngine 的 onPlaying/onPaused/onError/onEnded 映射而来）。 */
sealed interface PlayerEvent {
    data object Playing : PlayerEvent
    data object Paused : PlayerEvent
    data class Error(val detail: String) : PlayerEvent
    data object Ended : PlayerEvent
    /** fix13–16 看门狗动作（SOFT=暂停→继续，REOPEN=同地址从当前进度重开，GIVE_UP=额度用完，START_FAILED=起播判死）。 */
    data class Guard(val action: String, val message: String) : PlayerEvent
    /** 0.4.9：双内核换了内核（auto = 系统原生出错 / 超时自动换备用；否则是用户手动切）。 */
    data class KernelSwitched(val kernel: String, val reason: String, val auto: Boolean) : PlayerEvent
}

/** 播放请求（点播传 vod=true 才启用去广告和点播看门狗；直播走 5 秒死流判定由播放页处理）。 */
data class PlayRequest(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val ua: String = "",
    val referer: String = "",
    val startMs: Long = 0L,
    val speed: Float = 1f,
    val vod: Boolean = true,
    /** 点播起播前去插播广告（12.53，失败/直播原样）。 */
    val adFilter: Boolean = true,
    /** 音乐 / 纯音频（不贴画面、无起播看门狗）。 */
    val audioOnly: Boolean = false,
    /** 进播放页 / 换集 = true（PlaybackGuard 本集预算全清）；同集换线/重试 = false。 */
    val newEpisode: Boolean = true,
    /** 本期（安卓优先）：外挂字幕（本地文件 uri/path）；不支持的内核会在界面明说，不假装加载。 */
    val externalSubtitles: List<ExternalSubtitle> = emptyList(),
    /** 字幕字号缩放（ExoPlayer 的 SubtitleView 浮层实现，1f = 默认）；换内核重播时保留。 */
    val subtitleFontScale: Float = 1f,
    /** 字幕时间偏移（毫秒，正 = 延后显示，负 = 提前）；±0.5s 步进、按集记忆；ExoPlayer 延后向实时生效，提前向受字幕到达时机限制。 */
    val subtitleOffsetMs: Long = 0L
)

/** 本期：字幕轨 / 音轨面板用的轨信息（内核上报）。[id] 内核内部稳定标识（ExoPlayer Format.id + 轨道组）。 */
enum class TrackKind { Audio, Text }
data class TrackInfo(val id: String, val kind: TrackKind, val label: String, val language: String = "", val selected: Boolean = false)

/** 外挂字幕：[uri] 平台不透明地址（安卓 content://、桌面文件路径）；[name] 显示名。 */
data class ExternalSubtitle(val uri: String, val name: String = "", val language: String = "")

/** 播放内核：安卓 libVLC / 桌面 vlcj（第三期）/ iOS MPVKit（第三期）。 */
interface PlayerEngine {
    val name: String
    val state: StateFlow<PlayState>
    /** 事件流（错误、结束、看门狗动作）。 */
    val events: SharedFlow<PlayerEvent>
    val positionMs: Long
    val durationMs: Long
    val isBuffering: Boolean
    /** 用户暂停中（看门狗认它）。 */
    val userPaused: Boolean

    /** 绑定画面（安卓：VLCVideoLayout；桌面/iOS 第三期定）。传 null 解绑。 */
    fun attachSurface(surface: Any?)
    fun open(url: String, headers: Map<String, String> = emptyMap())
    fun play(request: PlayRequest)
    fun play()
    fun pause()
    /** 播放/暂停切换（fix13：按用户意图），返回切换后是否“用户暂停”。 */
    fun togglePause(): Boolean
    fun seekTo(positionMs: Long)
    fun seekBy(deltaMs: Long)
    fun setSpeed(speed: Float)
    fun stop()
    fun release()

    // ---- 2b 播放页兜底链要读的（默认值给桌面/iOS 占位引擎） ----
    /** 引擎此刻在播（VLC isPlaying）。 */
    val isPlaying: Boolean get() = state.value == PlayState.Playing
    /** 这一路收到过 Playing（首帧）。 */
    val hasStarted: Boolean get() = false
    /** 这一路 play() 时要求的起播进度（没出首帧时换线/重试用它续播）。 */
    val lastStartMs: Long get() = 0L
    /** 这一路真正 play() 的墙钟 / 引擎最后一次动静（直播 5 秒死流判定用）。 */
    val playCalledWallMs: Long get() = 0L
    val lastActivityMs: Long get() = 0L
    /** 换线/换源进行中（播放页设置），期间看门狗不判卡死。 */
    var switching: Boolean
        get() = false
        set(@Suppress("UNUSED_PARAMETER") value) {}
    /** 卡着的时候也转圈。 */
    fun looksStalled(): Boolean = false
    /** 画面比例。 */
    fun setVideoScale(scale: VideoScale) {}
    /** 0.4.11 进度条：已缓冲到的位置（毫秒）；内核给不出时 -1（缓冲轨不画，不再画假的 +8%）。 */
    val bufferedMs: Long get() = -1L
    // ---- 本期：字幕 / 音轨（安卓 ExoPlayer 实现；VLC 备用与其余平台默认不支持，界面明说） ----
    val supportsTrackSelection: Boolean get() = false
    val trackList: kotlinx.coroutines.flow.StateFlow<List<TrackInfo>> get() = kotlinx.coroutines.flow.MutableStateFlow(emptyList())
    /** [id]=null 表示自动（音轨）或关闭（字幕，kind=Text）。 */
    fun selectTrack(id: String?, kind: TrackKind) {}
    fun setSubtitleFontScale(scale: Float) {}
    val subtitleFontScale: Float get() = 1f
    /** 字幕延迟（毫秒）；不支持的内核空实现，界面明说。 */
    fun setSubtitleOffsetMs(ms: Long) {}
    val subtitleOffsetMs: Long get() = 0L
    /** 播放中换外挂字幕（内核可原地重建媒体项继续播；不支持时空实现，界面先拦）。 */
    fun setExternalSubtitles(list: List<ExternalSubtitle>) {}
}

/** 画面：适应 / 填充 / 16:9 / 4:3 / 原始。 */
enum class VideoScale(val label: String) { Fit("适应"), Fill("填充"), R16x9("16:9"), R4x3("4:3"), Original("原始") }

/**
 * 爬虫引擎（平台层）：安卓本地跑 jar/py/Guard；桌面/iOS 现在返回“仅安卓可用”（第四期接“电视当引擎”）。
 * 方法同 [SpiderEngineApi]（按源 kind 内部分发）。
 */
interface SpiderEngine : SpiderEngineApi {
    val supportsJar: Boolean
    val supportsPy: Boolean
    /** 本平台能不能跑这个源（false 时界面灰显 [unavailableReason]）。 */
    fun canRun(source: VodSource): Boolean
    val unavailableReason: String
}

data class LanDevice(val name: String, val host: String, val port: Int, val kind: String)

/** 局域网发现：mDNS _zxys._tcp（NSD / Bonjour / JmDNS）。 */
interface LanDiscovery {
    fun discover(serviceType: String = "_zxys._tcp"): Flow<List<LanDevice>>
    fun advertise(name: String, port: Int = 9958)
    fun stop()
}

/** 安全存储：安卓 EncryptedSharedPreferences（SecretStore）/ iOS 钥匙串 / 桌面本地文件。 */
interface SecureStore {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(key: String)
}

/** 当前平台名，例如 "Android" / "Desktop (Windows)" / "iOS"。 */
expect fun platformName(): String

expect fun createPlayerEngine(): PlayerEngine
expect fun createSpiderEngine(): SpiderEngine
expect fun createLanDiscovery(): LanDiscovery
expect fun createSecureStore(): SecureStore
