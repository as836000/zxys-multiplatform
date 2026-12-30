package com.linas.zxys.ui.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.linas.zxys.data.AltLine
import com.linas.zxys.data.AltSource
import com.linas.zxys.data.AutoSwitchPlan
import com.linas.zxys.data.EpgProg
import com.linas.zxys.data.EpgStore
import com.linas.zxys.data.Episode
import com.linas.zxys.data.FavoriteLive
import com.linas.zxys.data.LiveChannel
import com.linas.zxys.data.MediaUrls
import com.linas.zxys.data.MergedChannel
import com.linas.zxys.data.PlayLine
import com.linas.zxys.data.PlaybackGuard
import com.linas.zxys.data.PlayerConfig
import com.linas.zxys.data.PlaylistParser
import com.linas.zxys.data.SearchFilter
import com.linas.zxys.data.VodClient
import com.linas.zxys.data.VodSource
import com.linas.zxys.data.nowMs
import com.linas.zxys.data.ParseResolver
import com.linas.zxys.data.PlatformDirect
import com.linas.zxys.data.SniffBlackBox
import com.linas.zxys.platform.AppLifecycle
import com.linas.zxys.platform.NowPlaying
import com.linas.zxys.platform.NowPlayingInfo
import com.linas.zxys.platform.PlayRequest
import com.linas.zxys.platform.PlayerEngine
import com.linas.zxys.platform.PlayerEvent
import com.linas.zxys.platform.VideoScale
import com.linas.zxys.platform.ExternalSubtitle
import com.linas.zxys.platform.FilePicker
import com.linas.zxys.platform.TrackInfo
import com.linas.zxys.platform.TrackKind
import com.linas.zxys.ui.AppModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull

/** 播放页参数。 */
sealed interface PlayerArgs

/**
 * 点播：[lines] 详情页全部线路（原样），[episodes] 当前线路的集（被点那集已解析成直链），
 * [altSources] 聚合搜索里同片别的源（fix16 起不自动换别的源，保留给手动/以后）。
 */
data class VodArgs(
    val title: String,
    val pic: String,
    val src: VodSource,
    val vodId: String,
    val lines: List<PlayLine>,
    val lineIndex: Int,
    val episodes: List<Episode>,
    val index: Int,
    val resumeMs: Long,
    val headers: Map<String, String> = emptyMap(),
    val altSources: List<AltSource> = emptyList(),
) : PlayerArgs

/** 直播：[channels] 当前源合并后的台（同名台多线路），[allChannels] 全部源的台（台单里切源用）。 */
data class LiveArgs(
    val sourceName: String,
    val channels: List<MergedChannel>,
    val index: Int,
    val allChannels: List<LiveChannel>,
    val sourceNames: List<String>,
) : PlayerArgs

/**
 * 播放页状态机：把旧版 PlayerActivity（fix16）的回退链原样搬到共享层——
 * 起播报错同地址重试一次 → 同源换下一线路（不自动换别的源）；真播完才下一集，否则原地重开；
 * 换线期间 switching=true（看门狗不判卡死）；直播 5 秒死流 / 播中缓冲 3 秒 / 死区 → 先换同台线路再换台（最多连换 3 次）；
 * 断点续播、进后台存断点停流、回前台原进度重起（音乐除外：后台不停流，锁屏可控）。注释里的版本号对应旧版的修复。
 */
