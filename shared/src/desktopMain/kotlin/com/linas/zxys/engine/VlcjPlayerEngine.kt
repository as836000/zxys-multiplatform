package com.linas.zxys.engine

import androidx.compose.runtime.mutableStateOf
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import uk.co.caprica.vlcj.player.base.MediaPlayer
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter
import uk.co.caprica.vlcj.player.embedded.EmbeddedMediaPlayer
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 3期：桌面（Windows x64 / macOS Intel）播放内核 = vlcj 4.8 + 自带 libVLC 3.0.x。
 * 结构照安卓 VlcPlayerEngine + VlcEngine（fix13–16）：
 * - 每一路新建一个 MediaPlayer（同一个 libVLC 实例），旧的放后台线程 stop+release（死流 stop 会卡，别卡界面）；
 * - 点播起播前 AdFilter 去插播广告；点播起播后 VodWatchdog（起播判死 / 卡住软推 / 原地重开，额度 3 次）；
 * - 请求头：UA → :http-user-agent，Referer → :http-referrer，Authorization: Basic → 嵌进 URL；
 *   其他头（Cookie、Origin、Bearer…）VLC 传不进去 → 走本地代理（LocalProxyServer + [HeaderProxy]），
 *   m3u8 里的分片/密钥地址也改写成代理地址，点播顺手在代理里去广告；
 * - 画面：CallbackVideoSurface → [VideoFrameSink] → PlayerSurface（Compose Canvas，画面比例在这边算）。
 */
class VlcjPlayerEngine(private val profile: VlcjProfile = VlcjProfile.VOD) : PlayerEngine, WatchdogTarget {
    override val name: String = "vlcj · libVLC 3（桌面）"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    val frames = VideoFrameSink()
    /** 画面比例（PlayerSurface 读）。 */
    val scaleState = mutableStateOf(VideoScale.Fit)

    private val _state = MutableStateFlow(PlayState.Idle)
    override val state: StateFlow<PlayState> = _state
    private val _events = MutableSharedFlow<PlayerEvent>(extraBufferCapacity = 32)
    override val events: SharedFlow<PlayerEvent> = _events

    @Volatile private var mp: EmbeddedMediaPlayer? = null
    private var startJob: Job? = null
    @Volatile private var everPlayed = false
    @Volatile private var paused = false
    @Volatile private var nudging = false
    @Volatile private var buffering = false
    @Volatile private var pendingSeekMs = 0L
    @Volatile private var playStartMs = 0L
    private var lastPlayUrl = ""
    /** 用户那个原始地址（央视 Referer 按它判断；实际播的可能是去广告后的本地列表）。 */
    @Volatile private var originalUrl = ""
    /** 实际交给 VLC 的地址（诊断/冒烟：看是否走了本地代理或去广告后的本地 m3u8）。 */
    fun currentPlayUrl(): String = lastPlayUrl
    private var lastUa = ""
    private var lastReferer = ""
    private var lastHeaders: Map<String, String> = emptyMap()
    private var lastRate = 1f

    @Volatile override var lastActivityMs: Long = 0L
        private set
    @Volatile override var playCalledWallMs: Long = 0L
        private set
    @Volatile override var lastStartMs: Long = 0L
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

    // ---- 读数 ----
    override val positionMs: Long get() = try { mp?.status()?.time()?.coerceAtLeast(0L) ?: 0L } catch (_: Throwable) { 0L }
    override val durationMs: Long get() = try { mp?.status()?.length()?.coerceAtLeast(0L) ?: 0L } catch (_: Throwable) { 0L }
    override val isBuffering: Boolean get() = buffering
    override val isPlaying: Boolean get() = try { mp?.status()?.isPlaying == true } catch (_: Throwable) { false }
    override val hasStarted: Boolean get() = everPlayed
    override val userPaused: Boolean get() = paused
    override fun displayedFrames(): Int = if (mp == null) -1 else frames.frameCount
    override fun looksStalled(): Boolean = watchdog.looksStalled()

    override fun setVideoScale(scale: VideoScale) { scaleState.value = scale }

    override fun attachSurface(surface: Any?) {}

    override fun open(url: String, headers: Map<String, String>) = play(PlayRequest(url, headers))

    override fun play(request: PlayRequest) {
        startJob?.cancel()
        _state.value = PlayState.Loading
        current = this
        val vod = request.vod && !request.audioOnly
        if (vod) {
            if (request.newEpisode) PlaybackGuard.onNewEpisode()
            watchdog.markStart()
            watchdog.start(scope)
        } else watchdog.stop()
        startJob = scope.launch {
            val ua = request.ua.ifBlank { headerValue(request.headers, "User-Agent") }
            val ref = request.referer.ifBlank { headerValue(request.headers, "Referer") }
            val playUrl = try {
                prepareUrl(request.url, request.headers, ua, ref, vod && request.adFilter)
            } catch (_: Throwable) {
                request.url
            }
            originalUrl = request.url
            openPlayer(playUrl, ua, ref, request.headers, request.startMs, request.speed)
        }
    }

