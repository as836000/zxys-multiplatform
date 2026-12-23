package com.linas.zxys.ui.cast

import com.linas.zxys.cast.CAST_PORT
import com.linas.zxys.cast.Cast
import com.linas.zxys.cast.CastEngineExecutor
import com.linas.zxys.cast.CastHost
import com.linas.zxys.cast.CastMedia
import com.linas.zxys.cast.CastMsg
import com.linas.zxys.cast.CastServer
import com.linas.zxys.cast.TvBackedSpiderEngine
import com.linas.zxys.cast.TvInfo
import com.linas.zxys.cast.toEpisodes
import com.linas.zxys.cast.toPlayLine
import com.linas.zxys.data.Episode
import com.linas.zxys.data.LiveChannel
import com.linas.zxys.data.MediaUrls
import com.linas.zxys.data.MergedChannel
import com.linas.zxys.data.NeedsSniffingException
import com.linas.zxys.data.VodSource
import com.linas.zxys.data.ParseResolver
import com.linas.zxys.net.localIpv4s
import com.linas.zxys.platform.AppInfo
import com.linas.zxys.platform.DeviceControls
import com.linas.zxys.platform.DeviceInfo
import com.linas.zxys.platform.LanDiscovery
import com.linas.zxys.platform.createLanDiscovery
import com.linas.zxys.ui.AppModel
import com.linas.zxys.ui.Route
import com.linas.zxys.ui.player.LiveArgs
import com.linas.zxys.ui.player.PlayerArgs
import com.linas.zxys.ui.player.PlayerController
import com.linas.zxys.ui.player.VodArgs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 播放页正在用的控制器（电视端遥控 / 状态回传用；播放页进出时登记）。 */
object CastBridge {
    @kotlin.concurrent.Volatile
    var player: PlayerController? = null
}

/** 电视上的配对确认框。 */
class PairPrompt(val name: String, val code: String, val answer: CompletableDeferred<com.linas.zxys.cast.PairDecision>)

/**
 * 4期：ZXYS Cast 接收端（安卓 TV 默认开；手机 / 电脑可在设置里打开）。
 * 收到片源 → 直接进播放页（有同一个源就用自己的源定义，jar/py 源电视自己重新解析）；遥控 → 播放页控制器；每秒回状态。
 */
object CastReceiver {
    private var server: CastServer? = null
    private var app: AppModel? = null
    private var discovery: LanDiscovery? = null
    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running
    private val _clients = MutableStateFlow<List<String>>(emptyList())
    val clients: StateFlow<List<String>> = _clients
    var lastError: String = ""
        private set

    fun isOnFor(app: AppModel): Boolean = Cast.store.load().receiverOn ?: app.isTv

    /** App 启动时调：按设置开 / 关。 */
    fun ensure(app: AppModel) {
        this.app = app
        if (!supported) return
        app.scope.launch { if (isOnFor(app)) start() else stop() }
    }

    /** iOS 不当接收端（后台不能常驻服务）。 */
    val supported: Boolean get() = !com.linas.zxys.platform.platformName().startsWith("iOS")

    suspend fun setEnabled(app: AppModel, on: Boolean): Boolean {
        this.app = app
        Cast.store.update { it.copy(receiverOn = on) }
        if (!supported) return false
        return if (on) start() else { stop(); true }
    }

    fun tvName(): String = Cast.store.load().selfName.ifBlank { DeviceInfo.name.ifBlank { "壳电视" } }

    fun address(): String = localIpv4s().firstOrNull()?.let { "$it:$CAST_PORT" } ?: ""

    /** 二维码内容：手机系统相机扫了打开 ZXYS（zxys://），同时带上 ADB 端口给工具箱。 */
    fun qrText(): String {
        val ip = localIpv4s().firstOrNull() ?: return ""
        return "zxys://connect?h=$ip&p=$CAST_PORT&a=5555&n=" + tvName().encodeUrl()
    }

