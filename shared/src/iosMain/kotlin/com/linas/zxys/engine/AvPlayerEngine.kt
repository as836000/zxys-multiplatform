package com.linas.zxys.engine

import com.linas.zxys.data.AdFilter
import com.linas.zxys.data.PlaybackGuard
import com.linas.zxys.data.VodWatchdog
import com.linas.zxys.data.WatchdogTarget
import com.linas.zxys.data.nowMs
import com.linas.zxys.platform.PlayRequest
import com.linas.zxys.platform.PlayState
import com.linas.zxys.platform.PlayerEngine
import com.linas.zxys.platform.PlayerEvent
import com.linas.zxys.platform.VideoScale
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.readValue
import kotlinx.cinterop.useContents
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
import platform.AVFoundation.*
import platform.CoreMedia.*
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.QuartzCore.CATransaction
import platform.UIKit.UIColor
import platform.UIKit.UIScreen
import platform.UIKit.UIView

/**
 * 0.4.9：iOS 默认内核 = 系统原生 AVPlayer（AVPlayerLayer 挂在 UIKit 视图里，经 UIKitView 进 Compose；
 * 0.4.7 的横屏修正照旧：UIKitView 外面还原真实屏幕密度，见 PlayerSurface.ios.kt）。
 * 请求头走 AVURLAssetHTTPHeaderFieldsKey（UA / Referer / 源给的其他头，分片同一套）；点播起播前去广告（AdFilter 本地列表）。
 * 出错 / 超时没画面由外层 SwitchingPlayerEngine 换 MPV 备用内核。AVPlayer 不认 FLV / RTMP 等，这些会自动走 MPV。
 */
@OptIn(ExperimentalForeignApi::class)
class AvPlayerEngine(private val live: Boolean) : PlayerEngine, WatchdogTarget {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val host = AvHostView()
    private var player: AVPlayer? = null
    private var item: AVPlayerItem? = null
    private var observers = mutableListOf<Any>()
    private var pollJob: Job? = null
    private var startJob: Job? = null
    private var current: PlayRequest? = null
    private var playUrl = ""

    override val name: String = "AVPlayer（iOS 系统原生）"
    private val _state = MutableStateFlow(PlayState.Idle)
    override val state: StateFlow<PlayState> = _state
    private val _events = MutableSharedFlow<PlayerEvent>(extraBufferCapacity = 32)
    override val events: SharedFlow<PlayerEvent> = _events

    private var started = false
    private var userPausedFlag = false
    private var activity = 0L
    private var playWall = 0L
    private var startMs = 0L
    private var speed = 1f
    private var ended = false
    private var failedMsg: String? = null
    private var reported = false
    private var lastPos = -1L
    private var seeked = false

    private val watchdog = VodWatchdog(
        target = this,
        guard = PlaybackGuard,
        onAction = { act, msg -> _events.tryEmit(PlayerEvent.Guard(act.name, msg)) },
        onStartFailed = { msg -> _events.tryEmit(PlayerEvent.Guard("START_FAILED", msg)) }
    )

    override var switching: Boolean
        get() = watchdog.switching
        set(v) { watchdog.switching = v }

    /** 画面视图（PlayerSurface 里用 UIKitView 挂上）。 */
    fun view(): UIView = host

    private fun seconds(ms: Long) = CMTimeMakeWithSeconds(ms / 1000.0, 600)

