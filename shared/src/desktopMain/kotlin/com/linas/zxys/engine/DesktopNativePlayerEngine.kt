package com.linas.zxys.engine

import androidx.compose.runtime.mutableStateOf
import com.linas.zxys.data.PlaybackGuard
import com.linas.zxys.data.VodWatchdog
import com.linas.zxys.data.WatchdogTarget
import com.linas.zxys.platform.PlayRequest
import com.linas.zxys.platform.PlayState
import com.linas.zxys.platform.PlayerEngine
import com.linas.zxys.platform.PlayerEvent
import com.linas.zxys.platform.VideoScale
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File

/**
 * 0.4.9：桌面系统原生播放器的 C 接口（zxnative：Windows = Media Foundation IMFMediaEngine 帧服务，
 * macOS = AVPlayer + AVPlayerItemVideoOutput）。源码 desktopApp/native/，CI 编译后随包放在 resources/zxnative/。
 */
@Suppress("FunctionName")
interface ZxNativeLib : Library {
    fun zx_version(): Int
    fun zx_open(url: ByteArray, headers: ByteArray, startMs: Long, audioOnly: Int): Pointer?
    fun zx_last_error(buf: ByteArray, len: Int): Int
    fun zx_error(h: Pointer, buf: ByteArray, len: Int): Int
    fun zx_info(h: Pointer, buf: ByteArray, len: Int): Int
    fun zx_status(h: Pointer, out: LongArray)
    fun zx_frame(h: Pointer, dst: Pointer, cap: Int, wh: IntArray): Int
    fun zx_play(h: Pointer)
    fun zx_pause(h: Pointer)
    fun zx_seek(h: Pointer, ms: Long)
    fun zx_rate(h: Pointer, rate: Double)
    fun zx_volume(h: Pointer, v: Double)
    fun zx_close(h: Pointer)
    /** 0.4.11（zx_version ≥ 2）：已缓冲到的位置 ms，-1 不知道。 */
    fun zx_buffered(h: Pointer): Long
}

object ZxNative {
    @Volatile private var lib: ZxNativeLib? = null
    @Volatile var loadError: String = ""
        private set
    @Volatile private var tried = false

    private fun libFile(): File? {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        val name = when {
            os.contains("win") -> "zxnative.dll"
            os.contains("mac") -> "libzxnative.dylib"
            else -> return null
        }
        val dirs = listOfNotNull(
            System.getProperty("zxys.native.dir"),
            System.getProperty("compose.application.resources.dir")?.let { "$it/zxnative" },
            System.getProperty("compose.application.resources.dir"),
        )
        return dirs.map { File(it, name) }.firstOrNull { it.isFile }
    }

    @Synchronized
    fun get(): ZxNativeLib? {
        if (tried) return lib
        tried = true
        val f = libFile() ?: run { loadError = "没带系统原生播放组件（zxnative）"; return null }
        lib = try {
            Native.load(f.absolutePath, ZxNativeLib::class.java).also { it.zx_version() }
        } catch (t: Throwable) {
            loadError = "系统原生播放组件加载失败：${t.message?.take(160)}"
            null
        }
        return lib
    }

    fun utf8z(s: String): ByteArray = (s + "\u0000").toByteArray(Charsets.UTF_8)
    fun str(buf: ByteArray, n: Int): String = String(buf, 0, n.coerceIn(0, buf.size), Charsets.UTF_8)
}

/**
 * 0.4.9：桌面默认内核 = 系统原生（Windows Media Foundation / macOS AVPlayer），vlcj 留作备用。
 * 画面：原生库把每帧转成 BGRA 拷给我们 → [VideoFrameSink] → PlayerSurface 用 Compose 画（与 vlcj 同一条路，控制层照常盖在上面）。
 * 请求头 / 点播去广告：全部经本机代理（[HeaderProxy.wrapNamed]），原生库只拿 127.0.0.1 的地址。
 * 出错 / 超时没画面由外层 SwitchingPlayerEngine 换 vlcj。
 */
class DesktopNativePlayerEngine(private val live: Boolean) : PlayerEngine, WatchdogTarget {
    private val lib = ZxNative.get()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    val frames = VideoFrameSink()
    val scaleState = mutableStateOf(VideoScale.Fit)

    override val name: String = if (System.getProperty("os.name").orEmpty().lowercase().contains("mac")) "AVPlayer（macOS 系统原生）" else "Media Foundation（Windows 系统原生）"
    private val _state = MutableStateFlow(PlayState.Idle)
    override val state: StateFlow<PlayState> = _state
    private val _events = MutableSharedFlow<PlayerEvent>(extraBufferCapacity = 32)
    override val events: SharedFlow<PlayerEvent> = _events

