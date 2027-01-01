package com.linas.zxys.platform

import com.linas.zxys.data.WatchdogTarget
import com.linas.zxys.data.nowMs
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

/** 播放内核。系统原生（安卓 ExoPlayer / iOS·Mac AVPlayer / Windows Media Foundation）与备用（VLC / MPV）双向兜底；
 * 默认先播哪个由平台定（[NativePlayers.defaultKernel]）：0.4.28 起 Windows 与安卓默认备用先播，Mac / iOS 仍默认系统原生。 */
enum class PlayerKernel(val id: String, val label: String) {
    Native("native", "系统原生"), Backup("backup", "备用");

    companion object {
        fun of(id: String?): PlayerKernel = entries.firstOrNull { it.id == id } ?: Native
    }
}

/**
 * 0.4.9：平台注入的系统原生播放器（没注入 = 本平台只有备用内核）。
 * [canPlay]：明知系统播放器不认的地址（rtmp / rtsp / udp 等）直接用备用，不白等。
 */
object NativePlayers {
    var factory: ((live: Boolean) -> PlayerEngine)? = null
    var canPlay: (url: String) -> Boolean = { u ->
        val l = u.trim().lowercase()
        l.startsWith("http://") || l.startsWith("https://") || l.startsWith("file:") || l.startsWith("/")
    }
    /** 按扩展名判断系统播放器认不认（AVPlayer / Media Foundation 不认的容器直接用备用）。 */
    fun httpOrFileWithout(badExt: Set<String>): (String) -> Boolean = { u ->
        val l = u.trim().lowercase()
        val ok = l.startsWith("http://") || l.startsWith("https://") || l.startsWith("file:") || l.startsWith("/")
        val ext = l.substringBefore('?').substringBefore('#').substringAfterLast('/').substringAfterLast('.', "")
        ok && ext !in badExt
    }
    /** 设置里选的默认内核（AppModel 启动时读 ui_prefs.json 写进来）。 */
    var preferred: PlayerKernel = PlayerKernel.Native
    /** 用户没在设置里选过时的默认内核（平台 init 定：0.4.15 安卓 6.0 以下备用；0.4.28 起安卓全版本 + Windows 桌面默认备用）。 */
    var defaultKernel: PlayerKernel = PlayerKernel.Native
    /** 0.4.15：本机系统原生内核用不了的原因（null = 能用；非 null 时 [factory] 也已置空，界面只用备用并明说）。 */
    var unavailableReason: String? = null
    /** 0.4.15：运行中碰到链接类错误 → 本次运行停用系统原生内核（之后的播放页直接用备用）。 */
    fun disable(reason: String) {
        unavailableReason = reason
        factory = null
        preferred = PlayerKernel.Backup
    }
    /** 默认内核多久还没出画面就自动换另一个内核（点播 / 直播）。直播比播放页 5 秒换线早一点。 */
    var vodTimeoutMs = 10_000L
    var liveTimeoutMs = 2_500L // 2026-12-27：须早于播放页4秒换线判定，先翻内核再换线（盒子平台覆盖15秒不动）
    /** 盒子专用 ExoPlayer2 内核在岗（安卓老盒子 Media3 撞旧 Guava 时平台置 true）：旧存档里的「备用」不是真选择，AppModel 迁移默认到它。 */
    var boxLegacyKernel = false
    /** ARM 转译机（蓝叠 houdini）：备用 libVLC 是 ARM 原生库跑转译，自动翻过去正是原生闪退点；只许手动切，不自动翻。 */
    var noBackupAutoSwitch = false
    /** 转译机标记（AppModel 迁移默认内核到系统 Exo 用）。 */
    var translatedKernel = false
    var nativeName = "系统播放器"
    var backupName = "VLC"
}