    // ---- 读数 ----
    override val positionMs: Long get() {
        val p = player ?: return 0L
        val s = CMTimeGetSeconds(p.currentTime())
        return if (s.isFinite() && s > 0) (s * 1000).toLong() else 0L
    }
    override val durationMs: Long get() {
        val it = item ?: return 0L
        val s = CMTimeGetSeconds(it.duration)
        return if (s.isFinite() && s > 0) (s * 1000).toLong() else 0L
    }
    /** 0.4.11：真实缓冲位置（loadedTimeRanges 里包含当前进度的那一段的结尾）。 */
    override val bufferedMs: Long get() {
        val it = item ?: return -1L
        if (durationMs <= 0L) return -1L
        val pos = positionMs / 1000.0
        var best = -1.0
        try {
            it.loadedTimeRanges.forEach { v ->
                (v as? platform.Foundation.NSValue)?.CMTimeRangeValue?.useContents {
                    val st = CMTimeGetSeconds(start.readValue())
                    val en = st + CMTimeGetSeconds(duration.readValue())
                    if (st.isFinite() && en.isFinite() && st <= pos + 0.5 && en >= pos && en > best) best = en
                }
            }
        } catch (_: Throwable) { }
        return if (best >= 0) (best * 1000).toLong() else -1L
    }
    override val isBuffering: Boolean get() = player?.timeControlStatus == AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate
    override val isPlaying: Boolean get() = player?.timeControlStatus == AVPlayerTimeControlStatusPlaying
    override val hasStarted: Boolean get() = started
    override val userPaused: Boolean get() = userPausedFlag
    override val lastActivityMs: Long get() = activity
    override val playCalledWallMs: Long get() = playWall
    override val lastStartMs: Long get() = startMs
    override fun displayedFrames(): Int = -1
    override fun looksStalled(): Boolean = watchdog.looksStalled()
    override fun nudge() { player?.pause(); player?.playImmediatelyAtRate(speed) }
    override fun reopenAtCurrent(keepPosition: Boolean): Boolean {
        val r = current ?: return false
        openUrl(r, playUrl, if (keepPosition) positionMs else r.startMs)
        return true
    }
    override fun setVideoScale(scale: VideoScale) { host.scale = scale; host.setNeedsLayout() }

    override fun attachSurface(surface: Any?) {}
    override fun open(url: String, headers: Map<String, String>) = play(PlayRequest(url, headers))

    override fun play(request: PlayRequest) {
        startJob?.cancel()
        _state.value = PlayState.Loading
        current = request
        userPausedFlag = false
        startMs = request.startMs
        speed = request.speed
        if (request.vod && !request.audioOnly) {
            if (request.newEpisode) PlaybackGuard.onNewEpisode()
            watchdog.markStart()
            watchdog.start(scope)
        } else watchdog.stop()
        startJob = scope.launch {
            val ua = request.ua.ifBlank { request.headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value ?: "" }
            val ref = request.referer.ifBlank { request.headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value ?: "" }
            // 音乐（audioOnly）不去广告：歌曲地址过 AdFilter 只会白等一轮预取
            val url = if (request.vod && !request.audioOnly && request.adFilter) AdFilter.prepare(request.url, ua, ref) else request.url
            playUrl = url
            openUrl(request, url, request.startMs)
        }
    }

    private fun closeItem() {
        pollJob?.cancel()
        val nc = NSNotificationCenter.defaultCenter
        observers.forEach { nc.removeObserver(it) }
        observers.clear()
        player?.pause()
        player?.replaceCurrentItemWithPlayerItem(null)
        item = null
    }