    /** 去广告 / 本地代理（VLC 塞不进去的请求头）。 */
    private suspend fun prepareUrl(url: String, headers: Map<String, String>, ua: String, ref: String, adFilter: Boolean): String {
        if (!url.startsWith("http", true)) return url
        val extra = HeaderProxy.extraHeaders(headers)
        if (extra.isNotEmpty()) {
            HeaderProxy.ensureInstalled()
            HeaderProxy.wrap(url, headers, ua, ref, adFilter)?.let { return it }
        }
        return if (adFilter) AdFilter.prepare(url, ua, ref) else url
    }

    private fun openPlayer(playUrl: String, ua: String, referer: String, headers: Map<String, String>, startMs: Long, speed: Float) {
        stopCurrent()
        lastPlayUrl = playUrl
        lastUa = ua
        lastReferer = referer
        lastHeaders = headers
        lastStartMs = startMs
        lastRate = if (speed > 0f) speed else 1f
        playCalledWallMs = System.currentTimeMillis()
        lastActivityMs = playCalledWallMs
        // 起播位置用 :start-time（HLS 在 playing 回调里 setTime 常被吞掉，冒烟实测）；回调里的 seek 只兜底
        pendingSeekMs = startMs
        val factory = VlcjRuntime.factory(profile)
        if (factory == null) {
            _state.value = PlayState.Error
            _events.tryEmit(PlayerEvent.Error(VlcjRuntime.lastError.ifBlank { "VLC 播放组件不可用" }))
            return
        }
        frames.reset()
        val gen = frames.generation
        val p = try {
            factory.mediaPlayers().newEmbeddedMediaPlayer()
        } catch (t: Throwable) {
            _state.value = PlayState.Error
            _events.tryEmit(PlayerEvent.Error("建播放器失败：${t.message ?: t.javaClass.simpleName}"))
            return
        }
        p.videoSurface().set(factory.videoSurfaces().newVideoSurface(frames.formatCallback(), frames.renderCallback(gen), true))
        p.events().addMediaPlayerEventListener(Listener(p))
        mp = p
        applyAudio(p)
        playStartMs = System.currentTimeMillis()
        val opts = ArrayList<String>()
        if (ua.isNotBlank()) opts += ":http-user-agent=$ua"
        if (referer.isNotBlank()) opts += ":http-referrer=$referer"
        else if (VlcjRuntime.isCctvOrigin(originalUrl)) opts += ":http-referrer=https://tv.cctv.com/"
        opts += ":adaptive-logic=highest"
        if (startMs > 0) opts += ":start-time=${startMs / 1000.0}"
        val mrl = toMrl(embedBasicAuth(playUrl, headers))
        val ok = try { p.media().play(mrl, *opts.toTypedArray()) } catch (_: Throwable) { false }
        if (!ok) {
            _state.value = PlayState.Error
            _events.tryEmit(PlayerEvent.Error("VLC 打不开这个地址"))
            return
        }
        try { p.controls().setRate(lastRate) } catch (_: Throwable) { }
    }

    private inner class Listener(private val p: EmbeddedMediaPlayer) : MediaPlayerEventAdapter() {
        private fun mine() = mp === p
        override fun opening(mediaPlayer: MediaPlayer) { if (mine()) lastActivityMs = System.currentTimeMillis() }
        override fun timeChanged(mediaPlayer: MediaPlayer, newTime: Long) { if (mine()) lastActivityMs = System.currentTimeMillis() }
        override fun buffering(mediaPlayer: MediaPlayer, newCache: Float) {
            if (!mine()) return
            val was = buffering
            buffering = newCache < 100f
            if (was != buffering || newCache > 0f) lastActivityMs = System.currentTimeMillis()
        }
        override fun playing(mediaPlayer: MediaPlayer) {
            if (!mine()) return
            nudging = false
            buffering = false
            lastActivityMs = System.currentTimeMillis()
            val seek = pendingSeekMs
            // 回调线程里不能反调播放器（vlcj 规矩）：submit 到它自己的线程
            p.submit {
                if (seek > 0) {
                    pendingSeekMs = 0
                    // :start-time 没生效（个别封装）才补一次 setTime
                    try { if (p.status().time() < seek - 3_000) p.controls().setTime(seek) } catch (_: Throwable) { }
                }
                try { p.controls().setRate(lastRate) } catch (_: Throwable) { }
                applyAudio(p)
                readAspect(p)
            }
            everPlayed = true
            post { _state.value = PlayState.Playing; _events.tryEmit(PlayerEvent.Playing) }
        }
        // 0.4.5：直播 / HLS 在 playing 时轨道信息常常还没有（读不到 SAR → 变形片按方形像素画，扁 / 歪），出画面时再读一次
        override fun videoOutput(mediaPlayer: MediaPlayer, newCount: Int) {
            if (!mine() || newCount <= 0) return
            p.submit { readAspect(p) }
        }
        override fun paused(mediaPlayer: MediaPlayer) {
            if (!mine()) return
            buffering = false
            if (!nudging) post { _state.value = PlayState.Paused; _events.tryEmit(PlayerEvent.Paused) }
        }
        override fun finished(mediaPlayer: MediaPlayer) {
            if (!mine()) return
            buffering = false
            post { _state.value = PlayState.Ended; _events.tryEmit(PlayerEvent.Ended) }
        }
        override fun error(mediaPlayer: MediaPlayer) {
            if (!mine()) return
            buffering = false
            val elapsed = System.currentTimeMillis() - playStartMs
            val detail = "libVLC 播放出错（${elapsed}ms，${if (everPlayed) "已出首帧" else "未出首帧"}）"
            post { _state.value = PlayState.Error; _events.tryEmit(PlayerEvent.Error(detail)) }
        }
        private fun post(block: () -> Unit) {
            scope.launch { if (mp === p) block() }
        }
    }

