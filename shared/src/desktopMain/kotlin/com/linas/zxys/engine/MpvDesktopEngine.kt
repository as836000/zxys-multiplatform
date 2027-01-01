package com.linas.zxys.engine

import androidx.compose.runtime.mutableStateOf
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
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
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
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * libmpv 的 C 接口（client API + render API 的 SW 模式），JNA 直调。
 * 字符串一律传 UTF-8 带结尾零的 ByteArray：JNA 默认按系统代码页转 String，中文路径 / 地址会乱码。
 * 结构体（mpv_event 等）不建 JNA Structure，直接按 x64 布局读 Pointer 偏移，少一层映射出错面。
 */
@Suppress("FunctionName")
internal interface MpvLib : Library {
    fun mpv_client_api_version(): Long
    fun mpv_create(): Pointer?
    fun mpv_initialize(ctx: Pointer): Int
    fun mpv_terminate_destroy(ctx: Pointer)
    fun mpv_set_option_string(ctx: Pointer, name: ByteArray, value: ByteArray): Int
    fun mpv_set_property_string(ctx: Pointer, name: ByteArray, value: ByteArray): Int
    fun mpv_get_property_string(ctx: Pointer, name: ByteArray): Pointer?
    fun mpv_get_property(ctx: Pointer, name: ByteArray, format: Int, data: Pointer): Int
    fun mpv_command(ctx: Pointer, args: Array<Pointer?>): Int
    fun mpv_observe_property(ctx: Pointer, replyUserdata: Long, name: ByteArray, format: Int): Int
    fun mpv_wait_event(ctx: Pointer, timeout: Double): Pointer?
    fun mpv_wakeup(ctx: Pointer)
    fun mpv_error_string(error: Int): Pointer?
    fun mpv_free(ptr: Pointer?)
    fun mpv_free_node_contents(node: Pointer)
    fun mpv_render_context_create(out: Pointer, ctx: Pointer, params: Pointer): Int
    fun mpv_render_context_update(rctx: Pointer): Long
    fun mpv_render_context_render(rctx: Pointer, params: Pointer): Int
    fun mpv_render_context_free(rctx: Pointer)
}

// mpv_format 取值（client.h）
private const val MPV_FORMAT_NONE = 0
private const val MPV_FORMAT_STRING = 1
private const val MPV_FORMAT_FLAG = 3
private const val MPV_FORMAT_INT64 = 4
private const val MPV_FORMAT_DOUBLE = 5
private const val MPV_FORMAT_NODE = 6
private const val MPV_FORMAT_NODE_ARRAY = 7
private const val MPV_FORMAT_NODE_MAP = 8

// mpv_event_id 取值（只用到的几个）
private const val MPV_EVENT_SHUTDOWN = 1
private const val MPV_EVENT_START_FILE = 6
private const val MPV_EVENT_END_FILE = 7
private const val MPV_EVENT_FILE_LOADED = 8
private const val MPV_EVENT_PLAYBACK_RESTART = 21
private const val MPV_EVENT_PROPERTY_CHANGE = 22

// mpv_end_file_reason 取值
private const val MPV_END_FILE_EOF = 0
private const val MPV_END_FILE_ERROR = 4

// mpv_render_param_type 取值（render.h，SW 模式用到的）
private const val MPV_RENDER_PARAM_INVALID = 0
private const val MPV_RENDER_PARAM_API_TYPE = 1
private const val MPV_RENDER_PARAM_SW_SIZE = 17
private const val MPV_RENDER_PARAM_SW_FORMAT = 18
private const val MPV_RENDER_PARAM_SW_STRIDE = 19
private const val MPV_RENDER_PARAM_SW_POINTER = 20
private const val MPV_RENDER_UPDATE_FRAME = 1L

private fun utf8z(s: String): ByteArray = (s + "\u0000").toByteArray(Charsets.UTF_8)

/**
 * libmpv-2.dll 的查找与加载（进程内只试一次，成功后复用）。
 * 顺序：环境变量 ZXYS_MPV_DIR → 安装包 resources 下的 mpv 目录 → 程序目录旁的 mpv 目录 → 系统 PATH。
 * JNA 在 Windows 上用带 altered search path 的 LoadLibraryEx 加载，dll 同目录的依赖库能一起找到。
 */
internal object MpvRuntime {
    @Volatile private var lib: MpvLib? = null
    @Volatile var loadError: String = ""
        private set
    @Volatile private var tried = false

    private fun candidateFiles(): List<File> {
        val out = ArrayList<File>()
        fun addDir(dir: String?) {
            if (dir.isNullOrBlank()) return
            val d = File(dir)
            if (d.isFile) { out += d; return }
            out += File(d, "libmpv-2.dll")
            out += File(d, "mpv-2.dll")
        }
        addDir(System.getenv("ZXYS_MPV_DIR"))
        System.getProperty("compose.application.resources.dir")?.let { res ->
            addDir("$res/mpv")
            addDir(res)
        }
        // 程序目录：代码所在位置（jar 或 classes 目录）的父目录，以及它的上一级（安装包 app 目录布局）
        try {
            val loc = File(MpvRuntime::class.java.protectionDomain.codeSource.location.toURI())
            val base = if (loc.isDirectory) loc else loc.parentFile
            if (base != null) {
                addDir(File(base, "mpv").path)
                base.parentFile?.let { addDir(File(it, "mpv").path) }
            }
        } catch (_: Throwable) {
        }
        addDir(File(System.getProperty("user.dir") ?: ".", "mpv").path)
        return out
    }

    @Synchronized
    fun get(): MpvLib? {
        if (tried) return lib
        tried = true
        val errors = ArrayList<String>()
        var foundButFailed: String? = null
        for (f in candidateFiles()) {
            if (!f.isFile) continue
            // 2027-01-01：libmpv-2.dll 直接导入 vulkan-1.dll；先按完整路径载入同目录随包带的加载器，
            // 之后 libmpv 解析依赖时按模块名命中已载入的这份（机器上没装 Vulkan 也能起）。
            try {
                val vk = File(f.parentFile, "vulkan-1.dll")
                if (vk.isFile) com.sun.jna.NativeLibrary.getInstance(vk.absolutePath)
            } catch (t: Throwable) {
                errors += "vulkan-1.dll：${t.message?.take(80)}"
            }
            try {
                val loaded = Native.load(f.absolutePath, MpvLib::class.java)
                return checkVersion(loaded, f.absolutePath, errors)
            } catch (t: Throwable) {
                errors += "${f.name}：${t.message?.take(120)}"
                if (foundButFailed == null) foundButFailed = "${f.absolutePath}：${t.message?.take(120)}"
            }
        }
        foundButFailed?.let {
            // 文件在，只是加载失败（多半缺依赖 dll）——别再说「没找到」
            loadError = "MPV 播放组件加载失败（$it）"
            return null
        }
        // 系统 PATH（JNA 自己补 .dll 后缀）
        for (name in listOf("mpv-2", "libmpv-2", "mpv")) {
            try {
                val loaded = Native.load(name, MpvLib::class.java)
                return checkVersion(loaded, name, errors)
            } catch (t: Throwable) {
                errors += "$name：${t.message?.take(80)}"
            }
        }
        loadError = "MPV 播放组件缺失：没找到 libmpv-2.dll（已查 ZXYS_MPV_DIR、安装包 resources 的 mpv 目录、" +
            "程序目录旁的 mpv 目录和系统 PATH），请确认安装包完整" +
            if (errors.isEmpty()) "" else "（${errors.first()}）"
        return null
    }

