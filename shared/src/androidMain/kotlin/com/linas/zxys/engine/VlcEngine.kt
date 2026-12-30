package com.linas.zxys.engine

import com.linas.zxys.data.PlayerConfig

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.os.SystemClock
import android.view.View
import com.linas.zxys.data.CrashLog
import org.videolan.libvlc.interfaces.IVLCVout
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout

/**
 * 来源 android data/VlcEngine.kt（fix16，原样搬入；只加了 isUserPaused 读口）。PlayerEngine 适配见 VlcPlayerEngine.kt。
 *
 * 12.38：唯一播放器（LibVLC 3.6.0）。点播、直播、音乐、KTV、云盘音频全走它，
 * ExoPlayer/Media3 已整个拿掉。LibVLC 懒创建：不播时根本不建实例，不占内存不拖启动。
 * 回调一律 post 到主线程，调用方直接改 Compose 状态就行。
 *
 * 12.38：按用途分三档调优（选项名逐个对 libvlc-all 3.6.0 的 libvlc.so 字符串核过，
 * 都在；libvlc 3.6 没有 :http-header 选项，所以请求头只能走下面三条路）：
 * 直播要换台快、缓存不能太大，但他家网一抖就卡、缓存不能太小——网络缓存 1000ms；
 * 点播可以等一等求稳——网络缓存 5000ms；音乐是纯音频——500ms 就够。
 * 三档都开 http-reconnect（网一抖断了自动重连）；视频两档开硬件解码 + 掉帧/跳帧
 *（老机器解不动时丢帧保音画同步，不硬扛）。
 */
enum class VlcProfile {
    LIVE,
    VOD,
    MUSIC
}

