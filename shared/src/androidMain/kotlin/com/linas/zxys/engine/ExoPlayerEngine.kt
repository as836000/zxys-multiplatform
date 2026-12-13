package com.linas.zxys.engine

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.view.SurfaceView
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException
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
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * 0.4.9：安卓默认内核 = 系统原生 Media3 / ExoPlayer（手机 + 电视）。
 * - 格式：HLS（含直播 m3u8）、DASH、MP4 / MKV / TS / FLV 等（ExoPlayer 自带解析器）；地址没扩展名、按普通文件解析不认时再按 HLS 试一次。
 * - 请求头：源给的全部头（含 UA / Referer，直播台单 #EXTVLCOPT 解析出来的也在 PlayRequest 里）都交给 OkHttp 数据源，
 *   分片 / 子列表同一套头；https 用 TlsTrust（老盒子缺新根证书时内置根补）。
 * - 点播起播前去广告（AdFilter，同 VLC 路径）；点播看门狗 VodWatchdog（同 VLC 内核：卡住软推、原地重开）。
 * - 出错 / 超时没画面由外层 [com.linas.zxys.platform.SwitchingPlayerEngine] 换 libVLC 备用内核。
 */
@OptIn(UnstableApi::class)
class ExoPlayerEngine(private val live: Boolean) : PlayerEngine, WatchdogTarget {
    private val ctx: Context = ZxysAndroid.appContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var player: ExoPlayer? = null
    private var host: ExoVideoLayout? = null
    private var pending: PlayRequest? = null
    private var startJob: Job? = null
    private var current: PlayRequest? = null
    private var triedHls = false

    override val name: String = "ExoPlayer · Media3（安卓系统原生）"
    private val _state = MutableStateFlow(PlayState.Idle)
    override val state: StateFlow<PlayState> = _state
    private val _events = MutableSharedFlow<PlayerEvent>(extraBufferCapacity = 32)
    override val events: SharedFlow<PlayerEvent> = _events

    private var started = false
    private var userPausedFlag = false
    private var activity = 0L
    private var playWall = 0L
    private var startMs = 0L
    private var scale = VideoScale.Fit

    private val watchdog = VodWatchdog(
        target = this,
        guard = PlaybackGuard,
        onAction = { act, msg -> _events.tryEmit(PlayerEvent.Guard(act.name, msg)) },
        onStartFailed = { msg -> _events.tryEmit(PlayerEvent.Guard("START_FAILED", msg)) }
    )

    override var switching: Boolean
        get() = watchdog.switching
        set(v) { watchdog.switching = v }

    private val listener = object : Player.Listener {
        override fun onRenderedFirstFrame() {
            activity = SystemClock.elapsedRealtime()
            if (!started) {
                started = true
                _state.value = PlayState.Playing
                _events.tryEmit(PlayerEvent.Playing)
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            activity = SystemClock.elapsedRealtime()
            if (isPlaying) {
                if (started || current?.audioOnly == true) {
                    if (!started) started = true
                    _state.value = PlayState.Playing
                    _events.tryEmit(PlayerEvent.Playing)
                }
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            activity = SystemClock.elapsedRealtime()
            if (playbackState == Player.STATE_ENDED) {
                _state.value = PlayState.Ended
                _events.tryEmit(PlayerEvent.Ended)
            }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            host?.setVideoSize(videoSize.width, videoSize.height, videoSize.pixelWidthHeightRatio)
        }

        override fun onPlayerError(error: PlaybackException) {
            val req = current
            // 地址没扩展名（php / 跳转）按普通文件解析不认 → 按 HLS 再试一次
            if (!triedHls && req != null && !started && hasCause<UnrecognizedInputFormatException>(error)) {
                triedHls = true
                prepare(req, current?.url ?: req.url, forceHls = true)
                return
            }
            _state.value = PlayState.Error
            _events.tryEmit(PlayerEvent.Error("ExoPlayer ${error.errorCodeName}" + (error.cause?.message?.let { "：" + it.take(120) } ?: "")))
        }
    }

    private inline fun <reified T : Throwable> hasCause(e: Throwable): Boolean {
        var c: Throwable? = e
        var n = 0
        while (c != null && n < 8) { if (c is T) return true; c = c.cause; n++ }
        return false
    }

    private fun ensurePlayer(): ExoPlayer {
        player?.let { return it }
        val load = DefaultLoadControl.Builder()
            .setBufferDurationsMs(if (live) 3_000 else 15_000, if (live) 20_000 else 50_000, 1_000, 2_000)
            .build()
        val renderers = DefaultRenderersFactory(ctx)
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
        val p = ExoPlayer.Builder(ctx, renderers).setLoadControl(load).build()
        p.addListener(listener)
        host?.attach(p)
        player = p
        return p
    }

    private fun dataSourceFactory(req: PlayRequest): DefaultDataSource.Factory {
        val headers = LinkedHashMap<String, String>()
        req.headers.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) headers[k] = v }
        fun has(n: String) = headers.keys.any { it.equals(n, true) }
        if (req.ua.isNotBlank() && !has("User-Agent")) headers["User-Agent"] = req.ua
        if (req.referer.isNotBlank() && !has("Referer")) headers["Referer"] = req.referer
        val ua = headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value
        headers.keys.filter { it.equals("User-Agent", true) }.forEach { headers.remove(it) }
        val b = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
        val sf = TlsTrust.socketFactory()
        val tm = TlsTrust.trustManager()
        if (sf != null && tm != null) b.sslSocketFactory(sf, tm)
        val http = OkHttpDataSource.Factory(b.build()).setDefaultRequestProperties(headers)
        if (!ua.isNullOrBlank()) http.setUserAgent(ua)
        return DefaultDataSource.Factory(ctx, http)
    }