    private fun checkVersion(loaded: MpvLib, from: String, errors: MutableList<String>): MpvLib? {
        val v = try { loaded.mpv_client_api_version() } catch (t: Throwable) {
            errors += "$from 取版本号失败：${t.message?.take(80)}"
            return null
        }
        val major = (v shr 16).toInt()
        val minor = (v and 0xFFFF).toInt()
        if (major < 2) {
            loadError = "MPV 播放组件版本太旧（client API $major.$minor，需要 2.x 的 libmpv-2.dll）：$from"
            return null
        }
        jvmLog("MPV", "libmpv 已加载：$from，client API $major.$minor")
        lib = loaded
        return loaded
    }
}

/**
 * 桌面 Windows 主内核 = libmpv（JNA 直调 C API，render SW 模式出 BGRA 帧喂 [VideoFrameSink]，
 * 与 vlcj / 系统原生同一条画面路，PlayerSurface 不用改）。Mac 维持 vlcj，本引擎只在 Windows 被选用。
 * 系统原生兜底保留：出错 / 没出首帧就结束时发 [PlayerEvent.Error]，上层 SwitchingPlayerEngine 据此翻转。
 *
 * 线程模型（宁可稳）：
 * - 所有 mpv 调用（命令、属性、render）串行化到同一把锁 [mpvLock]，界面线程调控制方法也走这把锁；
 * - 事件线程单独跑 mpv_wait_event(0.1) 循环（wait 本身不持锁，不然命令全被堵住；mpv 官方保证
 *   wait_event 与 command 可并发，wakeup 更是为跨线程叫醒设计的）；
 * - 渲染线程轮询 mpv_render_context_update，有新帧才 render 到后备内存，再 pushFrame 给画面；
 *   不用 update 回调，免得 JNA 回调对象生命周期 / 原生线程回调里误调 mpv 的坑，代价是最多约 5ms 帧延迟；
 * - mpv 实例建好后跨集复用（loadfile replace 换一路），stop 只停当前文件，release 才真正销毁。
 *
 * 解码：hwdec=d3d11va-copy 硬解拷贝回内存（SW render 只能吃系统内存帧）；硬解不可用时 mpv 自己退软解，
 * 不用像 vlcj 那样自建回退梯子。渲染尺寸封顶 1920×1080，4K 源由 mpv 缩放后再拷帧。
 *
 * 请求头：UA / Referer / 其他头走 mpv 的 user-agent、referrer、http-header-fields，mp4 等文件直连
 * （mpv 自己跟重定向并带头）；带额外头的流和点播 HLS 仍走本机代理（[HeaderProxy]，吃段落缓存 +
 * 代理里去广告），走代理时不再给 mpv 塞额外头（代理已带全头，避免重复）。
 */
class MpvDesktopEngine(private val profile: VlcjProfile = VlcjProfile.VOD) : PlayerEngine, WatchdogTarget {
    override val name: String = "MPV（桌面）"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    val frames = VideoFrameSink()
    /** 画面比例（PlayerSurface 读）。 */
    val scaleState = mutableStateOf(VideoScale.Fit)

    private val _state = MutableStateFlow(PlayState.Idle)
    override val state: StateFlow<PlayState> = _state
    private val _events = MutableSharedFlow<PlayerEvent>(extraBufferCapacity = 32)
    override val events: SharedFlow<PlayerEvent> = _events
    private val _tracks = MutableStateFlow<List<TrackInfo>>(emptyList())
    override val trackList: StateFlow<List<TrackInfo>> = _tracks
    override val supportsTrackSelection: Boolean = true

    /** 串行化全部 mpv 调用（wait_event / wakeup 除外，见类注释）。 */
    private val mpvLock = ReentrantLock()
    @Volatile private var lib: MpvLib? = null
    @Volatile private var ctx: Pointer? = null
    @Volatile private var rctx: Pointer? = null
    private val running = AtomicBoolean(false)
    @Volatile private var released = false
    private var eventThread: Thread? = null
    private var renderThread: Thread? = null
    private var startJob: Job? = null

    /** 每次 play / reopen / stop 自增；旧一路晚到的事件靠它和 playlist entry id 双重甄别后丢弃。 */
    private val playGen = AtomicInteger(0)
    @Volatile private var sinkGen = 0
    @Volatile private var currentEntryId = -1L
    @Volatile private var entryGen = -1

    // ---- 读数缓存（事件线程写，界面 / 看门狗读） ----
    @Volatile private var positionCacheMs = 0L
    @Volatile private var durationCacheMs = 0L
    @Volatile private var bufferedCacheMs = -1L
    @Volatile private var mpvPaused = false
    @Volatile private var pausedForCache = false
    @Volatile private var seekingFlag = false
    @Volatile private var endedFlag = false
    @Volatile private var everPlayed = false
    @Volatile private var userPausedFlag = false
    @Volatile private var currentAudioOnly = false
    @Volatile private var pendingSeekMs = 0L
    @Volatile private var playStartWallMs = 0L

    @Volatile override var lastActivityMs: Long = 0L
        private set
    @Volatile override var playCalledWallMs: Long = 0L
        private set
    @Volatile override var lastStartMs: Long = 0L
        private set

    // ---- 这一路的入参（原地重开 / 结束后重播用） ----
    @Volatile private var lastPlayUrl = ""
    @Volatile private var lastProxied = false
    @Volatile private var originalUrl = ""
    private var lastUa = ""
    private var lastReferer = ""
    private var lastHeaders: Map<String, String> = emptyMap()
    private var lastRate = 1f
    private var lastVod = true
    /** 实际交给 mpv 的地址（诊断：看是否走了本机代理）。 */
    fun currentPlayUrl(): String = lastPlayUrl

    // ---- 字幕 ----
    @Volatile private var externalSubs: List<ExternalSubtitle> = emptyList()
    private val appliedSubUris = HashSet<String>()
    @Volatile private var subFontScale = 1f
    @Volatile private var subOffsetMs = 0L
    override val subtitleFontScale: Float get() = subFontScale
    override val subtitleOffsetMs: Long get() = subOffsetMs