class VlcEngine(context: Context, private val profile: VlcProfile = VlcProfile.VOD) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var libVlc: LibVLC? = null
    private var mediaPlayer: MediaPlayer? = null
    private var pendingSeekMs = 0L
    // 12.30：起播看门狗——这路播起来过没有（收到 Playing 即 true）。
    private var everPlayed = false
    // 12.51：用户按过暂停没有（pause() 置真、resume()/stop() 清掉）。起播看门狗
    // 只认它——加载中按暂停后，看门狗不再把播顶起来。
    private var userPaused = false
    /** 2a：给 PlayerEngine 适配层读（看门狗认它）。 */
    val isUserPaused: Boolean get() = userPaused
    private var playWatchdog: Runnable? = null
    private var watchdogShots = 0
    // 12.34：这次起播的时刻（报错时算耗时用）。
    private var playStartMs = 0L
    // 12.39：等 surface 建好再播的一次性回调（见 play()）；stop() 里摘掉。
    private var surfaceReadyCallback: IVLCVout.Callback? = null
    // 12.38：画面贴上没有——纯音频没贴画面，stop() 里别调 detachViews。
    private var viewsAttached = false
    // fix13：上一次 play() 的参数（卡死看门狗原地重开同一地址用）。
    private var lastLayout: VLCVideoLayout? = null
    private var lastUrl: String = ""
    private var lastUa: String = ""
    private var lastReferer: String = ""
    private var lastHeaders: Map<String, String> = emptyMap()
    // fix13：软恢复（暂停→继续）期间的 Paused 事件不往外报——不是用户暂停，别亮大暂停。
    @Volatile
    private var nudging = false
    private var lastBufferPct = -1f
    // 0.2.2：layout 还没进窗口时排队的起播（进窗口再播）；stop() 里摘掉。
    private var pendingAttach: Pair<View, View.OnAttachStateChangeListener>? = null
    // 0.2.2：兼容模式（上次起播时原生崩溃过 → 软解）。按引擎实例定，LibVLC 选项建实例时就固定了。
    // 0.2.5：0.2.3 在 x86 转译机（蓝叠）上强开兼容模式是错的——老版 12.50 同一个 libVLC 3.6.0、
    // 硬解 + SurfaceView 在蓝叠上播得好好的，反倒是 TextureView（libVLC 走 GLES 出画）在 Houdini 下出画 1 秒就原生崩。
    // translated 只留作足迹记录，不再改变播放方式。
    private val translated: Boolean = try { Build.SUPPORTED_ABIS.firstOrNull()?.startsWith("x86") == true } catch (_: Throwable) { false }
    private val safeMode: Boolean = CrashLog.isBlocked(SAFE_KEY)
    /** 0.4.16：电视（遥控器）设备——和 MainActivity / ExoVideoPolicy 同一判法。 */
    private val isTvDevice: Boolean = try {
        (appContext.getSystemService(Context.UI_MODE_SERVICE) as android.app.UiModeManager).currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
            appContext.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)
    } catch (_: Throwable) { false }
    private var riskyArmed = false

    /** fix13：引擎最后一次有动静（Opening / 缓冲百分比变化 / 时间前进）的墙钟时间。 */
    @Volatile
    var lastActivityMs: Long = 0L
        private set
    /** fix13：这一路真正调 play() 的墙钟时间（去广告预取之后）。 */
    @Volatile
    var playCalledWallMs: Long = 0L
        private set
    /** fix13：这一路 play() 时要求的起播进度（还没出首帧时换源/重试用它续播）。 */
    @Volatile
    var lastStartMs: Long = 0L
        private set
    /** fix13：这一路收到过 Playing 没有。 */
    val hasStarted: Boolean get() = everPlayed

    /** 播起来了（首帧出来）。 */
    var onPlaying: (() -> Unit)? = null
    /** 暂停了（用户按暂停 / 播被暂停）。与 onPlaying 对称，事件驱动置暂停标志。 */
    var onPaused: (() -> Unit)? = null
    /** 播失败 / 异常结束，参数是原因说明。 */
    var onError: ((String) -> Unit)? = null
    /** 播到自然结束（点播一集播完；直播不应该自然结束）。 */
    var onEnded: (() -> Unit)? = null

    val isPlaying: Boolean get() = try { mediaPlayer?.isPlaying == true } catch (_: Exception) { false }
    val positionMs: Long get() = try { mediaPlayer?.time ?: 0L } catch (_: Exception) { 0L }
    val durationMs: Long get() = try { mediaPlayer?.length ?: 0L } catch (_: Exception) { 0L }
    val seekable: Boolean get() = try { mediaPlayer?.isSeekable == true } catch (_: Exception) { false }
    // 12.38：正在缓冲（Buffering 事件，音乐卡死看门狗和“缓冲中…”在用）。
    @Volatile
    var isBuffering: Boolean = false
        private set

    private fun libVlcOptions(): ArrayList<String> = baseOptions().apply {
        // 画质增强（默认关）：VLC sharpen 锐化滤镜。硬解直出时滤镜要过一遍画面，费性能，
        // 只在用户开了开关才加；选项进了共享 LibVLC 的 key，开关变了下次起播建新实例生效。
        // 音量均衡（默认开）：normvol 动态归一，响压低小拉高；音频滤镜很轻，盒子可开。选项进共享实例 key，开关变下次起播生效。
        if (com.linas.zxys.data.AudioNormalize.enabled && profile != VlcProfile.MUSIC) {
            add("--audio-filter=normvol")
            add("--norm-max-level=0.9")
        }
        if (com.linas.zxys.data.VideoEnhance.enabled && profile != VlcProfile.MUSIC) {
            add("--video-filter=sharpen")
            add("--sharpen-sigma=0.12")
        }
        if (safeMode && profile != VlcProfile.MUSIC) {
            // 0.2.2 兼容模式：不走 MediaCodec，全软解（32 位老机型硬解 + surface 组合最容易原生崩）。
            remove("--avcodec-hw=any")
            add("--avcodec-hw=none")
            add("--codec=avcodec,all")
        }
    }

    private fun baseOptions(): ArrayList<String> = when (profile) {
        // 直播：换台要快、缓存别太大；但他家网一抖就卡，1000ms 是底线（VLC 默认值）。
        VlcProfile.LIVE -> arrayListOf(
            "--network-caching=1000",
            "--live-caching=300",
            "--file-caching=300",
            "--drop-late-frames",
            "--skip-frames",
            "--avcodec-hw=any",
            "--http-reconnect"
        )
        // 点播：0.4.25 缓存回升——0.4.20 把 5000 砍到 1500 后慢源一抖就冻住转圈（同源在别的播放器顺），
        // 回到 5000ms 厚缓冲扛抖动；起播会多等一两秒，换的是播中不卡。直播/音乐档不动。
        VlcProfile.VOD -> arrayListOf(
            "--network-caching=5000",
            "--live-caching=300",
            "--file-caching=1000",
            "--drop-late-frames",
            "--skip-frames",
            "--avcodec-hw=any",
            "--http-reconnect"
        )
        // 音乐：纯音频，500ms 就够，起播快。
        VlcProfile.MUSIC -> arrayListOf(
            "--network-caching=500",
            "--http-reconnect"
        )
    }

    private fun attachListener(mp: MediaPlayer) {
        mp.setEventListener { event ->
            when (event.type) {
                MediaPlayer.Event.Opening -> {
                    lastActivityMs = System.currentTimeMillis()
                }
                MediaPlayer.Event.TimeChanged -> {
                    lastActivityMs = System.currentTimeMillis()
                }
                MediaPlayer.Event.Playing -> {
                    if (!everPlayed) CrashLog.trail("播起来了（Playing）")
                    nudging = false
                    lastActivityMs = System.currentTimeMillis()
                    // 点播续播：开播前 setTime 不一定生效，首帧出来后再 seek 一次才稳。
                    val seek = pendingSeekMs
                    if (seek > 0) {
                        pendingSeekMs = 0
                        try { mp.time = seek } catch (_: Exception) { }
                    }
                    everPlayed = true
                    isBuffering = false
                    cancelPlayWatchdog()
                    postMain {
                        if (mediaPlayer === mp) onPlaying?.invoke()
                        // 0.2.2：出首帧后再稳 3 秒才算挂载 + 解码过关，收哨兵。
                        mainHandler.postDelayed({ if (mediaPlayer === mp) disarmRisky() }, 3000L)
                    }
                }
                // 12.51：Paused 事件——与 Playing 对称，暂停标志走事件驱动，不再靠
                // “调完立刻读 isPlaying”竞态；顺手清掉 isBuffering（pause 之前若正
                // 在缓冲，stale 的缓冲标志单独就能把转圈顶起来）。
                MediaPlayer.Event.Paused -> {
                    isBuffering = false
                    if (!nudging) postMain { if (mediaPlayer === mp) onPaused?.invoke() }
                }
                MediaPlayer.Event.Buffering -> {
                    val pct = event.buffering
                    isBuffering = pct < 100f
                    if (pct != lastBufferPct) {
                        lastBufferPct = pct
                        lastActivityMs = System.currentTimeMillis()
                    }
                }
                MediaPlayer.Event.EncounteredError -> {
                    CrashLog.trail("播放器报错（EncounteredError）")
                    cancelPlayWatchdog()
                    isBuffering = false
                    // 12.34：报错带上耗时和有没有出过首帧——立刻就错是网络/解析，
                    // 出过首帧才错是解码/中途断流；之前只有“播放出错”四个字，分不出来。
                    val elapsed = if (playStartMs > 0) SystemClock.elapsedRealtime() - playStartMs else -1
                    val detail = if (elapsed >= 0) {
                        "LibVLC 播放出错（${elapsed}ms，${if (everPlayed) "已出首帧" else "未出首帧"}）"
                    } else {
                        "LibVLC 播放出错"
                    }
                    postMain {
                        if (mediaPlayer === mp) {
                            disarmRisky()
                            onError?.invoke(detail)
                        }
                    }
                }
                MediaPlayer.Event.EndReached -> {
                    isBuffering = false
                    // 12.45：EndReached 也要取消起播看门狗——以前只有 Playing /
                    // EncounteredError 取消，死流发 EndReached 后看门狗还活着，1.5 秒
                    // 后对已结束的旧播放器再调一次 play()，死流重播、再发 EndReached、
                    // 播放页再 +1 集（2→6 的放大器）。归属校验同款：过期播放器的事件
                    // 不许再推进（postMain 投递有延迟，回调时可能已切到下一路）。
                    cancelPlayWatchdog()
                    postMain { if (mediaPlayer === mp) onEnded?.invoke() }
                }
            }
        }
    }

    fun play(layout: VLCVideoLayout, url: String, ua: String, referer: String, startMs: Long, speed: Float, headers: Map<String, String> = emptyMap()) {
        stop()
        CrashLog.trail("播放器 play（${profile}${if (safeMode) "，兼容模式" else ""}${if (translated) "，转译" else ""}）")
        // 0.2.2：layout 还没进窗口（Compose AndroidView 刚建好、还没 attach）就 attachViews，
        // libVLC 拿不到有效 surface / 尺寸，老机型（安卓 7.x、32 位）在这里原生崩。先排队，进窗口再播。
        if (!layout.isAttachedToWindow) {
            val listener = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    v.removeOnAttachStateChangeListener(this)
                    if (pendingAttach?.second !== this) return
                    pendingAttach = null
                    mainHandler.post {
                        try { play(layout, url, ua, referer, startMs, speed, headers) }
                        catch (t: Throwable) {
                            CrashLog.trail("libVLC 起播异常已拦：" + t.javaClass.simpleName)
                            onError?.invoke("libVLC 起播异常")
                        }
                    }
                }
                override fun onViewDetachedFromWindow(v: View) {}
            }
            CrashLog.trail("画面还没进窗口，排队")
            pendingAttach = layout to listener
            layout.addOnAttachStateChangeListener(listener)
            lastLayout = layout
            lastUrl = url; lastUa = ua; lastReferer = referer; lastHeaders = headers; lastStartMs = startMs
            return
        }
        lastLayout = layout
        lastUrl = url
        lastUa = ua
        lastReferer = referer
        lastHeaders = headers
        lastStartMs = startMs
        playCalledWallMs = System.currentTimeMillis()
        lastActivityMs = playCalledWallMs
        lastBufferPct = -1f
        // 0.2.2：原生崩溃哨兵——挂画面 + 硬解起播这段死了，下次启动自动进兼容模式。
        armRisky()
        step("取 LibVLC · " + ZxysAndroid.memLine())
        val lib = libVlc ?: sharedLibVlc(appContext, libVlcOptions(), translated).also { libVlc = it }
        step("建 MediaPlayer")
        val mp = MediaPlayer(lib)
        mediaPlayer = mp
        pendingSeekMs = startMs
        attachListener(mp)
        step("建 Media")
        val media = buildMedia(lib, url, ua, referer, headers)
        mp.media = media
        media.release()
        step("挂画面 attachViews")
        // 0.2.5：兼容模式只换软解，画面仍走 SurfaceView（和老版 12.50 一样）；TextureView 在转译机上会崩。
        mp.attachViews(layout, null, false, false)
        viewsAttached = true
        // 2b：画面比例（播放页「画面」胶囊），每一路起播都带上
        // 0.4.5：手机上「适应」画面歪 / 变形——libVLC 的 VideoHelper 按「系统方向」判横竖，系统方向和播放框实际形状
        // 不一致时（转屏那一下、分屏 / 小窗、折叠屏、手机横着播但系统还认竖屏）会把宽高对调再算画面尺寸。
        // 改成按播放框本身的宽高判（旧版只在电视上跑，电视永远横屏，碰不到）。
        // 0.4.16：电视上照 fix16 不调（fix16 只在电视跑，从不设这两样）：方向按播放框判只给手机 / 平板；
        // 画面比例只在用户改过（不是默认「适应」）时才设——默认路径和 fix16 一模一样，起播前少两次原生调用。
        if (!isTvDevice) try { mp.setUseOrientationFromBounds(true) } catch (_: Throwable) { }
        if (scaleType != MediaPlayer.ScaleType.SURFACE_BEST_FIT) try { mp.videoScale = scaleType } catch (_: Exception) { }
        try { mp.rate = speed } catch (_: Exception) { }
        playStartMs = SystemClock.elapsedRealtime()
        // 12.39：surface 建好再播——libvlc 3.6.0 的 MediaPlayer.play() 在 surface
        // 还没建好时只记 mPlayRequested 就直接 return（MediaPlayer.java
        // `if (mWindow.areSurfacesWaiting()) return;`，3.6.0 sources jar 核过），
        // 刚建好的 VLCVideoLayout 还没贴到窗口、surface 不存在，第一下 play()
        // 就这么被吞掉，只能等 1.5 秒看门狗补一次才播起来——Lin 13:09 报的就是这个。
        // 修法：先调一次 play()（surface 已建好就直接进了），同时挂一个一次性
        // IVLCVout 回调——surface 一建好（onSurfacesCreated）就立刻再调一次
        // play()，不用等看门狗；surface 本来就建好了的，回调永远不会触发，不会
        // 重复播。回调和 play() 都在主线程跑，中间插不进 surface 事件，不会漏。
        // 12.30 的看门狗只留作兜底（回调万一没触发，1.5 秒后还是补一次）。
        val vout = mp.vlcVout
        val readyCb = object : IVLCVout.Callback {
            override fun onSurfacesCreated(vout: IVLCVout) {
                // 别在这里直接 removeCallback——AWindow 正拿着回调列表在遍历，
                // 当场删会 ConcurrentModificationException；post 到主线程队尾再删。
                val self = this
                mainHandler.post {
                    try { vout.removeCallback(self) } catch (_: Exception) { }
                }
                if (surfaceReadyCallback === this) surfaceReadyCallback = null
                if (mediaPlayer === mp && !isPlaying) {
                    try { mp.play() } catch (_: Exception) { }
                }
            }
            override fun onSurfacesDestroyed(vout: IVLCVout) {
                val self = this
                mainHandler.post {
                    try { vout.removeCallback(self) } catch (_: Exception) { }
                }
                if (surfaceReadyCallback === this) surfaceReadyCallback = null
            }
        }
        surfaceReadyCallback = readyCb
        try { vout.addCallback(readyCb) } catch (_: Exception) { }
        step("起播 mp.play()")
        mp.play()
        // 12.30：自动播兜底——现在只是兜底（见上面 12.39）：起播后 1.5 秒 / 3.5 秒
        // 各复核一次，还没播起来（没收到过 Playing、isPlaying 仍 false）就再调一次
        // play()，和手动点 ▶ 是同一个动作。点播和直播都走这一个 play()，两边一起兜底。
        // fix13：everPlayed/isBuffering 已在开头 stop() 里清过；这里再清会和 VLC 线程上
        // 早到的 Playing 事件赛跑（把刚置真的 everPlayed 又写回 false）。
        armPlayWatchdog(mp)
    }

    /** 12.38：纯音频（音乐/KTV/云盘音频）——不贴画面，没有起播看门狗（没有 surface 可等）。 */
    fun playAudio(url: String, headers: Map<String, String> = emptyMap(), startMs: Long = 0L, speed: Float = 1f) {
        stop()
        val lib = libVlc ?: sharedLibVlc(appContext, libVlcOptions(), translated).also { libVlc = it }
        val mp = MediaPlayer(lib)
        mediaPlayer = mp
        pendingSeekMs = startMs
        attachListener(mp)
        val media = buildMedia(lib, url, "", "", headers)
        mp.media = media
        media.release()
        try { mp.rate = speed } catch (_: Exception) { }
        playStartMs = SystemClock.elapsedRealtime()
        mp.play()
    }

    /**
     * 12.38：请求头进 VLC 的三条路（libvlc 3.6 没有 :http-header 选项，别的头传不进去）：
     * User-Agent → :http-user-agent；Referer → :http-referrer；
     * Authorization: Basic → 嵌进 URL（http://user:pass@host/...，VLC 的 HTTP 层认这种写法）。
     * 显式传的 ua/referer 优先，headers 里的是兜底（spider 回包的键大小写不定，按名忽略大小写取）。
     */
    private fun buildMedia(lib: LibVLC, url: String, ua: String, referer: String, headers: Map<String, String>): Media {
        val effUa = ua.ifBlank { headerValue(headers, "User-Agent") }
        val effReferer = referer.ifBlank { headerValue(headers, "Referer") }
        val media = Media(lib, Uri.parse(embedBasicAuth(url, headers)))
        // fix15：撤掉 fix14 的 :adaptive-logic=highest（网速跟不上也硬拉最高码率 → 卡），回 VLC 默认自适应。
        // 2026-12-29 魔盒兜底崩：本地列表（爱奇艺直取 iqiyi_*.m3u8 / 去广告 adfree_*.m3u8）分片
        // 时间戳不连续时 adaptive FakeESOut 断言 SIGABRT。关时钟同步/抖动让它按分片顺序走，
        // 列表侧已在 PlatformDirect.sanitizePlaylist 清洗，这里再兜一层。
        val lowUrl = url.lowercase()
        if (lowUrl.startsWith("file:") && lowUrl.contains(".m3u8")) {
            media.addOption(":clock-synchro=0")
            media.addOption(":clock-jitter=0")
        }
        // 0.4.36 魔盒：盒子路径播本地 m3u8 先走 avformat（ffmpeg hls 解复用），不进 adaptive（FakeESOut 断言崩点）
        val boxOpts = VlcBoxHls.options(url)
        for (o in boxOpts) media.addOption(o)
        if (boxOpts.isNotEmpty()) CrashLog.trail("libVLC 盒子本地列表：先试 avformat（ffmpeg hls），打不开再走 adaptive")
        if (effUa.isNotBlank()) media.addOption(":http-user-agent=$effUa")
        if (effReferer.isNotBlank()) media.addOption(":http-referrer=$effReferer")
        return media
    }

    /** 起播看门狗：复核一次，没播起来再补一次 play()，最多补两下（数字见 PlayerConfig）。 */
    private fun armPlayWatchdog(mp: MediaPlayer) {
        cancelPlayWatchdog()
        watchdogShots = 0
        val task = object : Runnable {
            override fun run() {
                if (mediaPlayer !== mp || everPlayed) return
                watchdogShots++
                // 12.51：用户已暂停时不再补 play()——之前加载中按暂停，1.5 秒后
                // 看门狗会把播又顶起来。
                if (!isPlaying && !userPaused) {
                    try { mp.play() } catch (_: Exception) { }
                }
                if (watchdogShots < PlayerConfig.playRecheckMaxShots && !everPlayed) {
                    playWatchdog = this
                    mainHandler.postDelayed(this, PlayerConfig.playRecheckIntervalMs)
                }
            }
        }
        playWatchdog = task
        mainHandler.postDelayed(task, PlayerConfig.playRecheckFirstMs)
    }

    private fun cancelPlayWatchdog() {
        playWatchdog?.let { mainHandler.removeCallbacks(it) }
        playWatchdog = null
    }

    /**
     * fix13：软恢复——和用户手动“暂停再继续”同一个动作（用户实测这样能把卡住的画面救回来），
     * 期间的 Paused 事件不往外报（不亮大暂停、不改用户暂停标志）。用户已暂停时不动。
     */
    fun nudge() {
        val mp = mediaPlayer ?: return
        if (userPaused) return
        nudging = true
        try { mp.pause() } catch (_: Exception) { }
        mainHandler.postDelayed({
            if (mediaPlayer === mp && !userPaused) {
                try { mp.play() } catch (_: Exception) { }
            }
            // Playing 事件会清 nudging；万一没来，2 秒后也清掉，别吞掉之后真正的暂停事件。
            mainHandler.postDelayed({ nudging = false }, 2000L)
        }, 350L)
    }

    /**
     * fix13：同一地址、从当前进度原地重开（不换源不换线）。没有上一路参数返回 false。
     * 用户暂停中不重开。
     */
    fun reopenAtCurrent(keepPosition: Boolean = true): Boolean {
        val layout = lastLayout ?: return false
        if (lastUrl.isBlank() || userPaused) return false
        val pos = if (!keepPosition) 0L else positionMs.takeIf { it > 0L } ?: pendingSeekMs.takeIf { it > 0L } ?: lastStartMs
        val rate = try { mediaPlayer?.rate ?: 1f } catch (_: Exception) { 1f }
        return try {
            play(layout, lastUrl, lastUa, lastReferer, pos, if (rate > 0f) rate else 1f, lastHeaders)
            true
        } catch (_: Exception) {
            false
        }
    }

    /** 2b：画面比例（适应/填充/16:9/4:3/原始），立即生效并记住给下一路。 */
    private var scaleType: MediaPlayer.ScaleType = MediaPlayer.ScaleType.SURFACE_BEST_FIT
    fun setScale(t: MediaPlayer.ScaleType) {
        scaleType = t
        try { mediaPlayer?.videoScale = t } catch (_: Exception) { }
    }

    /** fix13：已显示的画面帧数（读不到 -1）。用来发现“时间在走、画面卡住”。 */
    fun displayedFrames(): Int {
        val mp = mediaPlayer ?: return -1
        return try {
            val m = mp.media ?: return -1
            try {
                m.stats?.displayedPictures ?: -1
            } finally {
                try { m.release() } catch (_: Exception) { }
            }
        } catch (_: Throwable) {
            -1
        }
    }

    /**
     * fix13：播放/暂停切换，按用户意图走（不看异步的 isPlaying 刚调完的读数）：
     * 用户暂停着 → 继续；否则（在播 / 缓冲 / 加载中）→ 暂停。返回切换后是否“用户暂停”。
     */
    fun togglePause(): Boolean {
        return if (userPaused || (everPlayed && !isPlaying && !isBuffering && !nudging)) {
            resume()
            false
        } else {
            pause()
            true
        }
    }

    fun pause() {
        // 12.51：记下用户暂停（起播看门狗认它），并清掉 isBuffering——pause 之前
        // 若正在缓冲，stale 的缓冲标志会一直留在 true，单独把转圈顶起来。
        userPaused = true
        isBuffering = false
        try { mediaPlayer?.pause() } catch (_: Exception) { }
    }

    fun resume() {
        userPaused = false
        try { mediaPlayer?.play() } catch (_: Exception) { }
    }

    fun setRate(rate: Float) {
        try { mediaPlayer?.rate = rate } catch (_: Exception) { }
    }

    fun setTime(ms: Long) {
        // 还没出首帧时 setTime 可能被吞掉（播还没开始），先记下来、首帧出来再 seek 一次；
        // 出过首帧后直接设。AudioPlayer 播完立刻 seekTo（续播断点）走的就是这条。
        val target = ms.coerceAtLeast(0L)
        if (!everPlayed && mediaPlayer != null) {
            pendingSeekMs = target
            return
        }
        try { mediaPlayer?.time = target } catch (_: Exception) { }
    }

    fun seekBy(deltaMs: Long) {
        try {
            val mp = mediaPlayer ?: return
            val len = mp.length
            val target = if (len > 0) (mp.time + deltaMs).coerceIn(0L, len)
            else (mp.time + deltaMs).coerceAtLeast(0L)
            mp.time = target
        } catch (_: Exception) { }
    }

    /**
     * 停掉当前这一路（detach 画面 + 释放 MediaPlayer；LibVLC 实例留着下次复用）。
     * 审查第 4 条：libVLC 3.x 的 MediaPlayer.stop() 要等 input 线程退出，死流（HTTP 读
     * 没超时）能在主线程卡好几秒 → ANR。现在主线程只做摘回调、静音、detachViews
     * （必须在主线程），真正的 stop() + release() 丢到单线程后台执行器里按顺序做；
     * 新的 MediaPlayer 不用等旧的停完就能建（libVLC 允许多个播放器并存）。
     * 旧播放器的事件先断开（setEventListener(null)），且回调本来就校验 mediaPlayer === mp，
     * 过期事件不会推进播放页状态。
     */
    fun stop() {
        cancelPlayWatchdog()
        disarmRisky()
        pendingAttach?.let { (v, l) ->
            pendingAttach = null
            try { v.removeOnAttachStateChangeListener(l) } catch (_: Exception) { }
        }
        // 12.39：先摘掉等 surface 的回调——别让它在播放器已释放后还调 play()。
        surfaceReadyCallback?.let { cb ->
            surfaceReadyCallback = null
            try { mediaPlayer?.vlcVout?.removeCallback(cb) } catch (_: Exception) { }
        }
        everPlayed = false
        isBuffering = false
        userPaused = false
        nudging = false
        val old = mediaPlayer
        mediaPlayer = null
        pendingSeekMs = 0
        if (old != null) {
            try { old.setEventListener(null as MediaPlayer.EventListener?) } catch (_: Exception) { }
            // 后台 stop 之前先静音：执行器若被上一个卡死的 stop 堵住，旧这一路也别继续出声。
            try { old.setVolume(0) } catch (_: Exception) { }
            if (viewsAttached) {
                try { old.detachViews() } catch (_: Exception) { }
            }
            releaseInBackground(old)
        }
        viewsAttached = false
    }

    /**
     * 0.2.2：画面被拿掉（AndroidView onRelease / 换了新 layout）——当前播放器若挂在它上面，立刻 detachViews。
     * 不停播（音频继续），新画面来了由上层重开；看门狗原地重开也不会再用这个死 layout。
     */
    fun detachFrom(layout: VLCVideoLayout) {
        pendingAttach?.let { (v, l) ->
            if (v === layout) {
                pendingAttach = null
                try { v.removeOnAttachStateChangeListener(l) } catch (_: Exception) { }
            }
        }
        if (lastLayout !== layout) return
        lastLayout = null
        if (viewsAttached) {
            try { mediaPlayer?.detachViews() } catch (_: Exception) { }
            viewsAttached = false
        }
    }

    private fun armRisky() {
        if (safeMode || profile == VlcProfile.MUSIC) return
        riskyArmed = true
        CrashLog.beginRisky(SAFE_KEY, "安卓 ${Build.VERSION.RELEASE}（${Build.SUPPORTED_ABIS.firstOrNull() ?: "?"}）起播：挂画面 + 硬解")
    }

    /** 0.2.3：起播走到哪一步（哨兵在就更新哨兵文字，否则只记足迹）。 */
    private fun step(what: String) {
        if (riskyArmed) CrashLog.beginRisky(SAFE_KEY, "安卓 ${Build.VERSION.RELEASE} 起播：$what")
        else CrashLog.trail("起播：$what")
    }

    private fun disarmRisky() {
        if (!riskyArmed) return
        riskyArmed = false
        CrashLog.endRisky(SAFE_KEY)
    }

    /**
     * 0.4.10：LibVLC 实例进程内共用（按选项分档：直播 / 点播 / 音乐 / 兼容模式），这里不再 release。
     * 0.4.9 每开一个播放页（以及系统原生内核失败换 VLC 时）都新建一个 LibVLC，退出时在后台线程释放；
     * 蓝叠（x86 + houdini 转译 ARM）上日志里点播 → 直播每次都「建 LibVLC」，一边新建一边在后台销毁上一个，
     * 进 libvlc 的模块表 / 转译层是并发的，而且每个实例都要重新加载一遍插件（转译下慢且吃内存），
     * 直播 85 秒后进程无 Java 堆栈地死掉。共用后整个进程同一档只建一次，MediaPlayer 照旧每路新建、后台释放。
     */
    fun release() {
        stop()
        val lib = libVlc
        libVlc = null
        if (lib != null) releaseSharedLibVlc(lib, translated)
    }

    private fun releaseInBackground(mp: MediaPlayer) {
        try {
            releaseExecutor.execute {
                try { mp.stop() } catch (_: Throwable) { }
                try { mp.release() } catch (_: Throwable) { }
            }
        } catch (_: Throwable) {
            // 执行器不可用（理论上不会）：退回原来的同步做法。
            try { mp.stop() } catch (_: Throwable) { }
            try { mp.release() } catch (_: Throwable) { }
        }
    }

    private fun postMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post { block() }
    }

    private companion object {
        private val sharedLibs = HashMap<String, LibVLC>()
        private val sharedRefs = HashMap<String, Int>()

        /**
         * 0.4.10：同一组选项共用一个 LibVLC（见 [release]）。只在主线程调。
         * 0.4.16（天猫魔盒 512M：直播播过、点播一起播就原生崩）：引用计数。ARM 真机照 fix16——没人用了（播放页退出）
         * 就在后台释放线程上释放（排在它那些 MediaPlayer 的释放后面），点播时进程里不再同时留着直播档的 LibVLC；
         * 建新档前也先把别的闲置档放掉。x86 转译机（蓝叠）保持 0.4.10 的进程内常驻共用（那边一边建一边销毁会原生崩）。
         */
        fun sharedLibVlc(ctx: Context, opts: ArrayList<String>, translated: Boolean): LibVLC = synchronized(sharedLibs) {
            val key = opts.joinToString("\u0001")
            val have = sharedLibs[key]
            if (have != null) {
                sharedRefs[key] = (sharedRefs[key] ?: 0) + 1
                return have
            }
            if (!translated) {
                // 建新档前先放掉别的闲置档（引用为 0）
                val idle = sharedLibs.keys.filter { (sharedRefs[it] ?: 0) <= 0 }
                for (k in idle) sharedLibs.remove(k)?.let { old -> sharedRefs.remove(k); releaseLibInBackground(old) }
            }
            LibVLC(ctx, opts).also {
                sharedLibs[key] = it
                sharedRefs[key] = 1
                CrashLog.trail("建 LibVLC（进程内现有 ${sharedLibs.size} 个${if (translated) "，之后共用" else ""}）")
            }
        }

        /** 0.4.16：引擎释放时还引用；ARM 真机引用到 0 就后台释放（同 fix16 VlcEngine.release）。 */
        fun releaseSharedLibVlc(lib: LibVLC, translated: Boolean) = synchronized(sharedLibs) {
            val key = sharedLibs.entries.firstOrNull { it.value === lib }?.key ?: return@synchronized
            val n = ((sharedRefs[key] ?: 1) - 1).coerceAtLeast(0)
            sharedRefs[key] = n
            if (n == 0 && !translated) {
                sharedLibs.remove(key)
                sharedRefs.remove(key)
                releaseLibInBackground(lib)
                CrashLog.trail("释放 LibVLC（没人用了）")
            }
        }

        private fun releaseLibInBackground(lib: LibVLC) {
            try {
                releaseExecutor.execute { try { lib.release() } catch (_: Throwable) { } }
            } catch (_: Throwable) {
                try { lib.release() } catch (_: Throwable) { }
            }
        }

        /** 原生崩溃哨兵 key：命中后此机进兼容模式（设置里「解除停用」可恢复）。 */
        const val SAFE_KEY = "vlc:hw"
        // 审查第 4 条：所有引擎共用一个后台线程做 stop()/release()，按提交顺序串行执行
        //（守护线程，不挡进程退出）。
        val releaseExecutor: java.util.concurrent.ExecutorService =
            java.util.concurrent.Executors.newSingleThreadExecutor { r ->
                Thread(r, "vlc-release").apply { isDaemon = true }
            }
    }
}