/**
 * 双内核播放器。对播放页它就是一个 [PlayerEngine]；先播哪个由平台默认（[initial]：Windows / 安卓 0.4.28 起备用先播，
 * Mac / iOS 系统原生先播），首选内核出错 / 超时没画面就自动换另一个从同一进度重播（发 [PlayerEvent.KernelSwitched]，
 * 播放页提示一句并重置换线计时）。每轮起播只自动翻一次（防乒乓）；翻过之后该路失败也停在本内核，
 * 由引擎自己的看门狗 / 播放页兜底链处理。本播放页里某内核失败过会被记住（nativeFailed / backupFailed），下集直接用另一个。
 * 播放页「内核」也能手动切。画面：[current] 变了 PlayerSurface 会换成新内核的画面。
 */
class SwitchingPlayerEngine(
    private val live: Boolean,
    private val nativeFactory: (Boolean) -> PlayerEngine,
    private val backupFactory: (Boolean) -> PlayerEngine,
    initial: PlayerKernel,
) : PlayerEngine, WatchdogTarget {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main + PlayerCrashGuard.handler("双内核"))
    private val _kernel = MutableStateFlow(initial)
    val kernel: StateFlow<PlayerKernel> = _kernel
    private val _current = MutableStateFlow(make(initial))
    /** 当前真正在播的内核（PlayerSurface 跟着它换画面）。 */
    val current: StateFlow<PlayerEngine> = _current
    private val inner: PlayerEngine get() = _current.value

    private val _state = MutableStateFlow(PlayState.Idle)
    override val state: StateFlow<PlayState> = _state
    private val _events = MutableSharedFlow<PlayerEvent>(extraBufferCapacity = 32)
    override val events: SharedFlow<PlayerEvent> = _events

    private var lastRequest: PlayRequest? = null
    private var pipeJob: Job? = null
    private var watchJob: Job? = null
    /** 本播放页里系统原生失败过（之后都用备用）。 */
    private var nativeFailed = false
    /** 0.4.28：本播放页里备用失败过（之后新一集直接先用系统原生，不再白等备用）。 */
    private var backupFailed = false
    /** 0.4.28：本轮起播自动翻转过一次没有（防双内核乒乓）。新一轮 play / 手动切内核时重置。 */
    private var autoFlipped = false
    private var released = false
    private var scaleNow = VideoScale.Fit
    private var speedNow = 1f
    private var fontScaleNow = 1f
    private var subtitleOffsetNow = 0L
    private var externalSubsNow: List<ExternalSubtitle> = emptyList()
    private var switchingFlag = false
    private val _tracks = MutableStateFlow<List<TrackInfo>>(emptyList())

    init { pipe() }

    private fun make(k: PlayerKernel): PlayerEngine = if (k == PlayerKernel.Native) nativeFactory(live) else backupFactory(live)

    override val name: String get() = _kernel.value.label + "（" + inner.name + "）"

    /** 把当前内核的状态 / 事件接到自己身上；系统原生的出错在这里拦下换备用。 */
    private fun pipe() {
        pipeJob?.cancel()
        val e = inner
        _tracks.value = emptyList()
        pipeJob = scope.launch {
            launch { e.trackList.collect { if (e === inner) _tracks.value = it } }
            launch { e.state.collect { if (e === inner) _state.value = it } }
            launch {
                e.events.collect { ev ->
                    if (e !== inner) return@collect
                    // 0.4.28：双向自动回落一次——首选内核（原生或备用）播不了（报错 / 没出画面就 Ended）就换另一个；
                    // 已经自动翻过一次的本轮不再翻（防乒乓），事件照常透传给播放页兜底链。
                    if (!autoFlipped && (ev is PlayerEvent.Error || (ev is PlayerEvent.Ended && !startedOf(e)))) {
                        val why = (ev as? PlayerEvent.Error)?.detail ?: "没出画面就结束了"
                        autoFallback(why)
                        return@collect
                    }
                    // 0.4.28：Playing 只是“开始播了”不等于出了画面（VLC 可能先播声后出帧），真出了帧才取消起播守护。
                    if (ev is PlayerEvent.Playing && startedOf(e)) watchJob?.cancel()
                    _events.tryEmit(ev)
                }
            }
        }
    }

    /** 首选内核 → 另一个内核，从当前进度（没出画面就从起播进度）重播。0.4.28：双向，每轮只自动翻一次。 */
    private fun autoFallback(why: String) {
        if (released || autoFlipped) return
        val from = _kernel.value
        val to = if (from == PlayerKernel.Native) PlayerKernel.Backup else PlayerKernel.Native
        // 目标内核本页已经失败过（已记为 failed）就不再翻回去硬试（等用户手动切）；双双失败时停在本内核由兜底链处理。
        if (to == PlayerKernel.Native && nativeFailed) return
        if (to == PlayerKernel.Backup && backupFailed) return
        // 转译机不自动翻 ARM libVLC（houdini 原生崩）；停在 Exo 让兜底链换线/换源，手动切仍可
        if (to == PlayerKernel.Backup && NativePlayers.noBackupAutoSwitch) return
        autoFlipped = true
        val reason = if (from == PlayerKernel.Native) "系统播放器播不了（$why）" else "备用播放器播不了（$why）"
        if (from == PlayerKernel.Native) nativeFailed = true else backupFailed = true
        switchTo(to, reason, auto = true)
    }

    /** 引擎真起播信号（见 [startedSignal]）。 */
    private fun startedOf(e: PlayerEngine): Boolean =
        startedSignal((e as? WatchdogTarget)?.displayedFrames() ?: -1, e.hasStarted)

    private fun switchTo(k: PlayerKernel, reason: String, auto: Boolean) {
        watchJob?.cancel()
        val old = inner
        val pos = if (old.hasStarted && old.positionMs > 0) old.positionMs else (lastRequest?.startMs ?: 0L)
        runCatching { old.stop() }
        runCatching { old.release() }
        _kernel.value = k
        val e = make(k)
        e.switching = switchingFlag
        runCatching { e.setVideoScale(scaleNow) }
        runCatching { e.setSubtitleFontScale(fontScaleNow) }
        runCatching { e.setSubtitleOffsetMs(subtitleOffsetNow) }
        _current.value = e
        pipe()
        _events.tryEmit(PlayerEvent.KernelSwitched(k.label, reason, auto))
        lastRequest?.let { r -> e.play(r.copy(startMs = pos, speed = speedNow, newEpisode = false)) }
        // 0.4.28：手动切内核后起播守护重新生效（自动翻转后 autoFlipped=true，armWatch 直接返回防乒乓）。
        lastRequest?.let { r -> if (!r.audioOnly) armWatch(r) }
    }

    /** 播放页「内核」手动切换（会记住为本页内核；默认值在设置里改）。 */
    fun selectKernel(k: PlayerKernel) {
        if (k == _kernel.value || released) return
        if (k == PlayerKernel.Native) nativeFailed = false
        if (k == PlayerKernel.Backup) backupFailed = false
        autoFlipped = false
        switchTo(k, "手动切换", auto = false)
    }

    private fun armWatch(r: PlayRequest) {
        watchJob?.cancel()
        // 01-01：自动翻转后不再翻回（防乒乓），但要终端看门狗：翻过去的内核也不出画面就发 Error，
        // 播放页换线/明确报错，别无限转圈（桌面原生卡 302 时永不发事件就是这么挂的）。
        if (autoFlipped) {
            val e2 = inner
            val t2 = if (live || !r.vod) 8_000L else 15_000L
            watchJob = scope.launch {
                val armed2 = nowMs(); var t02 = armed2; val p02 = e2.playCalledWallMs
                while (nowMs() - t02 < t2) {
                    delay(250)
                    if (e2 !== inner || startedOf(e2) || e2.userPaused) return@launch
                    if (e2.playCalledWallMs == p02 && nowMs() - armed2 < 15_000) t02 = nowMs()
                }
                if (e2 === inner && !startedOf(e2)) {
                    runCatching { e2.stop() }
                    _events.tryEmit(PlayerEvent.Error("换内核后 ${t2 / 1000} 秒没出画面"))
                }
            }
            return
        }
        // 2027-01-01：备用内核（安卓/Windows libVLC、iOS MPV、Mac VLC）就是各端旧版唯一的播放器，旧版没有「几秒没画面就换内核」——
        // 它先播时不做超时翻转（慢源由播放页自己的起播守护 / 换线链处理），只在真报错时才翻系统原生。
        // 以前直播 2.5 秒没画面就翻，几乎每次都先弹「已换内核」。系统原生先播的路径（盒子 / 转译机）守护照旧。
        if (_kernel.value == PlayerKernel.Backup) return
        val e = inner
        val timeout = if (live || !r.vod) NativePlayers.liveTimeoutMs else NativePlayers.vodTimeoutMs
        watchJob = scope.launch {
            // 0.4.10：计时从内核真正起播（去广告预取拉 m3u8 结束、playCalledWallMs 变了）开始算，预取最多让 15 秒；
            // 0.4.9 从 play() 就开始算，预取 + 慢机器（蓝叠转译）起播加起来常超过 10 s / 4.5 s，被误判失败换成 VLC。
            val p0 = e.playCalledWallMs
            val armed = nowMs()
            var t0 = armed
            while (nowMs() - t0 < timeout) {
                delay(250)
                if (e !== inner || startedOf(e)) return@launch
                // 用户暂停中：不计时
                if (e.userPaused) return@launch
                if (e.playCalledWallMs == p0 && nowMs() - armed < 15_000) t0 = nowMs()
            }
            if (e === inner && !startedOf(e)) autoFallback("${timeout / 1000} 秒没出画面")
        }
    }

    // ---- PlayerEngine ----
    override val positionMs: Long get() = inner.positionMs
    override val durationMs: Long get() = inner.durationMs
    override val bufferedMs: Long get() = inner.bufferedMs
    override val isBuffering: Boolean get() = inner.isBuffering
    override val userPaused: Boolean get() = inner.userPaused
    override val isPlaying: Boolean get() = inner.isPlaying
    override val hasStarted: Boolean get() = inner.hasStarted
    override val lastStartMs: Long get() = inner.lastStartMs
    override val playCalledWallMs: Long get() = inner.playCalledWallMs
    override val lastActivityMs: Long get() = inner.lastActivityMs
    override var switching: Boolean
        get() = switchingFlag
        set(v) { switchingFlag = v; inner.switching = v }
    override fun looksStalled(): Boolean = inner.looksStalled()
    override fun setVideoScale(scale: VideoScale) { scaleNow = scale; inner.setVideoScale(scale) }
    // ---- 本期：字幕/音轨透传当前内核；换内核后字号与外挂字幕靠 lastRequest 重播保留 ----
    override val supportsTrackSelection: Boolean get() = inner.supportsTrackSelection
    override val trackList: StateFlow<List<TrackInfo>> = _tracks
    override fun selectTrack(id: String?, kind: TrackKind) = inner.selectTrack(id, kind)
    override fun setSubtitleFontScale(scale: Float) { fontScaleNow = scale; inner.setSubtitleFontScale(scale) }
    override val subtitleFontScale: Float get() = fontScaleNow
    override fun setSubtitleOffsetMs(ms: Long) {
        subtitleOffsetNow = ms.coerceIn(-3000L, 3000L)
        lastRequest = lastRequest?.copy(subtitleOffsetMs = subtitleOffsetNow)
        inner.setSubtitleOffsetMs(subtitleOffsetNow)
    }
    override val subtitleOffsetMs: Long get() = subtitleOffsetNow
    override fun setExternalSubtitles(list: List<ExternalSubtitle>) { externalSubsNow = list; lastRequest = lastRequest?.copy(externalSubtitles = list); inner.setExternalSubtitles(list) }

    // ---- WatchdogTarget（播放页读帧数判断画面在不在动）----
    override fun displayedFrames(): Int = (inner as? WatchdogTarget)?.displayedFrames() ?: -1
    override fun nudge() { (inner as? WatchdogTarget)?.nudge() }
    override fun reopenAtCurrent(keepPosition: Boolean): Boolean = (inner as? WatchdogTarget)?.reopenAtCurrent(keepPosition) ?: false

    override fun attachSurface(surface: Any?) = inner.attachSurface(surface)
    override fun open(url: String, headers: Map<String, String>) = play(PlayRequest(url, headers))

    override fun play(request: PlayRequest) {
        if (released) return
        lastRequest = request
        speedNow = request.speed
        fontScaleNow = request.subtitleFontScale
        subtitleOffsetNow = request.subtitleOffsetMs.coerceIn(-3000L, 3000L)
        externalSubsNow = request.externalSubtitles
        // 新一轮起播：自动翻转额度重置（本页失败粘性 nativeFailed / backupFailed 保留，下面的短路直达另一内核）。
        autoFlipped = false
        // 0.4.28：本页备用失败过且这条地址系统原生能认 → 新一集直接先用系统原生（不白等备用超时）。
        if (_kernel.value == PlayerKernel.Backup && backupFailed && NativePlayers.canPlay(request.url)) {
            watchJob?.cancel()
            autoFlipped = true // 直达本身就是本轮的翻转：不再自动翻回去，失败时提示已在自动翻转那次发过
            val old = inner
            runCatching { old.stop() }; runCatching { old.release() }
            _kernel.value = PlayerKernel.Native
            val e = make(PlayerKernel.Native)
            e.switching = switchingFlag
            runCatching { e.setVideoScale(scaleNow) }
            runCatching { e.setSubtitleFontScale(fontScaleNow) }
            runCatching { e.setSubtitleOffsetMs(subtitleOffsetNow) }
            _current.value = e
            pipe()
            e.play(request)
            return
        }
        // 本页系统原生失败过 / 地址系统播放器不认 → 直接备用（不白等超时）
        if (_kernel.value == PlayerKernel.Native && !NativePlayers.noBackupAutoSwitch && (nativeFailed || !NativePlayers.canPlay(request.url))) {
            watchJob?.cancel()
            val old = inner
            runCatching { old.stop() }; runCatching { old.release() }
            _kernel.value = PlayerKernel.Backup
            val e = make(PlayerKernel.Backup)
            e.switching = switchingFlag
            runCatching { e.setVideoScale(scaleNow) }
            runCatching { e.setSubtitleFontScale(fontScaleNow) }
            runCatching { e.setSubtitleOffsetMs(subtitleOffsetNow) }
            _current.value = e
            pipe()
            autoFlipped = true // 直达本身就是本轮的翻转（见备用直达处注释）
            if (!nativeFailed) _events.tryEmit(PlayerEvent.KernelSwitched(PlayerKernel.Backup.label, "系统播放器不支持这种地址", true))
            e.play(request)
            return
        }
        inner.play(request)
        if (!request.audioOnly) armWatch(request)
    }

    override fun play() = inner.play()
    override fun pause() = inner.pause()
    override fun togglePause(): Boolean = inner.togglePause()
    override fun seekTo(positionMs: Long) = inner.seekTo(positionMs)
    override fun seekBy(deltaMs: Long) = inner.seekBy(deltaMs)
    override fun setSpeed(speed: Float) { speedNow = speed; inner.setSpeed(speed) }
    override fun stop() { watchJob?.cancel(); inner.stop() }
    override fun release() {
        if (released) return
        released = true
        watchJob?.cancel()
        pipeJob?.cancel()
        runCatching { inner.release() }
        scope.cancel()
    }
}

/**
 * 0.4.28：真起播信号判断——帧计数可信（>=0）时以真帧为准：VLC 的 Playing 在首帧前就到，
 * 只看 hasStarted 会把“已播声未出画”误判成起播成功。帧计数读不到（-1，如 AVPlayer）才退回 hasStarted。
 */
internal fun startedSignal(displayedFrames: Int, hasStarted: Boolean): Boolean =
    if (displayedFrames >= 0) displayedFrames > 0 else hasStarted

/** 设置页显示用的内核名（平台注入时一起写）。 */
fun nativePlayerName(): String = NativePlayers.nativeName
fun backupPlayerName(): String = NativePlayers.backupName