    /** 像素宽高比（广电 720×576 16:9 这类变形片要靠它才不扁）。 */
    private fun readAspect(p: EmbeddedMediaPlayer) {
        try {
            val v = p.media().info().videoTracks().firstOrNull()
            if (v == null) {
                // 0.4.5：轨道信息没有（Windows 上直播 HLS 实测）→ 退一步读视频尺寸（libvlc_video_get_size），至少知道可见宽高
                val d = p.video().videoDimension() ?: return
                if (d.width <= 0 || d.height <= 0) return
                scope.launch { if (mp === p) { frames.visibleW = d.width; frames.visibleH = d.height } }
                return
            }
            val w = v.width(); val h = v.height()
            if (w <= 0 || h <= 0) return
            val num = v.sampleAspectRatio(); val den = v.sampleAspectRatioBase()
            val sar = if (num > 0 && den > 0) num.toFloat() / den else 1f
            val a = w * sar / h
            scope.launch { if (mp === p) { frames.displayAspect = a; frames.sampleAspect = if (num > 0 && den > 0) sar else 0f; frames.visibleW = w; frames.visibleH = h } }
        } catch (_: Throwable) {
        }
    }

    // ---- 控制 ----
    override fun play() = resume()

    fun resume() {
        paused = false
        val p = mp ?: return
        try { if (p.status().state() == uk.co.caprica.vlcj.player.base.State.ENDED) p.controls().play() else p.controls().setPause(false) } catch (_: Throwable) { }
    }

    override fun pause() {
        paused = true
        buffering = false
        try { mp?.controls()?.setPause(true) } catch (_: Throwable) { }
    }

    /** fix13：按用户意图切换（不看刚调完的异步 isPlaying）。返回切换后是否「用户暂停」。 */
    override fun togglePause(): Boolean {
        return if (paused || (everPlayed && !isPlaying && !buffering && !nudging)) { resume(); false } else { pause(); true }
    }

    override fun seekTo(positionMs: Long) {
        val target = positionMs.coerceAtLeast(0L)
        val p = mp ?: return
        if (!everPlayed) { pendingSeekMs = target; return }
        try { p.controls().setTime(target) } catch (_: Throwable) { }
    }

    override fun seekBy(deltaMs: Long) {
        val p = mp ?: return
        try {
            val len = p.status().length()
            val t = p.status().time() + deltaMs
            p.controls().setTime(if (len > 0) t.coerceIn(0L, len) else t.coerceAtLeast(0L))
        } catch (_: Throwable) { }
    }

    override fun setSpeed(speed: Float) {
        lastRate = if (speed > 0f) speed else 1f
        try { mp?.controls()?.setRate(lastRate) } catch (_: Throwable) { }
    }

    /** 软恢复（暂停→继续），期间的 Paused 不往外报。 */
    override fun nudge() {
        val p = mp ?: return
        if (paused) return
        nudging = true
        try { p.controls().setPause(true) } catch (_: Throwable) { }
        scope.launch {
            delay(350)
            if (mp === p && !paused) try { p.controls().setPause(false) } catch (_: Throwable) { }
            delay(2000)
            nudging = false
        }
    }