    private fun openUrl(req: PlayRequest, url: String, start: Long) {
        closeItem()
        started = false; ended = false; failedMsg = null; reported = false; lastPos = -1L; seeked = false
        startMs = start
        val nsUrl = (if (url.startsWith("/")) NSURL.fileURLWithPath(url) else NSURL.URLWithString(url)) ?: run {
            _state.value = PlayState.Error
            _events.tryEmit(PlayerEvent.Error("地址无效"))
            return
        }
        val headers = LinkedHashMap<String, String>()
        req.headers.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) headers[k] = v }
        if (req.ua.isNotBlank() && headers.keys.none { it.equals("User-Agent", true) }) headers["User-Agent"] = req.ua
        if (req.referer.isNotBlank() && headers.keys.none { it.equals("Referer", true) }) headers["Referer"] = req.referer
        val opts: Map<Any?, Any?> = if (headers.isEmpty()) emptyMap() else mapOf("AVURLAssetHTTPHeaderFieldsKey" to headers)
        // 0.4.11 下集预载：预载时已建好并开始加载列表的 AVURLAsset（同地址同头）直接用，起播少一轮列表请求
        val asset = takeWarm(url, headers) ?: AVURLAsset.URLAssetWithURL(nsUrl, opts)
        val itm = AVPlayerItem.playerItemWithAsset(asset)
        // 0.4.10「卡 / 断」：不限码率上限（0 = 不限），让它能升到最高清（系统 ABR 自行升降）
        // 0.4.11 预缓存：点播往前缓冲 60 秒（内存里；AVPlayer 的 HLS 不能接磁盘缓存，见 notes）——
        // 0.4.25 核对发现代码实际只设了 10.0 与注释不符，慢源几秒一抖就转圈，改回注释承诺的 60 秒。
        // 音乐预缓冲 15 秒（照旧版 AudioPlayer：音源出声慢，默认缓冲太小一卡就断，后台更不能断）
        if (!live) itm.preferredForwardBufferDuration = if (req.audioOnly) 15.0 else 60.0
        itm.preferredPeakBitRate = 0.0
        item = itm
        val p = player ?: AVPlayer().also { np -> player = np; host.playerLayer.player = np }
        p.automaticallyWaitsToMinimizeStalling = !live // 直播不等攒缓冲，先出画（2026-12-27）
        p.replaceCurrentItemWithPlayerItem(itm)
        val nc = NSNotificationCenter.defaultCenter
        val q = NSOperationQueue.mainQueue
        observers += nc.addObserverForName(AVPlayerItemDidPlayToEndTimeNotification, itm, q) { _ -> ended = true }
        observers += nc.addObserverForName(AVPlayerItemFailedToPlayToEndTimeNotification, itm, q) { _ -> failedMsg = "播放中断" }
        p.playImmediatelyAtRate(speed)
        playWall = nowMs()
        activity = playWall
        pollJob = scope.launch { poll(itm) }
    }

    private suspend fun poll(it: AVPlayerItem) {
        while (scope.isActive && item === it) {
            val p = player ?: return
            val now = nowMs()
            if (!seeked && it.status == AVPlayerItemStatusReadyToPlay) {
                seeked = true
                if (startMs > 0) p.seekToTime(seconds(startMs))
            }
            val pos = positionMs
            if (pos != lastPos) { lastPos = pos; activity = now }
            val sz = it.presentationSize.useContents { width to height }
            if (sz.first > 0 && (sz.first != host.videoW || sz.second != host.videoH)) {
                host.videoW = sz.first; host.videoH = sz.second; host.setNeedsLayout()
            }
            if (!started) {
                val ready = host.playerLayer.readyForDisplay || (current?.audioOnly == true && p.timeControlStatus == AVPlayerTimeControlStatusPlaying)
                if (ready && p.timeControlStatus == AVPlayerTimeControlStatusPlaying) {
                    started = true
                    _state.value = PlayState.Playing
                    _events.tryEmit(PlayerEvent.Playing)
                }
            }
            if (!reported) {
                val err = when {
                    it.status == AVPlayerItemStatusFailed -> it.error?.localizedDescription ?: "AVPlayer 打不开"
                    p.status == AVPlayerStatusFailed -> p.error?.localizedDescription ?: "AVPlayer 出错"
                    failedMsg != null -> failedMsg
                    else -> null
                }
                if (err != null) {
                    reported = true
                    _state.value = PlayState.Error
                    _events.tryEmit(PlayerEvent.Error("AVPlayer：$err"))
                } else if (ended) {
                    reported = true
                    _state.value = PlayState.Ended
                    _events.tryEmit(PlayerEvent.Ended)
                }
            }
            delay(200)
        }
    }

    override fun play() {
        userPausedFlag = false
        player?.playImmediatelyAtRate(speed)
        if (started) { _state.value = PlayState.Playing; _events.tryEmit(PlayerEvent.Playing) }
    }
    override fun pause() {
        userPausedFlag = true
        player?.pause()
        _state.value = PlayState.Paused
        _events.tryEmit(PlayerEvent.Paused)
    }
    override fun togglePause(): Boolean { if (userPausedFlag) play() else pause(); return userPausedFlag }
    override fun seekTo(positionMs: Long) { ended = false; reported = false; player?.seekToTime(seconds(positionMs.coerceAtLeast(0L))) }
    override fun seekBy(deltaMs: Long) {
        val d = durationMs
        val t = (positionMs + deltaMs).coerceAtLeast(0L)
        seekTo(if (d > 0) t.coerceAtMost((d - 1000).coerceAtLeast(0L)) else t)
    }
    override fun setSpeed(speed: Float) {
        this.speed = speed.coerceIn(0.25f, 4f)
        val p = player ?: return
        if (p.rate != 0f) p.rate = this.speed
    }

    override fun stop() {
        startJob?.cancel()
        watchdog.stop()
        closeItem()
        started = false
        _state.value = PlayState.Idle
    }

    companion object {
        private var warmUrl: String? = null
        private var warmHeaders: Map<String, String> = emptyMap()
        private var warmAsset: AVURLAsset? = null

        /** 下集预载：建 AVURLAsset 并异步加载 playable / duration（AVFoundation 去拉主列表 / 媒体列表）。主线程调。 */
        fun warm(url: String, headers: Map<String, String>) {
            val nsUrl = (if (url.startsWith("/")) NSURL.fileURLWithPath(url) else NSURL.URLWithString(url)) ?: return
            val opts: Map<Any?, Any?> = if (headers.isEmpty()) emptyMap() else mapOf("AVURLAssetHTTPHeaderFieldsKey" to headers)
            val a = AVURLAsset.URLAssetWithURL(nsUrl, opts)
            a.loadValuesAsynchronouslyForKeys(listOf("playable", "duration"), null)
            warmUrl = url; warmHeaders = headers; warmAsset = a
        }

        private fun takeWarm(url: String, headers: Map<String, String>): AVURLAsset? {
            if (warmUrl != url || warmHeaders != headers) return null
            val a = warmAsset
            warmUrl = null; warmAsset = null
            return a
        }

        /** 屏幕能力 → DisplayCaps（HDR = 有 EDR 余量，iPhone 13 Pro 等 XDR 屏；广色域 = P3）。 */
        fun refreshDisplayCaps() {
            try {
                val sc = UIScreen.mainScreen
                com.linas.zxys.data.DisplayCaps.hdr = sc.potentialEDRHeadroom > 1.0
                com.linas.zxys.data.DisplayCaps.wideColor = sc.traitCollection.displayGamut == platform.UIKit.UIDisplayGamutP3
                sc.nativeBounds.useContents { com.linas.zxys.data.DisplayCaps.maxPixels = (size.width * size.height).toLong() }
            } catch (_: Throwable) { }
        }
    }

    override fun release() {
        stop()
        host.playerLayer.player = null
        player = null
        scope.cancel()
    }
}

