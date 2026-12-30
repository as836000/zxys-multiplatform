package com.linas.zxys.engine

import androidx.compose.runtime.mutableStateOf
import com.linas.zxys.data.AdFilter
import com.linas.zxys.data.PlaybackGuard
import com.linas.zxys.data.VodWatchdog
import com.linas.zxys.data.WatchdogTarget
import com.linas.zxys.data.nowMs
import com.linas.zxys.platform.NativeVideoListener
import com.linas.zxys.platform.NativeVideoPlayer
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 3期 iOS 播放内核：MPVKit（libmpv，Swift 包一层 = [NativeVideoPlayer]）。
 * 结构照桌面 VlcjPlayerEngine / 安卓 VlcPlayerEngine：
 * - 点播起播前 AdFilter 去插播广告（写本地 m3u8，mpv 放行 file/http 协议）；点播 VodWatchdog（起播判死 / 软推 / 原地重开）；
 * - 请求头：UA → mpv user-agent，Referer → referrer，其余（Cookie、Authorization、Origin…）→ http-header-fields，mpv 原生支持，
 *   不需要本地代理；
 * - 倍速 speed、起播进度 start、画面比例（适应/填充/16:9/4:3/原始 → keepaspect / video-aspect-override / video-unscaled）。
 * 降级：带 Cookie 等额外头的点播不去广告（去广告预取 m3u8 只带 UA/Referer，拿不到会原样播）。
 */
