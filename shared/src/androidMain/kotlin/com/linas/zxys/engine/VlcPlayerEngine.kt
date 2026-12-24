package com.linas.zxys.engine

import com.linas.zxys.data.AdFilter
import com.linas.zxys.data.PlaybackGuard
import com.linas.zxys.data.VodWatchdog
import com.linas.zxys.data.WatchdogTarget
import com.linas.zxys.platform.PlayRequest
import com.linas.zxys.platform.PlayState
import com.linas.zxys.platform.PlayerEngine
import com.linas.zxys.platform.PlayerEvent
import com.linas.zxys.platform.VideoScale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.videolan.libvlc.util.VLCVideoLayout

/**
 * PlayerEngine 的安卓实现：包一层 [VlcEngine]（libVLC 3.6，原样搬来的 fix13–16 版本），
 * 起播前点播去广告（[AdFilter]，12.53），点播起播后跑 [VodWatchdog]（fix13–16：起播判死 35s/空闲 20s/硬顶 75s、
 * 卡 7s 软推、再 8s 原地重开、额度 3 次）。看门狗动作通过 [events] 的 PlayerEvent.Guard 报给播放页，
 * 换线/换源由播放页决定（fix16：只试同源其他线路）。
 *
 * 画面：attachSurface(VLCVideoLayout)（2b 用 AndroidView 建 VLCVideoLayout 传进来，见 PlayerSurface.android.kt）。
 */
