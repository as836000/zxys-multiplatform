package com.linas.zxys.engine

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.view.SurfaceView
import android.widget.FrameLayout
import android.widget.TextView
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.DefaultLoadControl
import com.google.android.exoplayer2.DefaultRenderersFactory
import com.google.android.exoplayer2.ExoPlaybackException
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.PlaybackParameters
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.RendererCapabilities
import com.google.android.exoplayer2.RendererConfiguration
import com.google.android.exoplayer2.SimpleExoPlayer
import com.google.android.exoplayer2.Timeline
import com.google.android.exoplayer2.analytics.AnalyticsCollector
import com.google.android.exoplayer2.drm.DrmSessionManager
import com.google.android.exoplayer2.drm.DrmSessionManagerProvider
import com.google.android.exoplayer2.source.MediaSourceFactory
import com.google.android.exoplayer2.source.TrackGroup
import com.google.android.exoplayer2.audio.AudioAttributes
import com.google.android.exoplayer2.extractor.DefaultExtractorsFactory
import com.google.android.exoplayer2.source.MediaSource
import com.google.android.exoplayer2.source.MergingMediaSource
import com.google.android.exoplayer2.source.ProgressiveMediaSource
import com.google.android.exoplayer2.source.SingleSampleMediaSource
import com.google.android.exoplayer2.source.TrackGroupArray
import com.google.android.exoplayer2.source.hls.HlsMediaSource
import com.google.android.exoplayer2.text.Cue
import com.google.android.exoplayer2.trackselection.ExoTrackSelection
import com.google.android.exoplayer2.trackselection.FixedTrackSelection
import com.google.android.exoplayer2.trackselection.MappingTrackSelector
import com.google.android.exoplayer2.trackselection.TrackSelectionArray
import com.google.android.exoplayer2.upstream.BandwidthMeter
import com.google.android.exoplayer2.upstream.DataSource
import com.google.android.exoplayer2.upstream.DataSpec
import com.google.android.exoplayer2.upstream.ContentDataSource
import com.google.android.exoplayer2.upstream.FileDataSource
import com.google.android.exoplayer2.upstream.DefaultLoadErrorHandlingPolicy
import com.google.android.exoplayer2.upstream.HttpDataSource
import com.google.android.exoplayer2.upstream.LoadErrorHandlingPolicy
import com.google.android.exoplayer2.upstream.TransferListener
import com.google.android.exoplayer2.util.Clock
import com.google.android.exoplayer2.util.MimeTypes
import android.util.Pair as APair
import com.linas.zxys.data.AbrPolicy
import com.linas.zxys.data.AdFilter
import com.linas.zxys.data.PlaybackGuard
import com.linas.zxys.data.VodWatchdog
import com.linas.zxys.data.WatchdogTarget
import com.linas.zxys.platform.ExternalSubtitle
import com.linas.zxys.platform.PlayRequest
import com.linas.zxys.platform.PlayState
import com.linas.zxys.platform.PlayerEngine
import com.linas.zxys.platform.PlayerEvent
import com.linas.zxys.platform.TrackInfo
import com.linas.zxys.platform.TrackKind
import com.linas.zxys.platform.VideoScale
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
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
import okhttp3.Request
import okhttp3.Response

/**
 * 盒子专用内核：ExoPlayer2 2.13.3（只在 Media3Probe 撞 Guava 或 SDK<23 时启用，见 ZxysAndroid）。
 * 为什么不用 2.19：字节码扫过，2.14 起 Util 调 Ascii.equalsIgnoreCase、2.17 起调
 * ImmutableMap.Builder.buildOrThrow——正是魔盒旧 Guava 缺的两个方法，装上照样闪退。
 * 2.13.3 的 core+hls+extractor+common 只调 Guava 16 以前就有的老方法；dash 模块没带
 * （它的 DashManifestParser 调 Ascii.equalsIgnoreCase），DASH 地址直接报错由外层换 libVLC。
 * 能力：HLS 点播/直播、渐进文件（mp4/mkv/ts/flv）、请求头走自写 OkHttp 数据源（TlsTrust 同 Media3 路径）、
 * 倍速、清晰度固定选可播最高档（封顶同屏幕档，0.4.35 起不自适应）、音轨/字幕轨选择、外挂字幕、点播看门狗。
 * 弱项：无 DASH、无段落磁盘缓存/预缓存（MediaCache 是 Media3 的）、字幕浮层是纯文本 TextView。
 *
 * 0.4.35（魔盒 0.4.34 仍 VerifyError 的真根因）：SimpleExoPlayer.Builder(ctx, renderers) 构造时就
 * new DefaultTrackSelector / DefaultMediaSourceFactory / DefaultLoadControl 并调
 * DefaultBandwidthMeter.getSingletonInstance()，之后 setBandwidthMeter 来不及——DefaultBandwidthMeter
 * （ImmutableList.of 五参 + ImmutableListMultimap）照样被初始化 → Verifier rejected。现在改 7 参全参构造，
 * 起播路径上不碰 DefaultBandwidthMeter / DefaultTrackSelector / AdaptiveTrackSelection /
 * TrackSelectionParameters / DefaultMediaSourceFactory / DefaultDataSource(Factory) / DefaultHttpDataSource：
 * 固定估值测速器 + 固定选轨（不做自适应，稳定优先）+ 自写数据源路由。剩下躲不开的 ExoPlayer2 内部
 * Guava 调用由 Exo2GuavaProbe 启动时逐个反射核对，缺一项就不启用本内核（见 ZxysAndroid）。
 * 单测 Exo2BoxPathTest 静态核对本文件字节码与 ExoPlayer2 jar。
 */