    private fun String.encodeUrl(): String = buildString {
        for (b in this@encodeUrl.encodeToByteArray()) {
            val c = (b.toInt() and 0xFF)
            if (c in 0x30..0x39 || c in 0x41..0x5A || c in 0x61..0x7A || c == '-'.code || c == '_'.code || c == '.'.code) append(c.toChar())
            else append('%').append(c.toString(16).uppercase().padStart(2, '0'))
        }
    }

    suspend fun start(): Boolean {
        if (server?.running == true) return true
        val s = CastServer(Cast.store, host)
        val ok = s.start(CAST_PORT)
        if (!ok) {
            lastError = "端口 $CAST_PORT 被占用"
            _running.value = false
            return false
        }
        server = s
        lastError = ""
        _running.value = true
        runCatching {
            val d = discovery ?: createLanDiscovery().also { discovery = it }
            d.advertise(tvName(), CAST_PORT)
        }
        return true
    }

    fun stop() {
        server?.close()
        server = null
        runCatching { discovery?.stop() }
        discovery = null
        _running.value = false
        _clients.value = emptyList()
    }

    fun revokeAll() {
        Cast.store.revokeAll()
        server?.kick()
    }

    private val host = object : CastHost {
        override fun tvInfo(): TvInfo {
            val spider = app?.repo?.spider
            val engine = spider != null && spider !is TvBackedSpiderEngine && spider.supportsJar
            return TvInfo(id = Cast.store.selfId, name = tvName(), ver = AppInfo.VERSION_NAME, engine = engine)
        }

        override suspend fun confirmPair(clientName: String, code: String): com.linas.zxys.cast.PairDecision {
            val a = app ?: return com.linas.zxys.cast.PairDecision.Deny
            val d = CompletableDeferred<com.linas.zxys.cast.PairDecision>()
            withContext(Dispatchers.Main) {
                a.castPair?.answer?.complete(com.linas.zxys.cast.PairDecision.Deny)
                a.castPair = PairPrompt(clientName, code, d)
            }
            return try {
                d.await()
            } finally {
                withContext(Dispatchers.Main + kotlinx.coroutines.NonCancellable) { if (a.castPair?.answer === d) a.castPair = null }
            }
        }

        override fun onCast(media: CastMedia, from: String) {
            val a = app ?: return
            a.scope.launch {
                a.toast("收到 $from 的投屏：${media.title}")
                val args = try { argsFor(a, media) } catch (e: CancellationException) { throw e } catch (e: Throwable) {
                    a.toast("投屏解析失败：" + (e.message ?: "")); null
                } ?: return@launch
                if (a.stack.last() is Route.Player) a.replaceTop(Route.Player(args)) else a.push(Route.Player(args))
            }
        }

        override fun onControl(c: CastMsg.Control) {
            val a = app ?: return
            a.scope.launch { control(a, c) }
        }

        override fun status(): CastMsg.Status {
            val p = CastBridge.player ?: return CastMsg.Status(volume = DeviceControls.getVolume?.invoke() ?: -1f)
            val state = when {
                p.userPaused -> "paused"
                p.buffering -> "loading"
                p.playing -> "playing"
                else -> "loading"
            }
            return if (p.isVod) CastMsg.Status(
                state, p.title, p.epName, p.curIdx, p.playList.size, p.positionMs, p.durationMs,
                DeviceControls.getVolume?.invoke() ?: -1f, false, p.playList.map { it.name }, p.hint ?: "",
                (p.args as? VodArgs)?.pic ?: ""
            ) else CastMsg.Status(
                state, p.currentChannel?.name ?: "", p.liveSourceName, p.curCh, p.channels.size, p.positionMs, p.durationMs,
                DeviceControls.getVolume?.invoke() ?: -1f, true, p.channels.take(400).map { it.name }, p.hint ?: ""
            )
        }

        override suspend fun engine(req: CastMsg.EngineReq, relayBase: String): CastMsg.EngineRes {
            val spider = app?.repo?.spider ?: return CastMsg.EngineRes(req.id, false, "电视端还没准备好")
            if (spider is TvBackedSpiderEngine) return CastMsg.EngineRes(req.id, false, "这台设备不能运行 jar/py 源")
            return CastEngineExecutor.run(spider, req, relayBase)
        }

        override fun onSessionsChanged(names: List<String>) {
            _clients.value = names
        }
    }