class VlcPlayerEngine(profile: VlcProfile = VlcProfile.VOD) : PlayerEngine, WatchdogTarget {
    private val vlc = VlcEngine(ZxysAndroid.appContext, profile)
    // 0.4.15：协程异常护栏（拦下弹闪退日志，不带走进程）
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + com.linas.zxys.platform.PlayerCrashGuard.handler("libVLC"))
    private var layout: VLCVideoLayout? = null
    private var startJob: Job? = null
    private var memJob: Job? = null
    // 0.2.2：画面还没挂上时来的起播请求先排队，attachSurface 拿到画面后再起播（不再直接报错）。
    private var pendingRequest: PlayRequest? = null

    override val name: String = "libVLC 3.6（安卓）"
    private val _state = MutableStateFlow(PlayState.Idle)
    override val state: StateFlow<PlayState> = _state
    private val _events = MutableSharedFlow<PlayerEvent>(extraBufferCapacity = 32)
    override val events: SharedFlow<PlayerEvent> = _events

    private val watchdog = VodWatchdog(
        target = this,
        guard = PlaybackGuard,
        onAction = { act, msg -> _events.tryEmit(PlayerEvent.Guard(act.name, msg)) },
        onStartFailed = { msg -> _events.tryEmit(PlayerEvent.Guard("START_FAILED", msg)) }
    )

    /** 换线/换源进行中（播放页设置），期间看门狗不判卡死。 */
    override var switching: Boolean
        get() = watchdog.switching
        set(v) { watchdog.switching = v }

    init {
        vlc.onPlaying = { _state.value = PlayState.Playing; _events.tryEmit(PlayerEvent.Playing) }
        vlc.onPaused = { _state.value = PlayState.Paused; _events.tryEmit(PlayerEvent.Paused) }
        vlc.onError = { d -> _state.value = PlayState.Error; _events.tryEmit(PlayerEvent.Error(d)) }
        vlc.onEnded = { _state.value = PlayState.Ended; _events.tryEmit(PlayerEvent.Ended) }
    }

    // ---- WatchdogTarget / 读数 ----
    override val positionMs: Long get() = vlc.positionMs
    override val durationMs: Long get() = vlc.durationMs
    override val isBuffering: Boolean get() = vlc.isBuffering
    override val isPlaying: Boolean get() = vlc.isPlaying
    override val hasStarted: Boolean get() = vlc.hasStarted
    override val userPaused: Boolean get() = vlc.isUserPaused
    override val lastActivityMs: Long get() = vlc.lastActivityMs
    override val playCalledWallMs: Long get() = vlc.playCalledWallMs
    override fun displayedFrames(): Int = vlc.displayedFrames()
    override fun nudge() = vlc.nudge()
    override fun reopenAtCurrent(keepPosition: Boolean): Boolean = vlc.reopenAtCurrent(keepPosition)
    /** 这一路 play() 时要求的起播进度（还没出首帧时换源/重试用它续播）。 */
    override val lastStartMs: Long get() = vlc.lastStartMs
    /** 卡着的时候也转圈。 */
    override fun looksStalled(): Boolean = watchdog.looksStalled()

    override fun setVideoScale(scale: VideoScale) {
        vlc.setScale(
            when (scale) {
                VideoScale.Fit -> org.videolan.libvlc.MediaPlayer.ScaleType.SURFACE_BEST_FIT
                VideoScale.Fill -> org.videolan.libvlc.MediaPlayer.ScaleType.SURFACE_FILL
                VideoScale.R16x9 -> org.videolan.libvlc.MediaPlayer.ScaleType.SURFACE_16_9
                VideoScale.R4x3 -> org.videolan.libvlc.MediaPlayer.ScaleType.SURFACE_4_3
                VideoScale.Original -> org.videolan.libvlc.MediaPlayer.ScaleType.SURFACE_ORIGINAL
            }
        )
    }

    // ---- PlayerEngine ----
    override fun attachSurface(surface: Any?) {
        val l = surface as? VLCVideoLayout
        if (l === layout) return
        val old = layout
        layout = l
        // 0.2.2：旧画面被拿掉 → 立刻从 VLC 上摘下来，别往死 surface 上画（老机型原生崩溃点）。
        if (old != null) vlc.detachFrom(old)
        if (l != null) pendingRequest?.let { req ->
            pendingRequest = null
            play(req)
        }
    }

    override fun open(url: String, headers: Map<String, String>) = play(PlayRequest(url, headers))

    override fun play(request: PlayRequest) {
        startJob?.cancel()
        _state.value = PlayState.Loading
        if (request.audioOnly) {
            watchdog.stop()
            vlc.playAudio(request.url, request.headers, request.startMs, request.speed)
            return
        }
        val l = layout ?: run {
            // 0.2.2：画面还没挂好（AndroidView 还没 update）——排队，attachSurface 时再起播。
            pendingRequest = request
            return
        }
        pendingRequest = null
        if (request.vod) {
            if (request.newEpisode) PlaybackGuard.onNewEpisode()
            watchdog.markStart() // 起表含去广告预取（fix13）
            watchdog.start(scope)
        } else watchdog.stop()
        memJob?.cancel()
        memJob = scope.launch {
            // 0.4.10：播放中每 30 秒记一行内存足迹（只留最近 20 行），原生崩溃 / 被杀后下次启动能看到走势
            while (true) { kotlinx.coroutines.delay(30_000); com.linas.zxys.data.CrashLog.trail("播放中 · " + ZxysAndroid.memLine()) }
        }
        startJob = scope.launch {
            val ua = request.ua.ifBlank { request.headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value ?: "" }
            val ref = request.referer.ifBlank { request.headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value ?: "" }
            val playUrl = if (request.vod && request.adFilter) AdFilter.prepare(request.url, ua, ref) else request.url
            try {
                vlc.play(l, playUrl, ua.ifBlank { com.linas.zxys.data.PlatformProfile.userAgent }, ref, request.startMs, request.speed, request.headers)
            } catch (e: Throwable) {
                // Error（链接失败等）也要拦，转译机上裸抛就是闪退
                _state.value = PlayState.Error
                _events.tryEmit(PlayerEvent.Error("起播失败：" + (e.message ?: e.javaClass.simpleName)))
            }
        }
    }

    override fun play() = vlc.resume()
    override fun pause() = vlc.pause()
    override fun togglePause(): Boolean = vlc.togglePause()
    override fun seekTo(positionMs: Long) = vlc.setTime(positionMs)
    override fun seekBy(deltaMs: Long) = vlc.seekBy(deltaMs)
    override fun setSpeed(speed: Float) = vlc.setRate(speed)

    override fun stop() {
        memJob?.cancel()
        pendingRequest = null
        startJob?.cancel()
        watchdog.stop()
        vlc.stop()
        _state.value = PlayState.Idle
    }

    override fun release() {
        stop()
        vlc.release()
        scope.cancel()
    }
}
