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
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import com.linas.zxys.platform.ExternalSubtitle
import com.linas.zxys.platform.TrackInfo
import com.linas.zxys.platform.TrackKind
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.datasource.HttpDataSource
import com.linas.zxys.data.AbrPolicy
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
    // 0.4.15：协程里漏出的异常（含 Error）由护栏拦下 → 弹闪退日志、内核报错（外层换 libVLC），不再带走进程
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + com.linas.zxys.platform.PlayerCrashGuard.handler("ExoPlayer") { t -> failStart(t, reported = true) })
    private var player: ExoPlayer? = null
    private var host: ExoVideoLayout? = null
    private var pending: PlayRequest? = null
    private var startJob: Job? = null
    private var memJob: Job? = null
    @Volatile private var current: PlayRequest? = null
    private var triedHls = false
    private var curHttp: androidx.media3.datasource.DataSource.Factory? = null
    private var curHeaders: Map<String, String> = emptyMap()
    private val video = ExoVideoPolicy(this)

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
    // 本期：字幕/音轨面板
    private var selectorRef: DefaultTrackSelector? = null
    private var meterRef: DefaultBandwidthMeter? = null
    private val _tracks = MutableStateFlow<List<TrackInfo>>(emptyList())
    override val trackList: StateFlow<List<TrackInfo>> = _tracks
    override val supportsTrackSelection: Boolean = true
    private var trackIndexById: Map<String, Pair<androidx.media3.common.TrackGroup, Int>> = emptyMap()
    private var fontScaleNow = 1f
    private var externalSubsNow: List<ExternalSubtitle> = emptyList()
    // 0.4.24：字幕延迟（毫秒，正 = 延后显示；负 = 提前，时序受限见 onCues）+ 播放指标（仅落 CrashLog 足迹，不改播放行为）
    private var subtitleOffsetNow = 0L
    private val cueHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var cueToken = 0L
    private var metricsPlayWall = 0L
    private var metricsFirstFrameMs = -1L
    private var metricsBufferCount = 0
    private var metricsBufferStart = 0L
    private var metricsBufferTotal = 0L
    private var metricsLogged = false
    override val subtitleFontScale: Float get() = fontScaleNow

    private val watchdog = VodWatchdog(
        target = this,
        guard = PlaybackGuard,
        onAction = { act, msg -> _events.tryEmit(PlayerEvent.Guard(act.name, msg)) },
        onStartFailed = { msg -> _events.tryEmit(PlayerEvent.Guard("START_FAILED", msg)) }
    )

    internal fun emitGuard(action: String, msg: String) { _events.tryEmit(PlayerEvent.Guard(action, msg)) }

    /** 0.4.24：解码器丢帧数（读不到记 -1，不假装）。 */
    private fun droppedFrames(): Long = try { player?.videoDecoderCounters?.droppedBufferCount?.toLong() ?: -1L } catch (_: Throwable) { -1L }

    /** 0.4.24：本路播放指标一行落足迹（首帧 / 卡顿次数与时长 / 丢帧）；每路只记一次，停播、播完、播错、起播失败时结账。 */
    private fun logMetrics(reason: String) {
        if (metricsLogged || metricsPlayWall == 0L) return
        metricsLogged = true
        val bufTotal = metricsBufferTotal + if (metricsBufferStart > 0) SystemClock.elapsedRealtime() - metricsBufferStart else 0L
        try {
            com.linas.zxys.data.CrashLog.trail(
                "播放指标·$reason 首帧=" + (if (metricsFirstFrameMs >= 0) "${metricsFirstFrameMs}ms" else "未出") +
                    " 卡顿次数=$metricsBufferCount 卡顿时长=${bufTotal}ms 丢帧=" + droppedFrames()
            )
        } catch (_: Throwable) { }
    }

    override var switching: Boolean
        get() = watchdog.switching
        set(v) { watchdog.switching = v }

    private val loudness = AndroidLoudness()
    private val listener = object : Player.Listener {
        override fun onAudioSessionIdChanged(audioSessionId: Int) { loudness.apply(audioSessionId) }
        override fun onRenderedFirstFrame() {
            // 0.4.24：首帧耗时指标（play() 到第一帧上屏），只记第一次
            if (metricsFirstFrameMs < 0 && metricsPlayWall > 0) {
                metricsFirstFrameMs = SystemClock.elapsedRealtime() - metricsPlayWall
                try { com.linas.zxys.data.CrashLog.trail("播放指标·首帧 ${metricsFirstFrameMs}ms（" + (if (live) "直播" else "点播") + "）") } catch (_: Throwable) { }
            }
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
            // 0.4.24：卡顿指标——只数首帧之后的缓冲（起播前本来就在缓冲，不算卡顿）
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    if (metricsFirstFrameMs >= 0 && metricsBufferStart == 0L) {
                        metricsBufferCount++; metricsBufferStart = SystemClock.elapsedRealtime()
                    }
                    // 0.4.25：首帧后反复缓冲 → HDR 让位 SDR 档、再不行清掉轨道覆盖交回自适应降档
                    if (metricsFirstFrameMs >= 0) player?.let { video.onBuffering(it) }
                }
                Player.STATE_READY -> if (metricsBufferStart > 0) {
                    metricsBufferTotal += SystemClock.elapsedRealtime() - metricsBufferStart; metricsBufferStart = 0L
                }
                Player.STATE_ENDED -> logMetrics("播完")
            }
            if (playbackState == Player.STATE_ENDED) {
                _state.value = PlayState.Ended
                _events.tryEmit(PlayerEvent.Ended)
            }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            host?.setVideoSize(videoSize.width, videoSize.height, videoSize.pixelWidthHeightRatio)
            player?.let { video.onVideoFormat(it, host) }
        }

        override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
            val p = player ?: return
            video.applyHdrPolicy(p, tracks)
            video.onVideoFormat(p, host)
            publishTracks(tracks)
        }

        override fun onCues(cueGroup: CueGroup) {
            // 0.4.24 字幕延迟：正数（延后）把每一批字幕（含空批＝上一条结束）同等推迟，顺序不变；
            // 负数（提前）要预知下一条、字幕到时才知道，做不到，退回立即显示并在界面如实说明，不假装提前。
            val off = subtitleOffsetNow
            if (off <= 0L) {
                cueToken++
                host?.showCues(cueGroup.cues)
                return
            }
            val token = ++cueToken
            val snapshot = cueGroup.cues.toList()
            cueHandler.postDelayed({ if (token == cueToken) host?.showCues(snapshot) }, off)
        }

        override fun onPlayerError(error: PlaybackException) {
            val req = current
            // 地址没扩展名（php / 跳转）按普通文件解析不认 → 按 HLS 再试一次
            if (!triedHls && req != null && !started && hasCause<UnrecognizedInputFormatException>(error)) {
                triedHls = true
                prepare(req, current?.url ?: req.url, forceHls = true)
                return
            }
            // 0.4.10：播起来之后网断 / 直播掉出直播窗口 → 原地重连（同 VLC 的 --http-reconnect），
            // 不立刻报错让外层换内核 / 换线。60 秒内最多 [MAX_RECONNECT] 次，超过才报错。
            if (req != null && started && tryReconnect(error)) return
            logMetrics("播错")
            _state.value = PlayState.Error
            _events.tryEmit(PlayerEvent.Error("ExoPlayer ${error.errorCodeName}" + (error.cause?.message?.let { "：" + it.take(120) } ?: "")))
        }
    }

    /** 本期：把 ExoPlayer 轨道组摊成面板列表（音轨/字幕轨分开上报，id 带组内下标）。 */
    private fun publishTracks(tracks: androidx.media3.common.Tracks) {
        val list = mutableListOf<TrackInfo>()
        val map = HashMap<String, Pair<androidx.media3.common.TrackGroup, Int>>()
        for (g in tracks.groups) {
            val kind = when (g.type) {
                C.TRACK_TYPE_AUDIO -> TrackKind.Audio
                C.TRACK_TYPE_TEXT -> TrackKind.Text
                else -> continue
            }
            val group = g.mediaTrackGroup
            for (i in 0 until g.length) {
                val f = g.getTrackFormat(i)
                val label = listOfNotNull(
                    f.label?.takeIf { it.isNotBlank() },
                    f.language?.takeIf { it.isNotBlank() }
                ).joinToString(" · ").ifBlank { f.id ?: "轨道 ${i + 1}" }
                val id = "${kind.name}:$i:${f.id ?: i}"
                map[id] = group to i
                list.add(TrackInfo(id, kind, label, f.language ?: "", selected = g.isTrackSelected(i)))
            }
        }
        trackIndexById = map
        _tracks.value = list
    }

    override fun selectTrack(id: String?, kind: TrackKind) {
        val sel = selectorRef ?: return
        val type = if (kind == TrackKind.Audio) C.TRACK_TYPE_AUDIO else C.TRACK_TYPE_TEXT
        val b = sel.buildUponParameters()
        if (id == null) {
            if (kind == TrackKind.Text) b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            else b.clearOverridesOfType(C.TRACK_TYPE_AUDIO)
        } else {
            val (group, idx) = trackIndexById[id] ?: return
            b.setTrackTypeDisabled(type, false)
            b.clearOverridesOfType(type)
            b.addOverride(TrackSelectionOverride(group, listOf(idx)))
        }
        sel.setParameters(b)
    }

    override fun setSubtitleFontScale(scale: Float) {
        fontScaleNow = scale.coerceIn(0.5f, 2.5f)
        host?.setSubtitleScale(fontScaleNow)
    }

    /** 0.4.24：字幕延迟下发（毫秒，钳 ±3s）；作废还没显示的延后字幕，避免旧延迟窜到新设置上。 */
    override fun setSubtitleOffsetMs(ms: Long) {
        subtitleOffsetNow = ms.coerceIn(-3000L, 3000L)
        cueToken++
    }
    override val subtitleOffsetMs: Long get() = subtitleOffsetNow

    /** 本期：播放中换外挂字幕 —— 以当前进度重建媒体项（字幕轨随之上报，面板再选它）。 */
    override fun setExternalSubtitles(list: List<ExternalSubtitle>) {
        externalSubsNow = list
        val r = current ?: return
        val p = player ?: return
        if (p.currentMediaItem == null) return
        val pos = positionMs
        val wasPaused = userPausedFlag
        started = false
        try {
            prepare(r.copy(startMs = pos, externalSubtitles = list), r.url)
            p.playWhenReady = !wasPaused
        } catch (e: Throwable) { failStart(e) }
    }

    private val reconnectTimes = ArrayDeque<Long>()

    private fun tryReconnect(error: PlaybackException): Boolean {
        val p = player ?: return false
        val code = error.errorCode
        val behindLive = code == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW
        val network = code in 2000..2999 // IO_*：网络断开 / 超时 / HTTP 错误 / 读错
        val parsingLive = live && code in 3000..3999 // 直播流中途切片坏了：重拉列表
        if (!behindLive && !network && !parsingLive) return false
        val now = SystemClock.elapsedRealtime()
        while (reconnectTimes.isNotEmpty() && now - reconnectTimes.first() > 60_000) reconnectTimes.removeFirst()
        if (!behindLive && reconnectTimes.size >= MAX_RECONNECT) return false
        reconnectTimes.addLast(now)
        _events.tryEmit(PlayerEvent.Guard("RECONNECT", "网络不稳，正在重连…"))
        scope.launch {
            kotlinx.coroutines.delay(if (behindLive) 0L else 800L * reconnectTimes.size)
            val pp = player ?: return@launch
            if (pp !== p) return@launch
            if (live || behindLive) pp.seekToDefaultPosition()
            pp.prepare()
            pp.playWhenReady = !userPausedFlag
            activity = SystemClock.elapsedRealtime()
        }
        return true
    }

    private inline fun <reified T : Throwable> hasCause(e: Throwable): Boolean {
        var c: Throwable? = e
        var n = 0
        while (c != null && n < 8) { if (c is T) return true; c = c.cause; n++ }
        return false
    }

    private fun ensurePlayer(): ExoPlayer {
        player?.let { return it }
        // 0.4.10「卡 / 断」：0.4.9 点播只缓冲 15–50 s、直播 3–20 s，每次卡顿后 2 s 就续播（又马上卡）。
        // 对齐旧 VLC 档（点播 --network-caching=5000 + http-reconnect，直播 1000）且更宽：
        // 点播 30–120 s（低内存盒子 20–60 s），直播 8–30 s；起播 1.5 s，卡过之后攒够 4 s 再续，免得一卡一顿。
        val lowRam = try { (ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).isLowRamDevice } catch (_: Throwable) { false }
        val load = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                if (live) 8_000 else if (lowRam) 20_000 else 30_000,
                if (live) 30_000 else if (lowRam) 60_000 else 120_000,
                if (live) 500 else 1_000, // 2026-12-27 提速：起播缓冲调小，首帧更快（卡后攒够再续不变）
                if (live) 3_000 else 4_000
            )
            .build()
        // 0.4.19：解锁最高码率，改自适应（Lin 拍板）：按实测网速自动升降档，别锁最高硬拉导致卡。
        // 清晰度（Lin 2026-12-17「总感觉不够清晰」）：封顶按屏幕——4K 屏放开到 4K（以前一律封 1080p，
        // 4K 源在 4K 电视上也被压到 1080）；1080 屏照旧封 1080 保盒子硬解。
        // 0.4.25：慢源一抖就冻住转圈——初始带宽估算回保守值、低档起步，升档攒够缓冲（30 秒）才升、降档果断
        //（参数集中在 AbrPolicy）；HDR 只锁「档位组」不再锁死单轨，播中反复缓冲就让位 SDR（见 ExoVideoPolicy）。
        val maxW = if (com.linas.zxys.data.DisplayCaps.maxPixels > com.linas.zxys.data.DisplayCaps.CAP_1080P) 3840 else 1920
        val selector = DefaultTrackSelector(ctx, AdaptiveTrackSelection.Factory(
            AbrPolicy.MIN_DURATION_FOR_QUALITY_INCREASE_MS,
            AbrPolicy.MAX_DURATION_FOR_QUALITY_DECREASE_MS,
            AbrPolicy.MIN_DURATION_TO_RETAIN_AFTER_DISCARD_MS,
            AbrPolicy.BANDWIDTH_FRACTION)).apply {
            setParameters(
                buildUponParameters()
                    .setMaxVideoSize(maxW, if (maxW > 1920) 2176 else 1088)
                    .setExceedVideoConstraintsIfNecessary(true)
                    .setExceedRendererCapabilitiesIfNecessary(true)
            )
        }
        selectorRef = selector
        val meter = DefaultBandwidthMeter.Builder(ctx).setInitialBitrateEstimate(AbrPolicy.INITIAL_BITRATE_ESTIMATE_BPS).build()
        meterRef = meter
        // 硬解优先（MediaCodecSelector.DEFAULT 先列硬件解码器）；硬解初始化失败才退软解
        val renderers = DefaultRenderersFactory(ctx)
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
        val p = ExoPlayer.Builder(ctx, renderers)
            .setLoadControl(load)
            .setTrackSelector(selector)
            .setBandwidthMeter(meter)
            // 0.4.24：明确音频属性 + 让播放器自己处理音频焦点（来电/别的 App 抢声时暂停、恢复后续播，省得叠音）
            .setAudioAttributes(
                androidx.media3.common.AudioAttributes.Builder()
                    .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MOVIE)
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .build(),
                true
            )
            // 0.4.11：播放器加载时预缓存 / 下集预载让路（同一个 PriorityTaskManager，预取优先级更低）
            .setPriorityTaskManager(MediaCache.priority)
            .build()
        // 帧率：系统支持无缝切换刷新率时（安卓 11+ Surface.setFrameRate）按片源帧率切（ExoPlayer 默认就是这个策略，这里写明）
        p.videoChangeFrameRateStrategy = C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS
        p.addListener(listener)
        host?.attach(p)
        player = p
        return p
    }

    /** 0.4.11：OkHttp（全部请求头）+ 段落磁盘缓存（点播分片；列表 / 本地去广告列表 / 直播直连）。 */
    private fun dataSourceFactory(req: PlayRequest): androidx.media3.datasource.DataSource.Factory {
        val (headers, ua) = AndroidPrefetch.normalize(req.headers, req.ua, req.referer)
        val http = AndroidPrefetch.httpFactory(headers, ua)
        curHttp = http
        curHeaders = headers
        return MediaCache.playbackFactory(ctx, http, headers, live || !req.vod)
    }

    private fun prepare(req: PlayRequest, url: String, forceHls: Boolean = false) {
        com.linas.zxys.data.CrashLog.trail("ExoPlayer 起播（${if (live) "直播" else "点播"}${if (NativeLibGuard.nativeBridge) "，转译机" else ""}）· " + ZxysAndroid.memLine())
        val p = ensurePlayer()
        val low = url.substringBefore('?').lowercase()
        val subs = req.externalSubtitles.ifEmpty { externalSubsNow }
        val item = MediaItem.Builder().setUri(Uri.parse(url)).apply {
            if (subs.isNotEmpty()) {
                setSubtitleConfigurations(subs.map { sub ->
                    val low = sub.uri.substringBefore('?').lowercase()
                    val mime = when {
                        low.endsWith(".vtt") -> MimeTypes.TEXT_VTT
                        low.endsWith(".ass") || low.endsWith(".ssa") -> MimeTypes.TEXT_SSA
                        low.endsWith(".ttml") || low.endsWith(".xml") -> MimeTypes.APPLICATION_TTML
                        else -> MimeTypes.APPLICATION_SUBRIP
                    }
                    MediaItem.SubtitleConfiguration.Builder(Uri.parse(sub.uri))
                        .setMimeType(mime).setId("zxys-ext").setLabel(sub.name.ifBlank { "外挂字幕" })
                        .setLanguage(sub.language).setSelectionFlags(1).build()
                })
            }
            when {
                forceHls || low.endsWith(".m3u8") || low.contains(".m3u8") -> setMimeType(MimeTypes.APPLICATION_M3U8)
                low.endsWith(".mpd") -> setMimeType(MimeTypes.APPLICATION_MPD)
            }
        }.build()
        val source = DefaultMediaSourceFactory(dataSourceFactory(req))
            .setLoadErrorHandlingPolicy(RetryPolicy(live))
            .createMediaSource(item)
        video.reset(p)
        p.setMediaSource(source, if (req.startMs > 0) req.startMs else C.TIME_UNSET)
        p.playbackParameters = PlaybackParameters(req.speed.coerceIn(0.25f, 4f))
        p.playWhenReady = true
        p.prepare()
        playWall = SystemClock.elapsedRealtime()
        activity = playWall
    }

    private var aheadJob: Job? = null
    @Volatile private var aheadFuture: java.util.concurrent.Future<*>? = null
    private val aheadDone = HashSet<String>()
    private var aheadFor: String? = null

    /**
     * 0.4.11 预缓存：播放器缓冲健康（≥20 秒）且此刻没在加载时，把缓冲之后、窗口以内（10 分钟；低内存盒子 3 分钟、转译机 2 分钟，
     * 且不超过缓存上限的 1/3）的分片按顺序写进磁盘缓存。一次最多 3 片，在低优先级单线程里跑；播放器一开始加载，
     * 预取上游就被 PriorityTaskManager 拦下让路。之后播放器读这些分片直接从磁盘拿，网络抖一下也不卡。
     */
    private fun readAhead(p: ExoPlayer) {
        val req = current ?: return
        val http = curHttp ?: return
        if (MediaCache.get() == null) return
        if (aheadFuture?.isDone == false) return
        if (p.playbackState != Player.STATE_READY || p.isLoading) return
        val pos = p.currentPosition
        val buf = p.bufferedPosition
        if (buf - pos < 20_000L) return
        val m = p.currentManifest as? androidx.media3.exoplayer.hls.HlsManifest ?: return
        val pl = m.mediaPlaylist
        if (!pl.hasEndTag) return
        if (aheadFor != req.url) { aheadFor = req.url; aheadDone.clear() }
        val bitrate = (p.videoFormat?.bitrate?.takeIf { it > 0 } ?: 4_000_000).toLong()
        val byCap = MediaCache.capBytes / 3 * 8 * 1000 / bitrate
        val windowMs = minOf(
            when { NativeLibGuard.nativeBridge -> 120_000L; MediaCache.lowRam -> 180_000L; else -> 600_000L },
            byCap
        )
        val todo = pl.segments.asSequence()
            .filter { val st = it.relativeStartTimeUs / 1000; st + it.durationUs / 1000 > buf && st < pos + windowMs }
            .map { seg -> Triple(androidx.media3.common.util.UriUtil.resolve(pl.baseUri, seg.url), seg.byteRangeOffset, seg.byteRangeLength) }
            .filter { it.first.startsWith("http") && (it.first + "@" + it.second) !in aheadDone }
            .take(3).toList()
        if (todo.isEmpty()) return
        val headers = curHeaders
        val myUrl = req.url
        aheadFuture = MediaCache.prefetchExecutor.submit {
            for ((u, off, len) in todo) {
                if (Thread.currentThread().isInterrupted || current?.url != myUrl) return@submit
                val r = MediaCache.cacheBlocking(http, headers, u, off, len, { Thread.currentThread().isInterrupted || current?.url != myUrl })
                if (r < 0 && Thread.currentThread().isInterrupted) return@submit
                scope.launch { aheadDone.add("$u@$off") }
            }
        }
    }

    // ---- WatchdogTarget / 读数 ----
    override val positionMs: Long get() = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
    override val durationMs: Long get() = player?.duration?.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L
    /** 0.4.11：真实缓冲位置（进度条缓冲轨）。 */
    override val bufferedMs: Long get() = player?.let { p -> if (p.duration == C.TIME_UNSET) -1L else p.bufferedPosition.coerceAtLeast(0L) } ?: -1L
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
            ExoVideoPolicy.refreshDisplayCaps(h)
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
        // 0.4.24：新一路指标清零（TTFF 从这次 play() 起算）
        metricsPlayWall = SystemClock.elapsedRealtime()
        metricsFirstFrameMs = -1L; metricsBufferCount = 0; metricsBufferStart = 0L; metricsBufferTotal = 0L; metricsLogged = false
        host?.setSubtitleScale(fontScaleNow)
        if (request.vod && !request.audioOnly) {
            if (request.newEpisode) PlaybackGuard.onNewEpisode()
            watchdog.markStart()
            watchdog.start(scope)
        } else watchdog.stop()
        memJob?.cancel()
        memJob = scope.launch {
            // 0.4.10：播放中每 30 秒记一行内存足迹（只留最近 20 行），原生崩溃 / 被杀后下次启动能看到走势
            while (true) { kotlinx.coroutines.delay(30_000); com.linas.zxys.data.CrashLog.trail("播放中 · " + ZxysAndroid.memLine()) }
        }
        aheadJob?.cancel()
        if (request.vod && !live && !request.audioOnly) aheadJob = scope.launch {
            // 0.4.11：每 2 秒看一次——预缓存（读到播放器缓冲之后的分片进磁盘）+ HDR 掉帧检测
            while (true) {
                kotlinx.coroutines.delay(2_000)
                val p = player ?: continue
                video.checkDrops(p, host)
                video.checkBandwidth(p, host, meterRef?.bitrateEstimate ?: 0L)
                readAhead(p)
            }
        }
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
                // 0.4.15：以前只接 Exception，NoSuchMethodError 等 Error 直接打崩进程（天猫魔盒 YunOS 旧 Guava）
                failStart(e)
            }
        }
    }

    /** 0.4.15：起播失败（含链接类错误）→ 报错让外层换 libVLC；链接类错误 = 本机 Media3 用不了，本次运行停用系统原生内核。 */
    private fun failStart(e: Throwable, reported: Boolean = false) {
        logMetrics("起播失败")
        try { com.linas.zxys.data.CrashLog.trail("ExoPlayer 起播失败：" + e::class.simpleName + " " + (e.message ?: "").take(160)) } catch (_: Throwable) { }
        if (com.linas.zxys.platform.NativeKernelProbe.isLinkageFailure(e)) {
            // 弹「闪退日志」窗（护栏已拦下，没闪退），同时外层换 libVLC 继续播
            if (!reported) com.linas.zxys.platform.PlayerCrashGuard.report(e, "ExoPlayer 起播")
            com.linas.zxys.platform.NativePlayers.disable("系统原生内核在本机加载失败（${e::class.simpleName}），本次改用 libVLC")
            runCatching { player?.release() }
            player = null
        }
        _state.value = PlayState.Error
        _events.tryEmit(PlayerEvent.Error("起播失败：" + (e.message ?: e::class.simpleName ?: "")))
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
    override fun seekTo(positionMs: Long) { video.markSeek(); cueToken++; player?.seekTo(positionMs.coerceAtLeast(0L)) }
    override fun seekBy(deltaMs: Long) {
        val p = player ?: return
        val d = durationMs
        val t = (p.currentPosition + deltaMs).coerceAtLeast(0L)
        p.seekTo(if (d > 0) t.coerceAtMost(d - 1000).coerceAtLeast(0L) else t)
    }
    override fun setSpeed(speed: Float) { player?.playbackParameters = PlaybackParameters(speed.coerceIn(0.25f, 4f)) }

    override fun stop() {
        logMetrics("停止")
        memJob?.cancel()
        aheadJob?.cancel()
        aheadFuture?.cancel(true)
        aheadFuture = null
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
        video.restoreWindow(host)
        host?.detach()
        host = null
        player?.removeListener(listener)
        player?.release()
        player = null
        scope.cancel()
    }
}