class Exo2PlayerEngine(private val live: Boolean) : PlayerEngine, WatchdogTarget {
    private val ctx: Context = ZxysAndroid.appContext
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate +
            com.linas.zxys.platform.PlayerCrashGuard.handler("ExoPlayer2") { t -> failStart(t) }
    )
    private var player: SimpleExoPlayer? = null
    private var host: Exo2VideoLayout? = null
    private var pending: PlayRequest? = null
    private var startJob: Job? = null
    @Volatile private var current: PlayRequest? = null
    private var triedHls = false

    override val name: String = "ExoPlayer2 · 盒子内核"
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
    private var selectorRef: BoxTrackSelector? = null
    private val _tracks = MutableStateFlow<List<TrackInfo>>(emptyList())
    override val trackList: StateFlow<List<TrackInfo>> = _tracks
    override val supportsTrackSelection: Boolean = true
    private var trackIndexById: Map<String, Triple<Int, TrackGroupArray, Pair<Int, Int>>> = emptyMap()
    private var fontScaleNow = 1f
    private var externalSubsNow: List<ExternalSubtitle> = emptyList()
    private var subtitleOffsetNow = 0L
    private val cueHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var cueToken = 0L
    override val subtitleFontScale: Float get() = fontScaleNow
    override val subtitleOffsetMs: Long get() = subtitleOffsetNow

    private val watchdog = VodWatchdog(
        target = this,
        guard = PlaybackGuard,
        onAction = { act, msg -> _events.tryEmit(PlayerEvent.Guard(act.name, msg)) },
        onStartFailed = { msg -> _events.tryEmit(PlayerEvent.Guard("START_FAILED", msg)) }
    )

    override var switching: Boolean
        get() = watchdog.switching
        set(v) { watchdog.switching = v }

    private val loudness = AndroidLoudness()
    private val listener = object : Player.EventListener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            // ExoPlayer2 2.13 的 EventListener 没有 onAudioSessionIdChanged，播起来时按当前会话挂均衡
            if (isPlaying) player?.let { loudness.apply(it.audioSessionId) }
            activity = SystemClock.elapsedRealtime()
            if (isPlaying && (started || current?.audioOnly == true)) {
                if (!started) started = true
                _state.value = PlayState.Playing
                _events.tryEmit(PlayerEvent.Playing)
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            activity = SystemClock.elapsedRealtime()
            if (playbackState == Player.STATE_ENDED) {
                _state.value = PlayState.Ended
                _events.tryEmit(PlayerEvent.Ended)
            }
        }

        override fun onTracksChanged(trackGroups: TrackGroupArray, trackSelections: TrackSelectionArray) {
            publishTracks(trackSelections)
        }

        override fun onPlayerError(error: ExoPlaybackException) {
            val req = current
            if (!triedHls && req != null && !started && hasCauseName(error, "UnrecognizedInputFormatException")) {
                triedHls = true
                prepare(req, req.url, forceHls = true)
                return
            }
            if (req != null && started && tryReconnect(error)) return
            _state.value = PlayState.Error
            _events.tryEmit(PlayerEvent.Error("ExoPlayer2 播不了：" + (error.cause?.message ?: error.message ?: "").take(120)))
        }
    }

    private val videoListener = object : com.google.android.exoplayer2.video.VideoListener {
        override fun onRenderedFirstFrame() {
            activity = SystemClock.elapsedRealtime()
            if (!started) {
                started = true
                _state.value = PlayState.Playing
                _events.tryEmit(PlayerEvent.Playing)
            }
        }

        override fun onVideoSizeChanged(width: Int, height: Int, unappliedRotationDegrees: Int, pixelWidthHeightRatio: Float) {
            host?.setVideoSize(width, height, pixelWidthHeightRatio)
        }
    }

    private val textOutput = com.google.android.exoplayer2.text.TextOutput { cues: List<Cue> ->
        val off = subtitleOffsetNow
        if (off <= 0L) {
            cueToken++
            host?.showCues(cues)
        } else {
            val token = ++cueToken
            val snapshot = cues.toList()
            cueHandler.postDelayed({ if (token == cueToken) host?.showCues(snapshot) }, off)
        }
    }

    private fun publishTracks(selections: TrackSelectionArray) {
        val info = selectorRef?.currentMappedTrackInfo ?: return
        val list = mutableListOf<TrackInfo>()
        val map = HashMap<String, Triple<Int, TrackGroupArray, Pair<Int, Int>>>()
        for (r in 0 until info.rendererCount) {
            val kind = when (info.getRendererType(r)) {
                C.TRACK_TYPE_AUDIO -> TrackKind.Audio
                C.TRACK_TYPE_TEXT -> TrackKind.Text
                else -> continue
            }
            val groups = info.getTrackGroups(r)
            val sel = if (r < selections.length) selections.get(r) else null
            for (g in 0 until groups.length) {
                val group = groups.get(g)
                for (i in 0 until group.length) {
                    val f = group.getFormat(i)
                    val label = listOfNotNull(
                        f.label?.takeIf { it.isNotBlank() },
                        f.language?.takeIf { it.isNotBlank() }
                    ).joinToString(" · ").ifBlank { f.id ?: "轨道 ${i + 1}" }
                    val id = "${kind.name}:$r:$g:$i:${f.id ?: i}"
                    map[id] = Triple(r, groups, g to i)
                    val selected = sel != null && sel.trackGroup === group && sel.indexOf(i) >= 0
                    list.add(TrackInfo(id, kind, label, f.language ?: "", selected = selected))
                }
            }
        }
        trackIndexById = map
        _tracks.value = list
    }

    override fun selectTrack(id: String?, kind: TrackKind) {
        val sel = selectorRef ?: return
        val info = sel.currentMappedTrackInfo ?: return
        val type = if (kind == TrackKind.Audio) C.TRACK_TYPE_AUDIO else C.TRACK_TYPE_TEXT
        if (id == null) {
            for (r in 0 until info.rendererCount) {
                if (info.getRendererType(r) != type) continue
                if (kind == TrackKind.Text) sel.setRendererDisabled(r, true) else sel.clearOverride(r)
            }
        } else {
            val (r, groups, gi) = trackIndexById[id] ?: return
            sel.setOverride(r, groups, gi.first, gi.second)
        }
    }

    override fun setSubtitleFontScale(scale: Float) {
        fontScaleNow = scale.coerceIn(0.5f, 2.5f)
        host?.setSubtitleScale(fontScaleNow)
    }

    override fun setSubtitleOffsetMs(ms: Long) {
        subtitleOffsetNow = ms.coerceIn(-3000L, 3000L)
        cueToken++
    }

    override fun setExternalSubtitles(list: List<ExternalSubtitle>) {
        externalSubsNow = list
        val r = current ?: return
        if (player == null) return
        val pos = positionMs
        val wasPaused = userPausedFlag
        started = false
        try {
            prepare(r.copy(startMs = pos, externalSubtitles = list), r.url)
            player?.setPlayWhenReady(!wasPaused)
        } catch (e: Throwable) { failStart(e) }
    }

    private val reconnectTimes = ArrayDeque<Long>()

    private fun tryReconnect(error: ExoPlaybackException): Boolean {
        val p = player ?: return false
        val cause = error.cause
        val network = cause is HttpDataSource.HttpDataSourceException || cause is IOException
        if (!network && !live) return false
        val now = SystemClock.elapsedRealtime()
        while (reconnectTimes.isNotEmpty() && now - reconnectTimes.first() > 60_000) reconnectTimes.removeFirst()
        if (reconnectTimes.size >= MAX_RECONNECT) return false
        reconnectTimes.addLast(now)
        _events.tryEmit(PlayerEvent.Guard("RECONNECT", "网络不稳，正在重连…"))
        scope.launch {
            kotlinx.coroutines.delay(800L * reconnectTimes.size)
            val pp = player ?: return@launch
            if (pp !== p) return@launch
            if (live) pp.seekToDefaultPosition()
            pp.retry()
            pp.setPlayWhenReady(!userPausedFlag)
            activity = SystemClock.elapsedRealtime()
        }
        return true
    }

    private fun hasCauseName(e: Throwable, simpleName: String): Boolean {
        var c: Throwable? = e
        var n = 0
        while (c != null && n < 8) { if (c::class.simpleName == simpleName) return true; c = c.cause; n++ }
        return false
    }

    private fun ensurePlayer(): SimpleExoPlayer {
        player?.let { return it }
        val lowRam = try {
            (ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).isLowRamDevice
        } catch (_: Throwable) { false }
        val load = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                if (live) 8_000 else if (lowRam) 20_000 else 30_000,
                if (live) 30_000 else if (lowRam) 60_000 else 120_000,
                if (live) 500 else 1_000, // 2026-12-27 提速：起播缓冲调小，首帧更快（卡后攒够再续不变）
                if (live) 3_000 else 4_000
            )
            .build()
        val maxW = if (com.linas.zxys.data.DisplayCaps.maxPixels > com.linas.zxys.data.DisplayCaps.CAP_1080P) 3840 else 1920
        // 0.4.35：固定选轨（自写 BoxTrackSelector，零 Guava）。画面轨：解码器自认能播（FORMAT_HANDLED）、
        // 不超屏幕档里取最高的一档，不做码率自适应；解码器都说播不了就不选（同旧 exceedRendererCapabilities=false，
        // H.265 超盒子能力别硬喂 Amlogic）。音轨/字幕轨的手动选择照旧。
        val selector = BoxTrackSelector(maxW, if (maxW > 1920) 2176 else 1088)
        selectorRef = selector
        // 0.4.35：必须用 7 参全参构造。2 参 Builder(ctx, renderers) 在构造函数里就调
        // DefaultBandwidthMeter.getSingletonInstance()（javap 核对 2.13.3），魔盒旧 Guava 上 Verifier rejected，
        // 0.4.34 的 setBandwidthMeter 来不及。测速器用固定估值（选轨不自适应，估值只给内部统计用）。
        val meter = BoxFixedBandwidthMeter(AbrPolicy.INITIAL_BITRATE_ESTIMATE_BPS)
        val renderers = DefaultRenderersFactory(ctx)
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
        val p = SimpleExoPlayer.Builder(
            ctx, renderers, selector, BoxNoMediaSourceFactory, load, meter, AnalyticsCollector(Clock.DEFAULT)
        )
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(C.CONTENT_TYPE_MOVIE)
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .build(),
                true
            )
            .build()
        p.addListener(listener)
        p.addVideoListener(videoListener)
        p.addTextOutput(textOutput)
        host?.attach(p)
        player = p
        return p
    }

    private fun dataSourceFactory(req: PlayRequest): DataSource.Factory {
        val (headers, ua) = AndroidPrefetch.normalize(req.headers, req.ua, req.referer)
        // 0.4.35：不用 DefaultDataSourceFactory / DefaultDataSource（会牵出 DefaultHttpDataSource / DataSchemeDataSource）；
        // 自写路由：http(s) → OkHttp，file / 无协议 → FileDataSource，content → ContentDataSource。
        return BoxDataSourceFactory(ctx, Exo2OkHttpDataSourceFactory(headers, ua))
    }

    private fun prepare(req: PlayRequest, url: String, forceHls: Boolean = false) {
        try { com.linas.zxys.data.CrashLog.trail("ExoPlayer2 起播（" + (if (live) "直播" else "点播") + "）· " + ZxysAndroid.memLine()) } catch (_: Throwable) { }
        val p = ensurePlayer()
        val low = url.substringBefore('?').lowercase()
        // 2026-12-29 魔盒潮剧闪退真根因不在编码（Lin 实测 265/264 都能用）：是上面测速器
        // VerifyError 让盒子内核根本没起播、翻 libVLC 后时间戳断言崩。H.265 本地列表照常喂
        // 盒子内核硬解，不再翻 libVLC。
        if (low.endsWith(".mpd")) {
            _state.value = PlayState.Error
            _events.tryEmit(PlayerEvent.Error("ExoPlayer2 盒子内核不支持 DASH，换 libVLC"))
            return
        }
        val ds = dataSourceFactory(req)
        val item = MediaItem.fromUri(Uri.parse(url))
        val policy = Exo2RetryPolicy(live)
        val main: MediaSource = if (forceHls || low.endsWith(".m3u8") || low.contains(".m3u8")) {
            HlsMediaSource.Factory(ds).setLoadErrorHandlingPolicy(policy).createMediaSource(item)
        } else {
            ProgressiveMediaSource.Factory(ds, DefaultExtractorsFactory())
                .setLoadErrorHandlingPolicy(policy).createMediaSource(item)
        }
        // 0.4.35：外挂字幕要 MergingMediaSource（用 Guava MultimapBuilder）；启动自检说本机旧 Guava 缺它就不挂外挂字幕，只播正片。
        val wantSubs = req.externalSubtitles.ifEmpty { externalSubsNow }
        val subs = if (Exo2GuavaProbe.mergeOk) wantSubs else emptyList()
        if (!Exo2GuavaProbe.mergeOk && wantSubs.isNotEmpty()) {
            try { com.linas.zxys.data.CrashLog.trail("ExoPlayer2：本机旧 Guava 缺外挂字幕组件，跳过外挂字幕") } catch (_: Throwable) { }
        }
        val source: MediaSource = if (subs.isEmpty()) main else {
            val parts = ArrayList<MediaSource>()
            parts.add(main)
            for (sub in subs) {
                val sLow = sub.uri.substringBefore('?').lowercase()
                val mime = when {
                    sLow.endsWith(".vtt") -> MimeTypes.TEXT_VTT
                    sLow.endsWith(".ass") || sLow.endsWith(".ssa") -> MimeTypes.TEXT_SSA
                    sLow.endsWith(".ttml") || sLow.endsWith(".xml") -> MimeTypes.APPLICATION_TTML
                    else -> MimeTypes.APPLICATION_SUBRIP
                }
                parts.add(
                    SingleSampleMediaSource.Factory(ds).createMediaSource(
                        MediaItem.Subtitle(Uri.parse(sub.uri), mime, sub.language, C.SELECTION_FLAG_DEFAULT, 0, sub.name.ifBlank { "外挂字幕" }),
                        C.TIME_UNSET
                    )
                )
            }
            MergingMediaSource(*parts.toTypedArray())
        }
        if (req.startMs > 0) p.setMediaSource(source, req.startMs) else p.setMediaSource(source)
        p.setPlaybackParameters(PlaybackParameters(req.speed.coerceIn(0.25f, 4f)))
        p.setPlayWhenReady(true)
        p.prepare()
        playWall = SystemClock.elapsedRealtime()
        activity = playWall
    }

    override val positionMs: Long get() = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
    override val durationMs: Long get() = player?.duration?.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L
    override val bufferedMs: Long get() = player?.let { p -> if (p.duration == C.TIME_UNSET) -1L else p.bufferedPosition.coerceAtLeast(0L) } ?: -1L
    override val isBuffering: Boolean get() = player?.playbackState == Player.STATE_BUFFERING
    override val isPlaying: Boolean get() = player?.isPlaying == true
    override val hasStarted: Boolean get() = started
    override val userPaused: Boolean get() = userPausedFlag
    override val lastActivityMs: Long get() = activity
    override val playCalledWallMs: Long get() = playWall
    override val lastStartMs: Long get() = startMs
    override fun displayedFrames(): Int = try { player?.videoDecoderCounters?.renderedOutputBufferCount ?: -1 } catch (_: Throwable) { -1 }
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

    override fun attachSurface(surface: Any?) {
        val h = surface as? Exo2VideoLayout
        if (h === host) return
        host?.detach()
        host = h
        if (h != null) {
            h.setScale(scale)
            h.setSubtitleScale(fontScaleNow)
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
        reconnectTimes.clear()
        startMs = request.startMs
        externalSubsNow = request.externalSubtitles
        fontScaleNow = request.subtitleFontScale.coerceIn(0.5f, 2.5f)
        subtitleOffsetNow = request.subtitleOffsetMs.coerceIn(-3000L, 3000L)
        cueToken++
        host?.setSubtitleScale(fontScaleNow)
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
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                failStart(e)
            }
        }
    }

    private fun failStart(e: Throwable) {
        try { com.linas.zxys.data.CrashLog.trail("ExoPlayer2 起播失败：" + e::class.simpleName + " " + (e.message ?: "").take(160)) } catch (_: Throwable) { }
        // 0.4.35：链接类错误（VerifyError / NoSuchMethodError…）= 本机这套盒子内核用不了，本次运行不再试，后面直接 libVLC。
        if (com.linas.zxys.platform.NativeKernelProbe.isLinkageFailure(e)) {
            try { com.linas.zxys.platform.NativePlayers.disable("盒子内核 ExoPlayer2 在本机加载失败（${e::class.simpleName}），本次改用 libVLC") } catch (_: Throwable) { }
        }
        _state.value = PlayState.Error
        _events.tryEmit(PlayerEvent.Error("ExoPlayer2 起播失败：" + (e.message ?: e::class.simpleName ?: "")))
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
    override fun seekTo(positionMs: Long) { cueToken++; player?.seekTo(positionMs.coerceAtLeast(0L)) }
    override fun seekBy(deltaMs: Long) {
        val p = player ?: return
        val d = durationMs
        val t = (p.currentPosition + deltaMs).coerceAtLeast(0L)
        p.seekTo(if (d > 0) t.coerceAtMost(d - 1000).coerceAtLeast(0L) else t)
    }
    override fun setSpeed(speed: Float) { player?.setPlaybackParameters(PlaybackParameters(speed.coerceIn(0.25f, 4f))) }

    override fun stop() {
        pending = null
        startJob?.cancel()
        watchdog.stop()
        player?.stop()
        player?.clearMediaItems()
        _tracks.value = emptyList()
        trackIndexById = emptyMap()
        started = false
        _state.value = PlayState.Idle
    }

    override fun release() {
        loudness.release()
        stop()
        host?.detach()
        host = null
        player?.removeListener(listener)
        player?.removeVideoListener(videoListener)
        player?.removeTextOutput(textOutput)
        player?.release()
        player = null
        scope.cancel()
    }
}