/** AVPlayerLayer 的宿主视图：按「画面」比例摆层（适应 / 拉满 / 16:9 / 4:3 / 原始像素）。 */
@OptIn(ExperimentalForeignApi::class)
class AvHostView : UIView(frame = CGRectMake(0.0, 0.0, 0.0, 0.0)) {
    val playerLayer = AVPlayerLayer()
    var scale = VideoScale.Fit
    var videoW = 0.0
    var videoH = 0.0

    init {
        backgroundColor = UIColor.blackColor
        userInteractionEnabled = false
        layer.addSublayer(playerLayer)
    }

    override fun layoutSubviews() {
        super.layoutSubviews()
        val (cw, ch) = bounds.useContents { size.width to size.height }
        if (cw <= 0.0 || ch <= 0.0) return
        fun contain(ar: Double): Pair<Double, Double> = if (cw / ch > ar) (ch * ar) to ch else cw to (cw / ar)
        val (w, h) = when (scale) {
            VideoScale.Fit -> cw to ch
            VideoScale.Fill -> cw to ch
            VideoScale.R16x9 -> contain(16.0 / 9.0)
            VideoScale.R4x3 -> contain(4.0 / 3.0)
            VideoScale.Original -> {
                val s = UIScreen.mainScreen.scale.coerceAtLeast(1.0)
                if (videoW > 0) (videoW / s) to (videoH / s) else cw to ch
            }
        }
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        playerLayer.frame = CGRectMake((cw - w) / 2, (ch - h) / 2, w, h)
        playerLayer.videoGravity = if (scale == VideoScale.Fit) AVLayerVideoGravityResizeAspect!! else AVLayerVideoGravityResize!!
        CATransaction.commit()
    }
}