class MpvPlayerEngine(
    private val native: NativeVideoPlayer,
    private val live: Boolean
) : PlayerEngine, WatchdogTarget, NativeVideoListener {
    override val name: String = "MPV（MPVKit · iOS）"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    val scaleState = mutableStateOf(VideoScale.Fit)

    private val _state = MutableStateFlow(PlayState.Idle)
    override val state: StateFlow<PlayState> = _state
    private val _events = MutableSharedFlow<PlayerEvent>(extraBufferCapacity = 32)
    override val events: SharedFlow<PlayerEvent> = _events

    private var startJob: Job? = null
    private var pollJob: Job? = null
    private var everPlayed = false
    private var paused = false
    private var nudging = false
    private var released = false
    private var loaded = false
    private var lastPlayUrl = ""
    private var lastUa = ""
    private var lastReferer = ""
    private var lastHeaders: Map<String, String> = emptyMap()
    private var lastRate = 1f
    /** 当前这一路纯音频（音乐）：下发给 Swift，进后台只停 GL 不 pause；stop 后清掉。 */
    private var audioOnly = false
    private var lastPos = -1L
    private var lastBuffering = false

    override var lastActivityMs: Long = 0L
        private set
    override var playCalledWallMs: Long = 0L
        private set
    override var lastStartMs: Long = 0L
        private set

    private val watchdog = VodWatchdog(
        target = this,
        guard = PlaybackGuard,
        onAction = { act, msg -> _events.tryEmit(PlayerEvent.Guard(act.name, msg)) },
        onStartFailed = { msg -> _events.tryEmit(PlayerEvent.Guard("START_FAILED", msg)) }
    )

    override var switching: Boolean
        get() = watchdog.switching
        set(v) { watchdog.switching = v }

    init {
        native.attach(this)
    }

    /** PlayerSurface 挂的画面。 */
    fun view() = native.view()

    // ---- 读数 ----
    private fun dbl(name: String): Double = if (released) Double.NaN else try { native.readDouble(name) } catch (_: Throwable) { Double.NaN }
    private fun flag(name: String): Boolean = !released && try { native.readFlag(name) } catch (_: Throwable) { false }

    override val positionMs: Long
        get() = dbl("time-pos").let { if (it.isNaN() || it < 0) 0L else (it * 1000).toLong() }
    override val durationMs: Long
        get() = if (live) 0L else dbl("duration").let { if (it.isNaN() || it < 0) 0L else (it * 1000).toLong() }
    /** 0.4.11：真实缓冲位置（mpv demuxer-cache-time = 缓存读到的绝对时间）。 */
    override val bufferedMs: Long
        get() = if (live) -1L else dbl("demuxer-cache-time").let { if (it.isNaN() || it <= 0) -1L else (it * 1000).toLong() }
    override val isBuffering: Boolean
        get() = loaded && !paused && (flag("paused-for-cache") || flag("seeking") || (!everPlayed))
    override val isPlaying: Boolean
        get() = everPlayed && !paused && !flag("paused-for-cache") && !flag("core-idle")
    override val hasStarted: Boolean get() = everPlayed
    override val userPaused: Boolean get() = paused
    override fun displayedFrames(): Int = dbl("estimated-frame-number").let { if (it.isNaN()) -1 else it.toInt() }
    override fun looksStalled(): Boolean = watchdog.looksStalled()

    override fun setVideoScale(scale: VideoScale) {
        scaleState.value = scale
        applyScale(scale)
    }

    private fun applyScale(scale: VideoScale) {
        if (released) return
        val (keep, aspect, unscaled) = when (scale) {
            VideoScale.Fit -> Triple("yes", "no", "no")
            VideoScale.Fill -> Triple("no", "no", "no")
            VideoScale.R16x9 -> Triple("yes", "16:9", "no")
            VideoScale.R4x3 -> Triple("yes", "4:3", "no")
            VideoScale.Original -> Triple("yes", "no", "downscale-big")
        }
        try {
            native.putProperty("panscan", "0")
            native.putProperty("keepaspect", keep)
            native.putProperty("video-aspect-override", aspect)
            native.putProperty("video-unscaled", unscaled)
        } catch (_: Throwable) {
        }
    }

    /**
     * 画质增强（默认关）：mpv 高质量缩放 ewa_lanczossharp（luma+chroma）+ 抗振铃 + 轻锐化，
     * 低清片放大到屏幕更锐；关时写回默认 lanczos。属性运行时可改，load 后写也生效。
     * iOS 软解 + GL 渲染，开了费电费性能，所以默认关、用户自选。
     */
    private fun applyEnhance() {
        if (released) return
        try {
            // 音量均衡（默认开）：dynaudnorm 实时动态归一（loudnorm 延迟大、直播不合适）；关时清掉滤镜链
            native.putProperty("af", if (com.linas.zxys.data.AudioNormalize.enabled) "dynaudnorm=f=150:g=15" else "")
            if (com.linas.zxys.data.VideoEnhance.enabled) {
                native.putProperty("scale", "ewa_lanczossharp")
                native.putProperty("cscale", "ewa_lanczossharp")
                native.putProperty("dscale", "mitchell")
                native.putProperty("scale-antiring", "0.8")
                native.putProperty("cscale-antiring", "0.8")
                native.putProperty("sharpen", "0.3")
            } else {
                native.putProperty("scale", "lanczos")
                native.putProperty("cscale", "lanczos")
                native.putProperty("sharpen", "0")
            }
        } catch (_: Throwable) {
        }
    }

    override fun attachSurface(surface: Any?) {}

    override fun open(url: String, headers: Map<String, String>) = play(PlayRequest(url, headers))

    override fun play(request: PlayRequest) {
        if (released) return
        startJob?.cancel()
        _state.value = PlayState.Loading
        audioOnly = request.audioOnly
        val vod = request.vod && !request.audioOnly
        if (vod) {
            if (request.newEpisode) PlaybackGuard.onNewEpisode()
            watchdog.markStart()
            watchdog.start(scope)
        } else watchdog.stop()
        ensurePoll()
        startJob = scope.launch {
            val ua = request.ua.ifBlank { headerValue(request.headers, "User-Agent") }
            val ref = request.referer.ifBlank { headerValue(request.headers, "Referer") }
            val extra = extraHeaders(request.headers)
            val playUrl = if (vod && request.adFilter && extra.isEmpty()) {
                try { AdFilter.prepare(request.url, ua, ref) } catch (_: Throwable) { request.url }
            } else request.url
            openPlayer(playUrl, ua, ref, request.headers, request.startMs, request.speed)
        }
    }

    private fun openPlayer(playUrl: String, ua: String, referer: String, headers: Map<String, String>, startMs: Long, speed: Float) {
        if (released) return
        everPlayed = false
        paused = false
        nudging = false
        loaded = false
        lastPos = -1L
        lastPlayUrl = playUrl
        lastUa = ua
        lastReferer = referer
        lastHeaders = headers
        lastStartMs = startMs
        lastRate = if (speed > 0f) speed else 1f
        playCalledWallMs = nowMs()
        lastActivityMs = playCalledWallMs
        val fields = extraHeaders(headers).entries.joinToString("\n") { "${it.key}: ${it.value}" }
        try {
            // load 前先告诉 Swift 是不是纯音频：后台切歌/换内核在后台建核时，它据此决定停不停音频、建不建 GL
            native.setAudioOnly(audioOnly)
            native.load(toMpvUrl(playUrl), ua, referer, fields, if (startMs > 0) startMs / 1000.0 else 0.0, lastRate.toDouble())
            applyScale(scaleState.value)
            applyEnhance()
        } catch (t: Throwable) {
            _state.value = PlayState.Error
            _events.tryEmit(PlayerEvent.Error("MPV 打不开这个地址：${t.message ?: t::class.simpleName}"))
        }
    }

    /** 500ms 记一次「动静」（进度前进 / 缓存状态变化），给看门狗和直播死流判定。 */
    private fun ensurePoll() {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch {
            while (isActive) {
                delay(500)
                if (released) break
                val p = positionMs
                val b = flag("paused-for-cache")
                if ((p > 0 && p != lastPos) || b != lastBuffering) lastActivityMs = nowMs()
                lastPos = p
                lastBuffering = b
            }
        }
    }

    // ---- Swift 事件 ----
    override fun onEvent(kind: String, detail: String) {
        if (released) return
        when (kind) {
            "loaded" -> { loaded = true; lastActivityMs = nowMs() }
            "activity", "restart" -> lastActivityMs = nowMs()
            "playing" -> {
                lastActivityMs = nowMs()
                nudging = false
                if (!everPlayed) {
                    everPlayed = true
                    try { native.changeSpeed(lastRate.toDouble()) } catch (_: Throwable) { }
                }
                if (!paused) {
                    _state.value = PlayState.Playing
                    _events.tryEmit(PlayerEvent.Playing)
                }
            }
            "ended" -> {
                _state.value = PlayState.Ended
                _events.tryEmit(PlayerEvent.Ended)
            }
            "error" -> {
                _state.value = PlayState.Error
                val d = detail.ifBlank { "MPV 播放出错" }
                _events.tryEmit(PlayerEvent.Error("$d（${if (everPlayed) "已出首帧" else "未出首帧"}）"))
            }
        }
    }

    // ---- 控制 ----
    override fun play() = resume()

    fun resume() {
        paused = false
        if (released) return
        try { native.pauseVideo(false) } catch (_: Throwable) { }
        if (everPlayed) { _state.value = PlayState.Playing; _events.tryEmit(PlayerEvent.Playing) }
    }

    override fun pause() {
        paused = true
        if (released) return
        try { native.pauseVideo(true) } catch (_: Throwable) { }
        _state.value = PlayState.Paused
        _events.tryEmit(PlayerEvent.Paused)
    }

    override fun togglePause(): Boolean = if (paused) { resume(); false } else { pause(); true }

    override fun seekTo(positionMs: Long) {
        if (released) return
        try { native.seekTo(positionMs.coerceAtLeast(0L) / 1000.0) } catch (_: Throwable) { }
    }

    override fun seekBy(deltaMs: Long) {
        if (released) return
        try { native.seekBy(deltaMs / 1000.0) } catch (_: Throwable) { }
    }

    override fun setSpeed(speed: Float) {
        lastRate = if (speed > 0f) speed else 1f
        if (released) return
        try { native.changeSpeed(lastRate.toDouble()) } catch (_: Throwable) { }
    }

    /** 软恢复：暂停 350ms 再继续（期间不往外报 Paused）。 */
    override fun nudge() {
        if (paused || released) return
        nudging = true
        try { native.pauseVideo(true) } catch (_: Throwable) { }
        scope.launch {
            delay(350)
            if (!paused && !released) try { native.pauseVideo(false) } catch (_: Throwable) { }
            delay(2000)
            nudging = false
        }
    }

    override fun reopenAtCurrent(keepPosition: Boolean): Boolean {
        if (lastPlayUrl.isBlank() || paused || released) return false
        val pos = if (!keepPosition) 0L else positionMs.takeIf { it > 0L } ?: lastStartMs
        openPlayer(lastPlayUrl, lastUa, lastReferer, lastHeaders, pos, lastRate)
        return true
    }

    override fun stop() {
        startJob?.cancel()
        watchdog.stop()
        everPlayed = false
        loaded = false
        audioOnly = false
        if (!released) try { native.setAudioOnly(false); native.stopVideo() } catch (_: Throwable) { }
        _state.value = PlayState.Idle
    }

    override fun release() {
        if (released) return
        stop()
        released = true
        pollJob?.cancel()
        try { native.attach(null) } catch (_: Throwable) { }
        try { native.destroyPlayer() } catch (_: Throwable) { }
        scope.cancel()
    }

    companion object {
        /** AdFilter 写的 file:///… → 本地路径（mpv 两种都认，路径最稳）。 */
        fun toMpvUrl(url: String): String =
            if (url.startsWith("file://", true)) "/" + url.substring(7).trimStart('/') else url

        /** UA / Referer 之外的请求头（mpv http-header-fields）。Host、Content-Length 这类不传。 */
        fun extraHeaders(headers: Map<String, String>): Map<String, String> = headers.filter { (k, v) ->
            v.isNotBlank() && !k.equals("User-Agent", true) && !k.equals("Referer", true) &&
                !k.equals("Host", true) && !k.equals("Content-Length", true) && !k.contains('\n') && !v.contains('\n')
        }

        fun headerValue(headers: Map<String, String>, name: String): String {
            headers[name]?.let { return it }
            for ((k, v) in headers) if (k.equals(name, ignoreCase = true)) return v
            return ""
        }
    }
}