private const val MAX_RECONNECT = 4

/** 分片/列表加载重试（同 Media3 路径 RetryPolicy 口径）：点播 8 次、直播 12 次，403/404/410 不重试。 */
internal class Exo2RetryPolicy(private val live: Boolean) : DefaultLoadErrorHandlingPolicy(if (live) 12 else 8) {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val base = super.getRetryDelayMsFor(loadErrorInfo)
        if (base == C.TIME_UNSET) return base
        val e = loadErrorInfo.exception
        if (e is HttpDataSource.InvalidResponseCodeException && e.responseCode in setOf(403, 404, 410)) return C.TIME_UNSET
        return minOf(700L * loadErrorInfo.errorCount, 4_000L)
    }

    override fun getMinimumLoadableRetryCount(dataType: Int): Int = if (live) 12 else 8
}

/**
 * ExoPlayer2 的 OkHttp 数据源（2.13 的 extension-okhttp 编译期绑 okhttp3，老版本不引，自己写最小实现）：
 * 全部请求头 + UA、Range、重定向由 OkHttp 跟、https 走 TlsTrust 补根。非 2xx 抛 InvalidResponseCodeException，
 * 让上面的重试策略认得出 403/404/410。
 */
internal class Exo2OkHttpDataSourceFactory(
    private val headers: Map<String, String>,
    private val ua: String?,
    private val transferListener: TransferListener? = null
) : DataSource.Factory {
    override fun createDataSource(): DataSource = Exo2OkHttpDataSource(headers, ua, transferListener)

    companion object {
        val client: OkHttpClient by lazy {
            val b = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .followRedirects(true)
                .followSslRedirects(true)
            val sf = TlsTrust.socketFactory()
            val tm = TlsTrust.trustManager()
            if (sf != null && tm != null) b.sslSocketFactory(sf, tm)
            b.build()
        }
    }
}