/**
 * 0.4.10：分片 / 列表加载重试。ExoPlayer 默认每个分片只重试 3 次（间隔 1、2、3 s），一次 WiFi 抖动或 CDN 偶发 5xx
 * 就报错 → 外层换内核 / 换线（用户看到「卡 / 断」）。改成点播 8 次、直播 12 次，间隔 0.7 s 递增、最长 4 s；
 * 明确不会好的（403/404/410、解析错）照默认策略不重试。
 */
@OptIn(UnstableApi::class)
internal class RetryPolicy(private val live: Boolean) : DefaultLoadErrorHandlingPolicy(if (live) 3 else 8) { // 直播重试降3次，外层换线决策别叠着耗
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val base = super.getRetryDelayMsFor(loadErrorInfo)
        if (base == C.TIME_UNSET) return base
        val e = loadErrorInfo.exception
        if (e is HttpDataSource.InvalidResponseCodeException && e.responseCode in setOf(403, 404, 410)) return C.TIME_UNSET
        return minOf(700L * loadErrorInfo.errorCount, if (live) 1_000L else 4_000L)
    }

    override fun getMinimumLoadableRetryCount(dataType: Int): Int = if (live) 3 else 8
}

private const val MAX_RECONNECT = 4

/**
 * ExoPlayer 的画面：FrameLayout 里放一个 SurfaceView（电视上比 TextureView 省电、走硬件合成），
 * 按「画面」比例在 onLayout 里摆位置：适应 / 填充（拉满）/ 16:9 / 4:3 / 原始（1:1 像素居中）。
 */
@OptIn(UnstableApi::class)
class ExoVideoLayout(context: Context) : FrameLayout(context) {
    private val surface = SurfaceView(context)
    // 0.4.15：字幕浮层建不出来（老系统/组件冲突）就不要字幕浮层，不能让整个播放画面跟着崩
    private val subtitleView: androidx.media3.ui.SubtitleView? = try { androidx.media3.ui.SubtitleView(context) } catch (_: Throwable) { null }
    private var player: ExoPlayer? = null
    private var vw = 0
    private var vh = 0
    private var par = 1f
    private var scale = VideoScale.Fit

    init {
        setBackgroundColor(android.graphics.Color.BLACK)
        addView(surface, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        // 本期：SubtitleView 浮层（SurfaceView 本身不画字幕；字号缩放走 setFractionalTextSize）
        subtitleView?.let { sv ->
            addView(sv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            runCatching { sv.setApplyEmbeddedStyles(true) }
        }
    }

    fun showCues(cues: List<Cue>) { runCatching { subtitleView?.setCues(cues) } }
    fun setSubtitleScale(scale: Float) {
        subtitleView?.setFractionalTextSize(androidx.media3.ui.SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * scale.coerceIn(0.5f, 2.5f))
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