    /** 同一地址从当前进度原地重开（不换源不换线）。 */
    override fun reopenAtCurrent(keepPosition: Boolean): Boolean {
        if (lastPlayUrl.isBlank() || paused) return false
        val pos = if (!keepPosition) 0L else positionMs.takeIf { it > 0L } ?: pendingSeekMs.takeIf { it > 0L } ?: lastStartMs
        return try {
            openPlayer(lastPlayUrl, lastUa, lastReferer, lastHeaders, pos, lastRate)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun stopCurrent() {
        everPlayed = false
        buffering = false
        paused = false
        nudging = false
        pendingSeekMs = 0
        val old = mp
        mp = null
        if (old != null) {
            // 0.4.6：不再 setMute(true)。Windows 的 mmdevice（WASAPI）静音 / 音量作用在整个进程共用的音频会话上，
            // 静音旧播放器 = 新播放器也被静音 → 换集 / 重开 / 起播重试之后（点播几乎必经）一直没声音。
            // 旧 WPF 版从不调 Mute（静音键是把音量拖到 0）。这里改成先暂停，后台再 stop/release。
            try { old.controls().setPause(true) } catch (_: Throwable) { }
            releaseExecutor.execute {
                try { old.controls().stop() } catch (_: Throwable) { }
                try { old.release() } catch (_: Throwable) { }
            }
        }
    }

    override fun stop() {
        startJob?.cancel()
        watchdog.stop()
        stopCurrent()
        frames.reset()
        _state.value = PlayState.Idle
    }

    override fun release() {
        stop()
        if (current === this) current = null
        scope.cancel()
    }

    /** 0.4.6：新播放器显式取消静音 + 设音量（会话可能被别的播放器 / 以前的版本静音过）。 */
    private fun applyAudio(p: MediaPlayer) {
        try { if (p.audio().isMute) p.audio().setMute(false) } catch (_: Throwable) { }
        try { p.audio().setVolume((volume * 100).toInt().coerceIn(0, 200)) } catch (_: Throwable) { }
    }

    /** 冒烟诊断：音轨数 / 当前音轨 / 静音 / 音量 / 已解码音频块数。 */
    fun audioDiag(): String {
        val p = mp ?: return "audio=noplayer"
        return try {
            val st = try { p.media().info()?.statistics() } catch (_: Throwable) { null }
            val devs = try { p.audio().outputDevices()?.size } catch (_: Throwable) { null }
            "audioTracks=${p.audio().trackCount()} track=${p.audio().track()} mute=${p.audio().isMute} vol=${p.audio().volume()} " +
                "decodedAudio=${st?.decodedAudio()} buffersPlayed=${st?.audioBuffersPlayed()} buffersLost=${st?.audioBuffersLost()} aoutDevices=$devs"
        } catch (t: Throwable) { "audio=err ${t.javaClass.simpleName}" }
    }

    fun applyVolume() {
        try { mp?.audio()?.setVolume((volume * 100).toInt().coerceIn(0, 200)) } catch (_: Throwable) { }
    }

    companion object {
        /** 播放音量 0..1（桌面没有系统音量接口，手势/滚轮/± 键调的是播放器音量，跨集保留）。 */
        @Volatile var volume: Float = 1f
        /** 最近在播的引擎（音量热键用）。 */
        @Volatile var current: VlcjPlayerEngine? = null

        // 审查第 4 条（安卓同款）：stop()/release() 串行放后台线程
        private val releaseExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
            Thread(r, "vlcj-release").apply { isDaemon = true }
        }

        /** AdFilter 写的 file:// 本地列表 → 本地路径（Windows 盘符路径 file:///C:\… 直接给 VLC 会打不开）。 */
        fun toMrl(url: String): String {
            if (!url.startsWith("file:", true)) return url
            var p = url.substringAfter("file:").trimStart('/')
            val win = p.length > 1 && p[1] == ':'
            if (!win) p = "/$p"
            return File(p).absolutePath
        }
    }
}

/** 请求头里按名取值（不区分大小写）。 */
internal fun headerValue(headers: Map<String, String>, name: String): String {
    headers[name]?.let { return it }
    for ((k, v) in headers) if (k.equals(name, ignoreCase = true)) return v
    return ""
}

/** Authorization: Basic → http://user:pass@host/…（VLC 的 HTTP 层认这种写法；只在内存里拼）。来源安卓 VlcEngine。 */
internal fun embedBasicAuth(url: String, headers: Map<String, String>): String {
    val auth = headerValue(headers, "Authorization")
    if (!auth.startsWith("Basic ")) return url
    val raw = try {
        String(java.util.Base64.getDecoder().decode(auth.removePrefix("Basic ").trim()), Charsets.UTF_8)
    } catch (_: Exception) {
        return url
    }
    val colon = raw.indexOf(':')
    if (colon <= 0) return url
    val schemeEnd = url.indexOf("://")
    if (schemeEnd < 0) return url
    val rest = url.substring(schemeEnd + 3)
    if ('@' in rest.substringBefore('/')) return url
    fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    return url.substring(0, schemeEnd + 3) + enc(raw.substring(0, colon)) + ":" + enc(raw.substring(colon + 1)) + "@" + rest
}