    private fun prepare(req: PlayRequest, url: String, forceHls: Boolean = false) {
        val p = ensurePlayer()
        val low = url.substringBefore('?').lowercase()
        val item = MediaItem.Builder().setUri(Uri.parse(url)).apply {
            when {
                forceHls || low.endsWith(".m3u8") || low.contains(".m3u8") -> setMimeType(MimeTypes.APPLICATION_M3U8)
                low.endsWith(".mpd") -> setMimeType(MimeTypes.APPLICATION_MPD)
            }
        }.build()
        val source = DefaultMediaSourceFactory(dataSourceFactory(req)).createMediaSource(item)
        p.setMediaSource(source, if (req.startMs > 0) req.startMs else C.TIME_UNSET)
        p.playbackParameters = PlaybackParameters(req.speed.coerceIn(0.25f, 4f))
        p.playWhenReady = true
        p.prepare()
        playWall = SystemClock.elapsedRealtime()
        activity = playWall
    }

    // ---- WatchdogTarget / 读数 ----
    override val positionMs: Long get() = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
    override val durationMs: Long get() = player?.duration?.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L
    override val isBuffering: Boolean get() = player?.playbackState == Player.STATE_BUFFERING
    override val isPlaying: Boolean get() = player?.isPlaying == true
    override val hasStarted: Boolean get() = started
    override val userPaused: Boolean get() = userPausedFlag
    override val lastActivityMs: Long get() = activity
    override val playCalledWallMs: Long get() = playWall
    override val lastStartMs: Long get() = startMs
    override fun displayedFrames(): Int = player?.videoDecoderCounters?.renderedOutputBufferCount ?: -1
    override fun nudge() {
        val p = player ?: return
        p.pause(); p.play()
    }
    override fun reopenAtCurrent(keepPosition: Boolean): Boolean {
        val r = current ?: return false
        val pos = if (keepPosition) positionMs else r.startMs
        started = false
        prepare(r.copy(startMs = pos), r.url)
        return true
    }
    override fun looksStalled(): Boolean = watchdog.looksStalled()

    override fun setVideoScale(scale: VideoScale) {
        this.scale = scale
        host?.setScale(scale)
    }

    // ---- PlayerEngine ----
    override fun attachSurface(surface: Any?) {
        val h = surface as? ExoVideoLayout
        if (h === host) return
        host?.detach()
        host = h
        if (h != null) {
            h.setScale(scale)
            player?.let { h.attach(it) }
            pending?.let { pending = null; play(it) }
        }
    }

    override fun open(url: String, headers: Map<String, String>) = play(PlayRequest(url, headers))

