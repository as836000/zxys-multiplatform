package com.linas.zxys.engine

import androidx.compose.runtime.mutableStateOf
import com.linas.zxys.data.AdFilter
import com.linas.zxys.data.CrashLog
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
 * - 0.4.26 解码：默认硬解优先（[VlcjHwMode.HW]）；硬解首帧前报错/无帧/持续纯绿帧才退软解工厂同地址重播一次
 *   （软解再不行照旧抛 Error，播放页换线/换源）；硬解原生崩溃靠 CrashLog 哨兵跨启动自动落软解（防崩循环）。
 * - 0.4.27 冻帧守护：暂停恢复后「进度走、画面帧停」这类冻结（桌面 VLC 3.0.24 硬解回归症状）由
 *   [armFreezeWatchdog] 按小跳→原地重开→硬解退软解的梯子处理；起播时 libVLC 工厂提前在后台预建。
 *   桌面随包仍是 VLC 3.0.24（见两处 workflow 默认值），不降级到 3.0.23（3.0.24 带 130+ 安全修复）。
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
    // 0.4.26 硬解优先/软解回退：这一路当前解码模式、每次 play() 只允许回退一次、纯音频不-arm 帧看门狗。
    @Volatile private var hwMode: VlcjHwMode = VlcjHwMode.HW
    @Volatile private var hwFallbackUsed = false
    private val fallbackLock = Any()
    private var hwWatchJob: Job? = null
    @Volatile private var currentAudioOnly = false
    @Volatile private var riskyArmed = false
    // 0.4.27 冻帧守护状态（见 armFreezeWatchdog）：台阶与基线都放引擎字段上，跨原地重开保留台阶才知道升级。
    private var freezeWatchJob: Job? = null
    @Volatile private var freezeLevel = 0
    @Volatile private var freezeExhausted = false
    @Volatile private var freezeBaseFrames = -1
    @Volatile private var freezeBasePos = -1L
    @Volatile private var freezeLastFrameAtMs = 0L
    @Volatile private var freezeActionFrames = -1

    init {
        // 0.4.27 起播优化：libVLC 工厂（找库 + 建实例）提前在后台建好，与上层解析地址/去广告重叠；
        // 失败只记在 VlcjRuntime.lastError，真正起播时 openPlayer 仍会按原路取工厂并报错，不靠这次预建。
        scope.launch {
            try { withContext(Dispatchers.IO) { VlcjRuntime.factory(profile) } } catch (_: Throwable) { }
        }
    }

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
        resetFreezeLadder()
        currentAudioOnly = request.audioOnly
        synchronized(fallbackLock) { hwFallbackUsed = false }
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
            val prepAt = System.currentTimeMillis()
            val playUrl = try {
                prepareUrl(request.url, request.headers, ua, ref, vod && request.adFilter, vod)
            } catch (_: Throwable) {
                request.url
            }
            // 0.4.27 起播分段计时（诊断）：地址准备（去广告/本地代理）这一段单独记，首帧总时长播放页指标已有。
            jvmLog("VLC", "起播准备地址 ${System.currentTimeMillis() - prepAt}ms")
            originalUrl = request.url
            // 0.4.26：默认硬解优先；本机硬解崩过（哨兵）或本会话确诊坏了（无帧/纯绿）则直接软解起播。
            openPlayer(playUrl, ua, ref, request.headers, request.startMs, request.speed, VlcjRuntime.defaultHwMode())
        }
    }

    /** 去广告 / 本地代理（VLC 塞不进去的请求头）。
     * 0.4.28 暂停缓存：点播 HLS 即便没有额外请求头也走本机代理并带 c=1，吃 SegmentCache 那套段落磁盘缓存 + 预取水位
     * （aheadSeconds 240 秒；暂停时 VLC 不再要新分片，预取线程仍按水位往后补，恢复直接接上）。直播、非 HLS 文件局限在此不走。 */
    private suspend fun prepareUrl(url: String, headers: Map<String, String>, ua: String, ref: String, adFilter: Boolean, vod: Boolean = false): String {
        if (!url.startsWith("http", true)) return url
        val extra = HeaderProxy.extraHeaders(headers)
        val cacheVod = vod && url.substringBefore('?').lowercase().contains(".m3u8")
        // 01-01：非 HLS 的 http 文件（mp4 等）也走本机代理：Java 网络栈手动跟重定向/补 Range/编码中文路径，
        // libVLC 直连对这类直链常 0.3 秒被拒（防盗链/重定向/中文名）。直播 HLS 仍直连保换台速度。
        val fileViaProxy = !url.substringBefore('?').lowercase().contains(".m3u8")
        if (extra.isNotEmpty() || cacheVod || fileViaProxy) {
            HeaderProxy.ensureInstalled()
            HeaderProxy.wrap(url, headers, ua, ref, adFilter, cacheVod)?.let { return it }
        }
        return if (adFilter) AdFilter.prepare(url, ua, ref) else url
    }

    private fun openPlayer(playUrl: String, ua: String, referer: String, headers: Map<String, String>, startMs: Long, speed: Float, mode: VlcjHwMode) {
        stopCurrent()
        hwMode = mode
        if (mode == VlcjHwMode.SOFT && !hwFallbackUsed) {
            CrashLog.trail("桌面起播：软解（硬解哨兵命中或本会话已确诊硬解不可用）")
        }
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
        val factory = VlcjRuntime.factory(profile, mode)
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
        // 0.4.26：硬解起播前立哨兵（真原生崩溃下次启动自动落软解）；软解不起哨兵。
        if (mode == VlcjHwMode.HW) armRisky()
        applyAudio(p)
        playStartMs = System.currentTimeMillis()
        val opts = ArrayList<String>()
        if (ua.isNotBlank()) opts += ":http-user-agent=$ua"
        if (referer.isNotBlank()) opts += ":http-referrer=$referer"
        else if (VlcjRuntime.isCctvOrigin(originalUrl)) opts += ":http-referrer=https://tv.cctv.com/"
        // 0.4.19：解锁最高码率，自适应升降
        if (startMs > 0) opts += ":start-time=${startMs / 1000.0}"
        val mrl = toMrl(embedBasicAuth(playUrl, headers))
        val ok = try { p.media().play(mrl, *opts.toTypedArray()) } catch (_: Throwable) { false }
        if (!ok) {
            // 0.4.26：硬解这一路连开都开不了 → 软解工厂同地址重播一次（URL 不可达这类网络问题软解也会失败，
            // 那时才走下面的 Error → 播放页换线/换源，不在第一条线路上守死）。
            if (mode == VlcjHwMode.HW && !currentAudioOnly && claimHwFallback()) {
                fallbackToSoftAfterClaim("硬解起播失败（play=false）", poison = false)
                return
            }
            _state.value = PlayState.Error
            _events.tryEmit(PlayerEvent.Error("VLC 打不开这个地址"))
            return
        }
        try { p.controls().setRate(lastRate) } catch (_: Throwable) { }
        // 0.4.26：硬解帧看门狗（无帧/纯绿帧退软解 + 稳播收哨兵）。纯音频不跑（永远没视频帧）。
        if (mode == VlcjHwMode.HW && !currentAudioOnly) armHwWatchdog(p)
        // 0.4.27：冻帧守护（VOD 非纯音频才 arm；直播不跑，判定纯函数也只认 VOD）。
        if (!currentAudioOnly) armFreezeWatchdog(p)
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
            // 0.4.26：硬解首帧前 EncounteredError → 先退软解同地址重播一次，不急着把错误抛给播放页换线。
            // （这类报错也可能是网络/解析问题，无法从事件本身区分，所以不据它拉黑本机会话的硬解：poison=false；
            //  软解再错就走下面的 Error，播放页按原有流程切下一条线路。）已出帧后的报错不回退，照旧上报。
            if (hwMode == VlcjHwMode.HW && !currentAudioOnly && !paused && frames.frameCount == 0 && claimHwFallback()) {
                fallbackToSoftAfterClaim("硬解首帧前报错（EncounteredError）", poison = false)
                return
            }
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
        resetFreezeLadder()
        paused = false
        val p = mp ?: return
        try { if (p.status().state() == uk.co.caprica.vlcj.player.base.State.ENDED) p.controls().play() else p.controls().setPause(false) } catch (_: Throwable) { }
    }

    override fun pause() {
        resetFreezeLadder()
        paused = true
        buffering = false
        try { mp?.controls()?.setPause(true) } catch (_: Throwable) { }
    }

    /** fix13：按用户意图切换（不看刚调完的异步 isPlaying）。返回切换后是否「用户暂停」。 */
    override fun togglePause(): Boolean {
        return if (paused || (everPlayed && !isPlaying && !buffering && !nudging)) { resume(); false } else { pause(); true }
    }

    override fun seekTo(positionMs: Long) {
        resetFreezeLadder()
        val target = positionMs.coerceAtLeast(0L)
        val p = mp ?: return
        if (!everPlayed) { pendingSeekMs = target; return }
        try { p.controls().setTime(target) } catch (_: Throwable) { }
    }

    override fun seekBy(deltaMs: Long) {
        resetFreezeLadder()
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
            openPlayer(lastPlayUrl, lastUa, lastReferer, lastHeaders, pos, lastRate, hwMode)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun stopCurrent() {
        hwWatchJob?.cancel(); hwWatchJob = null
        freezeWatchJob?.cancel(); freezeWatchJob = null
        disarmRisky()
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

    // ---- 0.4.26 硬解优先 / 软解回退（每次 play() 至多退一次，防死循环） ----

    private fun claimHwFallback(): Boolean = synchronized(fallbackLock) {
        if (hwMode != VlcjHwMode.HW || hwFallbackUsed) false else { hwFallbackUsed = true; true }
    }

    /** claimHwFallback 成功后执行：软解工厂以同 URL/请求头/进度重播。[poison] 为真时本进程后续起播直接软解。
     *  进度在 Main 线程的 launch 里再读（事件线程读 positionMs 未必稳）；若期间已切了别的播放（mp 变了）就放弃本次回退，不抢新播放。 */
    private fun fallbackToSoftAfterClaim(reason: String, poison: Boolean) {
        hwWatchJob?.cancel(); hwWatchJob = null
        if (poison) VlcjRuntime.markHwBroken(reason)
        jvmLog("VLC", "0.4.26 硬解不可用（$reason），退软解（多线程）同地址重播")
        CrashLog.trail("VLC 硬解退软解：$reason")
        val target = mp
        scope.launch {
            if (mp !== target) return@launch
            val cur = positionMs
            val pos = if (cur > 0) cur else maxOf(lastStartMs, pendingSeekMs)
            openPlayer(lastPlayUrl, lastUa, lastReferer, lastHeaders, pos, lastRate, VlcjHwMode.SOFT)
        }
    }

    /**
     * 硬解帧看门狗（500ms 一轮，只在 HW 模式跑）：无画面帧超时或持续纯绿帧 → 退软解（并确诊本机硬解）；
     * 稳播收哨兵。判定规则在 [vlcHwFallbackReason]（纯函数）。
     * 纯绿确诊窗是起播后 20 秒内连击 >=3 次抽样。收哨兵和看门狗退场是两件事：哨兵在首帧证据后 3 秒就收
     * （同安卓 vlc:hw，正常关 App 不会被误判成崩溃），看门狗则继续跑到帧数>=216（9 次抽样）或 20 秒窗口走完，
     * 免得低帧率下还没抽满 3 次就退场、把绿屏漏掉。
     */
    private fun armHwWatchdog(p: EmbeddedMediaPlayer) {
        hwWatchJob?.cancel()
        val noFrameTimeout = if (profile == VlcjProfile.LIVE) HW_LIVE_NO_FRAME_MS else HW_VOD_NO_FRAME_MS
        hwWatchJob = scope.launch {
            var disarmDueAt = 0L
            while (isActive) {
                delay(500)
                if (mp !== p) break
                val now = System.currentTimeMillis()
                val elapsed = now - playStartMs
                val reason = vlcHwFallbackReason(
                    mode = hwMode, fallbackUsed = hwFallbackUsed, paused = paused,
                    frames = frames.frameCount, everPlayed = everPlayed, elapsedMs = elapsed,
                    noFrameTimeoutMs = noFrameTimeout, activityIdleMs = now - lastActivityMs,
                    pureGreenStreak = frames.pureGreenStreak
                )
                if (reason != null && claimHwFallback()) {
                    fallbackToSoftAfterClaim(reason, poison = true)
                    break
                }
                val fc = frames.frameCount
                if (fc > 0) {
                    if (disarmDueAt == 0L) disarmDueAt = now + 3000L
                    if (now >= disarmDueAt) {
                        // 首帧证据后 3 秒先收哨兵（同安卓），但看门狗不跟着退场：纯绿抽样未走够前继续盯。
                        disarmRisky()
                        if (fc >= 216 || elapsed > 20_000L) break
                    }
                }
            }
        }
    }

    // ---- 0.4.27 冻帧守护（暂停恢复后进度走、画面帧停；只管 VOD） ----

    /** 用户暂停/恢复/拖动/新开一集：冻帧梯子从头来（本路已走完梯子的停手标记也清）。 */
    private fun resetFreezeLadder() {
        freezeLevel = 0
        freezeExhausted = false
        freezeBaseFrames = -1
        freezeBasePos = -1L
        freezeLastFrameAtMs = 0L
        freezeActionFrames = -1
    }

    /** 不该判冻帧的时候把基线贴到当前（暂停/缓冲/还没首帧时帧数本来就停，停住时钟从这儿重算）。 */
    private fun freezeRebaseline(now: Long) {
        freezeBaseFrames = frames.frameCount
        freezeBasePos = positionMs
        freezeLastFrameAtMs = now
        if (freezeLevel > 0) freezeActionFrames = freezeBaseFrames
    }

    /**
     * 冻帧守护（500ms 一轮，只在 VOD 非纯音频跑）：进度在走、[frames] 停住约 2.5 秒 → 按梯子救：
     * 1) 小跳到当前进度 +[FREEZE_SEEK_STEP_MS] 冲一下（不动台阶基线以外的状态，故意不走 seekTo——
     *    用户拖动才会 resetFreezeLadder）；
     * 2) 还冻 → 同地址同进度原地重开一次（[reopenAtCurrent]，同一解码模式；新播放器上 arm 时保留台阶，
     *    画面恢复连出 24 帧后才回落到 0）；
     * 3) 还冻 → 硬解模式退软解多线程重播（claimHwFallback 保证每次 play() 只退一次，poison=true 本会话后续起播直接软解）；
     *    已经是软解就停手（freezeExhausted），把场子让给 VodWatchdog 原有卡死链，不自动绕圈。
     * 判定本体在 [vlcFrozenFrameAction]（纯函数）；这里只测基线（帧计数/进度/时间）并执行动作。
     */
    private fun armFreezeWatchdog(p: EmbeddedMediaPlayer) {
        if (profile != VlcjProfile.VOD || currentAudioOnly) return
        freezeWatchJob?.cancel()
        freezeRebaseline(System.currentTimeMillis())
        freezeWatchJob = scope.launch {
            while (isActive) {
                delay(500)
                if (mp !== p) break
                val now = System.currentTimeMillis()
                if (paused || !everPlayed || buffering || currentAudioOnly) { freezeRebaseline(now); continue }
                val fc = frames.frameCount
                if (fc <= 0 || freezeBaseFrames < 0) { freezeRebaseline(now); continue }
                if (fc != freezeBaseFrames) {
                    // 画面在动：基线跟上；若已动过手（小跳/重开后），连出 24 帧才算真恢复、台阶回落。
                    if (freezeLevel > 0 && freezeActionFrames >= 0 && fc - freezeActionFrames >= 24) {
                        freezeLevel = 0
                        freezeActionFrames = -1
                    }
                    freezeBaseFrames = fc
                    freezeBasePos = positionMs
                    freezeLastFrameAtMs = now
                    continue
                }
                val pos = positionMs
                val dur = durationMs
                val act = vlcFrozenFrameAction(
                    profile = profile, audioOnly = currentAudioOnly, everPlayed = everPlayed,
                    paused = paused, buffering = buffering, playing = isPlaying,
                    nearEnd = dur > 0L && dur - pos in 0..4000L, frames = fc,
                    framesStagnantMs = now - freezeLastFrameAtMs,
                    positionAdvancedMs = if (freezeBasePos >= 0L) pos - freezeBasePos else 0L,
                    recoveryLevel = freezeLevel, exhausted = freezeExhausted
                ) ?: continue
                val stagnant = now - freezeLastFrameAtMs
                when (act) {
                    VlcjFreezeAction.SEEK_FLUSH -> {
                        jvmLog("VLC", "0.4.27 冻帧守护：进度在走、画面 ${stagnant}ms 没动（pos=$pos frames=$fc 模式=$hwMode），小跳 ${FREEZE_SEEK_STEP_MS}ms")
                        CrashLog.trail("VLC 冻帧守护 SEEK_FLUSH pos=$pos frames=$fc mode=$hwMode")
                        freezeLevel = 1
                        freezeActionFrames = fc
                        freezeBasePos = pos
                        freezeLastFrameAtMs = now
                        try { p.controls().setTime(pos + FREEZE_SEEK_STEP_MS) } catch (_: Throwable) { }
                        // 0.4.28 协调：冻帧守护刚处理过，VodWatchdog 的计时基线重置，避免老看门狗按旧基线紧接着重复动作（双重触发窗口）。
                        watchdog.markStart()
                        _events.tryEmit(PlayerEvent.Guard("FROZEN_SEEK_FLUSH", "画面冻结，已小跳恢复"))
                    }
                    VlcjFreezeAction.REOPEN -> {
                        jvmLog("VLC", "0.4.27 冻帧守护：小跳后画面仍冻（pos=$pos frames=$fc 模式=$hwMode），同地址原地重开")
                        CrashLog.trail("VLC 冻帧守护 REOPEN pos=$pos frames=$fc mode=$hwMode")
                        freezeLevel = 2
                        freezeActionFrames = fc
                        freezeBasePos = pos
                        freezeLastFrameAtMs = now
                        // 重开会 stopCurrent + 重新 arm 本守护（台阶在字段上保留）；被拒（暂停中等）就停手防绕圈。
                        if (!reopenAtCurrent(true)) {
                            freezeLevel = 0
                            freezeExhausted = true
                        }
                        watchdog.markStart() // 0.4.28：同上，基线重置交给重开后的新一轮判定
                    }
                    VlcjFreezeAction.ESCALATE -> {
                        if (hwMode == VlcjHwMode.HW && claimHwFallback()) {
                            jvmLog("VLC", "0.4.27 冻帧守护：原地重开后画面仍冻（pos=$pos frames=$fc），硬解退软解")
                            CrashLog.trail("VLC 冻帧守护 FALLBACK_SOFT pos=$pos frames=$fc")
                            freezeLevel = 0
                            freezeActionFrames = fc
                            fallbackToSoftAfterClaim("硬解暂停恢复后画面冻结（进度走、帧停）", poison = true)
                            watchdog.markStart() // 0.4.28：退软解重开后基线重置（同上）
                        } else {
                            jvmLog("VLC", "0.4.27 冻帧守护：梯子走完画面仍冻（pos=$pos frames=$fc 模式=$hwMode），停手交给原有卡死处理")
                            CrashLog.trail("VLC 冻帧守护 EXHAUSTED pos=$pos frames=$fc mode=$hwMode")
                            freezeLevel = 0
                            freezeExhausted = true
                            watchdog.markStart() // 0.4.28：梯子走完把场子让给 VodWatchdog 时基线重置，不按旧基线立刻重复动作
                            _events.tryEmit(PlayerEvent.Guard("FROZEN_GIVE_UP", "画面冻结恢复无效"))
                        }
                    }
                }
            }
        }
    }

    /** 硬解原生崩溃哨兵：起播前立、稳播 3 秒后收（同安卓 vlc:hw）；真崩了下次启动 CrashLog 转 blocked，本机落软解。 */
    private fun armRisky() {
        riskyArmed = true
        CrashLog.beginRisky(VlcjRuntime.HW_SENTINEL_KEY, "桌面起播：硬解（${profile.name}，${System.getProperty("os.name")}）")
    }

    private fun disarmRisky() {
        if (!riskyArmed) return
        riskyArmed = false
        CrashLog.endRisky(VlcjRuntime.HW_SENTINEL_KEY)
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
        /** 0.4.26 硬解无帧判死：点播给慢源起播留足余量（Playing 后 12 秒还没帧才退软解）；直播换台优先，4 秒。 */
        const val HW_VOD_NO_FRAME_MS = 12_000L
        const val HW_LIVE_NO_FRAME_MS = 4_000L

        /** 0.4.27 冻帧守护门槛：画面帧停住约 2.5 秒（回归症状是恢复后 1-2 秒冻住，给解码器自己喘的时间再动手）。 */
        const val FREEZE_STAGNANT_MS = 2_500L
        /** 同一窗口里播放进度至少前进 1.5 秒才认定是「进度走、画面冻」，纯缓冲不会误触发。 */
        const val FREEZE_MIN_POS_ADVANCE_MS = 1_500L
        /** 小跳冲一下：跳到当前进度 +120ms，强制解码/合成链往前推一格。 */
        const val FREEZE_SEEK_STEP_MS = 120L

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