internal class Exo2OkHttpDataSource(
    private val headers: Map<String, String>,
    private val ua: String?,
    private val transferListener: TransferListener? = null
) : DataSource {
    private var response: Response? = null
    private var stream: InputStream? = null
    private var openedUri: Uri? = null
    private var remaining: Long = C.LENGTH_UNSET.toLong()
    private var extraListener: TransferListener? = null
    private var openSpec: DataSpec? = null

    override fun addTransferListener(transferListener: TransferListener) { extraListener = transferListener }

    override fun open(dataSpec: DataSpec): Long {
        val rb = Request.Builder().url(dataSpec.uri.toString())
        headers.forEach { (k, v) -> rb.header(k, v) }
        dataSpec.httpRequestHeaders.forEach { (k, v) -> rb.header(k, v) }
        if (!ua.isNullOrBlank() && headers.keys.none { it.equals("User-Agent", true) }) rb.header("User-Agent", ua)
        if (dataSpec.position > 0 || dataSpec.length != C.LENGTH_UNSET.toLong()) {
            val end = if (dataSpec.length != C.LENGTH_UNSET.toLong()) (dataSpec.position + dataSpec.length - 1).toString() else ""
            rb.header("Range", "bytes=${dataSpec.position}-$end")
        }
        val resp = Exo2OkHttpDataSourceFactory.client.newCall(rb.build()).execute()
        response = resp
        openedUri = Uri.parse(resp.request.url.toString())
        if (!resp.isSuccessful) {
            val code = resp.code
            val msg = resp.message
            closeQuietly()
            throw HttpDataSource.InvalidResponseCodeException(code, msg, emptyMap(), dataSpec, ByteArray(0))
        }
        val body = resp.body ?: throw IOException("空响应体")
        stream = body.byteStream()
        val contentLength = body.contentLength()
        remaining = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            contentLength >= 0 -> contentLength
            else -> C.LENGTH_UNSET.toLong()
        }
        openSpec = dataSpec
        try { transferListener?.onTransferStart(this, dataSpec, true) } catch (_: Throwable) { }
        try { extraListener?.onTransferStart(this, dataSpec, true) } catch (_: Throwable) { }
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val toRead = if (remaining == C.LENGTH_UNSET.toLong()) length else minOf(length.toLong(), remaining).toInt()
        val read = stream?.read(buffer, offset, toRead) ?: C.RESULT_END_OF_INPUT
        if (read > 0) {
            if (remaining != C.LENGTH_UNSET.toLong()) remaining -= read
            val spec = openSpec
            if (spec != null) {
                try { transferListener?.onBytesTransferred(this, spec, true, read) } catch (_: Throwable) { }
                try { extraListener?.onBytesTransferred(this, spec, true, read) } catch (_: Throwable) { }
            }
        }
        return read
    }

    override fun getUri(): Uri? = openedUri

    override fun close() = closeQuietly()

    private fun closeQuietly() {
        val spec = openSpec
        if (spec != null) {
            try { transferListener?.onTransferEnd(this, spec, true) } catch (_: Throwable) { }
            try { extraListener?.onTransferEnd(this, spec, true) } catch (_: Throwable) { }
            openSpec = null
        }
        try { stream?.close() } catch (_: Throwable) { }
        try { response?.close() } catch (_: Throwable) { }
        stream = null
        response = null
        openedUri = null
        remaining = C.LENGTH_UNSET.toLong()
    }
}