    override fun play(request: PlayRequest) {
        startJob?.cancel()
        _state.value = PlayState.Loading
        if (host == null && !request.audioOnly) { pending = request; return }
        pending = null
        current = request
        started = false
        userPausedFlag = false
        triedHls = false
        startMs = request.startMs
        if (request.vod && !request.audioOnly) {
            if (request.newEpisode) PlaybackGuard.onNewEpisode()
            watchdog.markStart()
            watchdog.start(scope)
        } else watchdog.stop()
        startJob = scope.launch {
            val ua = request.ua.ifBlank { request.headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value ?: "" }
            val ref = request.referer.ifBlank { request.headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value ?: "" }
            val url = if (request.vod && request.adFilter) AdFilter.prepare(request.url, ua, ref) else request.url
            try {
                current = request.copy(url = url)
                prepare(request, url)
            } catch (e: Exception) {
                _state.value = PlayState.Error
                _events.tryEmit(PlayerEvent.Error("起播失败：" + (e.message ?: "")))
            }
        }
    }

    override fun play() { userPausedFlag = false; player?.play() }
    override fun pause() {
        userPausedFlag = true
        player?.pause()
        _state.value = PlayState.Paused
        _events.tryEmit(PlayerEvent.Paused)
    }
    override fun togglePause(): Boolean {
        if (userPausedFlag) play() else pause()
        return userPausedFlag
    }
    override fun seekTo(positionMs: Long) { player?.seekTo(positionMs.coerceAtLeast(0L)) }
    override fun seekBy(deltaMs: Long) {
        val p = player ?: return
        val d = durationMs
        val t = (p.currentPosition + deltaMs).coerceAtLeast(0L)
        p.seekTo(if (d > 0) t.coerceAtMost(d - 1000).coerceAtLeast(0L) else t)
    }
    override fun setSpeed(speed: Float) { player?.playbackParameters = PlaybackParameters(speed.coerceIn(0.25f, 4f)) }

    override fun stop() {
        pending = null
        startJob?.cancel()
        watchdog.stop()
        player?.stop()
        player?.clearMediaItems()
        started = false
        _state.value = PlayState.Idle
    }

    override fun release() {
        stop()
        host?.detach()
        host = null
        player?.removeListener(listener)
        player?.release()
        player = null
        scope.cancel()
    }
}

/**
 * ExoPlayer 的画面：FrameLayout 里放一个 SurfaceView（电视上比 TextureView 省电、走硬件合成），
 * 按「画面」比例在 onLayout 里摆位置：适应 / 填充（拉满）/ 16:9 / 4:3 / 原始（1:1 像素居中）。
 */
@OptIn(UnstableApi::class)
class ExoVideoLayout(context: Context) : FrameLayout(context) {
    private val surface = SurfaceView(context)
    private var player: ExoPlayer? = null
    private var vw = 0
    private var vh = 0
    private var par = 1f
    private var scale = VideoScale.Fit

    init {
        setBackgroundColor(android.graphics.Color.BLACK)
        addView(surface, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun attach(p: ExoPlayer) {
        if (player === p) return
        player?.clearVideoSurfaceView(surface)
        player = p
        p.setVideoSurfaceView(surface)
        p.videoSize.let { if (it.width > 0) setVideoSize(it.width, it.height, it.pixelWidthHeightRatio) }
    }

    fun detach() {
        player?.clearVideoSurfaceView(surface)
        player = null
    }

    fun setVideoSize(w: Int, h: Int, pixelRatio: Float) {
        vw = w; vh = h; par = if (pixelRatio > 0f) pixelRatio else 1f
        requestLayout()
    }

    fun setScale(s: VideoScale) {
        scale = s
        requestLayout()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val cw = right - left
        val ch = bottom - top
        if (cw <= 0 || ch <= 0) return
        if (vw <= 0 || vh <= 0) {
            surface.layout(0, 0, cw, ch)
            return
        }
        val srcAr = vw * par / vh
        fun contain(ar: Float): Pair<Int, Int> = if (cw.toFloat() / ch > ar) (ch * ar).toInt() to ch else cw to (cw / ar).toInt()
        val (w, h) = when (scale) {
            VideoScale.Fill -> cw to ch
            VideoScale.R16x9 -> contain(16f / 9f)
            VideoScale.R4x3 -> contain(4f / 3f)
            VideoScale.Original -> (vw * par).toInt() to vh
            VideoScale.Fit -> contain(srcAr)
        }
        val l = (cw - w) / 2
        val t = (ch - h) / 2
        surface.layout(l, t, l + w, t + h)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        surface.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
        setMeasuredDimension(w, h)
    }
}