/**
 * 0.4.36：电视盒子（Media3 不可用的老盒子，ZxysAndroid 置 [enabled]）上 libVLC 播「本地」m3u8
 * （爱奇艺平台直取 iqiyi_*.m3u8、去广告 adfree_*.m3u8）时，给 Media 加 `:demux=avformat,any`：
 * 先用 libavformat 的 hls 解复用（ffmpeg 自己拉分片、出时间戳），不进 VLC adaptive 模块——魔盒 12-28/12-30 两次现场都是
 * adaptive FakeESOut.cpp:535 applyTimestampContinuity 断言 "ts >= VLC_TICK_INVALID" SIGABRT。
 * `,any`：avformat 打不开（例如分片是 https——本工程 libvlc 3.6.0 / VLC 3.0.21 内置 ffmpeg 有 hls 解复用与 file/http 协议，
 * 没有 https/tls 协议）时按原优先级回到 adaptive，行为同 0.4.35。手机 / 其它电视不加（[enabled] 为 false）。
 * 沙箱核对（libvlc-all-3.6.0.aar 的 armeabi-v7a libvlc.so 字符串/符号）：Avformat demuxer、avformat-format、ff_hls_demuxer、
 * ff_file_protocol、ff_http_protocol 都在；VLC 3.0.x avformat_OpenDemux 被点名（force）时不走黑名单，按 .m3u8 扩展名 + #EXTM3U 探测 hls。
 */