/**
 * 0.4.35 固定估值测速器（替 DefaultBandwidthMeter，魔盒旧 Guava 上 Verifier rejected）。
 * 选轨已是固定选轨（[BoxTrackSelector]），不需要实时测速；只用 java 基础类，零 Guava。
 */
internal class BoxFixedBandwidthMeter(initialBps: Long) : BandwidthMeter {
    private val estimate: Long = initialBps.coerceAtLeast(100_000L)
    override fun getBitrateEstimate(): Long = estimate
    override fun getTransferListener(): TransferListener? = null
    override fun addEventListener(handler: android.os.Handler, eventListener: BandwidthMeter.EventListener) {}
    override fun removeEventListener(eventListener: BandwidthMeter.EventListener) {}
}

/**
 * 0.4.35 全参 Builder 要一个 MediaSourceFactory；本内核一律 setMediaSource 自己建源，从不 setMediaItem，
 * 所以给个空壳，免得 DefaultMediaSourceFactory（反射找 DASH/SS/HLS 工厂、牵出 DefaultDataSourceFactory）被初始化。
 */
internal object BoxNoMediaSourceFactory : MediaSourceFactory {
    override fun setDrmSessionManagerProvider(drmSessionManagerProvider: DrmSessionManagerProvider?): MediaSourceFactory = this
    override fun setDrmSessionManager(drmSessionManager: DrmSessionManager?): MediaSourceFactory = this
    override fun setDrmHttpDataSourceFactory(drmHttpDataSourceFactory: HttpDataSource.Factory?): MediaSourceFactory = this
    override fun setDrmUserAgent(userAgent: String?): MediaSourceFactory = this
    override fun setLoadErrorHandlingPolicy(loadErrorHandlingPolicy: LoadErrorHandlingPolicy?): MediaSourceFactory = this
    override fun getSupportedTypes(): IntArray = IntArray(0)
    override fun createMediaSource(mediaItem: MediaItem): MediaSource =
        throw UnsupportedOperationException("ExoPlayer2 盒子内核只用 setMediaSource")
}