    @Volatile private var handle: Pointer? = null
    @Volatile private var poller: Thread? = null
    @Volatile private var gen = 0
    private val st = LongArray(8)
    @Volatile private var started = false
    @Volatile private var userPausedFlag = false
    @Volatile private var activity = 0L
    @Volatile private var playWall = 0L
    @Volatile private var startMs = 0L
    private var current: PlayRequest? = null
    private var playUrl = ""
    @Volatile var info: String = ""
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

    // ---- 读数（轮询线程每 100ms 更新一次缓存）----
    override val positionMs: Long get() = synchronized(st) { st[3] }
    override val durationMs: Long get() = synchronized(st) { st[4].coerceAtLeast(0L) }
    @Volatile private var buffered = -1L
    private val hasBuffered: Boolean by lazy { try { (lib?.zx_version() ?: 0) >= 2 } catch (_: Throwable) { false } }
    /** 0.4.11：真实缓冲位置（Media Foundation GetBuffered / AVPlayer loadedTimeRanges）。 */
    override val bufferedMs: Long get() = if (handle == null) -1L else buffered
    override val isBuffering: Boolean get() = synchronized(st) { st[1] != 0L } && handle != null
    override val isPlaying: Boolean get() = synchronized(st) { st[0] == 1L } && !userPausedFlag && handle != null
    override val hasStarted: Boolean get() = started
    override val userPaused: Boolean get() = userPausedFlag
    override val lastActivityMs: Long get() = activity
    override val playCalledWallMs: Long get() = playWall
    override val lastStartMs: Long get() = startMs
    override fun displayedFrames(): Int = if (handle == null) -1 else frames.frameCount
    override fun looksStalled(): Boolean = watchdog.looksStalled()
    override fun setVideoScale(scale: VideoScale) { scaleState.value = scale }

    override fun nudge() { val h = handle ?: return; lib?.zx_pause(h); lib?.zx_play(h) }
    override fun reopenAtCurrent(keepPosition: Boolean): Boolean {
        val r = current ?: return false
        openNative(r, playUrl, if (keepPosition) positionMs else r.startMs)
        return true
    }

    override fun attachSurface(surface: Any?) {}
    override fun open(url: String, headers: Map<String, String>) = play(PlayRequest(url, headers))

    override fun play(request: PlayRequest) {
        val l = lib
        if (l == null) {
            _state.value = PlayState.Error
            _events.tryEmit(PlayerEvent.Error(ZxNative.loadError))
            return
        }
        _state.value = PlayState.Loading
        current = request
        userPausedFlag = false
        startMs = request.startMs
        if (request.vod && !request.audioOnly) {
            if (request.newEpisode) PlaybackGuard.onNewEpisode()
            watchdog.markStart()
            watchdog.start(scope)
        } else watchdog.stop()
        val u = request.url
        val url = if (u.startsWith("http", true)) {
            HeaderProxy.ensureInstalled()
            HeaderProxy.wrapNamed(u, request.headers, request.ua, request.referer, request.vod && request.adFilter, vod = request.vod && !live) ?: u
        } else u
        playUrl = url
        openNative(request, url, request.startMs)
        current?.let { applyRate(it.speed) }
    }

    private fun openNative(req: PlayRequest, url: String, start: Long) {
        val l = lib ?: return
        closeNative()
        started = false
        frames.reset()
        val g = ++gen
        val h = l.zx_open(ZxNative.utf8z(url), ZxNative.utf8z(""), start, if (req.audioOnly) 1 else 0)
        playWall = System.currentTimeMillis()
        activity = playWall
        if (h == null) {
            val b = ByteArray(512)
            val why = ZxNative.str(b, l.zx_last_error(b, b.size))
            _state.value = PlayState.Error
            _events.tryEmit(PlayerEvent.Error(why.ifBlank { "系统播放器打不开" }))
            return
        }
        handle = h
        current = req
        runCatching { val b = ByteArray(256); info = ZxNative.str(b, l.zx_info(h, b, b.size)) }
        l.zx_volume(h, (if (System.getProperty("os.name").lowercase().contains("win")) MpvDesktopEngine.volume else VlcjPlayerEngine.volume).toDouble().coerceIn(0.0, 1.0))
        current = req
        current?.let { if (it.speed != 1f) l.zx_rate(h, it.speed.toDouble()) }
        val audioOnly = req.audioOnly
        poller = Thread({ pollLoop(l, h, g, audioOnly) }, "zxnative-poll").apply { isDaemon = true; start() }
    }