    // ---- 渲染尺寸（封顶 1080p、偶数） ----
    @Volatile private var renderW = 0
    @Volatile private var renderH = 0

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
        // 提前在后台把 dll 加载好（找库 + LoadLibrary），与上层解析地址 / 去广告重叠；失败记在
        // MpvRuntime.loadError，真正起播时再明确报错并让上层翻系统原生，不靠这次预载。
        scope.launch { withContext(Dispatchers.IO) { MpvRuntime.get() } }
    }

    // ---- 读数 ----
    override val positionMs: Long get() = positionCacheMs.coerceAtLeast(0L)
    override val durationMs: Long get() = durationCacheMs.coerceAtLeast(0L)
    override val bufferedMs: Long
        get() {
            val dur = durationCacheMs
            if (dur <= 0L || bufferedCacheMs < 0L) return -1L
            return maxOf(positionCacheMs, bufferedCacheMs).coerceIn(0L, dur)
        }
    override val isBuffering: Boolean get() = (pausedForCache || seekingFlag) && ctx != null
    override val isPlaying: Boolean
        get() = everPlayed && !userPausedFlag && !mpvPaused && !pausedForCache && !endedFlag && ctx != null
    override val hasStarted: Boolean get() = everPlayed
    override val userPaused: Boolean get() = userPausedFlag
    override fun displayedFrames(): Int = if (ctx == null) -1 else frames.frameCount
    override fun looksStalled(): Boolean = watchdog.looksStalled()
    override fun setVideoScale(scale: VideoScale) { scaleState.value = scale }
    override fun attachSurface(surface: Any?) {}
    override fun open(url: String, headers: Map<String, String>) = play(PlayRequest(url, headers))

    override fun play(request: PlayRequest) {
        if (released) return
        startJob?.cancel()
        val myGen = playGen.incrementAndGet()
        current = this
        currentAudioOnly = request.audioOnly
        userPausedFlag = false
        endedFlag = false
        everPlayed = false
        pendingSeekMs = request.startMs
        lastStartMs = request.startMs
        externalSubs = request.externalSubtitles
        synchronized(appliedSubUris) { appliedSubUris.clear() }
        if (request.subtitleFontScale > 0f) subFontScale = request.subtitleFontScale
        subOffsetMs = request.subtitleOffsetMs
        _state.value = PlayState.Loading
        val vod = request.vod && !request.audioOnly
        if (vod) {
            if (request.newEpisode) PlaybackGuard.onNewEpisode()
            watchdog.markStart()
            watchdog.start(scope)
        } else watchdog.stop()
        startJob = scope.launch {
            val ua = request.ua.ifBlank { mpvHeaderValue(request.headers, "User-Agent") }
            val ref = request.referer.ifBlank { mpvHeaderValue(request.headers, "Referer") }
            val prepAt = System.currentTimeMillis()
            val (playUrl, proxied) = try {
                prepareUrl(request.url, request.headers, ua, ref, vod && request.adFilter, vod)
            } catch (_: Throwable) {
                request.url to false
            }
            jvmLog("MPV", "起播准备地址 ${System.currentTimeMillis() - prepAt}ms proxied=$proxied")
            if (released || playGen.get() != myGen) return@launch
            originalUrl = request.url
            openMpv(playUrl, proxied, ua, ref, request.headers, request.startMs, request.speed, request.audioOnly, vod, myGen)
        }
    }

    /**
     * 地址准备（结构照 vlcj 版，差别在文件直连）：
     * - 带 mpv 塞不进去的额外请求头、或点播 HLS（要吃代理的段落缓存 / 预取）→ 本机代理；
     * - mp4 等文件和直播 HLS 直连，请求头交给 mpv 自己带（它跟重定向时也会带上）；
     * - 非代理的点播 HLS 先 AdFilter 去插播广告（代理路在代理里去）。
     * 返回值第二项表示是否走了代理（走代理时不再给 mpv 塞额外头）。
     */
    private suspend fun prepareUrl(
        url: String, headers: Map<String, String>, ua: String, ref: String,
        adFilter: Boolean, vod: Boolean
    ): Pair<String, Boolean> {
        if (!url.startsWith("http", true)) return url to false
        val isHls = url.substringBefore('?').lowercase().contains(".m3u8")
        val extra = HeaderProxy.extraHeaders(headers)
        val cacheVod = vod && isHls
        if (extra.isNotEmpty() || cacheVod) {
            HeaderProxy.ensureInstalled()
            HeaderProxy.wrap(url, headers, ua, ref, adFilter, cacheVod)?.let { return it to true }
            // 代理起不来就直连兜底，额外头改走 mpv 的 http-header-fields，不至于直接播不了
        }
        return (if (adFilter && isHls) AdFilter.prepare(url, ua, ref) else url) to false
    }

    /** 建 mpv 实例 + render context + 两条线程（只建一次，跨集复用）。调用方须已持 [mpvLock]。 */
    private fun ensureContextLocked(): Boolean {
        if (ctx != null && rctx != null) return true
        val l = lib ?: MpvRuntime.get()?.also { lib = it }
        if (l == null) return false
        val c = try { l.mpv_create() } catch (_: Throwable) { null }
        if (c == null) {
            jvmLog("MPV", "mpv_create 失败")
            return false
        }
        // initialize 之前定的选项（vo / hwdec 这类初始化后改不了或改了要重建 vo）
        val live = profile == VlcjProfile.LIVE
        val opts = linkedMapOf(
            "config" to "no",                      // 不读用户 mpv 配置文件，行为只由这里定
            "load-scripts" to "no",
            "terminal" to "no",
            "input-default-bindings" to "no",
            "input-vo-keyboard" to "no",
            "osc" to "no",
            "osd-level" to "0",
            "ytdl" to "no",
            "vo" to "libmpv",                      // render API 出帧，不开自己的窗口
            "hwdec" to "d3d11va-copy",             // 硬解拷贝回内存喂 SW render；不可用时 mpv 自动退软解
            "hwdec-codecs" to "all",
            "sws-scaler" to "bilinear",            // 4K 缩到 1080p 的软件缩放求快
            "audio-display" to "no",               // 纯音频不显示封面图
            "sub-auto" to "no",                    // 外挂字幕只认显式 sub-add 的，不自动扫同目录
            "keep-open" to "no",
            "idle" to "yes",                       // 播完 / 停掉后实例留着，下一集 loadfile 直接换
            "cache" to "yes",
            "demuxer-max-bytes" to if (live) "32MiB" else "128MiB",
            "demuxer-max-back-bytes" to if (live) "8MiB" else "32MiB",
            "cache-secs" to if (live) "2" else "10",
            "network-timeout" to "15",
            "tls-verify" to "no",                  // 源站证书经常是烂的（自签 / 过期 / 域名不符）
            "hls-bitrate" to "max",
            "hr-seek" to "yes",
            "audio-pitch-correction" to "yes",
            "volume-max" to "100",
            "volume" to (volume * 100f).toInt().coerceIn(0, 100).toString(),
            "mute" to "no",
            "pause" to "no"
        )
        for ((k, v) in opts) {
            val r = try { l.mpv_set_option_string(c, utf8z(k), utf8z(v)) } catch (_: Throwable) { -1 }
            if (r < 0) jvmLog("MPV", "选项 $k=$v 设置失败（${errorText(l, r)}），忽略继续")
        }
        val initRet = try { l.mpv_initialize(c) } catch (_: Throwable) { -1 }
        if (initRet < 0) {
            jvmLog("MPV", "mpv_initialize 失败：${errorText(l, initRet)}")
            try { l.mpv_terminate_destroy(c) } catch (_: Throwable) { }
            return false
        }
        // render context（SW 模式）：参数数组以 type=0 结尾，每项是 int type + 指针（x64 上 16 字节）
        val apiType = Memory(3).apply { setString(0, "sw", "UTF-8") }
        val createParams = Memory(16L * 2)
        createParams.setInt(0, MPV_RENDER_PARAM_API_TYPE)
        createParams.setPointer(8, apiType)
        createParams.setInt(16, MPV_RENDER_PARAM_INVALID)
        createParams.setPointer(24, null)
        val out = Memory(8)
        val rcRet = try { l.mpv_render_context_create(out, c, createParams) } catch (_: Throwable) { -1 }
        val rc = if (rcRet >= 0) out.getPointer(0) else null
        if (rc == null) {
            jvmLog("MPV", "mpv_render_context_create 失败：${errorText(l, rcRet)}")
            try { l.mpv_terminate_destroy(c) } catch (_: Throwable) { }
            return false
        }
        ctx = c
        rctx = rc
        // 观察属性：数值类直接带值通知；track-list / video-params 只通知变化、再整表读（免得解析事件里的 node 所有权）
        for ((name, format) in listOf(
            "time-pos" to MPV_FORMAT_DOUBLE, "duration" to MPV_FORMAT_DOUBLE,
            "pause" to MPV_FORMAT_FLAG, "paused-for-cache" to MPV_FORMAT_FLAG,
            "cache-buffering-state" to MPV_FORMAT_INT64, "seeking" to MPV_FORMAT_FLAG,
            "eof-reached" to MPV_FORMAT_FLAG, "demuxer-cache-time" to MPV_FORMAT_DOUBLE,
            "track-list" to MPV_FORMAT_NONE, "video-params" to MPV_FORMAT_NONE
        )) observeLocked(l, c, name, format)
        running.set(true)
        eventThread = Thread({ eventLoop(l, c) }, "mpv-events").apply { isDaemon = true; start() }
        renderThread = Thread({ renderLoop(l) }, "mpv-render").apply { isDaemon = true; start() }
        return true
    }

    private fun observeLocked(l: MpvLib, c: Pointer, name: String, format: Int) {
        try { l.mpv_observe_property(c, 0L, utf8z(name), format) } catch (_: Throwable) { }
    }

    /** 真正把一路地址交给 mpv（loadfile replace）。[myGen] 过期说明已被更新的一路取代，直接放弃。 */
    private fun openMpv(
        playUrl: String, proxied: Boolean, ua: String, referer: String, headers: Map<String, String>,
        startMs: Long, speed: Float, audioOnly: Boolean, vod: Boolean, myGen: Int
    ) {
        frames.reset()
        sinkGen = frames.generation
        mpvLock.withLock {
            if (released || playGen.get() != myGen) return
            if (!ensureContextLocked()) {
                _state.value = PlayState.Error
                _events.tryEmit(PlayerEvent.Error(MpvRuntime.loadError.ifBlank { "MPV 播放组件不可用" }))
                return
            }
            val l = lib!!
            val c = ctx!!
            lastPlayUrl = playUrl
            lastProxied = proxied
            lastUa = ua
            lastReferer = referer
            lastHeaders = headers
            lastRate = if (speed > 0f) speed else 1f
            lastVod = vod
            currentAudioOnly = audioOnly
            everPlayed = false
            endedFlag = false
            pausedForCache = false
            seekingFlag = false
            positionCacheMs = 0L
            durationCacheMs = 0L
            bufferedCacheMs = -1L
            renderW = 0
            renderH = 0
            _tracks.value = emptyList()
            synchronized(appliedSubUris) { appliedSubUris.clear() }
            pendingSeekMs = startMs
            lastStartMs = startMs
            playCalledWallMs = System.currentTimeMillis()
            lastActivityMs = playCalledWallMs
            playStartWallMs = playCalledWallMs
            // 每一路都把这些属性显式写一遍：mpv 实例跨集复用，上一路的头 / 起播位置不能串到这一路
            setPropLocked(l, c, "vid", if (audioOnly) "no" else "auto")
            setPropLocked(l, c, "user-agent", ua.ifBlank { DEFAULT_UA })
            val ref = referer.ifBlank { if (isCctvOrigin(originalUrl)) "https://tv.cctv.com/" else "" }
            setPropLocked(l, c, "referrer", ref)
            setPropLocked(l, c, "http-header-fields", if (proxied) "" else headerFields(headers))
            setPropLocked(l, c, "demuxer-max-bytes", if (vod) "128MiB" else "32MiB")
            setPropLocked(l, c, "cache-secs", if (vod) "10" else "2")
            setPropLocked(l, c, "speed", lastRate.toString())
            setPropLocked(l, c, "volume", (volume * 100f).toInt().coerceIn(0, 100).toString())
            setPropLocked(l, c, "mute", "no")
            setPropLocked(l, c, "sub-scale", subFontScale.toString())
            setPropLocked(l, c, "sub-delay", fmtSec(subOffsetMs))
            // 起播位置用 start 选项（loadfile 前写好）；个别封装不认时 FILE_LOADED 后再 seek 兜底
            setPropLocked(l, c, "start", if (startMs > 0) fmtSec(startMs) else "none")
            setPropLocked(l, c, "pause", if (userPausedFlag) "yes" else "no")
            val url = if (proxied) playUrl else mpvEmbedBasicAuth(playUrl, headers)
            val ret = commandLocked(l, c, "loadfile", url, "replace")
            if (ret < 0) {
                _state.value = PlayState.Error
                _events.tryEmit(PlayerEvent.Error("MPV 打不开这个地址（${errorText(l, ret)}）"))
            }
        }
    }

    // ---- mpv 调用小工具（调用方须已持 mpvLock） ----

    private fun setPropLocked(l: MpvLib, c: Pointer, name: String, value: String) {
        try { l.mpv_set_property_string(c, utf8z(name), utf8z(value)) } catch (_: Throwable) { }
    }

    private fun commandLocked(l: MpvLib, c: Pointer, vararg args: String): Int {
        val mems = args.map { Memory(it.toByteArray(Charsets.UTF_8).size + 1L).apply { setString(0, it, "UTF-8") } }
        val argv = arrayOfNulls<Pointer>(args.size + 1)
        mems.forEachIndexed { i, m -> argv[i] = m }
        argv[args.size] = null
        return try { l.mpv_command(c, argv) } catch (_: Throwable) { -1 }
    }

    private fun getInt64Locked(l: MpvLib, c: Pointer, name: String): Long? {
        val out = Memory(8)
        val r = try { l.mpv_get_property(c, utf8z(name), MPV_FORMAT_INT64, out) } catch (_: Throwable) { -1 }
        return if (r >= 0) out.getLong(0) else null
    }

    private fun errorText(l: MpvLib, code: Int): String {
        if (code >= 0) return "ok"
        val p = try { l.mpv_error_string(code) } catch (_: Throwable) { null }
        val s = try { p?.getString(0, "UTF-8") } catch (_: Throwable) { null }
        return if (s.isNullOrBlank()) "mpv 错误 $code" else "$s（$code）"
    }

    /** 额外请求头拼成 http-header-fields 的值：逗号分隔、值里的逗号和反斜杠要转义（mpv 列表选项的规矩）。 */
    private fun headerFields(headers: Map<String, String>): String {
        val skip = setOf("user-agent", "referer", "host", "content-length", "connection", "accept-encoding", "range")
        return headers.entries
            .filter { (k, v) ->
                val lk = k.lowercase()
                v.isNotBlank() && lk !in skip && !(lk == "authorization" && v.startsWith("Basic "))
            }
            .joinToString(",") { (k, v) -> "${escapeList(k)}: ${escapeList(v)}" }
    }

    private fun escapeList(s: String): String = s.replace("\\", "\\\\").replace(",", "\\,")

    private fun fmtSec(ms: Long): String = String.format(Locale.US, "%.3f", ms / 1000.0)

    private fun isCctvOrigin(url: String): Boolean {
        val host = url.substringAfter("://", "").substringBefore('/').substringBefore('?').lowercase()
        return host.contains("cctv") || host.contains("kcdnvip")
    }

    // ---- 事件线程 ----

    /**
     * mpv_wait_event 循环。事件指针只在下一次 wait 之前有效，所以先把需要的字段拷出来再处理；
     * 处理里要调 mpv（读轨道表等）时走 [mpvLock]，与命令 / 渲染串行。wait 超时 0.1 秒，
     * release 时靠 running 标志 + wakeup 退出，不会死等。
     */
    private fun eventLoop(l: MpvLib, c: Pointer) {
        while (running.get()) {
            val ev = try { l.mpv_wait_event(c, 0.1) } catch (_: Throwable) { null } ?: continue
            // mpv_event 布局（x64）：int event_id 在 0，int error 在 4，uint64 reply 在 8，void 指针 data 在 16
            val id = try { ev.getInt(0) } catch (_: Throwable) { continue }
            val error = try { ev.getInt(4) } catch (_: Throwable) { 0 }
            val data = try { ev.getPointer(16) } catch (_: Throwable) { null }
            when (id) {
                MPV_EVENT_SHUTDOWN -> {
                    if (!released && running.get()) {
                        // mpv 自己退了（不该发生：idle=yes 且没人调 quit）；报 Error 让上层翻系统原生
                        _state.value = PlayState.Error
                        _events.tryEmit(PlayerEvent.Error("MPV 播放组件已退出"))
                    }
                    return
                }
                MPV_EVENT_START_FILE -> {
                    // mpv_event_start_file：uint64 playlist_entry_id 在 0
                    currentEntryId = try { data?.getLong(0) ?: -1L } catch (_: Throwable) { -1L }
                    entryGen = playGen.get()
                    lastActivityMs = System.currentTimeMillis()
                }
                MPV_EVENT_FILE_LOADED -> onFileLoaded(l, c)
                MPV_EVENT_PLAYBACK_RESTART -> {
                    if (entryGen != playGen.get()) continue
                    lastActivityMs = System.currentTimeMillis()
                    if (currentAudioOnly) markStarted()
                    else if (everPlayed && !userPausedFlag) _state.value = PlayState.Playing
                }
                MPV_EVENT_END_FILE -> {
                    // mpv_event_end_file：int reason 在 0，int error 在 4，uint64 playlist_entry_id 在 8
                    val reason = try { data?.getInt(0) ?: -1 } catch (_: Throwable) { -1 }
                    val fileError = try { data?.getInt(4) ?: error } catch (_: Throwable) { error }
                    val entryId = try { data?.getLong(8) ?: -1L } catch (_: Throwable) { -1L }
                    onEndFile(l, reason, fileError, entryId)
                }
                MPV_EVENT_PROPERTY_CHANGE -> onPropertyChange(l, c, data)
                else -> { } // 其余事件（日志、重配等）不处理
            }
        }
    }

    private fun onFileLoaded(l: MpvLib, c: Pointer) {
        if (entryGen != playGen.get()) return
        lastActivityMs = System.currentTimeMillis()
        val seek = pendingSeekMs
        mpvLock.withLock {
            if (ctx !== c || entryGen != playGen.get()) return
            // start 选项没生效（个别封装 / 直播）才补一次绝对 seek，别把已到位的进度又跳一遍
            if (seek > 0 && positionCacheMs < seek - 3_000) {
                commandLocked(l, c, "seek", fmtSec(seek), "absolute")
            }
            pendingSeekMs = 0L
            setPropLocked(l, c, "speed", lastRate.toString())
            setPropLocked(l, c, "volume", (volume * 100f).toInt().coerceIn(0, 100).toString())
            applyExternalSubsLocked(l, c)
            refreshVideoSizeLocked(l, c)
            refreshTracksLocked(l, c)
        }
        if (currentAudioOnly) markStarted()
    }

    private fun onEndFile(l: MpvLib, reason: Int, fileError: Int, entryId: Long) {
        // 旧一路的结束事件（换集时 loadfile replace 会先结束旧文件）：entry 对不上或代次已过期就丢
        if (entryGen != playGen.get()) return
        if (entryId != -1L && currentEntryId != -1L && entryId != currentEntryId) return
        when (reason) {
            MPV_END_FILE_EOF -> {
                endedFlag = true
                pausedForCache = false
                if (!everPlayed) {
                    // 没出首帧就播完了：多半是地址失效 / 防盗链回了个空文件，报 Error 让上层翻系统原生
                    val elapsed = System.currentTimeMillis() - playStartWallMs
                    _state.value = PlayState.Error
                    _events.tryEmit(PlayerEvent.Error("MPV 没出画面就结束了（${elapsed}ms）"))
                } else {
                    _state.value = PlayState.Ended
                    _events.tryEmit(PlayerEvent.Ended)
                }
            }
            MPV_END_FILE_ERROR -> {
                endedFlag = true
                pausedForCache = false
                val elapsed = System.currentTimeMillis() - playStartWallMs
                val detail = "MPV 播放出错：${errorText(l, fileError)}（${elapsed}ms，${if (everPlayed) "已出首帧" else "未出首帧"}）"
                jvmLog("MPV", detail)
                _state.value = PlayState.Error
                _events.tryEmit(PlayerEvent.Error(detail))
            }
            else -> { } // stop / quit / redirect 是我们自己换一路或重定向，不往外报
        }
    }

    private fun onPropertyChange(l: MpvLib, c: Pointer, data: Pointer?) {
        if (data == null) return
        // mpv_event_property 布局（x64）：char 指针 name 在 0，int format 在 8，void 指针 data 在 16
        val name = try { data.getPointer(0)?.getString(0, "UTF-8") } catch (_: Throwable) { null } ?: return
        val format = try { data.getInt(8) } catch (_: Throwable) { MPV_FORMAT_NONE }
        val value = try { data.getPointer(16) } catch (_: Throwable) { null }
        fun dbl(): Double? = if (format == MPV_FORMAT_DOUBLE && value != null) {
            try { value.getDouble(0) } catch (_: Throwable) { null }
        } else null
        fun flag(): Boolean? = if (format == MPV_FORMAT_FLAG && value != null) {
            try { value.getInt(0) != 0 } catch (_: Throwable) { null }
        } else null
        when (name) {
            "time-pos" -> dbl()?.let { sec ->
                val ms = (sec * 1000).toLong()
                if (ms != positionCacheMs) {
                    positionCacheMs = ms
                    lastActivityMs = System.currentTimeMillis()
                }
            }
            "duration" -> dbl()?.let { durationCacheMs = (it * 1000).toLong().coerceAtLeast(0L) }
            "demuxer-cache-time" -> bufferedCacheMs = dbl()?.let { (it * 1000).toLong() } ?: -1L
            "pause" -> flag()?.let { p ->
                mpvPaused = p
                if (!p && everPlayed && !userPausedFlag && !endedFlag && _state.value == PlayState.Paused) {
                    _state.value = PlayState.Playing
                    _events.tryEmit(PlayerEvent.Playing)
                }
            }
            "paused-for-cache" -> flag()?.let { b ->
                if (b != pausedForCache) {
                    pausedForCache = b
                    lastActivityMs = System.currentTimeMillis()
                }
            }
            "seeking" -> flag()?.let { seekingFlag = it }
            "eof-reached" -> flag()?.let { if (it) endedFlag = true }
            "cache-buffering-state" -> lastActivityMs = System.currentTimeMillis()
            "track-list" -> mpvLock.withLock { if (ctx === c) refreshTracksLocked(l, c) }
            "video-params" -> mpvLock.withLock { if (ctx === c) refreshVideoSizeLocked(l, c) }
        }
    }

    /** 首帧（或纯音频起播）到达：只报一次 Playing。渲染线程和事件线程都可能调，靠 everPlayed 闩住。 */
    private fun markStarted() {
        if (entryGen != playGen.get()) return
        synchronized(this) {
            if (everPlayed) return
            everPlayed = true
        }
        lastActivityMs = System.currentTimeMillis()
        _state.value = if (userPausedFlag) PlayState.Paused else PlayState.Playing
        _events.tryEmit(PlayerEvent.Playing)
    }

    // ---- 渲染线程 ----

    /**
     * 轮询 update 标志出帧：render 到后备原生内存（持锁，与命令串行），拷进 [frames] 时不持锁
     * （后备内存只有本线程碰）。暂停时 mpv 只在 seek 后给新帧，标志照样会来，不用特判。
     */
    private fun renderLoop(l: MpvLib) {
        var frameMem: Memory? = null
        var frameCap = 0
        // render 参数数组和各参数值内存预分配复用，每帧只改尺寸 / 步长 / 指针
        val params = Memory(16L * 5)
        val sizeMem = Memory(8)
        val formatMem = Memory(5).apply { setString(0, "bgr0", "UTF-8") }
        val strideMem = Memory(8)
        fun setParam(idx: Int, type: Int, ptr: Pointer?) {
            params.setInt(idx * 16L, type)
            params.setPointer(idx * 16L + 8, ptr)
        }
        while (running.get()) {
            val rc = rctx
            val c = ctx
            if (rc == null || c == null || currentAudioOnly) {
                Thread.sleep(20)
                continue
            }
            val flags = try {
                mpvLock.withLock { if (rctx === rc) l.mpv_render_context_update(rc) else 0L }
            } catch (_: Throwable) { 0L }
            if (flags and MPV_RENDER_UPDATE_FRAME == 0L) {
                Thread.sleep(5)
                continue
            }
            if (renderW <= 0 || renderH <= 0) {
                mpvLock.withLock { if (ctx === c) refreshVideoSizeLocked(l, c) }
                if (renderW <= 0 || renderH <= 0) {
                    Thread.sleep(10)
                    continue
                }
            }
            val w = renderW
            val h = renderH
            val need = w * h * 4
            if (frameMem == null || frameCap < need) {
                frameMem = Memory(need.toLong())
                frameCap = need
            }
            val mem = frameMem!!
            sizeMem.setInt(0, w)
            sizeMem.setInt(4, h)
            strideMem.setLong(0, (w * 4).toLong())
            setParam(0, MPV_RENDER_PARAM_SW_SIZE, sizeMem)
            setParam(1, MPV_RENDER_PARAM_SW_FORMAT, formatMem)
            setParam(2, MPV_RENDER_PARAM_SW_STRIDE, strideMem)
            setParam(3, MPV_RENDER_PARAM_SW_POINTER, mem)
            setParam(4, MPV_RENDER_PARAM_INVALID, null)
            val gen = sinkGen
            val ret = try {
                mpvLock.withLock { if (rctx === rc && running.get()) l.mpv_render_context_render(rc, params) else -1 }
            } catch (_: Throwable) { -1 }
            if (ret < 0) {
                Thread.sleep(10)
                continue
            }
            // bgr0 内存序就是 BGRA（第 4 字节填充），与 VideoFrameSink 的约定一致
            frames.pushFrame(gen, w, h) { arr -> mem.read(0, arr, 0, need) }
            lastActivityMs = System.currentTimeMillis()
            if (gen == sinkGen) markStarted()
        }
    }

    /** 读 video-params 定渲染尺寸：用显示尺寸（dw/dh，已含像素宽高比），封顶 1920×1080 且取偶数。须持锁。 */
    private fun refreshVideoSizeLocked(l: MpvLib, c: Pointer) {
        val dw = getInt64Locked(l, c, "video-params/dw") ?: getInt64Locked(l, c, "dwidth")
            ?: getInt64Locked(l, c, "video-params/w") ?: getInt64Locked(l, c, "width") ?: 0L
        val dh = getInt64Locked(l, c, "video-params/dh") ?: getInt64Locked(l, c, "dheight")
            ?: getInt64Locked(l, c, "video-params/h") ?: getInt64Locked(l, c, "height") ?: 0L
        if (dw <= 0 || dh <= 0) return
        var w = dw.toInt()
        var h = dh.toInt()
        if (w > 1920 || h > 1080) {
            val k = minOf(1920.0 / w, 1080.0 / h)
            w = (w * k).toInt()
            h = (h * k).toInt()
        }
        w = (w / 2 * 2).coerceAtLeast(2)
        h = (h / 2 * 2).coerceAtLeast(2)
        if (w == renderW && h == renderH) return
        renderW = w
        renderH = h
        val aspect = dw.toFloat() / dh.toFloat()
        scope.launch {
            frames.displayAspect = aspect
            frames.sampleAspect = 0f
            frames.visibleW = w
            frames.visibleH = h
        }
    }

    /** 外挂字幕逐个 sub-add 并选中最后一个（同一路只加一次，换集时 appliedSubUris 已清）。须持锁。 */
    private fun applyExternalSubsLocked(l: MpvLib, c: Pointer) {
        for (sub in externalSubs) {
            val uri = sub.uri
            if (uri.isBlank()) continue
            val fresh = synchronized(appliedSubUris) { appliedSubUris.add(uri) }
            if (!fresh) continue
            val path = if (uri.startsWith("file:", true)) mpvFileUrlToPath(uri) else uri
            val ret = commandLocked(l, c, "sub-add", path, "select")
            if (ret < 0) jvmLog("MPV", "外挂字幕加载失败：${sub.name.ifBlank { uri }}（${errorText(l, ret)}）")
        }
    }

    // ---- 音轨 / 字幕轨（track-list node 解析） ----

    /**
     * 读 track-list（node 数组，每项是 map：id / type / title / lang / selected 等）刷到 [trackList]。
     * node 布局（x64）：联合体指针在 0，int format 在 8，共 16 字节；node_list 是 int num 在 0、
     * values 指针在 8、keys 指针在 16。读完必须 mpv_free_node_contents 释放。须持锁。
     */
    private fun refreshTracksLocked(l: MpvLib, c: Pointer) {
        val node = Memory(16)
        val ret = try { l.mpv_get_property(c, utf8z("track-list"), MPV_FORMAT_NODE, node) } catch (_: Throwable) { -1 }
        if (ret < 0) return
        try {
            val list = parseTrackList(node)
            _tracks.value = list
        } catch (_: Throwable) {
            // 解析失败就当没有轨道信息，界面会明说不支持，不影响播放
        } finally {
            try { l.mpv_free_node_contents(node) } catch (_: Throwable) { }
        }
    }

    private fun parseTrackList(node: Pointer): List<TrackInfo> {
        if (node.getInt(8) != MPV_FORMAT_NODE_ARRAY) return emptyList()
        val listPtr = node.getPointer(0) ?: return emptyList()
        val num = listPtr.getInt(0)
        val values = listPtr.getPointer(8) ?: return emptyList()
        val out = ArrayList<TrackInfo>()
        var audioIdx = 0
        var subIdx = 0
        for (i in 0 until num) {
            val item = values.share(i * 16L)
            if (item.getInt(8) != MPV_FORMAT_NODE_MAP) continue
            val map = readNodeMap(item.getPointer(0) ?: continue)
            val type = map["type"] as? String ?: continue
            val kind = when (type) {
                "audio" -> TrackKind.Audio
                "sub" -> TrackKind.Text
                else -> continue
            }
            val id = (map["id"] as? Long) ?: continue
            val title = (map["title"] as? String).orEmpty()
            val lang = (map["lang"] as? String).orEmpty()
            val codec = (map["codec"] as? String).orEmpty()
            val selected = (map["selected"] as? Boolean) == true
            val external = (map["external"] as? Boolean) == true
            val label = when {
                title.isNotBlank() -> title
                kind == TrackKind.Audio -> "音轨 ${++audioIdx}" + if (lang.isNotBlank()) "（$lang）" else ""
                else -> "字幕 ${++subIdx}" + if (lang.isNotBlank()) "（$lang）" else ""
            } + if (external) "（外挂）" else if (codec.isNotBlank() && title.isNotBlank()) "（$codec）" else ""
            out += TrackInfo(id = id.toString(), kind = kind, label = label, language = lang, selected = selected)
        }
        return out
    }

    /** node_map 转成普通 Map：值只取 string / int64 / flag / double 四种，其余忽略。 */
    private fun readNodeMap(listPtr: Pointer): Map<String, Any> {
        val num = listPtr.getInt(0)
        val values = listPtr.getPointer(8) ?: return emptyMap()
        val keys = listPtr.getPointer(16) ?: return emptyMap()
        val out = HashMap<String, Any>()
        for (i in 0 until num) {
            val key = keys.getPointer(i * 8L)?.getString(0, "UTF-8") ?: continue
            val v = values.share(i * 16L)
            when (v.getInt(8)) {
                MPV_FORMAT_STRING -> v.getPointer(0)?.getString(0, "UTF-8")?.let { out[key] = it }
                MPV_FORMAT_INT64 -> out[key] = v.getLong(0)
                MPV_FORMAT_FLAG -> out[key] = v.getInt(0) != 0
                MPV_FORMAT_DOUBLE -> out[key] = v.getDouble(0)
            }
        }
        return out
    }

    override fun selectTrack(id: String?, kind: TrackKind) = withMpv { l, c ->
        when (kind) {
            TrackKind.Audio -> setPropLocked(l, c, "aid", id ?: "auto")
            TrackKind.Text -> setPropLocked(l, c, "sid", id ?: "no")
        }
        refreshTracksLocked(l, c)
    }

    override fun setSubtitleFontScale(scale: Float) {
        if (scale <= 0f) return
        subFontScale = scale
        withMpv { l, c -> setPropLocked(l, c, "sub-scale", scale.toString()) }
    }

    override fun setSubtitleOffsetMs(ms: Long) {
        subOffsetMs = ms
        withMpv { l, c -> setPropLocked(l, c, "sub-delay", fmtSec(ms)) }
    }

    override fun setExternalSubtitles(list: List<ExternalSubtitle>) {
        externalSubs = list
        // 已经在播就立刻挂上；还没起播的等 FILE_LOADED 时统一加
        if (everPlayed) withMpv { l, c ->
            applyExternalSubsLocked(l, c)
            refreshTracksLocked(l, c)
        }
    }

    /** 持锁拿到 lib 和 ctx 才执行（没建好实例时静默跳过，控制方法共用）。 */
    private inline fun withMpv(block: (MpvLib, Pointer) -> Unit) {
        mpvLock.withLock {
            val l = lib ?: return
            val c = ctx ?: return
            block(l, c)
        }
    }

    // ---- 控制 ----

    override fun play() = resume()

    fun resume() {
        if (released) return
        userPausedFlag = false
        if (endedFlag && lastPlayUrl.isNotBlank()) {
            // keep-open=no，播完文件已卸载，seek 回不去：同地址从头重开
            val myGen = playGen.incrementAndGet()
            _state.value = PlayState.Loading
            openMpv(lastPlayUrl, lastProxied, lastUa, lastReferer, lastHeaders, 0L, lastRate, currentAudioOnly, lastVod, myGen)
            return
        }
        withMpv { l, c -> setPropLocked(l, c, "pause", "no") }
    }

    override fun pause() {
        userPausedFlag = true
        withMpv { l, c -> setPropLocked(l, c, "pause", "yes") }
        if (everPlayed && !endedFlag) {
            _state.value = PlayState.Paused
            _events.tryEmit(PlayerEvent.Paused)
        }
    }

    /** 按用户意图切换（不看刚调完的异步状态）。返回切换后是否「用户暂停」。 */
    override fun togglePause(): Boolean {
        return if (userPausedFlag || (everPlayed && !isPlaying && !isBuffering)) {
            resume(); false
        } else {
            pause(); true
        }
    }

    override fun seekTo(positionMs: Long) {
        val target = positionMs.coerceAtLeast(0L)
        if (!everPlayed) {
            // 还没出首帧：记下等 FILE_LOADED 补 seek，同时 start 属性和 seek 命令都下（哪个生效算哪个）
            pendingSeekMs = target
            withMpv { l, c ->
                setPropLocked(l, c, "start", fmtSec(target))
                commandLocked(l, c, "seek", fmtSec(target), "absolute")
            }
            return
        }
        // 2027-01-01：拖进度按关键帧跳（mpv 手册：精确跳要从前一关键帧解到落点，慢）；落点可能早几秒，用户同意。
        // 起播前的续播 seek（上面）仍精确。
        withMpv { l, c -> commandLocked(l, c, "seek", fmtSec(target), "absolute+keyframes") }
        lastActivityMs = System.currentTimeMillis()
    }

    override fun seekBy(deltaMs: Long) {
        val dur = durationMs
        var target = (positionMs + deltaMs).coerceAtLeast(0L)
        if (dur > 0) target = target.coerceAtMost((dur - 1000).coerceAtLeast(0L))
        seekTo(target)
    }

    override fun setSpeed(speed: Float) {
        lastRate = if (speed > 0f) speed else 1f
        withMpv { l, c -> setPropLocked(l, c, "speed", lastRate.toString()) }
    }

    /** 软恢复（暂停→继续），看门狗卡住时用；期间不往外报 Paused / Playing。 */
    override fun nudge() {
        if (userPausedFlag || ctx == null) return
        val myGen = playGen.get()
        withMpv { l, c -> setPropLocked(l, c, "pause", "yes") }
        scope.launch {
            delay(350)
            if (playGen.get() == myGen && !userPausedFlag && !released) {
                withMpv { l, c -> setPropLocked(l, c, "pause", "no") }
            }
        }
    }

    /** 同一地址从当前进度原地重开（不换源不换线）。 */
    override fun reopenAtCurrent(keepPosition: Boolean): Boolean {
        if (lastPlayUrl.isBlank() || userPausedFlag || released) return false
        val pos = if (!keepPosition) 0L
        else positionMs.takeIf { it > 0L } ?: pendingSeekMs.takeIf { it > 0L } ?: lastStartMs
        val myGen = playGen.incrementAndGet()
        return try {
            openMpv(lastPlayUrl, lastProxied, lastUa, lastReferer, lastHeaders, pos, lastRate, currentAudioOnly, lastVod, myGen)
            true
        } catch (_: Throwable) {
            false
        }
    }

    override fun stop() {
        startJob?.cancel()
        watchdog.stop()
        playGen.incrementAndGet()
        entryGen = -1
        everPlayed = false
        endedFlag = false
        userPausedFlag = false
        pausedForCache = false
        seekingFlag = false
        pendingSeekMs = 0L
        mpvLock.withLock {
            val l = lib
            val c = ctx
            if (l != null && c != null) {
                try { commandLocked(l, c, "stop") } catch (_: Throwable) { }
            }
        }
        frames.reset()
        sinkGen = frames.generation
        _tracks.value = emptyList()
        _state.value = PlayState.Idle
    }

    /**
     * 彻底释放：先停两条线程再销毁 mpv。顺序不能反——render 线程可能正持锁 render、
     * 事件线程可能正持锁读轨道表，先 join 它们（不持锁等，免得死锁），最后才 free / terminate。
     * wait_event 超时 0.1 秒 + wakeup，事件线程最迟约 0.1 秒退出；join 都带超时兜底，绝不卡死界面。
     */
    override fun release() {
        if (released) return
        released = true
        stop()
        if (current === this) current = null
        running.set(false)
        val l = lib
        val c = ctx
        if (l != null && c != null) {
            try { l.mpv_wakeup(c) } catch (_: Throwable) { }
        }
        val et = eventThread
        val rt = renderThread
        eventThread = null
        renderThread = null
        try { et?.join(1500) } catch (_: InterruptedException) { }
        try { rt?.join(1500) } catch (_: InterruptedException) { }
        if (et?.isAlive == true || rt?.isAlive == true) {
            jvmLog("MPV", "释放时线程未退出，放弃销毁 mpv 实例（宁可漏掉也不能 use-after-free）")
            scope.cancel()
            return
        }
        mpvLock.withLock {
            val rc = rctx
            rctx = null
            ctx = null
            if (l != null && rc != null) {
                try { l.mpv_render_context_free(rc) } catch (_: Throwable) { }
            }
            if (l != null && c != null) {
                try { l.mpv_terminate_destroy(c) } catch (_: Throwable) { }
            }
        }
        scope.cancel()
    }

    /** 音量热键 / 手势调完 [volume] 后调这个，把新音量写进正在播的 mpv。 */
    fun applyVolume() = withMpv { l, c ->
        setPropLocked(l, c, "volume", (volume * 100f).toInt().coerceIn(0, 100).toString())
        setPropLocked(l, c, "mute", "no")
    }

    /** 冒烟诊断：当前音轨 / 字幕轨 / 音量。 */
    fun audioDiag(): String {
        val l = lib ?: return "audio=nolib"
        val c = ctx ?: return "audio=noplayer"
        return mpvLock.withLock {
            fun prop(name: String): String {
                val p = try { l.mpv_get_property_string(c, utf8z(name)) } catch (_: Throwable) { null }
                    ?: return "?"
                val s = try { p.getString(0, "UTF-8") } catch (_: Throwable) { "?" }
                try { l.mpv_free(p) } catch (_: Throwable) { }
                return s ?: "?"
            }
            "aid=${prop("aid")} sid=${prop("sid")} volume=${prop("volume")} mute=${prop("mute")} tracks=${_tracks.value.size}"
        }
    }

    companion object {
        private const val DEFAULT_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
        /** 播放音量 0..1（桌面没有系统音量接口，手势 / 滚轮 / ± 键调的是播放器音量，跨集保留）。 */
        @Volatile var volume: Float = 1f
        /** 最近在播的引擎（音量热键用）。 */
        @Volatile var current: MpvDesktopEngine? = null
    }
}

/** 请求头里按名取值（不区分大小写）。 */
private fun mpvHeaderValue(headers: Map<String, String>, name: String): String {
    headers[name]?.let { return it }
    for ((k, v) in headers) if (k.equals(name, ignoreCase = true)) return v
    return ""
}

/** Authorization: Basic → http://user:pass@host/…（mpv 的 HTTP 层认这种写法；只在内存里拼）。 */
private fun mpvEmbedBasicAuth(url: String, headers: Map<String, String>): String {
    val auth = mpvHeaderValue(headers, "Authorization")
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

/** file:// 本地路径 → 普通路径（外挂字幕 sub-add 用；Windows 盘符路径去掉多余斜杠并解百分号编码）。 */
private fun mpvFileUrlToPath(url: String): String {
    var p = url.substringAfter("file:").trimStart('/')
    val win = p.length > 1 && p[1] == ':'
    if (!win) p = "/$p"
    return try {
        java.net.URLDecoder.decode(p, "UTF-8")
    } catch (_: Exception) {
        p
    }
}