/**
 * 0.4.35 数据源路由（替 DefaultDataSourceFactory / DefaultDataSource）：http(s) 走 OkHttp；
 * file 或无协议（本地列表 iqiyi_*.m3u8 / adfree_*.m3u8）走 FileDataSource；content 走 ContentDataSource；
 * 其它协议报 IOException（外层换 libVLC，同旧 DefaultDataSource 遇不认协议报错）。
 */
internal class BoxDataSourceFactory(
    private val ctx: Context,
    private val http: DataSource.Factory
) : DataSource.Factory {
    override fun createDataSource(): DataSource = BoxRoutingDataSource(ctx, http)
}

internal class BoxRoutingDataSource(
    private val ctx: Context,
    private val http: DataSource.Factory
) : DataSource {
    private val listeners = ArrayList<TransferListener>()
    private var delegate: DataSource? = null

    override fun addTransferListener(transferListener: TransferListener) {
        listeners.add(transferListener)
        delegate?.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val d: DataSource = when (routeOf(dataSpec.uri.scheme)) {
            Route.HTTP -> http.createDataSource()
            Route.FILE -> FileDataSource()
            Route.CONTENT -> ContentDataSource(ctx)
            Route.UNSUPPORTED -> throw IOException("ExoPlayer2 盒子内核不认这个协议：" + (dataSpec.uri.scheme ?: ""))
        }
        for (l in listeners) d.addTransferListener(l)
        delegate = d
        return d.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        delegate?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT

    override fun getUri(): Uri? = delegate?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = delegate?.responseHeaders ?: emptyMap()

    override fun close() {
        val d = delegate
        delegate = null
        d?.close()
    }

    enum class Route { HTTP, FILE, CONTENT, UNSUPPORTED }

    companion object {
        fun routeOf(scheme: String?): Route {
            val s = scheme?.lowercase()
            return when {
                s == null || s.isEmpty() || s == "file" -> Route.FILE
                s == "http" || s == "https" -> Route.HTTP
                s == "content" -> Route.CONTENT
                else -> Route.UNSUPPORTED
            }
        }
    }
}

/**
 * 0.4.35 固定选轨（替 DefaultTrackSelector + AdaptiveTrackSelection；那两个连同 TrackSelectionParameters
 * 大量用 Guava Ordering/ComparisonChain/MultimapBuilder）。只用 MappingTrackSelector + FixedTrackSelection（零 Guava）。
 * - 画面：所有轨里挑解码器自认能播（FORMAT_HANDLED）且不超 [maxW]×[maxH] 的最大一档（同分取码率高）；
 *   都超尺寸就取能播的最小一档（同旧 setExceedVideoConstraintsIfNecessary(true)）；都播不了就不选
 *   （同旧 setExceedRendererCapabilitiesIfNecessary(false)）。不做码率自适应（盒子稳定优先）。
 * - 音轨：手动选的优先；否则带 default 标记的；否则第一条能播的。
 * - 字幕：手动选的优先；用户关了就不选；否则 default/forced 标记的（外挂字幕带 default，照旧会显示）。
 * - 其它渲染器（元数据等）不选。
 */
internal class BoxTrackSelector(private val maxW: Int, private val maxH: Int) : MappingTrackSelector() {
    private class Override(val groups: TrackGroupArray, val group: Int, val track: Int)

    private val lock = Any()
    private val overrides = HashMap<Int, Override>()
    private val disabled = HashSet<Int>()

    fun setOverride(renderer: Int, groups: TrackGroupArray, group: Int, track: Int) {
        synchronized(lock) {
            disabled.remove(renderer)
            overrides[renderer] = Override(groups, group, track)
        }
        invalidate()
    }

    fun clearOverride(renderer: Int) {
        synchronized(lock) { overrides.remove(renderer) }
        invalidate()
    }

    fun setRendererDisabled(renderer: Int, off: Boolean) {
        synchronized(lock) {
            if (off) { disabled.add(renderer); overrides.remove(renderer) } else disabled.remove(renderer)
        }
        invalidate()
    }

    override fun selectTracks(
        mappedTrackInfo: MappedTrackInfo,
        rendererFormatSupports: Array<Array<IntArray>>,
        rendererMixedMimeTypeAdaptationSupport: IntArray,
        mediaPeriodId: MediaSource.MediaPeriodId,
        timeline: Timeline
    ): APair<Array<RendererConfiguration>, Array<ExoTrackSelection>> {
        val n = mappedTrackInfo.rendererCount
        val configs = arrayOfNulls<RendererConfiguration>(n)
        val selections = arrayOfNulls<ExoTrackSelection>(n)
        val (ov, off) = synchronized(lock) { HashMap(overrides) to HashSet(disabled) }
        for (r in 0 until n) {
            val type = mappedTrackInfo.getRendererType(r)
            val groups = mappedTrackInfo.getTrackGroups(r)
            val supports = rendererFormatSupports[r]
            val pick: IntArray? = if (r in off) null else {
                val o = ov[r]
                if (o != null && o.groups == groups && o.group < groups.length && o.track < groups.get(o.group).length) {
                    intArrayOf(o.group, o.track)
                } else when (type) {
                    C.TRACK_TYPE_VIDEO -> pickVideo(groups, supports, maxW, maxH)
                    C.TRACK_TYPE_AUDIO -> pickFlagged(groups, supports, C.SELECTION_FLAG_DEFAULT, fallbackFirst = true)
                    C.TRACK_TYPE_TEXT -> pickFlagged(groups, supports, C.SELECTION_FLAG_DEFAULT or C.SELECTION_FLAG_FORCED, fallbackFirst = false)
                    else -> null
                }
            }
            if (pick != null) selections[r] = FixedTrackSelection(groups.get(pick[0]), pick[1])
            val noneType = type == C.TRACK_TYPE_NONE
            configs[r] = if (r !in off && (noneType || selections[r] != null)) RendererConfiguration.DEFAULT else null
        }
        // 2.13 的 @NullableType 在 Kotlin 里显示成非空元素，实际允许 null（null = 该渲染器不启用 / 不选轨）
        @Suppress("UNCHECKED_CAST")
        return APair.create(configs as Array<RendererConfiguration>, selections as Array<ExoTrackSelection>)
    }

    companion object {
        /** RendererCapabilities.FORMAT_SUPPORT_MASK = 7，FORMAT_HANDLED = 4（2.13.3 常量，单测核对）。 */
        fun handled(support: Int): Boolean =
            (support and RendererCapabilities.FORMAT_SUPPORT_MASK) == RendererCapabilities.FORMAT_HANDLED

        /** 返回 [组, 轨]；纯计算，单测覆盖。 */
        internal fun pickVideoIndex(
            formats: List<List<Triple<Int, Int, Int>>>, // 每组每轨 (宽, 高, 码率)，未知为 -1
            handled: List<List<Boolean>>,
            maxW: Int,
            maxH: Int
        ): IntArray? {
            var best: IntArray? = null
            var bestPx = -1L; var bestBr = -1
            var small: IntArray? = null
            var smallPx = Long.MAX_VALUE
            for (g in formats.indices) for (t in formats[g].indices) {
                if (!handled[g][t]) continue
                val (w, h, br) = formats[g][t]
                val px = if (w > 0 && h > 0) w.toLong() * h else 0L
                val fits = (w <= 0 || w <= maxW) && (h <= 0 || h <= maxH)
                if (fits) {
                    if (px > bestPx || (px == bestPx && br > bestBr)) { best = intArrayOf(g, t); bestPx = px; bestBr = br }
                } else if (px < smallPx) { small = intArrayOf(g, t); smallPx = px }
            }
            return best ?: small
        }

        fun pickVideo(groups: TrackGroupArray, supports: Array<IntArray>, maxW: Int, maxH: Int): IntArray? {
            val formats = ArrayList<List<Triple<Int, Int, Int>>>()
            val ok = ArrayList<List<Boolean>>()
            for (g in 0 until groups.length) {
                val group: TrackGroup = groups.get(g)
                formats.add((0 until group.length).map { val f = group.getFormat(it); Triple(f.width, f.height, f.bitrate) })
                ok.add((0 until group.length).map { handled(supports[g][it]) })
            }
            return pickVideoIndex(formats, ok, maxW, maxH)
        }

        fun pickFlagged(groups: TrackGroupArray, supports: Array<IntArray>, flags: Int, fallbackFirst: Boolean): IntArray? {
            var first: IntArray? = null
            for (g in 0 until groups.length) {
                val group = groups.get(g)
                for (t in 0 until group.length) {
                    if (!handled(supports[g][t])) continue
                    if (group.getFormat(t).selectionFlags and flags != 0) return intArrayOf(g, t)
                    if (first == null) first = intArrayOf(g, t)
                }
            }
            return if (fallbackFirst) first else null
        }
    }
}


/** ExoPlayer2 画面：SurfaceView + 纯文本字幕浮层，比例摆法同 ExoVideoLayout。 */
class Exo2VideoLayout(context: Context) : FrameLayout(context) {
    private val surface = SurfaceView(context)
    private val subtitle = TextView(context).apply {
        setTextColor(android.graphics.Color.WHITE)
        setShadowLayer(4f, 0f, 0f, android.graphics.Color.BLACK)
        gravity = android.view.Gravity.CENTER
        textSize = 18f
    }
    private var player: SimpleExoPlayer? = null
    private var vw = 0
    private var vh = 0
    private var par = 1f
    private var scale = VideoScale.Fit
    private var subtitleScale = 1f

    init {
        setBackgroundColor(android.graphics.Color.BLACK)
        addView(surface, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(
            subtitle,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, android.view.Gravity.BOTTOM).apply {
                bottomMargin = (24 * resources.displayMetrics.density).toInt()
            }
        )
    }

    fun showCues(cues: List<Cue>) {
        subtitle.text = cues.mapNotNull { it.text?.toString()?.takeIf { s -> s.isNotBlank() } }.joinToString("\n")
    }

    fun setSubtitleScale(scale: Float) {
        subtitleScale = scale.coerceIn(0.5f, 2.5f)
        subtitle.textSize = 18f * subtitleScale
    }

    fun attach(p: SimpleExoPlayer) {
        if (player === p) return
        player?.clearVideoSurfaceView(surface)
        player = p
        p.setVideoSurfaceView(surface)
        p.videoFormat?.let { if (it.width > 0) setVideoSize(it.width, it.height, it.pixelWidthHeightRatio) }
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
        super.onLayout(changed, left, top, right, bottom)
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
        subtitle.bringToFront()
    }
}