    private fun control(a: AppModel, c: CastMsg.Control) {
        val p = CastBridge.player
        when (c.action) {
            "volume" -> DeviceControls.setVolume?.invoke(c.f.coerceIn(0f, 1f))
            "volumeBy" -> DeviceControls.getVolume?.invoke()?.let { v -> DeviceControls.setVolume?.invoke((v + c.f).coerceIn(0f, 1f)) }
            "stop" -> if (a.stack.last() is Route.Player) a.pop()
        }
        p ?: return
        when (c.action) {
            "play" -> if (p.userPaused) p.togglePause()
            "pause" -> if (!p.userPaused) p.togglePause()
            "toggle" -> p.togglePause()
            "seek" -> if (p.isVod) p.seekTo(c.value.coerceAtLeast(0))
            "seekBy" -> if (p.isVod) p.seekBy(c.value)
            "episode" -> if (p.isVod) p.selectEpisode(c.value.toInt()) else p.selectChannel(c.value.toInt())
            "next" -> if (p.isVod) p.selectEpisode(p.curIdx + 1) else p.switchChannel(1)
            "prev" -> if (p.isVod) p.selectEpisode(p.curIdx - 1) else p.switchChannel(-1)
        }
    }

    /** 片源 → 播放页参数。引擎源当前集没解析的，电视先自己解析。 */
    suspend fun argsFor(a: AppModel, m: CastMedia): PlayerArgs? {
        if (m.live) {
            val ep = m.episodes.firstOrNull() ?: return null
            val ch = LiveChannel(
                name = ep.name.ifBlank { m.title }, url = ep.url, source = "投屏",
                ua = m.headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value ?: "",
                referer = m.headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value ?: "",
            )
            return LiveArgs("投屏", listOf(MergedChannel(ch.name, "", "投屏", listOf(ch))), 0, listOf(ch), listOf("投屏"))
        }
        if (m.episodes.isEmpty()) return null
        val provided = m.source?.toVodSource()
        val src: VodSource = provided?.let { p ->
            a.stores.loadVodSources().firstOrNull { it.api == p.api && it.kind == p.kind && (p.ext.isBlank() || it.ext == p.ext) }
        } ?: provided ?: VodSource(id = "cast", name = "投屏", api = "cast:" + m.title, kind = "api")
        if (!a.repo.isRunnable(src)) {
            a.toast("${src.name}：这台设备不能运行此类源")
            return null
        }
        val eps = m.episodes.toEpisodes().toMutableList()
        val idx = m.index.coerceIn(0, eps.size - 1)
        var headers = m.headers
        val ep = eps[idx]
        if (src.isEngineKind && !MediaUrls.isLocalProxyUrl(ep.url) && !(ep.url.startsWith("http") && MediaUrls.looksLikeMediaUrl(ep.url))) {
            val flag = m.lines.getOrNull(m.lineIndex)?.name ?: ""
            val r = a.repo.resolvePlay(src, flag, ep.url)
            val ok = r.getOrNull()
            if (ok != null) {
                eps[idx] = Episode(ep.name, ok.first)
                headers = ok.second
            } else {
                val e = r.exceptionOrNull()
                if (e is NeedsSniffingException && e.pageUrl.isNotBlank()) eps[idx] = Episode(ep.name, ParseResolver.resolvePage(a.stores, flag, e.pageUrl))
                else { a.toast("这集解析失败：" + (e?.message ?: "")); return null }
            }
        }
        return VodArgs(
            title = m.title, pic = m.pic, src = src, vodId = m.vodId,
            lines = m.lines.map { it.toPlayLine() }, lineIndex = m.lineIndex.coerceAtLeast(0),
            episodes = eps, index = idx, resumeMs = m.positionMs, headers = headers,
        )
    }
}