class PlayerController(
    val args: PlayerArgs,
    private val app: AppModel,
    val engine: PlayerEngine,
    private val scope: CoroutineScope,
) {
    val isVod = args is VodArgs
    /** 音乐会话（zxmusic://，与 PlayerScreen 的判定一致）：整页按纯音频走，进后台不停流、锁屏可控；影视直播照旧停流。 */
    val isMusic: Boolean = (args as? VodArgs)?.episodes?.any { com.linas.zxys.ui.library.LazyPlay.isMusic(it.url) } == true
    private val vodArgs = args as? VodArgs
    private val liveArgs = args as? LiveArgs
    private val stores = app.stores

    // ---------------- 界面读的状态 ----------------
    var title by mutableStateOf(vodArgs?.title ?: "")
    var epName by mutableStateOf("")
    var positionMs by mutableLongStateOf(0L)
    var durationMs by mutableLongStateOf(0L)
    /** 0.4.11：真实缓冲位置（-1 = 内核给不出）。 */
    var bufferedMs by mutableLongStateOf(-1L)
    private val seekHold = com.linas.zxys.data.SeekHold()
    /** 0.4.11 下集预载：已为哪一集（代次 + 下标）发过预载。 */
    private var preloadedFor = -1 to -1
    private var preloadJob: Job? = null
    var playing by mutableStateOf(false)
    var buffering by mutableStateOf(true)
    var userPaused by mutableStateOf(false)
    var speed by mutableStateOf(if (isVod) stores.loadPlaySpeed() else 1f)
    var scale by mutableStateOf(VideoScale.Fit)
    val adFilterOn: Boolean get() = app.adFilterOn // 去广告默认开可关（设置→播放）
    // ---- 本期：字幕 / 音轨面板状态（按集记忆在 subtitle_prefs.json）----
    var tracks by mutableStateOf<List<TrackInfo>>(emptyList())
    var tracksSupported by mutableStateOf(engine.supportsTrackSelection)
    var subtitleFontScale by mutableStateOf(1f)
    /** 字幕延迟（毫秒，正延后、负提前，步进 0.5s）；按集记忆，默认 0 不改原行为。 */
    var subtitleOffsetMs by mutableLongStateOf(0L)
    var externalSubtitle by mutableStateOf<ExternalSubtitle?>(null)
    private var subPrefKey = ""
    private var currentSubPref: com.linas.zxys.data.Stores.SubtitlePref? = null
    private var pendingTrackApply = false
    /** 顶部居中小胶囊（已去除 N 段插播广告 / 正在换线路…）。 */
    var hint by mutableStateOf<String?>(null)
    private var hintJob: Job? = null

    // ---------------- 点播 ----------------
    var playList by mutableStateOf(vodArgs?.episodes ?: emptyList())
    var curIdx by mutableIntStateOf(vodArgs?.index?.coerceIn(0, (vodArgs.episodes.size - 1).coerceAtLeast(0)) ?: 0)
    var lines by mutableStateOf(vodArgs?.lines ?: emptyList())
    var currentLineName by mutableStateOf(vodArgs?.let { it.lines.getOrNull(it.lineIndex)?.name } ?: "")
    private var headers: Map<String, String> = vodArgs?.headers ?: emptyMap()
    private var currentSourceApi = vodArgs?.src?.api ?: ""
    private var currentVodId = vodArgs?.vodId ?: ""
    private val resolvedIdx = mutableSetOf<Int>().apply { vodArgs?.let { add(it.index) } }
    private val switchedIndices = mutableSetOf<Int>()
    private var vodSwitching = false
        set(v) { field = v; engine.switching = v }
    private var vodDead = false
    private var generation = 0
    private var firstFrameMs = 0L
    private var lastPlayUrl: String? = null
    private var currentUrl = ""
    private var lastStartPos = 0L
    private var firstPlay = true
    private var altTries = 0
    private var sessionAltFails = 0
    private val triedLines = mutableSetOf<String>()
    private val triedPlayUrls = mutableSetOf<String>()
    private val triedPairs = mutableSetOf<Pair<String, String>>()
    private val fallbackSources = mutableListOf<AltSource>()
    private var fallbackSearchTitle = ""
    private val altMutex = Mutex()
    private var adHintShownGen = -1
    private var startJob: Job? = null
    private var startWatchJob: Job? = null
    private var attemptStartMs = 0L

    /** 同源其他线路（12.25：当前线路以外的，全集列表）。 */
    private val altLines: List<AltLine> get() = lines.filter { it.name != currentLineName }.map { AltLine(it.name, it.episodes) }

    // ---------------- 直播 ----------------
    var channels by mutableStateOf(liveArgs?.channels ?: emptyList())
    var liveSourceName by mutableStateOf(liveArgs?.sourceName ?: "")
    var curCh by mutableIntStateOf(liveArgs?.index?.coerceIn(0, (liveArgs.channels.size - 1).coerceAtLeast(0)) ?: 0)
    var lineIdx by mutableIntStateOf(0)
    var epgMap by mutableStateOf<Map<String, List<EpgProg>>>(emptyMap())
    private var liveAutoTries = 0
    private val liveTriedLineIdx = mutableSetOf<Int>()
    private var liveWatchStart = 0L

    // ---------------- 卡死监测基线 ----------------
    private var lastPosMs = 0L
    private var lastAdvanceMs = 0L
    private var lastPosChangeMs = 0L
    private var lastFrames = -1
    private var lastFrameMoveMs = 0L
    private var lastStallFireMs = 0L

    // ---------------- 前后台 ----------------
    /** App 在后台（生命周期事实，音乐影视都记）。 */
    private var inBackground = false
    /**
     * 进后台时已把流停掉（只影视/直播）：起播、轮询、起播计时都认它，不认 inBackground。
     * 音乐进后台不停流，此标志恒 false，后台能播完自动切下一首、轮询照常更新进度。
     */
    private var bgStreamStopped = false
    private var bgPos = 0L
    private var bgWasPaused = false
    private var pauseOnNextPlaying = false
    /** 音乐最后一首真播完（锁屏按播放从头重播本首用）。 */
    private var musicEnded = false
    private var lastNowPlayingPushMs = 0L

    init {
        vodArgs?.let { a ->
            // fix10：初始已试（源，影片）：api 一份，源 id 一份
            triedPairs += a.src.api to a.vodId
            triedPairs += a.src.id to a.vodId
        }
    }

    // ---------------- 锁屏 / 耳机远程命令（音乐专用，回调身份存字段，dispose 时只清自己的） ----------------
    private val remotePlay: () -> Boolean = {
        when {
            !isMusic -> false
            userPaused -> { togglePause(); true }
            musicEnded || vodDead -> { vodDead = false; musicEnded = false; playAt(curIdx, 0, force = true); true }
            else -> { if (!playing) engine.play(); true }
        }
    }
    private val remotePause: () -> Boolean = {
        when {
            !isMusic -> false
            userPaused || musicEnded || vodDead -> true
            else -> { togglePause(); true }
        }
    }
    private val remoteToggle: () -> Boolean = {
        if (userPaused || musicEnded || vodDead) remotePlay() else remotePause()
    }
    private val remoteNext: () -> Boolean = {
        if (isMusic && curIdx < playList.lastIndex) { playAt(curIdx + 1, 0, force = true); true } else false
    }
    private val remotePrevious: () -> Boolean = {
        // 与音乐页上一首按钮一致：播过 3 秒先回本首开头
        when {
            !isMusic -> false
            positionMs > 3000 -> { seekTo(0); true }
            curIdx > 0 -> { playAt(curIdx - 1, 0, force = true); true }
            else -> { seekTo(0); true }
        }
    }
    private val remoteSeek: (Long) -> Boolean = { ms ->
        if (isMusic) { seekTo(ms); true } else false
    }

    // =========================================================================
    fun start() {
        if (isMusic) {
            NowPlaying.onPlay = remotePlay
            NowPlaying.onPause = remotePause
            NowPlaying.onToggle = remoteToggle
            NowPlaying.onNext = remoteNext
            NowPlaying.onPrevious = remotePrevious
            NowPlaying.onSeek = remoteSeek
        }
        scope.launch { engine.events.collect { onEvent(it) } }
        scope.launch {
            engine.trackList.collect { list ->
                tracks = list
                tracksSupported = engine.supportsTrackSelection
                if (tracksSupported) applyPendingTrackPref()
            }
        }
        scope.launch { pollLoop() }
        scope.launch {
            AppLifecycle.foreground.collect { fg -> if (fg) onForeground() else onBackground() }
        }
        if (isVod) {
            PlaybackGuard.onNewEpisode()
            playAt(curIdx, vodArgs!!.resumeMs)
            startBackgroundResolve()
        } else {
            scope.launch {
                epgMap = try { EpgStore.load() } catch (e: CancellationException) { throw e } catch (_: Throwable) { emptyMap() }
            }
            playLive(curCh, 0, force = true)
        }
    }

    /** 截图 / 预览：不起播，直接按引擎读数和第一集摆出界面。 */
    fun preview() {
        epName = playList.getOrNull(curIdx)?.name ?: ""
        positionMs = engine.positionMs
        durationMs = engine.durationMs
        playing = true
        buffering = false
        firstFrameMs = 1L
        showHint("已去除 2 段插播广告", 600_000)
    }

    fun dispose() {
        startWatchJob?.cancel()
        saveProgressNow()
        if (isMusic) {
            // 只清自己登记的远程命令（防新会话已登记时被旧页 dispose 误清），锁屏信息一并清掉
            if (NowPlaying.onPlay === remotePlay) NowPlaying.onPlay = null
            if (NowPlaying.onPause === remotePause) NowPlaying.onPause = null
            if (NowPlaying.onToggle === remoteToggle) NowPlaying.onToggle = null
            if (NowPlaying.onNext === remoteNext) NowPlaying.onNext = null
            if (NowPlaying.onPrevious === remotePrevious) NowPlaying.onPrevious = null
            if (NowPlaying.onSeek === remoteSeek) NowPlaying.onSeek = null
            NowPlaying.clear?.invoke()
        }
        try { engine.release() } catch (_: Throwable) { }
    }

    fun showHint(text: String?, ms: Long = 4000) {
        hintJob?.cancel()
        hint = text
        if (text != null) hintJob = scope.launch { delay(ms); hint = null }
    }

    // =========================================================================
    // 点播起播
    // =========================================================================

    /**
     * 用播放器播第 [idx] 集（换集/换线/换源/重试共用）。force=true 清掉“同地址只起一次”的记号（手动点的、原地重试）。
     * 12.45：换集时新预算（altTries/vodDead 清掉）；代次 +1，过期回调凭它认。
     */
    fun playAt(idx: Int, pos: Long, force: Boolean = false) {
        val ep = playList.getOrNull(idx) ?: return
        val newEpisode = firstPlay || idx != curIdx
        if (idx != curIdx) {
            altTries = 0
            vodDead = false
        }
        firstPlay = false
        musicEnded = false
        generation++
        val gen = generation
        curIdx = idx
        epName = ep.name
        loadSubPrefForCurrent()
        // 换歌先把锁屏信息换成新歌（解析直链期间也显示新歌名，进度从起播点算）
        if (isMusic) pushNowPlaying(posMs = pos, durMs = 0L, isPlayingNow = false)
        if (force) lastPlayUrl = null
        resetWatch()
        // 0.4.30：本次尝试起播计时——超时还没首帧就进兜底链（先同源、再下一源）；首帧到达、手动换集/换线/离开播放页都会取消。
        // 0.4.31 后修正：这里先起表兜住解析/嗅探卡死，引擎真正 play() 和换内核时再重置（见 armStartWatch 调用处）。
        armStartWatch(gen)
        startJob?.cancel()
        startJob = scope.launch {
            var url = ep.url
            val src = vodArgs!!.src
            try {
                if (src.isEngineKind && idx !in resolvedIdx && !MediaUrls.isLocalProxyUrl(url) && !(url.startsWith("http") && MediaUrls.looksLikeMediaUrl(url))) {
                    // 引擎源这集后台还没解析到：现解析（整段 30 秒）
                    val r = withTimeoutOrNull(PlayerConfig.resolveTimeoutMs) { app.repo.resolvePlay(src, currentLineName, url) }
                    r?.getOrNull()?.let { (u, h) ->
                        url = u
                        if (h.isNotEmpty()) headers = h
                        resolvedIdx += idx
                        replaceSlot(idx, Episode(ep.name, u))
                    } ?: run {
                        val e = r?.exceptionOrNull()
                        if (e is com.linas.zxys.data.NeedsSniffingException && e.pageUrl.isNotBlank()) {
                            // 换集/下一集与详情页首点同一条解析队列（静态版，四端一致）
                            url = ParseResolver.resolvePage(stores, currentLineName, e.pageUrl)
                            if (MediaUrls.isPlayableMediaUrl(url)) { resolvedIdx += idx; replaceSlot(idx, Episode(ep.name, url)) }
                        }
                    }
                } else if (src.isLibraryKind && com.linas.zxys.ui.library.LazyPlay.isLazy(url)) {
                    // 0.4.37：网盘（123 / PikPak）与音乐（洛雪 / MusicFree）的有时效直链：起播这一刻现取，不写回列表（过期了下次再取）
                    val (u, h) = com.linas.zxys.ui.library.LazyPlay.resolve(app, url)
                    url = u
                    headers = h
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (src.isLibraryKind && com.linas.zxys.ui.library.LazyPlay.isLazy(url)) {
                    if (gen != generation) return@launch
                    showHint("取播放地址失败：" + (e.message ?: "未知错误").take(80), 8000)
                    return@launch
                }
            }
            if (gen != generation) return@launch
            // 直取/解析全空只剩平台 HTML 页面：别喂引擎（Exo 报错翻 libVLC 是闪退链），直接进兜底换线/换源
            // 0.4.34：资源库文件（Emby stream.xxx?…、WebDAV 任意后缀）本身就是直链，照常喂引擎
            if (!src.isLibraryKind && url.startsWith("http") && !MediaUrls.isPlayableMediaUrl(url)) {
                SniffBlackBox.log("只剩页面地址不喂引擎，进兜底链")
                tryAltSource()
                return@launch
            }
            if (url.isBlank() || url == lastPlayUrl) return@launch
            // 平台直取流（本地 iqiyi 列表 / 优酷 m3u8 / B站 bilivideo mp4）要 UA+Referer，空头会被 CDN 403
            // （2026-12-27 Lin 实测 B站拉到播不了：这里原来只认 iqiyi/youku，B站头被漏掉一直转圈）
            val ph = PlatformDirect.headersFor(ep.url).ifEmpty { PlatformDirect.headersFor(url) }
            if (ph.isNotEmpty() && (headers.isEmpty() || url.contains("bilivideo"))) headers = ph
            lastPlayUrl = url
            currentUrl = url
            lastStartPos = pos
            // 影视进后台已停流：不在后台起播，回前台重起；音乐不停流，后台切下一首照常走到这里
            if (bgStreamStopped) return@launch
            // 解析/嗅探耗时不算进起播超时：引擎真正起播时重新计时
            armStartWatch(gen)
            // 音频会话：音乐 .playback/.default、影视 .playback/.moviePlayback（iOS 实现，含重新 setActive）
            NowPlaying.activateSession?.invoke(isMusic)
            engine.setSpeed(speed)
            engine.play(
                PlayRequest(
                    url = url, headers = headers, startMs = pos, speed = speed,
                    // 音乐真传 audioOnly（引擎据此关看门狗/画面/去广告）；去广告对歌曲地址也直接关掉
                    vod = true, adFilter = adFilterOn && !isMusic, audioOnly = isMusic, newEpisode = newEpisode,
                    externalSubtitles = externalSubtitle?.let { listOf(it) } ?: emptyList(),
                    subtitleFontScale = subtitleFontScale, subtitleOffsetMs = subtitleOffsetMs
                )
            )
        }
    }

    /** 起播尝试计时（0.4.30 引入，0.4.31 后修正数值与重置点）：超时无首帧进兜底链。 */
    private fun armStartWatch(gen: Int) {
        startWatchJob?.cancel()
        attemptStartMs = nowMs()
        startWatchJob = scope.launch {
            delay(PlayerConfig.vodSwitchStartTimeoutMs)
            if (gen != generation) return@launch
            if (!isVod || vodSwitching || vodDead || userPaused || bgStreamStopped) return@launch
            if (PlaybackGuard.startAttemptTimedOut(nowMs(), attemptStartMs, firstFrameMs != 0L)) {
                scope.launch { tryAltSource() }
            }
        }
    }

    private fun replaceSlot(idx: Int, ep: Episode) {
        val l = playList.toMutableList()
        if (idx in l.indices) {
            l[idx] = ep
            playList = l
        }
    }

    private fun resetWatch() {
        val now = nowMs()
        firstFrameMs = 0L
        lastPosMs = 0L
        lastAdvanceMs = now
        lastPosChangeMs = now
        lastFrames = -1
        lastFrameMoveMs = 0L
        lastStallFireMs = 0L
        liveWatchStart = now
        buffering = true
        seekHold.clear()
        bufferedMs = -1L
    }

    /** 换到某条直链立即起播、从原进度续播（换线路与换源共用，只换当前集）。 */
    private fun switchTo(idx: Int, pos: Long, ep: Episode, gen: Int) {
        if (gen != generation) return
        replaceSlot(idx, ep)
        switchedIndices.add(idx)
        resolvedIdx.add(idx)
        playAt(idx, pos)
    }

    /** v12 Task 5：引擎源其余集后台接着解析，解析到的直链即时换进列表（已换源的集不覆盖）。 */
    private fun startBackgroundResolve() {
        val a = vodArgs ?: return
        if (!a.src.isEngineKind || playList.isEmpty()) return
        scope.launch {
            try {
                app.repo.spider.resolveLine(a.src, PlayLine(currentLineName, playList)) { idx, url ->
                    if (idx !in switchedIndices) {
                        replaceSlot(idx, playList[idx].copy(url = url))
                        resolvedIdx += idx
                    }
                }
            } catch (e: CancellationException) {
                if (e !is TimeoutCancellationException) throw e
            } catch (_: Throwable) {
            }
        }
    }

    // =========================================================================
    // 引擎事件
    // =========================================================================

    private fun onEvent(ev: PlayerEvent) {
        when (ev) {
            PlayerEvent.Playing -> {
                playing = true
                userPaused = false
                lastPlayUrl = null
                liveAutoTries = 0
                firstFrameMs = nowMs()
                lastAdvanceMs = firstFrameMs
                startWatchJob?.cancel()
                if (isVod && adHintShownGen != generation) {
                    adHintShownGen = generation
                    if (hint?.startsWith("正在换") == true) showHint(null)
                } else if (hint?.startsWith("正在换") == true) showHint(null)
                if (pauseOnNextPlaying) {
                    pauseOnNextPlaying = false
                    engine.pause()
                    userPaused = true
                    playing = false
                }
                if (isMusic) pushNowPlaying()
            }
            PlayerEvent.Paused -> {
                userPaused = true
                playing = false
                if (isMusic) pushNowPlaying()
            }
            is PlayerEvent.Error -> {
                playing = false
                if (isMusic) pushNowPlaying(isPlayingNow = false)
                if (isVod) onVodError() else autoLiveFallback()
            }
            PlayerEvent.Ended -> {
                playing = false
                if (isVod) onVodEnded() else autoLiveFallback()
            }
            is PlayerEvent.KernelSwitched -> {
                // 换内核 = 同一地址从同一进度重播：换线 / 死流计时从现在重新算
                val now = nowMs()
                liveWatchStart = now; lastAdvanceMs = now; lastPosChangeMs = now; lastStallFireMs = now
                playing = false
                // 换内核重播同一地址：起播计时重置，别让上一个内核耗掉的时间把新内核也切了
                if (isVod && firstFrameMs == 0L) armStartWatch(generation)
                kernel = dual?.kernel?.value ?: kernel
                if (ev.auto) showHint("系统播放器播不了，已换${ev.kernel}内核", 3000)
            }
            is PlayerEvent.Guard -> when (ev.action) {
                // 点播起播判死（35s 无 Playing 且 20s 无动静 / 硬顶 75s）→ 兜底链
                "START_FAILED" -> if (isVod && !vodSwitching && !vodDead) scope.launch { tryAltSource() }
                // 原地重开额度用完：本集没真正播起来过才算真失败
                "GIVE_UP" -> if (isVod && !PlaybackGuard.startedOk && !vodSwitching && !vodDead) scope.launch { tryAltSource(allowAfterFirstFrame = true) }
                // 0.4.11：HDR / 10 bit 掉帧自动回 SDR（丝滑优先），提示一句
                "HDR_SDR" -> showHint(ev.message, 3500)
                else -> {}
            }
        }
    }

    /**
     * 12.50 / fix13：起播前报错先同地址原地重试一次（本地代理 / jar 第一下常失败），同址再错才进兜底链；
     * 播中报错只原地从当前进度重开（额度见 PlaybackGuard），本集正常播过就永不换源；没真正播起来过、
     * 重开额度又用完，才算真失败进兜底。
     */
    private fun onVodError() {
        if (vodSwitching || vodDead) return
        val url = currentUrl
        if (firstFrameMs == 0L) {
            if (PlaybackGuard.shouldRetrySameUrl(url)) {
                playAt(curIdx, engine.lastStartMs.takeIf { it > 0 } ?: lastStartPos, force = true)
            } else {
                scope.launch { tryAltSource() }
            }
        } else if (PlaybackGuard.takeReopen(nowMs())) {
            playAt(curIdx, positionMs, force = true)
        } else if (!PlaybackGuard.startedOk) {
            scope.launch { tryAltSource(allowAfterFirstFrame = true) }
        }
    }

    /**
     * 12.45 / fix13：死流常不报错直接 EndReached——没出首帧、或离片尾还远（>5 秒且 <97%）就不是播完，
     * 本集正常播过 → 原地重开；没播起来 → 兜底链。真播完才下一集，到尾停住。换源进行中不推进。
     */
    private fun onVodEnded() {
        val dur = durationMs
        val pos = positionMs
        val reallyFinished = firstFrameMs != 0L &&
            ((dur > 0L && pos > 0L && (dur - pos <= 5000L || pos >= dur - dur / 33)) || (dur <= 0L && pos >= 30_000L))
        if (vodSwitching) return
        if (reallyFinished) {
            val next = curIdx + 1
            if (next < playList.size) {
                saveProgressNow()
                // 音乐在后台播完也走这里切下一首（bgStreamStopped 恒 false，playAt 不被后台拦）
                playAt(next, 0, force = true)
            } else if (isMusic) {
                musicEnded = true
                pushNowPlaying(isPlayingNow = false)
            }
        } else if (!vodDead) {
            if (PlaybackGuard.startedOk) {
                if (PlaybackGuard.takeReopen(nowMs())) playAt(curIdx, pos, force = true)
            } else {
                scope.launch { tryAltSource(allowAfterFirstFrame = true) }
            }
        }
    }

    // =========================================================================
    // 点播兜底链（Task 13 / 12.44–12.51 / fix10 / fix13 / fix16）
    // =========================================================================

    private fun playUrlKey(url: String): String? {
        // fix11：本地代理地址按完整地址去重
        if (MediaUrls.isLocalProxyUrl(url)) return url.trim()
        val noQuery = url.substringBefore('#').substringBefore('?').trim()
        if (!noQuery.lowercase().startsWith("http")) return null
        val afterScheme = noQuery.substringAfter("://", noQuery)
        val host = afterScheme.substringBefore('/').lowercase()
        if (host.isBlank()) return null
        return host + "/" + afterScheme.substringAfter('/', "")
    }

    /** 12.25：取某条线路里某一集的直链——CMS 原样；引擎源 resolvePlay（30 秒）。 */
    private suspend fun resolveLineEpisodeUrl(playId: String, flag: String): String {
        val src = vodArgs!!.src
        if (!src.isEngineKind) return playId
        if (playId.startsWith("http")) return playId
        return withTimeoutOrNull(PlayerConfig.resolveTimeoutMs) {
            app.repo.resolvePlay(src, flag, playId).getOrNull()?.first
        } ?: ""
    }

    /** 12.45：onError / 看门狗双路启动串行化；已有一路在换时另一路直接返回。 */
    suspend fun tryAltSource(allowAfterFirstFrame: Boolean = false) {
        if (!altMutex.tryLock()) return
        try {
            tryAltSourceLocked(allowAfterFirstFrame)
        } finally {
            altMutex.unlock()
        }
    }

    private suspend fun tryAltSourceLocked(allowAfterFirstFrame: Boolean) {
        if (vodSwitching || vodDead) return
        // fix13：本集已正常播放过——不再自动换源/换线，只原地救
        if (PlaybackGuard.startedOk) return
        // 12.50：首帧已出说明流自己缓过来了，别再切
        if (!allowAfterFirstFrame && firstFrameMs != 0L) return
        val idx = curIdx
        val gen = generation
        // fix13：没出首帧时读数是 0——用这一路要求的起播进度续播
        val pos = if (firstFrameMs == 0L || positionMs <= 0L) (engine.lastStartMs.takeIf { it > 0 } ?: lastStartPos) else positionMs
        val ep0 = playList.getOrNull(idx)?.name ?: epName
        // 12.44：当前失败的线路先记成已试过（防 ping-pong）；12.46：起播地址也记上
        triedLines.add(currentLineName)
        playList.getOrNull(idx)?.url?.let { playUrlKey(it)?.let { k -> triedPlayUrls.add(k) } }
        playUrlKey(currentUrl)?.let { triedPlayUrls.add(it) }

        // ---- 第一阶段：同源其他线路（按详情页顺序） ----
        while (true) {
            if (vodDead) return
            if (!allowAfterFirstFrame && firstFrameMs != 0L) return
            val candName = AutoSwitchPlan.nextSameSourceLine(altLines.map { it.lineName }, currentLineName, triedLines) ?: break
            val cand = altLines.firstOrNull { it.lineName == candName } ?: break
            if (sessionAltFails >= PlayerConfig.sessionAltFailMax) {
                vodDead = true
                showHint(null)
                return
            }
            triedLines.add(cand.lineName)
            vodSwitching = true
            showHint("正在换线路：${cand.lineName}", 20_000)
            var switched = false
            try {
                // 12.45：集名 → 集号 → 同一下标；找不到判该线路不可用
                val target = SearchFilter.findSameEpisode(cand.episodes, ep0, idx)
                if (target != null) {
                    val raw = resolveLineEpisodeUrl(target.url, cand.lineName)
                    if (gen != generation || idx != curIdx) return
                    if (!allowAfterFirstFrame && firstFrameMs != 0L) return
                    // fix16：解析出的是播放页/平台线就先过解析队列抓直链
                    val url = ParseResolver.resolvePage(stores, cand.lineName, raw)
                    if (url.isNotBlank() && MediaUrls.isPlayableMediaUrl(url)) {
                        val key = playUrlKey(url)
                        if (key == null || key !in triedPlayUrls) {
                            if (key != null) triedPlayUrls.add(key)
                            sessionAltFails++
                            headers = PlatformDirect.headersFor(raw).ifEmpty { PlatformDirect.headersFor(url) }
                            currentLineName = cand.lineName
                            // 手动/自动换线后，列表跟着换成这条线路（下一集按新线路走）
                            val lineEps = lines.firstOrNull { it.name == cand.lineName }?.episodes
                            vodSwitching = false
                            if (lineEps != null && lineEps.size == playList.size) {
                                playList = lineEps
                                resolvedIdx.clear()
                                switchedIndices.clear()
                            }
                            switchTo(idx, pos, Episode(target.name, url), gen)
                            switched = true
                        }
                    }
                }
            } catch (e: CancellationException) {
                if (e !is TimeoutCancellationException) throw e
            } catch (_: Throwable) {
            } finally {
                vodSwitching = false
            }
            if (switched) return
        }
        showHint(null)
        // 0.4.34：资源库文件没有「别的源」，不按片名去搜影视源
        if (vodArgs?.src?.isLibraryKind == true) {
            vodDead = true
            showHint("这个文件播不了：检查服务器是否在线，或换个内核试试", 6000)
            return
        }
        // 0.4.30：同源线路试完自动换下一个源（用户 2026-12-21 要求）
        if (!PlayerConfig.autoSwitchOtherSource) {
            vodDead = true
            showHint("这一集的线路都播不了，换一集或回详情换源试试", 6000)
            return
        }
        tryOtherSources(idx, gen, pos, ep0, allowAfterFirstFrame)
    }

    /** 第二阶段（0.4.30 打开）：按详情页换源列表顺序逐个别的源，走到末尾停。 */
    private suspend fun tryOtherSources(idx: Int, gen: Int, pos: Long, ep0: String, allowAfterFirstFrame: Boolean) {
        val a = vodArgs ?: return
        while (true) {
            if (vodDead) return
            if (!allowAfterFirstFrame && firstFrameMs != 0L) return
            var cand = AutoSwitchPlan.nextOtherSource(a.altSources, triedPairs)
            if (cand == null && altTries < PlayerConfig.maxAltTries) {
                vodSwitching = true
                try {
                    if (fallbackSearchTitle != a.title) {
                        fallbackSearchTitle = a.title
                        searchTitleSources(a.title)
                    }
                    cand = AutoSwitchPlan.nextOtherSource(fallbackSources, triedPairs)
                } finally {
                    vodSwitching = false
                }
                if (gen != generation || idx != curIdx) return
            }
            if (altTries >= PlayerConfig.maxAltTries || sessionAltFails >= PlayerConfig.sessionAltFailMax || cand == null) {
                vodDead = true
                showHint("所有线路和源都播不了，换一集或回详情换源试试", 6000)
                return
            }
            triedPairs.add(cand.sourceApi to cand.vodId)
            val stored = stores.loadVodSources().let { all -> all.firstOrNull { it.id == cand.sourceApi } ?: all.firstOrNull { it.api == cand.sourceApi } }
            val src = stored ?: VodSource(id = "", name = "", api = cand.sourceApi, kind = VodSource.classify(cand.sourceApi))
            vodSwitching = true
            showHint("正在换源：${stored?.name ?: cand.sourceApi}", 20_000)
            var switched = false
            try {
                val lineEps = app.repo.resolveAltSourceLineEpisodes(src, cand.vodId, ep0, idx)
                if (gen != generation || idx != curIdx) return
                val le = AutoSwitchPlan.firstPlayableAltEpisode(lineEps, triedPlayUrls) { playUrlKey(it) }
                if (le != null) {
                    val ep = le.episode
                    playUrlKey(ep.url)?.let { triedPlayUrls.add(it) }
                    altTries++
                    sessionAltFails++
                    vodSwitching = false
                    currentSourceApi = src.api
                    currentVodId = cand.vodId
                    currentLineName = le.lineName
                    switchTo(idx, pos, Episode(ep.name, ep.url), gen)
                    switched = true
                }
            } catch (e: CancellationException) {
                if (e !is TimeoutCancellationException) throw e
            } catch (_: Throwable) {
            } finally {
                vodSwitching = false
            }
            if (switched) return
        }
    }

    /** 12.43/12.46：按片名搜全源找备选（各源 15 秒，全量收集）。 */
    private suspend fun searchTitleSources(vodName: String) {
        val want = SearchFilter.normalizeTitle(vodName)
        if (want.isBlank()) return
        val all = stores.loadVodSources().filter { it.searchable && app.repo.isRunnable(it) }
        try {
            coroutineScope {
                val found = all.map { src ->
                    async {
                        withTimeoutOrNull(PlayerConfig.searchTimeoutMs) {
                            app.repo.searchOne(src, vodName).getOrNull()
                                ?.filter { SearchFilter.normalizeTitle(it.name) == want }
                                ?.map { AltSource(src.id.ifBlank { src.api }, it.id, it.name) } ?: emptyList()
                        } ?: emptyList()
                    }
                }.awaitAll().flatten()
                fallbackSources += found.filter { (it.sourceApi to it.vodId) !in triedPairs }
                    .distinctBy { it.sourceApi to it.vodId }
                    .filter { c -> fallbackSources.none { it.sourceApi == c.sourceApi && it.vodId == c.vodId } }
            }
        } catch (e: CancellationException) {
            if (e !is TimeoutCancellationException) throw e
        } catch (_: Throwable) {
        }
    }

    // =========================================================================
    // 用户操作（点播）
    // =========================================================================

    fun togglePause() {
        // fix13：按用户意图切，状态以引擎的用户暂停标志为准
        userPaused = engine.togglePause()
        if (userPaused) playing = false
        if (isMusic) pushNowPlaying(isPlayingNow = !userPaused)
    }

    /**
     * 0.4.11 进度条不准：以前 seekBy 交给内核按「内核当前读数 + delta」算——连按时内核还没跳过去，读数是旧的，
     * 3 下只跳 1 下；而且 500ms 轮询会把进度条拉回旧读数再跳到新位置（来回跳）。现在播放页自己记目标：
     * 连按从上一次目标累加，内核跳到目标附近（或 6 秒超时）前进度条一直显示目标。
     */
    fun seekBy(delta: Long) {
        val now = nowMs()
        val base = seekHold.base(engine.positionMs.takeIf { it > 0 } ?: positionMs)
        val target = com.linas.zxys.data.ProgressMath.clampSeek(base + delta, durationMs)
        seekHold.begin(target, now)
        engine.seekTo(target)
        positionMs = target
        if (isMusic) pushNowPlaying(posMs = target)
    }

    fun seekTo(ms: Long) {
        val target = com.linas.zxys.data.ProgressMath.clampSeek(ms, durationMs)
        seekHold.begin(target, nowMs())
        engine.seekTo(target)
        positionMs = target
        if (isMusic) pushNowPlaying(posMs = target)
    }

    fun selectEpisode(i: Int) {
        if (i !in playList.indices) return
        saveProgressNow()
        val name = playList[i].name
        val resume = stores.progressFor("vod:$currentSourceApi:$currentVodId:$name")?.positionMs ?: 0L
        playAt(i, resume, force = true)
    }

    /** 手动换线（同源）：同一集按集名/集号/下标找，从当前进度续播。 */
    fun selectLine(name: String) {
        val line = lines.firstOrNull { it.name == name } ?: return
        if (name == currentLineName) return
        val target = SearchFilter.findSameEpisode(line.episodes, epName, curIdx) ?: run {
            showHint("线路「$name」里没有这一集", 3000)
            return
        }
        val pos = if (firstFrameMs != 0L) positionMs else lastStartPos
        currentLineName = name
        playList = line.episodes
        resolvedIdx.clear()
        switchedIndices.clear()
        vodDead = false
        triedLines.clear()
        val idx = line.episodes.indexOf(target).coerceAtLeast(0)
        showHint("正在换线路：$name", 20_000)
        if (vodArgs?.src?.isEngineKind == true) startBackgroundResolve()
        curIdx = -1 // 让 playAt 认成“换集”，换线也重置本集预算
        playAt(idx, pos, force = true)
    }

    fun changeSpeed(v: Float) {
        speed = v
        engine.setSpeed(v)
        stores.savePlaySpeed(v)
        if (isMusic) pushNowPlaying()
    }

    // ---------------- 0.4.9 播放内核 ----------------
    private val dual = engine as? com.linas.zxys.platform.SwitchingPlayerEngine
    val hasKernels: Boolean get() = dual != null
    var kernel by mutableStateOf(dual?.kernel?.value ?: com.linas.zxys.platform.PlayerKernel.Backup)

    fun changeKernel(k: com.linas.zxys.platform.PlayerKernel) {
        val d = dual ?: return
        if (k == d.kernel.value) return
        showHint("正在切换到${k.label}内核…", 3000)
        d.selectKernel(k)
    }

    fun changeScale(s: VideoScale) {
        scale = s
        engine.setVideoScale(s)
    }

    // ---------------- 本期：字幕 / 音轨面板 ----------------
    private fun loadSubPrefForCurrent() {
        subPrefKey = if (isVod) "vod:$currentSourceApi:$currentVodId:$epName" else "live:$currentUrl"
        currentSubPref = stores.loadSubtitlePref(subPrefKey)
        subtitleFontScale = currentSubPref?.fontScale ?: 1f
        subtitleOffsetMs = currentSubPref?.subtitleOffsetMs ?: 0L
        val p = currentSubPref
        externalSubtitle = if (p != null && p.externalUri.isNotBlank()) ExternalSubtitle(p.externalUri, p.externalName) else null
        pendingTrackApply = p != null
    }

    private fun saveSubPref(p: com.linas.zxys.data.Stores.SubtitlePref) {
        currentSubPref = p
        if (subPrefKey.isNotBlank()) stores.saveSubtitlePref(subPrefKey, p)
    }

    private fun matchTrack(list: List<TrackInfo>, kind: TrackKind, id: String, label: String, lang: String): TrackInfo? {
        val c = list.filter { it.kind == kind }
        if (id.isNotBlank()) c.firstOrNull { it.id == id || it.id.endsWith(":$id") }?.let { return it }
        if (label.isNotBlank()) c.firstOrNull { it.label == label }?.let { return it }
        if (lang.isNotBlank()) c.firstOrNull { it.language == lang }?.let { return it }
        return null
    }

    private fun applyPendingTrackPref() {
        if (!pendingTrackApply || tracks.isEmpty()) return
        val p = currentSubPref ?: return
        matchTrack(tracks, TrackKind.Audio, p.audioId, p.audioLabel, p.audioLang)?.let { engine.selectTrack(it.id, TrackKind.Audio) }
        if (p.subOff) engine.selectTrack(null, TrackKind.Text)
        else matchTrack(tracks, TrackKind.Text, p.subId, p.subLabel, p.subLang)?.let { engine.selectTrack(it.id, TrackKind.Text) }
        pendingTrackApply = false
    }

    fun selectAudioTrack(t: TrackInfo?) {
        engine.selectTrack(t?.id, TrackKind.Audio)
        val cur = currentSubPref ?: com.linas.zxys.data.Stores.SubtitlePref()
        saveSubPref(cur.copy(audioId = t?.id ?: "", audioLabel = t?.label ?: "", audioLang = t?.language ?: ""))
        showHint(if (t == null) "音轨：自动" else "音轨：${t.label}", 2500)
    }

    fun selectSubtitleTrack(t: TrackInfo?) {
        engine.selectTrack(t?.id, TrackKind.Text)
        val cur = currentSubPref ?: com.linas.zxys.data.Stores.SubtitlePref()
        saveSubPref(cur.copy(subId = t?.id ?: "", subLabel = t?.label ?: "", subLang = t?.language ?: "", subOff = t == null))
        showHint(if (t == null) "字幕已关闭" else "字幕：${t.label}", 2500)
    }

    val subtitleFontScales = listOf(0.75f, 1.0f, 1.25f, 1.5f)
    fun cycleSubtitleFontScale() {
        val next = subtitleFontScales[(subtitleFontScales.indexOf(subtitleFontScale).coerceAtLeast(0) + 1) % subtitleFontScales.size]
        subtitleFontScale = next
        engine.setSubtitleFontScale(next)
        saveSubPref((currentSubPref ?: com.linas.zxys.data.Stores.SubtitlePref()).copy(fontScale = next))
    }

    /** 字幕延迟步进调整（面板 ±0.5s 按钮）：钳在 ±3s、按集存档、立刻下发内核；归零回到同步。 */
    fun adjustSubtitleOffset(deltaMs: Long) {
        val next = (subtitleOffsetMs + deltaMs).coerceIn(-3000L, 3000L)
        subtitleOffsetMs = next
        engine.setSubtitleOffsetMs(next)
        saveSubPref((currentSubPref ?: com.linas.zxys.data.Stores.SubtitlePref()).copy(subtitleOffsetMs = next))
        showHint(when {
            next == 0L -> "字幕延迟：0（同步）"
            next > 0 -> "字幕延后 ${next / 1000.0} 秒"
            else -> "字幕提前 ${-next / 1000.0} 秒（提前向受字幕到达时机限制）"
        }, 3000)
    }
    fun resetSubtitleOffset() {
        subtitleOffsetMs = 0L
        engine.setSubtitleOffsetMs(0L)
        saveSubPref((currentSubPref ?: com.linas.zxys.data.Stores.SubtitlePref()).copy(subtitleOffsetMs = 0L))
        showHint("字幕延迟：0（同步）", 2500)
    }

    fun clearExternalSubtitle() {
        externalSubtitle = null
        engine.setExternalSubtitles(emptyList())
        saveSubPref((currentSubPref ?: com.linas.zxys.data.Stores.SubtitlePref()).copy(externalUri = "", externalName = ""))
        showHint("外挂字幕已移除", 2500)
    }

    /** 系统文件选择器选外挂字幕（安卓已接入；未注入的平台明说不支持，不假装）。 */
    suspend fun pickExternalSubtitle() {
        val picker = FilePicker.pickSubtitleFile
        if (picker == null) { showHint("此平台暂不支持选择外挂字幕文件（安卓系统原生内核可用）", 3500); return }
        if (!engine.supportsTrackSelection) { showHint("当前内核不支持字幕（请切到系统原生内核）", 3500); return }
        val picked = picker() ?: return
        val name = picked.name.ifBlank { picked.uri.substringAfterLast('/').substringBefore('?') }
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext !in setOf("srt", "ass", "ssa", "vtt", "ttml")) {
            showHint("请选择字幕文件（srt / ass / vtt）", 3500); return
        }
        val sub = ExternalSubtitle(picked.uri, name)
        externalSubtitle = sub
        val cur = (currentSubPref ?: com.linas.zxys.data.Stores.SubtitlePref()).copy(
            externalUri = sub.uri, externalName = sub.name, subId = "zxys-ext", subLabel = sub.name, subOff = false
        )
        saveSubPref(cur)
        pendingTrackApply = true
        engine.setExternalSubtitles(listOf(sub))
        showHint("已加载外挂字幕：$name（从当前进度继续）", 3500)
    }


    // =========================================================================
    // 直播
    // =========================================================================

    val currentChannel: MergedChannel? get() = channels.getOrNull(curCh)

    private fun playLive(idx: Int, line: Int, force: Boolean) {
        val ch = channels.getOrNull(idx) ?: return
        val l = ch.lines.getOrNull(line) ?: ch.lines.firstOrNull() ?: return
        curCh = idx
        lineIdx = ch.lines.indexOf(l).coerceAtLeast(0)
        title = ch.name
        epName = l.source
        if (force) lastPlayUrl = null
        generation++
        resetWatch()
        if (l.url.isBlank() || l.url == lastPlayUrl) return
        lastPlayUrl = l.url
        currentUrl = l.url
        subPrefKey = "live:${l.url}"
        currentSubPref = stores.loadSubtitlePref(subPrefKey)
        subtitleFontScale = currentSubPref?.fontScale ?: 1f
        subtitleOffsetMs = currentSubPref?.subtitleOffsetMs ?: 0L
        externalSubtitle = null
        pendingTrackApply = currentSubPref != null
        if (bgStreamStopped) return
        NowPlaying.activateSession?.invoke(false)
        engine.play(PlayRequest(url = l.url, ua = l.ua, referer = l.referer, vod = false, adFilter = false, newEpisode = true, subtitleFontScale = subtitleFontScale, subtitleOffsetMs = subtitleOffsetMs))
    }

    /** 手动换台：自动兜底计数清零，线路回首选。 */
    fun switchChannel(dir: Int) {
        val n = channels.size
        if (n < 2) return
        selectChannel((curCh + dir + n) % n)
    }

    fun selectChannel(idx: Int) {
        if (idx !in channels.indices) return
        liveAutoTries = 0
        liveTriedLineIdx.clear()
        playLive(idx, 0, force = true)
    }

    fun selectLiveLine(i: Int) {
        val ch = currentChannel ?: return
        if (i !in ch.lines.indices) return
        // 审查第 16 条：手动换线路清掉自动兜底的计数和已试记录
        liveAutoTries = 0
        liveTriedLineIdx.clear()
        playLive(curCh, i, force = true)
    }

    /** 台单里切源：按源重新合并台（同名台合并多线路），停在原台名（有的话）。 */
    fun switchLiveSource(name: String) {
        val all = liveArgs?.allChannels ?: return
        val merged = PlaylistParser.groupMerged(PlaylistParser.mergeForSource(all, name)).values.flatten()
        if (merged.isEmpty()) return
        stores.saveLastLiveSub(name)
        liveSourceName = name
        val curName = currentChannel?.name
        channels = merged
        val idx = merged.indexOfFirst { it.name == curName }
        if (idx >= 0) curCh = idx
    }

    fun isLiveFav(): Boolean {
        val ch = currentChannel ?: return false
        val url = ch.lines.getOrNull(lineIdx)?.url ?: return false
        return stores.loadFavLives().any { it.url == url }
    }

    fun toggleLiveFav(): Boolean {
        val ch = currentChannel ?: return false
        val l = ch.lines.getOrNull(lineIdx) ?: return false
        val cur = stores.loadFavLives()
        val exists = cur.any { it.url == l.url }
        stores.saveFavLives(if (exists) cur.filter { it.url != l.url } else cur + FavoriteLive(ch.name, l.url, ch.group, l.ua, l.referer))
        return !exists
    }

    /**
     * 12.33/12.38/12.42：直播播不了自动兜底——先试同台没试过的线路，再切下一台（到头绕回）；
     * “线路+台”一共最多连换 3 次，播起来就清零。
     */
    private fun autoLiveFallback() {
        if (liveAutoTries >= 3) {
            showHint("这个台暂时播不了，换个台试试", 4000)
            return
        }
        val ch = currentChannel ?: return
        val next = ch.lines.indices.firstOrNull { it != lineIdx && it !in liveTriedLineIdx }
        if (next != null) {
            liveAutoTries++
            liveTriedLineIdx += lineIdx
            liveTriedLineIdx += next
            playLive(curCh, next, force = true)
            return
        }
        if (channels.size < 2) return
        liveAutoTries++
        liveTriedLineIdx.clear()
        playLive((curCh + 1) % channels.size, 0, force = true)
    }

    fun epgNowNext(): Pair<EpgProg?, EpgProg?> {
        val name = currentChannel?.name ?: return null to null
        return EpgStore.nowAndNext(EpgStore.progsFor(epgMap, name))
    }

    // =========================================================================
    // 500ms 轮询：进度读数 + 直播死流判定
    // =========================================================================

    private suspend fun pollLoop() {
        while (scope.isActive) {
            // 只认「流已停」：影视后台停流不轮询；音乐后台照常 tick，进度/时长保持新鲜，
            // 播完判定（onVodEnded 认 positionMs/durationMs）与锁屏进度才准
            if (!bgStreamStopped) tick()
            delay(500)
        }
    }

    private fun tick() {
        val now = nowMs()
        val pos = engine.positionMs
        // 0.4.11：拖动 / 快进后内核跳过去之前显示目标位置（不来回跳）；时长内核没报时用去广告列表的总时长
        positionMs = seekHold.display(pos, now)
        durationMs = if (isVod) com.linas.zxys.data.ProgressMath.duration(engine.durationMs, 0L) else engine.durationMs
        bufferedMs = engine.bufferedMs
        // 锁屏进度每 5 秒校准一次（系统按 rate 自己往前走，不用 500ms 刷）
        if (isMusic && now - lastNowPlayingPushMs >= 5_000L) pushNowPlaying()
        if (isVod && !userPaused && firstFrameMs != 0L) maybePreloadNext()
        if (!isVod && !userPaused && firstFrameMs != 0L) maybePreloadAdjacentLive()
        val engPlaying = engine.isPlaying
        if (engPlaying && !userPaused) playing = true
        if (pos != lastPosMs) {
            lastPosMs = pos
            lastAdvanceMs = now
            lastPosChangeMs = now
        }
        // 0.4.5：画面在走（进度在变 / 帧数在涨）就不转圈。libVLC / vlcj 播中会断续发 Buffering(<100%)，
        // 最后那个 100% 常常不来，isBuffering 就一直挂着 → 正常播放时画面中间一直有个圈。
        val frames = (engine as? com.linas.zxys.data.WatchdogTarget)?.displayedFrames() ?: -1
        if (frames >= 0 && frames != lastFrames) {
            if (lastFrames in 0 until frames) lastFrameMoveMs = now
            lastFrames = frames
        }
        val flowing = firstFrameMs != 0L && engPlaying &&
            (now - lastPosChangeMs < 1_500L || now - lastFrameMoveMs < 1_500L)
        buffering = !userPaused && ((firstFrameMs == 0L && currentUrl.isNotBlank()) ||
            (!flowing && (engine.isBuffering || engine.looksStalled())))
        if (!engine.isBuffering || userPaused) lastAdvanceMs = now
        // 2026-12-27 Lin 实测起播一直转圈（时长已出、进度 00:00 不动）：引擎报了 Playing 就被当首帧、
        // 起播计时被取消，但进度从没走过。没真正播起来（!startedOk）且首帧后 20 秒进度还停在起播点
        // 附近，就进兜底换线，别无限转圈。魔盒慢起播有 20 秒余量，不误杀。
        if (isVod && !userPaused && !vodSwitching && !vodDead && firstFrameMs != 0L &&
            !PlaybackGuard.startedOk && now - firstFrameMs >= 20_000L &&
            pos <= lastStartPos + 1_000L && currentUrl.isNotBlank()
        ) {
            firstFrameMs = now // 防 tick 每 500ms 重复触发；换线后 playAt 会重置
            scope.launch { tryAltSource(allowAfterFirstFrame = true) }
        }
        // 12.45：连续播满 30 秒算健康，整场换源失败计数清零
        if (playing && firstFrameMs != 0L && now - firstFrameMs >= 30_000L && sessionAltFails > 0) sessionAltFails = 0
        if (isVod || userPaused) return
        // ---- 直播：起播 5 秒没首帧 / 播中缓冲 3 秒不动 / 死区 5 秒不动 → 换线换台 ----
        val noFrame = firstFrameMs == 0L
        val startStalled = noFrame && liveWatchStart > 0 && now - liveWatchStart >= PlayerConfig.liveStartTimeoutMs
        val midStalled = !noFrame && engine.isBuffering && now - lastAdvanceMs >= PlayerConfig.midStallMs
        val deadZone = !noFrame && !engPlaying && !engine.isBuffering && now - lastPosChangeMs >= PlayerConfig.bufferTimeoutMs
        // 2026-12-27 直播无限转圈漏洞：VLC先报Playing（当了首帧）但进度/帧数从没动过，
        // midStalled要buffering、deadZone要!playing都不成立。6秒不动就换线。
        val fakePlaying = !noFrame && now - firstFrameMs >= 6_000L &&
            now - lastPosChangeMs >= 6_000L && now - lastFrameMoveMs >= 6_000L
        if ((startStalled || midStalled || deadZone || fakePlaying) && now - lastStallFireMs >= PlayerConfig.bufferTimeoutMs) {
            lastStallFireMs = now
            autoLiveFallback()
            liveWatchStart = now
            lastAdvanceMs = now
            lastPosChangeMs = now
        }
    }

    // =========================================================================
    // 断点 / 前后台
    // =========================================================================

    /**
     * 0.4.11 下集预载：片尾前 3 分钟 / 85% 起，后台把下一集解析成直链（引擎源 resolvePlay、CMS 解析页抓直链），
     * 换进列表（换集时不再现解析），再交给平台预取：拉列表 + 去广告预处理（下集起播省掉最多 6 秒）+ 开头分片进磁盘缓存。
     * 只发一次；不在播放线程；平台层在缓冲不够时不预取（丝滑优先）。
     */
    private var preloadedLiveFor = -1

    /** 2026-12-27 提速换台：直播出首帧后预加载相邻台（下一台分片进缓存、上一台拉列表暖连接），换台少等一截。 */
    private fun maybePreloadAdjacentLive() {
        if (channels.size < 2 || preloadedLiveFor == curCh) return
        preloadedLiveFor = curCh
        val n = channels.size
        val next = channels[(curCh + 1) % n].lines.firstOrNull()
        val prev = channels[(curCh - 1 + n) % n].lines.firstOrNull()
        if (next != null && next.url.startsWith("http")) {
            com.linas.zxys.data.MediaPrefetch.prefetch(
                com.linas.zxys.data.PrefetchRequest(url = next.url, ua = next.ua, referer = next.referer, adFilter = false, headSeconds = 6)
            )
        }
        if (prev != null && prev.url.startsWith("http") && prev.url != next?.url) {
            scope.launch {
                try {
                    com.linas.zxys.data.Http.rawGet(prev.url, 4000, 256 * 1024,
                        buildMap { if (prev.ua.isNotBlank()) put("User-Agent", prev.ua); if (prev.referer.isNotBlank()) put("Referer", prev.referer) })
                } catch (e: CancellationException) { throw e } catch (_: Throwable) { }
            }
        }
    }

    private fun maybePreloadNext() {
        val next = com.linas.zxys.data.NextEpisode.nextIndex(playList.size, curIdx)
        if (next < 0) return
        if (preloadedFor == (generation to next)) return
        if (!com.linas.zxys.data.NextEpisode.shouldPreload(positionMs, durationMs)) return
        preloadedFor = generation to next
        val gen = generation
        preloadJob?.cancel()
        preloadJob = scope.launch {
            try {
                val url = resolveForPreload(next) ?: return@launch
                if (gen != generation) return@launch
                val ua = headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value ?: ""
                val ref = headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value ?: ""
                com.linas.zxys.data.MediaPrefetch.prefetch(
                    com.linas.zxys.data.PrefetchRequest(url = url, headers = headers, ua = ua, referer = ref, adFilter = adFilterOn)
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
        }
    }

    /** 下集直链（解析到了就换进列表，换集时 playAt 不再解析）。 */
    private suspend fun resolveForPreload(idx: Int): String? {
        val ep = playList.getOrNull(idx) ?: return null
        val src = vodArgs?.src ?: return null
        var url = ep.url
        if (src.isEngineKind && idx !in resolvedIdx && !MediaUrls.isLocalProxyUrl(url) && !(url.startsWith("http") && MediaUrls.looksLikeMediaUrl(url))) {
            val r = withTimeoutOrNull(PlayerConfig.resolveTimeoutMs) { app.repo.resolvePlay(src, currentLineName, url) }
            val ok = r?.getOrNull()
            if (ok == null) {
                // 下集是平台线（parse=1）：预载也走同一条静态解析队列，解析到直链换进列表
                val e = r?.exceptionOrNull()
                if (e !is com.linas.zxys.data.NeedsSniffingException || e.pageUrl.isBlank()) return null
                val u = ParseResolver.resolvePage(stores, currentLineName, e.pageUrl)
                if (!MediaUrls.isPlayableMediaUrl(u)) return null
                url = u
                if (idx !in switchedIndices) { replaceSlot(idx, Episode(ep.name, u)); resolvedIdx += idx }
            } else {
                val (u, h) = ok
                if (h.isNotEmpty() && h != headers) return null // 下集要另一套头：不预载，起播时照常解析
                url = u
                if (idx !in switchedIndices) { replaceSlot(idx, Episode(ep.name, u)); resolvedIdx += idx }
            }
        } else if (!src.isEngineKind && !src.isLibraryKind && url.startsWith("http") && !MediaUrls.isPlayableMediaUrl(url)) {
            val u = ParseResolver.resolvePage(stores, currentLineName, url)
            if (u == url || !MediaUrls.isPlayableMediaUrl(u)) return null
            url = u
            if (idx !in switchedIndices) replaceSlot(idx, Episode(ep.name, u))
        }
        if (MediaUrls.isLocalProxyUrl(url) || !url.startsWith("http")) return null
        return url
    }

    fun saveProgressNow() {
        try {
            val pos = positionMs
            val dur = durationMs
            if (pos <= 0) return
            if (isVod) {
                val ep = playList.getOrNull(curIdx) ?: return
                if (currentSourceApi.isBlank()) return
                // Task 13：断点键跟着当前源走
                stores.saveProgress(
                    key = "vod:$currentSourceApi:$currentVodId:${ep.name}",
                    title = vodArgs!!.title, url = ep.url, posMs = pos, durMs = if (dur > 0) dur else 0,
                    sourceApi = currentSourceApi, vodId = currentVodId, epName = ep.name
                )
            } else {
                val ch = currentChannel ?: return
                val url = ch.lines.getOrNull(lineIdx)?.url ?: return
                stores.saveProgress(key = "live:$url", title = ch.name, url = url, posMs = pos, durMs = if (dur > 0) dur else 0)
            }
        } catch (_: Throwable) {
        }
    }

    /** 审查第 1 条：影视/直播进后台存断点、停流（不在后台出声跑流量、不判卡死）；音乐只存断点，不停流。 */
    /** 把当前歌曲信息推给锁屏（歌名/歌手/专辑/封面/进度/时长/上下首可用性）；非音乐或平台未注入时为空操作。 */
    private fun pushNowPlaying(
        posMs: Long? = null,
        durMs: Long? = null,
        isPlayingNow: Boolean? = null,
    ) {
        if (!isMusic) return
        val ep = playList.getOrNull(curIdx) ?: return
        val track = com.linas.zxys.ui.library.LazyPlay.parseMusic(ep.url)
        val dur = durMs ?: durationMs
        lastNowPlayingPushMs = nowMs()
        NowPlaying.update?.invoke(
            NowPlayingInfo(
                title = track?.title?.takeIf { it.isNotBlank() } ?: ep.name.ifBlank { title },
                artist = track?.artist.orEmpty(),
                album = track?.album.orEmpty(),
                coverUrl = track?.cover?.takeIf { it.isNotBlank() } ?: vodArgs?.pic.orEmpty(),
                positionMs = (posMs ?: positionMs).coerceAtLeast(0L),
                durationMs = if (dur > 0L) dur else (track?.durationSec ?: 0) * 1000L,
                playing = isPlayingNow ?: (playing && !userPaused),
                rate = speed,
                hasNext = curIdx < playList.lastIndex,
                hasPrevious = curIdx > 0,
            )
        )
    }

    private fun onBackground() {
        if (inBackground) return
        inBackground = true
        val pos = if (firstFrameMs != 0L) engine.positionMs else lastStartPos
        if (firstFrameMs != 0L && pos > 0) positionMs = pos
        saveProgressNow()
        bgPos = if (isVod) pos.coerceAtLeast(0) else 0L
        bgWasPaused = userPaused
        if (isMusic) {
            // 只豁免音乐：不停流、不改 playing，锁屏刷一次当前进度；后台播完由 onVodEnded 切下一首
            pushNowPlaying()
            return
        }
        bgStreamStopped = true
        playing = false
        try { engine.stop() } catch (_: Throwable) { }
    }

    /** 回前台从记下的位置重起（surface 重建后重起最可靠），之前暂停的出首帧后再暂停住。音乐没停过流，不重起。 */
    private fun onForeground() {
        if (!inBackground) return
        inBackground = false
        if (isMusic) {
            pushNowPlaying()
            return
        }
        bgStreamStopped = false
        pauseOnNextPlaying = bgWasPaused
        if (isVod) playAt(curIdx, bgPos, force = true) else playLive(curCh, lineIdx, force = true)
    }

    // =========================================================================
    // 4期：投屏（ZXYS Cast）——把正在播的打包推给电视
    // =========================================================================

    /**
     * [tvEngine]=电视能跑 jar/py：引擎源推原始集 id 让电视自己解析（手机本地代理 127.0.0.1 地址电视用不了）；
     * 否则推已解析的直链（本地代理地址换回原始 id）。
     */
    fun castMedia(tvEngine: Boolean): com.linas.zxys.cast.CastMedia? {
        if (!isVod) {
            val ch = currentChannel ?: return null
            val line = ch.lines.getOrNull(lineIdx) ?: ch.lines.firstOrNull() ?: return null
            val h = buildMap {
                if (line.ua.isNotBlank()) put("User-Agent", line.ua)
                if (line.referer.isNotBlank()) put("Referer", line.referer)
            }
            return com.linas.zxys.cast.CastMedia(
                title = ch.name, live = true,
                episodes = listOf(com.linas.zxys.cast.CastEp(ch.name, line.url)), headers = h, adFilter = false,
            )
        }
        val a = vodArgs ?: return null
        val src = app.sourceByApi(currentSourceApi)?.takeIf { it.api == currentSourceApi } ?: a.src
        val lineIndex = lines.indexOfFirst { it.name == currentLineName }.coerceAtLeast(0)
        val rawLine = lines.getOrNull(lineIndex)?.episodes.orEmpty()
        val cur = playList.getOrNull(curIdx)
        val eps: List<Episode>
        val idx: Int
        if (src.isEngineKind && tvEngine && rawLine.isNotEmpty()) {
            eps = rawLine
            idx = rawLine.indexOfFirst { it.name == cur?.name }.let { if (it >= 0) it else curIdx.coerceIn(0, rawLine.size - 1) }
        } else {
            eps = playList.map { e ->
                if (MediaUrls.isLocalProxyUrl(e.url)) rawLine.firstOrNull { it.name == e.name } ?: e else e
            }
            idx = curIdx
        }
        return com.linas.zxys.cast.CastMedia(
            title = title.ifBlank { a.title }, pic = a.pic, source = com.linas.zxys.cast.CastSource.of(src), vodId = currentVodId,
            lines = lines.map { com.linas.zxys.cast.CastLine(it.name, it.episodes.map { e -> com.linas.zxys.cast.CastEp(e.name, e.url) }) },
            lineIndex = lineIndex, episodes = eps.map { com.linas.zxys.cast.CastEp(it.name, it.url) }, index = idx,
            positionMs = positionMs, headers = if (MediaUrls.isLocalProxyUrl(cur?.url ?: "")) emptyMap() else headers, adFilter = adFilterOn,
        )
    }

    /** 投出去后本机暂停（不在两边同时出声）。 */
    fun pauseForCast() {
        if (!userPaused) togglePause()
    }

    @Suppress("unused")
    private fun describe(e: Throwable?) = VodClient.describeFailure(e)
}