    private fun pollLoop(l: ZxNativeLib, h: Pointer, g: Int, audioOnly: Boolean) {
        var mem: Memory? = null
        var cap = 0
        val wh = IntArray(2)
        val tmp = LongArray(8)
        var lastStatus = 0L
        var lastBuf = 0L
        var lastPos = -1L
        var reported = false
        try {
            while (g == gen && handle === h) {
                val now = System.currentTimeMillis()
                if (!audioOnly) {
                    if (mem == null) { cap = 1920 * 1080 * 4; mem = Memory(cap.toLong()) }
                    var r = l.zx_frame(h, mem, cap, wh)
                    if (r == -1) {
                        cap = wh[0] * wh[1] * 4
                        mem = Memory(cap.toLong())
                        r = l.zx_frame(h, mem, cap, wh)
                    }
                    if (r == 1) {
                        val w = wh[0]; val hh = wh[1]; val m = mem
                        frames.pushFrame(frames.generation, w, hh) { arr -> m.read(0, arr, 0, w * hh * 4) }
                        activity = now
                    }
                }
                if (now - lastStatus >= 100) {
                    lastStatus = now
                    l.zx_status(h, tmp)
                    synchronized(st) { System.arraycopy(tmp, 0, st, 0, 8) }
                    if (hasBuffered && now - lastBuf >= 500) { lastBuf = now; buffered = try { l.zx_buffered(h) } catch (_: Throwable) { -1L } }
                    if (tmp[3] != lastPos) { lastPos = tmp[3]; activity = now }
                    if (!started && tmp[2] != 0L) {
                        started = true
                        scope.launch { if (g == gen) { _state.value = PlayState.Playing; _events.tryEmit(PlayerEvent.Playing) } }
                    }
                    if (!reported && tmp[0] == 4L) {
                        reported = true
                        val b = ByteArray(512)
                        val why = ZxNative.str(b, l.zx_error(h, b, b.size))
                        scope.launch { if (g == gen) { _state.value = PlayState.Error; _events.tryEmit(PlayerEvent.Error(why.ifBlank { "系统播放器出错" })) } }
                    }
                    if (!reported && tmp[0] == 3L) {
                        reported = true
                        scope.launch { if (g == gen) { _state.value = PlayState.Ended; _events.tryEmit(PlayerEvent.Ended) } }
                    }
                }
                Thread.sleep(if (started) 6 else 15)
            }
        } catch (_: InterruptedException) {
        } catch (t: Throwable) {
            scope.launch { if (g == gen) _events.tryEmit(PlayerEvent.Error("系统播放器异常：${t.message?.take(120)}")) }
        } finally {
            // 原生对象只在这个线程里关（不和取帧并发，避免关掉后再取帧）
            if (handle !== h) runCatching { l.zx_close(h) }
        }
    }

    private fun closeNative() {
        val h = handle ?: return
        handle = null
        gen++
        val p = poller
        poller = null
        // 轮询线程看到 handle 变了就退出并在它自己的线程里 zx_close；没有轮询线程才在这里关
        if (p == null || !p.isAlive) runCatching { lib?.zx_close(h) }
        synchronized(st) { st.fill(0) }
        buffered = -1L
    }

    private fun applyRate(speed: Float) { handle?.let { lib?.zx_rate(it, speed.toDouble().coerceIn(0.25, 4.0)) } }

    fun applyVolume() { handle?.let { lib?.zx_volume(it, (if (System.getProperty("os.name").lowercase().contains("win")) MpvDesktopEngine.volume else VlcjPlayerEngine.volume).toDouble().coerceIn(0.0, 1.0)) } }

    override fun play() { userPausedFlag = false; handle?.let { lib?.zx_play(it) } }
    override fun pause() {
        userPausedFlag = true
        handle?.let { lib?.zx_pause(it) }
        _state.value = PlayState.Paused
        _events.tryEmit(PlayerEvent.Paused)
    }
    override fun togglePause(): Boolean { if (userPausedFlag) play() else pause(); return userPausedFlag }
    override fun seekTo(positionMs: Long) { handle?.let { lib?.zx_seek(it, positionMs.coerceAtLeast(0L)) } }
    override fun seekBy(deltaMs: Long) {
        val d = durationMs
        val t = (positionMs + deltaMs).coerceAtLeast(0L)
        seekTo(if (d > 0) t.coerceAtMost((d - 1000).coerceAtLeast(0L)) else t)
    }
    override fun setSpeed(speed: Float) = applyRate(speed)

    override fun stop() {
        watchdog.stop()
        closeNative()
        frames.reset()
        started = false
        _state.value = PlayState.Idle
    }

    override fun release() {
        stop()
        if (current_ === this) current_ = null
        scope.cancel()
    }

    init { current_ = this }

    companion object {
        @Volatile var current_: DesktopNativePlayerEngine? = null
    }
}