internal object VlcBoxHls {
    @Volatile var enabled = false

    fun options(url: String, on: Boolean = enabled): List<String> {
        if (!on) return emptyList()
        val low = url.lowercase()
        val path = low.substringBefore('?').substringBefore('#')
        return if (low.startsWith("file:") && path.endsWith(".m3u8")) listOf(":demux=avformat,any") else emptyList()
    }
}

/** 请求头里按名取值（HTTP 头名不区分大小写；spider 回包的键大小写不定）。 */
private fun headerValue(headers: Map<String, String>, name: String): String {
    headers[name]?.let { return it }
    for ((k, v) in headers) if (k.equals(name, ignoreCase = true)) return v
    return ""
}

/**
 * 云盘认证头进 VLC：libvlc 3.6 没有 :http-header 选项（libvlc.so 字符串核过），
 * 只有 Authorization: Basic 能嵌进 URL（http://user:pass@host/...，VLC 的 HTTP
 * 层认这种写法）；其他头（Cookie 等）传不进去。只在内存里拼 URL，不记盘、不打日志。
 * URL 里已经带了账号信息时不重复嵌；账号密码里 @ : / 这类字符做 URL 编码。
 */
private fun embedBasicAuth(url: String, headers: Map<String, String>): String {
    val auth = headerValue(headers, "Authorization")
    if (!auth.startsWith("Basic ")) return url
    val token = auth.removePrefix("Basic ").trim()
    if (token.isEmpty()) return url
    val raw = try {
        String(android.util.Base64.decode(token, android.util.Base64.DEFAULT), Charsets.UTF_8)
    } catch (_: Exception) {
        return url
    }
    val colon = raw.indexOf(':')
    if (colon <= 0) return url
    val user = raw.substring(0, colon)
    val pass = raw.substring(colon + 1)
    if (user.isEmpty()) return url
    val schemeEnd = url.indexOf("://")
    if (schemeEnd < 0) return url
    val rest = url.substring(schemeEnd + 3)
    if ('@' in rest.substringBefore('/')) return url
    fun enc(s: String): String = try {
        java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    } catch (_: Exception) {
        s
    }
    return url.substring(0, schemeEnd + 3) + enc(user) + ":" + enc(pass) + "@" + rest
}
