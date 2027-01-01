package com.linas.zxys.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import com.linas.zxys.data.Stores
import com.linas.zxys.data.VodClient
import com.linas.zxys.data.VodItem
import com.linas.zxys.data.VodRepository
import com.linas.zxys.data.VodSource
import com.linas.zxys.data.WatchProgress
import com.linas.zxys.data.optBoolean
import com.linas.zxys.data.optInt
import com.linas.zxys.data.optLong
import com.linas.zxys.data.optString
import com.linas.zxys.ui.kit.Toaster
import com.linas.zxys.ui.player.PlayerArgs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 页面栈（只画栈顶）。 */
sealed interface Route {
    data object Main : Route
    /** [origin]：从海报点进来的那条（0.4.2：聚合搜索一条都没搜到时，可以直接打开它所在的源）。 */
    data class Search(val prefill: String = "", val origin: VodItem? = null) : Route
    /**
     * 详情：[alts] 是聚合搜索里同一片在别的源的条目（换源 / 播放兜底用）；
     * [autoPlay] 进页加载完就按断点续播（首页「继续观看」）；[focusEp] 换源后要接着看的集名。
     */
    data class Detail(
        val src: VodSource,
        val item: VodItem,
        val alts: List<VodItem> = emptyList(),
        val autoPlay: Boolean = false,
        val focusEp: String = "",
        val focusPos: Long = 0L,
        /**
         * 0.4.32：从首页 / 影视 / 推荐海报一次点进来（没经过聚合搜索结果页）。详情页后台聚合搜同名片补「换源」和播放兜底；
         * 这个源打不开这部就换成聚合搜索页（12.49 的兜底）。
         */
        val fromPoster: Boolean = false,
    ) : Route
    data class Player(val args: PlayerArgs) : Route
    data object Settings : Route
    data object Sources : Route
    /** 4期：电视工具箱（ADB）。 */
    data object Toolbox : Route
    /** 0.4.34 资源库目录：[loc] WebDAV/SMB/FTP 是相对路径，Emby/Jellyfin 是条目 Id（空 = 根 / 媒体库列表）。 */
    data class LibBrowse(val serverId: String, val loc: String, val title: String) : Route
    /** 0.4.37 资源库「音乐」：kind = lx（洛雪音乐）/ mf（MusicFree）。 */
    data class Music(val kind: String) : Route
}

/**
 * 0.4.32：页面栈每一层的可保存状态 key。按对象身份认（同一个 Route 对象 = 同一层页面，key 不变）；
 * 某层换成了另一个 Route 对象（push / replaceTop / 弹掉再进）就发新 key，旧页面的滚动位置等不会串到新页面。
 * 只出字符串（安卓存状态要能放进 Bundle），不对 Route 求哈希（直播参数可能带上千个台）。
 */
class RouteKeyTracker {
    private val routes = mutableListOf<Route>()
    private val keys = mutableListOf<String>()
    private var seq = 0
    fun keysFor(stack: List<Route>): List<String> {
        var i = 0
        while (i < routes.size && i < stack.size && routes[i] === stack[i]) i++
        // 从第一处不同的层起往上都是新页面
        while (routes.size > i) { routes.removeAt(routes.lastIndex); keys.removeAt(keys.lastIndex) }
        for (j in i until stack.size) { routes.add(stack[j]); keys.add("r$j:" + (seq++)) }
        return keys.toList()
    }
}

/** 导航入口：首页/影视/直播/资源库/我的（收藏已全删，不留死入口）。 */
enum class HomeTab(val label: String) { Home("首页"), Vod("影视"), Live("直播"), Library("资源库"), Mine("我的") }

/**
 * 同步确认弹窗：某台手机第一次直推过来，电视上点允许才收并记住它；
 * 包里带音乐音源脚本时记住过的设备也要再问一次（lxCount/mfCount > 0，rememberDevice=false 只管这一包）。
 */
class SyncConfirmPrompt(
    val deviceName: String,
    val answer: CompletableDeferred<Boolean>,
    val lxCount: Int = 0,
    val mfCount: Int = 0,
    val rememberDevice: Boolean = true
)

/** 首页「继续观看」一条（来自断点 watch_progress.json）。 */
data class ContinueEntry(val p: WatchProgress, val pic: String, val src: VodSource?)

/**
 * 搜索页会话状态（12-31 详情返回搜索结果）：页面栈只画栈顶，进详情后搜索页整棵销毁，
 * 状态若只放页面 remember，返回时关键词/结果/滚动全丢（手动搜索直接回输入页）。
 * 会话挂在 AppModel 上、按 Route.Search 对象身份认：同一层搜索进详情再返回还是它，
 * 新推一层搜索（新 Route 对象）就是新会话。搜索任务也跑在 app.scope 上，进详情后继续流式出结果。
 */
class SearchSession(val route: Route.Search) {
    var query by mutableStateOf(route.prefill)
    var searched by mutableStateOf(false)
    var searching by mutableStateOf(false)
    var results by mutableStateOf<List<com.linas.zxys.data.AggResult>>(emptyList())
    var errors by mutableStateOf<List<String>>(emptyList())
    var noSource by mutableStateOf("")
    var targetCount by mutableStateOf(0)
    var history by mutableStateOf<List<String>>(emptyList())
    var hot by mutableStateOf<List<String>>(emptyList())
    var pool by mutableStateOf<List<String>>(emptyList())
    var suggestions by mutableStateOf<List<String>>(emptyList())
    var hint by mutableStateOf("")
    var picked by mutableStateOf<String?>(null)
    var lastSel by mutableStateOf<String?>(null)
    var lastOpenedKey by mutableStateOf("")
    var focusAsked by mutableStateOf(false)
    var started by mutableStateOf(false)
    var job: Job? = null
    /** 结果格子滚动位置（电视/手机共用一个，返回详情时原样恢复）。 */
    val gridState = androidx.compose.foundation.lazy.grid.LazyGridState()
}

/** 音乐音源订阅确认/结果弹窗（App 根部画；cancelLabel 为空 = 只有确认钮的结果提示）。 */
class MusicConfirmPrompt(
    val title: String,
    val body: String,
    val confirmLabel: String,
    val cancelLabel: String?,
    val answer: CompletableDeferred<Boolean>,
)

/** 全局状态（App 根部 remember，跨页面保留：当前 tab、浏览位置、搜索结果）。 */
class AppModel(val isTv: Boolean, val scope: CoroutineScope, val toaster: Toaster) {
    val stores = Stores()
    val repo = VodRepository(stores)
    /** 0.4.34 资源库（WebDAV/SMB/FTP/Emby/Jellyfin）本地配置。 */
    val libStore = com.linas.zxys.data.library.LibraryStore(stores)

    val stack = mutableStateListOf<Route>(Route.Main)
    var tab by mutableStateOf(HomeTab.Home)

    private var searchSession: SearchSession? = null
    /** 取这一层搜索页的会话（同一 Route 对象 = 同一会话，进详情返回不丢结果）。 */
    fun searchSessionFor(route: Route.Search): SearchSession =
        searchSession?.takeIf { it.route === route } ?: SearchSession(route).also { searchSession = it }

    /** 音乐音源订阅确认弹窗（null = 不显示）。 */
    var musicConfirm by mutableStateOf<MusicConfirmPrompt?>(null)
    /** 音乐音源装/删后 +1，音乐页跟着刷新平台胶囊和榜单。 */
    var musicTick by mutableStateOf(0)
    private var musicJob: Job? = null

    private suspend fun askMusicConfirm(title: String, body: String, confirmLabel: String, cancelLabel: String?): Boolean {
        val answer = CompletableDeferred<Boolean>()
        withContext(Dispatchers.Main) {
            musicConfirm?.answer?.complete(false)
            musicConfirm = MusicConfirmPrompt(title, body, confirmLabel, cancelLabel, answer)
        }
        val ok = answer.await()
        withContext(Dispatchers.Main) {
            if (musicConfirm?.answer === answer) musicConfirm = null
        }
        return ok
    }

    /**
     * 导入带 music 段时异步处理（主导入已返回，不拖慢）：并行下载脚本比对，
     * 已装同内容静默同步启用状态；有新增/变化/移除才弹窗确认个数，失败逐条回显。
     */
    fun handleMusicImport(entries: List<com.linas.zxys.music.MusicSubEntry>, configUrl: String) {
        if (musicJob?.isActive == true) { toast("音乐音源正在处理中，稍等一下"); return }
        musicJob = scope.launch {
            try {
                val plan = com.linas.zxys.music.MusicSubscription.prepare(stores, entries, configUrl)
                settleMusicPlan(plan, checked = false, manual = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                toast("音乐音源处理失败：" + (e.message ?: "").take(60))
            }
        }
    }

    /**
     * 进音乐页自动跟新（限频 6 小时）：拉已导入的采集订阅只看 music 段。
     * 列表没变 / 拉不到 / 没 music 段都静默，不挡音乐页；有变化才弹窗确认。
     */
    fun maybeCheckMusicSubscription() {
        if (musicJob?.isActive == true) return
        val sub = com.linas.zxys.music.MusicSubscription
        if (!sub.shouldAutoCheck(sub.loadState(stores).lastCheckMs)) return
        musicJob = scope.launch {
            try {
                // 只拉记下的 configUrls（导入时确认带 music 段才记）；不拿导入历史的 http 配置兜底，
                // 历史里没 music 段/旧订阅拉出空数组会误判成全删、误删本机插件
                for (url in sub.loadState(stores).configUrls) {
                    val body = VodClient.fetchImportTextResult(url).getOrNull() ?: continue
                    val entries = sub.parseEntriesFromText(body) ?: continue
                    val st = sub.loadState(stores)
                    val fp = sub.fingerprint(entries)
                    if (fp == sub.fingerprint(st.installed.map { it.asEntry() }) || fp == st.declinedFingerprint) {
                        sub.markChecked(stores)
                        return@launch
                    }
                    val plan = sub.prepare(stores, entries, url)
                    settleMusicPlan(plan, checked = true, manual = false)
                    return@launch
                }
                // 候选都拉不到/没 music 段：也记一次检查时间，6 小时内不再反复拉
                sub.markChecked(stores)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // 自动跟新失败静默，不报错不挡音乐页
            }
        }
    }

    private suspend fun settleMusicPlan(plan: com.linas.zxys.music.MusicSubPlan, checked: Boolean, manual: Boolean) {
        val sub = com.linas.zxys.music.MusicSubscription
        if (!plan.needsConfirm) {
            val r = sub.apply(stores, plan, checked)
            musicTick++
            if (r.failures.isNotEmpty()) {
                askMusicConfirm(
                    "音乐音源",
                    (listOf("已装同内容 ${r.already} 个，不用重装。") + r.failures).joinToString("\n"),
                    "知道了", null,
                )
            } else if (manual && plan.entries.isNotEmpty()) {
                toast("音乐音源 ${plan.entries.size} 个已是最新，不用重装")
            }
            return
        }
        val lx = plan.prepared.count { it.needsInstall && it.entry.kind == "lx" }
        val mf = plan.prepared.count { it.needsInstall && it.entry.kind == "mf" }
        val body = buildString {
            append("订阅里有音乐音源脚本，将在这台上运行，只装你信任的订阅。\n")
            if (lx > 0) append("洛雪音源 $lx 个")
            if (mf > 0) append((if (lx > 0) "、" else "") + "MusicFree 插件 $mf 个")
            if (plan.installCount > 0) append("待安装/更新。")
            if (plan.alreadyCount > 0) append("\n已装同内容 ${plan.alreadyCount} 个，跳过不重装。")
            if (plan.removals.isNotEmpty()) append("\n订阅里已删 ${plan.removals.size} 个，确认后跟着移除。")
            plan.failures.forEach { append("\n${it.entry.name}：失败（${it.error}）") }
        }
        // 只有移除、没有要装的：确认钮写「移除」，别写「安装」误导
        val removeOnly = plan.installCount == 0 && plan.removals.isNotEmpty()
        val ok = askMusicConfirm(
            if (removeOnly) "移除音乐音源" else "安装音乐音源", body,
            if (removeOnly) "移除" else "安装", if (removeOnly) "先不移除" else "先不装",
        )
        if (!ok) {
            sub.markDeclined(stores, plan, checked)
            return
        }
        val r = sub.apply(stores, plan, checked)
        musicTick++
        val summary = "音乐音源：安装 ${r.installed} 个" +
            (if (r.already > 0) "，已装跳过 ${r.already} 个" else "") +
            (if (r.removed > 0) "，移除 ${r.removed} 个" else "")
        if (r.failures.isNotEmpty()) {
            askMusicConfirm("音乐音源", (listOf(summary + "。") + r.failures).joinToString("\n"), "知道了", null)
        } else {
            toast(summary)
        }
    }

    /** Lin 2026-12-18：当前海报半透明全屏背景。各页把当前/焦点影片海报（或高清背景链）写进来，
     *  App 根部铺满全屏半透明显示；空 = 用默认壁纸。直播/设置等没海报的页写空。 */
    var posterBg by mutableStateOf("")
        private set
    fun updatePosterBg(url: String) { if (posterBg != url) posterBg = url }

    val vod = VodModel(this)
    private var live: com.linas.zxys.ui.live.LiveState? = null
    fun liveState(): com.linas.zxys.ui.live.LiveState = live ?: com.linas.zxys.ui.live.LiveState(this).also { live = it }

    // ---- 界面偏好（ui_prefs.json） ----
    private fun prefsObj(): JsonObject = stores.readObject("ui_prefs.json")
    var focusOutline by mutableStateOf(prefsObj().optBoolean("focusOutline", true))
        private set
    /** 去广告（对齐 OK 名单制 + 收紧阈值，默认开可关；引擎起播时读）。 */
    var adFilterOn by mutableStateOf(prefsObj().optBoolean("adFilter", true))
        private set

    /** 0.3.1：背景图亮度档 0 关 / 1 暗 / 2 标准（默认）/ 3 亮。 */
    var backdropLevel by mutableStateOf(prefsObj().optInt("backdrop", 2).coerceIn(0, 3))
        private set

    /** 0.4.9：默认播放内核（系统原生 / 备用）。 */
    var playerKernel by mutableStateOf(prefsObj().let { prefs ->
        val k = prefs.optString("kernel", "")
        // 没选过 = 平台默认（0.4.15 起安卓 6.0 以下 libVLC，0.4.28 起安卓全版本 + Windows 默认备用）；选过以存档为准，不静默覆盖
        // 盒子 ExoPlayer2 上岗迁移：老盒子以前没得选、存档里的「备用」是被 savePrefs 顺手写下的，不是真选择，
        // kernelV<2 时默认改 ExoPlayer2；之后用户在设置里改的（savePrefs 写 kernelV=2）照存档走，libVLC 仍可切回。
        if (com.linas.zxys.platform.NativePlayers.boxLegacyKernel && prefs.optInt("kernelV", 0) < 2)
            com.linas.zxys.platform.PlayerKernel.Native
        else if (com.linas.zxys.platform.NativePlayers.translatedKernel && prefs.optInt("kernelV", 0) < 3)
            // 转译机旧存档多半是默认写下的「备用」，迁移到系统 Exo 防 houdini 闪退；之后手动改的照存档
            com.linas.zxys.platform.PlayerKernel.Native
        else if (prefs.optInt("kernelV", 0) < 4)
            // 2027-01-01：各端照旧版改回备用内核先播（iOS/Mac 旧版全走 MPV，安卓 fix16 / Windows 旧版全走 libVLC）；
            // 旧存档里的「系统原生」多半是 savePrefs 顺手写下的默认，kernelV<4 时按平台默认走一次；
            // 之后用户在设置里改的（savePrefs 写 kernelV=4）照存档。盒子 / 转译机在上面两条先处理，不受影响。
            com.linas.zxys.platform.NativePlayers.defaultKernel
        else if (k.isBlank()) com.linas.zxys.platform.NativePlayers.defaultKernel
        else com.linas.zxys.platform.PlayerKernel.of(k)
    })
        private set
    /** 画质增强（高质量缩放+锐化；0.4.38 起默认开，开关在播放页菜单；引擎起播时读 VideoEnhance.enabled）。 */
    var videoEnhance by mutableStateOf(prefsObj().optBoolean("videoEnhance", true))
        private set
    /** 音量均衡（响压低小拉高，默认开；引擎起播时读 AudioNormalize.enabled）。 */
    var audioNormalize by mutableStateOf(prefsObj().optBoolean("audioNormalize", true))
        private set
    init {
        // 去广告名单从盘上装回内存（导入时已装，冷启动补装）
        runCatching { val (a, r) = stores.loadAdRules(); com.linas.zxys.data.AdRules.install(a, r) }
        com.linas.zxys.platform.NativePlayers.preferred = playerKernel
        com.linas.zxys.data.VideoEnhance.enabled = videoEnhance
        com.linas.zxys.data.AudioNormalize.enabled = audioNormalize
    }
    fun changeVideoEnhance(on: Boolean) {
        videoEnhance = on
        com.linas.zxys.data.VideoEnhance.enabled = on
        savePrefs()
    }
    fun changeAdFilter(on: Boolean) { adFilterOn = on; savePrefs() }
    fun changeAudioNormalize(on: Boolean) {
        audioNormalize = on
        com.linas.zxys.data.AudioNormalize.enabled = on
        savePrefs()
    }
    fun changePlayerKernel(k: com.linas.zxys.platform.PlayerKernel) {
        playerKernel = k
        com.linas.zxys.platform.NativePlayers.preferred = k
        savePrefs()
    }

    fun changeFocusOutline(on: Boolean) { focusOutline = on; savePrefs() }
    fun changeBackdrop(level: Int) { backdropLevel = level.coerceIn(0, 3); savePrefs() }
    private fun savePrefs() {
        stores.writeObject("ui_prefs.json", buildJsonObject {
            put("focusOutline", focusOutline)
            put("backdrop", backdropLevel)
            put("kernel", playerKernel.id)
            put("kernelV", 4)
            put("videoEnhance", videoEnhance)
            put("audioNormalize", audioNormalize)
            put("adFilter", adFilterOn)
        })
    }

    // ---- 海报缓存（断点里没有图：进详情时记下，给「继续观看」用） ----
    fun rememberPic(api: String, vodId: String, pic: String) {
        if (pic.isBlank() || api.isBlank()) return
        val o = stores.readObject("ui_pics.json")
        val key = "$api|$vodId"
        if (o.optString(key) == pic) return
        val kept = o.entries.toList().takeLast(150).associate { it.key to it.value }
        stores.writeObject("ui_pics.json", JsonObject(kept + (key to JsonPrimitive(pic))))
    }

    fun picFor(api: String, vodId: String): String = stores.readObject("ui_pics.json").optString("$api|$vodId")

    // ---- 导航 ----
    fun push(r: Route) { stack.add(r) }
    fun pop() { if (stack.size > 1) stack.removeAt(stack.lastIndex) }
    /** 回首页（播放页右上首页图标）：清栈回主界面首页 tab。 */
    fun goHome() { stack.clear(); stack.add(Route.Main); tab = HomeTab.Home }
    fun replaceTop(r: Route) {
        if (stack.size > 1) stack[stack.lastIndex] = r else stack.add(r)
    }

    fun toast(msg: String) = toaster.show(msg)

    // ---- 4期：投屏 / 电视工具箱 ----
    /** 发送端「投到电视」面板（null = 不显示）。 */
    var castSheet by mutableStateOf<com.linas.zxys.ui.cast.CastRequest?>(null)
    /** 电视端配对确认框。 */
    var castPair by mutableStateOf<com.linas.zxys.ui.cast.PairPrompt?>(null)

    fun openCast(req: com.linas.zxys.ui.cast.CastRequest = com.linas.zxys.ui.cast.CastRequest()) { castSheet = req }

    /** 0.4.2：fix16 式导入弹层（导入 / 🏠 首页源 / ⟲ 历史），App 根部画。 */
    var importSheet by mutableStateOf<com.linas.zxys.ui.settings.ImportSheetReq?>(null)
    /** 导入 / 删源后 +1（设置页的「当前配置」跟着刷新）。 */
    var importTick by mutableStateOf(0)
    fun openImport(kind: com.linas.zxys.ui.settings.ImportSheetKind = com.linas.zxys.ui.settings.ImportSheetKind.Import, mode: com.linas.zxys.ui.settings.ImportMode = com.linas.zxys.ui.settings.ImportMode.VOD) {
        importSheet = com.linas.zxys.ui.settings.ImportSheetReq(kind, mode)
    }

    init {
        try {
            com.linas.zxys.cast.Cast.init(
                com.linas.zxys.cast.CastStore({ stores.readRaw("cast.json") }, { stores.writeRaw("cast.json", it) }),
                clientName = "壳 · " + com.linas.zxys.platform.DeviceInfo.name.ifBlank { com.linas.zxys.platform.platformName() },
            )
            com.linas.zxys.adb.TvToolbox.init(
                { stores.readRaw("adb.json") }, { stores.writeRaw("adb.json", it) },
                "zxys@" + com.linas.zxys.platform.DeviceInfo.name.ifBlank { com.linas.zxys.platform.platformName() }.replace(' ', '_'),
            )
        } catch (_: Throwable) {
        }
    }

    private var backgroundStarted = false

    /** App() 首帧后调：电视端起接收服务；桌面/iOS 保「电视当引擎」的连接；处理扫码深链。截图测试不调。 */
    // ---- 0.4.11 本机自更新 ----
    /** 待弹的「有新版本」（App 根部在非播放页时弹）。 */
    var updateOffer by mutableStateOf<com.linas.zxys.data.SelfUpdate.Found?>(null)
    /** 设置 → 关于「检查更新」那一行的状态字。 */
    var updateStatus by mutableStateOf("")
    var updateBusy by mutableStateOf(false)
    private var updateJob: kotlinx.coroutines.Job? = null

    /** 查新版。manual=false：启动时自动查（20 小时最多一次；用户点过「以后再说」的版本不再自动弹）。 */
    fun checkUpdate(manual: Boolean) {
        if (updateBusy) return
        val st = stores.readObject("update_check.json")
        if (!manual && !com.linas.zxys.data.SelfUpdate.shouldAutoCheck(st.optLong("last", 0L))) return
        updateBusy = true
        if (manual) updateStatus = "正在检查…"
        updateJob = scope.launch {
            try {
                val f = com.linas.zxys.data.SelfUpdate.check()
                stores.writeObject("update_check.json", buildJsonObject {
                    put("last", com.linas.zxys.data.nowMs())
                    put("ignored", st.optString("ignored", ""))
                })
                if (f == null || !com.linas.zxys.data.SelfUpdate.isNewer(f)) {
                    updateStatus = "已是最新（${com.linas.zxys.platform.AppInfo.VERSION_NAME}）"
                    if (manual) toast("已是最新版本")
                } else {
                    updateStatus = "有新版本 ${f.version}"
                    if (manual || st.optString("ignored", "") != f.tag) updateOffer = f
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                updateStatus = "检查失败：" + (e.message ?: "网络不通").take(60)
                if (manual) toast(updateStatus)
            } finally {
                updateBusy = false
            }
        }
    }

    /** 「以后再说」：这个版本不再自动弹（手动检查照样提示）。 */
    fun ignoreUpdate(f: com.linas.zxys.data.SelfUpdate.Found) {
        val st = stores.readObject("update_check.json")
        stores.writeObject("update_check.json", buildJsonObject {
            put("last", st.optLong("last", com.linas.zxys.data.nowMs()))
            put("ignored", f.tag)
        })
        updateOffer = null
    }

    /** 安卓「立即更新」：下载对应 ABI 的包 → 核对 → 系统安装器。进度写进 [updateStatus]。 */
    fun installUpdate(f: com.linas.zxys.data.SelfUpdate.Found) {
        val apk = f.apk ?: return
        val inst = com.linas.zxys.data.SelfUpdate.install ?: return
        if (updateBusy) return
        updateBusy = true
        updateStatus = "正在下载 ${f.version}…"
        updateJob = scope.launch {
            try {
                var lastPct = -1
                val path = com.linas.zxys.data.SelfUpdate.download(apk) { got, total ->
                    val pct = if (total > 0) (got * 100 / total).toInt() else -1
                    if (pct != lastPct) { lastPct = pct; updateStatus = if (pct >= 0) "正在下载 ${f.version}：$pct%" else "正在下载 ${f.version}…" }
                }
                updateStatus = "正在核对安装包…"
                updateStatus = inst(path)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                updateStatus = "更新失败：" + (e.message ?: e::class.simpleName ?: "").take(80)
                toast(updateStatus)
            } finally {
                updateBusy = false
            }
        }
    }

    // ---- 0.4.20 多端同步源地址（局域网直连，Lin 定不依附外部服务） ----
    var syncBusy by mutableStateOf(false)
        private set
    var syncStatus by mutableStateOf("")
        private set
    /** 接收同步的服务句柄（接收页开着时非 null；pairCode = 6 位配对码，addressText = 手动填地址）。 */
    var syncReceive by mutableStateOf<com.linas.zxys.platform.ScanPushHandle?>(null)
        private set
    /** 上次同步到的电视地址 IP:端口（手动填时预填，令牌一次性不记）。 */
    val syncLastTarget: String get() = stores.loadSyncTarget()
    /** 自动发现到的电视列表（手机端「同步到电视」打开时刷新）。 */
    var syncTvs by mutableStateOf<List<com.linas.zxys.platform.SyncTvDevice>>(emptyList())
        private set
    var syncDiscovering by mutableStateOf(false)
        private set
    /** 首次直推确认弹窗（电视端，null = 不显示）。 */
    var syncConfirm by mutableStateOf<SyncConfirmPrompt?>(null)
    /** 已记住的发送设备（设置里可删，删了下次推要重新确认）。 */
    var syncTrusted by mutableStateOf<List<Pair<String, String>>>(emptyList())
        private set

    fun refreshSyncTrusted() { syncTrusted = stores.loadSyncTrusted() }

    fun removeSyncTrusted(id: String) {
        stores.removeSyncTrusted(id)
        refreshSyncTrusted()
        toast("已删除记住的设备，下次它同步要重新确认")
    }

    private fun syncDeviceName(): String =
        com.linas.zxys.platform.DeviceInfo.name.ifBlank { com.linas.zxys.platform.platformName() }

    /**
     * 接收端「接收同步」：开本机服务显示 6 位配对码，并 UDP 广播自己（带配对码标识）；
     * 只在这页开着时广播/可被发现，关页即停（Lin 定不常驻广播，推一次能用很久；别二维码了）。
     */
    fun startSyncReceive() {
        if (syncReceive != null) return
        val receiver = com.linas.zxys.platform.LanSync.startReceiver
        val starter = com.linas.zxys.platform.LanSync.start
        if (receiver == null && starter == null) {
            syncStatus = "这台设备不支持接收同步（安卓电视/桌面可以）"
            toast(syncStatus)
            return
        }
        val handle = receiver?.invoke(
            { payload -> onSyncPayload(payload) },
            { payload -> onSyncPush(payload) }
        ) ?: starter?.invoke { payload -> onSyncPayload(payload) }
        if (handle == null || handle.pairCode.isBlank()) {
            handle?.stop()
            syncStatus = "接收服务起不来，确认连着 WiFi 再试"
            toast(syncStatus)
            return
        }
        syncReceive = handle
        syncStatus = "等手机同步…手机「同步到电视」输入配对码 ${handle.pairCode} 就能找到这台"
    }

    fun stopSyncReceive() {
        syncReceive?.stop()
        syncReceive = null
    }

    /** 弹窗问一次同步确认，等最长 55 秒（手机等 65 秒），超时/拒绝返 false。 */
    private suspend fun askSyncConfirm(device: String, lxCount: Int, mfCount: Int, rememberDevice: Boolean): Boolean {
        val answer = CompletableDeferred<Boolean>()
        withContext(Dispatchers.Main) {
            syncConfirm?.answer?.complete(false)
            syncConfirm = SyncConfirmPrompt(device.ifBlank { "手机" }, answer, lxCount, mfCount, rememberDevice)
        }
        val allowed = withTimeoutOrNull(55_000) { answer.await() } ?: false
        withContext(Dispatchers.Main) {
            if (syncConfirm?.answer === answer) syncConfirm = null
        }
        return allowed
    }

    /**
     * 收到手机同步包：合并导入、刷新列表、弹窗报条数，返回给手机的结果 JSON。
     * 带音乐脚本的包没确认过（令牌路直达这里）先弹窗问，确认才装；直推路已在 onSyncPush 问过。
     */
    private suspend fun onSyncPayload(payload: String, fromPush: Boolean = false, musicConfirmed: Boolean = false): String {
        if (!musicConfirmed) {
            val peek = com.linas.zxys.data.MultiSync.peek(payload)
            if (peek != null && peek.hasMusic) {
                if (!askSyncConfirm(peek.device, peek.lxCount, peek.mfCount, rememberDevice = false)) {
                    syncStatus = "已拒绝${peek.device.ifBlank { "手机" }}的同步"
                    return """{"ok":false,"msg":"电视上拒绝了这次同步"}"""
                }
            }
        }
        return try {
            val r = com.linas.zxys.data.MultiSync.applyPayload(stores, payload)
            vod.refreshSources()
            if (r.addedLive > 0) liveState().reload()
            vod.ensureStarted()
            importTick++
            syncStatus = "已收到${r.device.ifBlank { "手机" }}同步：点播源 ${r.totalVod} 个（新增 ${r.addedVod}）、直播订阅 ${r.totalLive} 个（新增 ${r.addedLive}）" +
                if (r.totalLx + r.totalMf > 0) "、洛雪音源 ${r.totalLx} 个（新增 ${r.addedLx}）、MusicFree 插件 ${r.totalMf} 个（新增 ${r.addedMf}）" else ""
            toast(syncStatus)
            // 令牌路一次性，服务端收完自停，清掉接收状态关接收页；
            // 配对码直推路接收页还开着可继续收，不清。
            if (!fromPush) syncReceive = null
            """{"ok":true,"addedVod":${r.addedVod},"addedLive":${r.addedLive},"addedLx":${r.addedLx},"addedMf":${r.addedMf}}"""
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            val msg = (e.message ?: "同步包不对").take(60)
            syncStatus = "同步失败：$msg"
            toast(syncStatus)
            """{"ok":false,"msg":"$msg"}"""
        }
    }

    /**
     * 自动发现直推（无令牌）：记住过的手机直接收；第一次弹窗确认，允许才收并记住，
     * 之后一键推免确认。例外：包里带音乐音源脚本时记住过的也要弹窗确认一次——
     * /sync-push 不验配对码、senderId 可伪造，不能凭记住就装脚本；无音乐的同步保持免确认。
     * 确认等最长 55 秒（手机等 65 秒），超时/拒绝回失败 JSON。
     */
    private suspend fun onSyncPush(payload: String): String {
        val peek = com.linas.zxys.data.MultiSync.peek(payload)
            ?: return """{"ok":false,"msg":"收到的不是同步包"}"""
        val trusted = stores.isSyncTrusted(peek.senderId)
        if (!trusted || peek.hasMusic) {
            val allowed = askSyncConfirm(peek.device, peek.lxCount, peek.mfCount, rememberDevice = !trusted)
            if (!allowed) {
                syncStatus = "已拒绝${peek.device.ifBlank { "手机" }}的同步"
                return """{"ok":false,"msg":"电视上拒绝了这次同步"}"""
            }
            if (!trusted) {
                stores.addSyncTrusted(peek.senderId, peek.device.ifBlank { "手机" })
                withContext(Dispatchers.Main) { refreshSyncTrusted() }
            }
        }
        return onSyncPayload(payload, fromPush = true, musicConfirmed = true)
    }

    /**
     * 手机端输配对码同步：广播查询只匹配这个码的接收端，找到一台直接推；
     * 找到多台（撞码）列出来点选；没找到提示检查配对码/WiFi/接收页。
     */
    fun syncByPairCode(rawCode: String, onDone: (Boolean) -> Unit = {}) {
        val code = rawCode.filter { it.isDigit() }
        if (code.length != 6) {
            toast("配对码是接收页显示的 6 位数字")
            onDone(false)
            return
        }
        if (syncDiscovering || syncBusy) return
        val discover = com.linas.zxys.platform.LanSync.discover
        if (discover == null) {
            toast("这台设备不支持配对码发现，可手动填地址")
            onDone(false)
            return
        }
        syncDiscovering = true
        syncTvs = emptyList()
        syncStatus = "正在按配对码 $code 找接收端…"
        scope.launch {
            try {
                val found = discover(code)
                syncTvs = found
                when {
                    found.isEmpty() -> {
                        syncStatus = "没找到配对码 $code 的接收端：确认接收页开着、配对码没输错、同一个 WiFi"
                        toast(syncStatus)
                        onDone(false)
                    }
                    found.size == 1 -> sendSyncToTv(found[0], onDone)
                    else -> {
                        syncStatus = "找到 ${found.size} 台配对码相同的接收端，点一台同步"
                        onDone(false)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                syncTvs = emptyList()
                syncStatus = "查找失败，确认连着 WiFi 再试"
                toast(syncStatus)
                onDone(false)
            } finally {
                syncDiscovering = false
            }
        }
    }

    /** 手机端点列表里一台接收端直接推（首次接收端弹窗确认，之后免确认）。 */
    fun sendSyncToTv(tv: com.linas.zxys.platform.SyncTvDevice, onDone: (Boolean) -> Unit = {}) {
        if (syncBusy) return
        syncBusy = true
        syncStatus = "正在同步到「${tv.name}」，第一次或带音乐脚本要在电视上点允许…"
        scope.launch {
            try {
                val r = com.linas.zxys.data.MultiSync.sendToDiscovered(stores, tv.host, tv.port, syncDeviceName())
                stores.saveSyncTarget("${tv.host}:${tv.port}")
                syncStatus = "已同步到「${tv.name}」：点播源 ${r.sentVod} 个（电视新增 ${r.addedVod}）、直播订阅 ${r.sentLive} 个（新增 ${r.addedLive}）" +
                    if (r.sentLx + r.sentMf > 0) "、洛雪音源 ${r.sentLx} 个（新增 ${r.addedLx}）、MusicFree 插件 ${r.sentMf} 个（新增 ${r.addedMf}）" else ""
                toast("已同步到电视")
                onDone(true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                syncStatus = "同步失败：" + (e.message ?: "连不上电视，确认同一个 WiFi、电视接收页开着").take(80)
                toast(syncStatus)
                onDone(false)
            } finally { syncBusy = false }
        }
    }

    /** 手机端手动填接收端地址兜底：把本机源地址直连 POST 过去。 */
    fun sendSyncTo(rawTarget: String, onDone: (Boolean) -> Unit = {}) {
        val target = com.linas.zxys.data.MultiSync.parseTarget(rawTarget)
        if (target == null) {
            toast("地址认不出：填接收页显示的 IP:端口/令牌，或用配对码")
            onDone(false)
            return
        }
        if (syncBusy) return
        syncBusy = true; syncStatus = "正在同步到电视 ${target.host}…"
        scope.launch {
            try {
                val r = com.linas.zxys.data.MultiSync.sendTo(stores, target, syncDeviceName())
                stores.saveSyncTarget("${target.host}:${target.port}")
                syncStatus = "已同步到电视：点播源 ${r.sentVod} 个（电视新增 ${r.addedVod}）、直播订阅 ${r.sentLive} 个（新增 ${r.addedLive}）" +
                    if (r.sentLx + r.sentMf > 0) "、洛雪音源 ${r.sentLx} 个（新增 ${r.addedLx}）、MusicFree 插件 ${r.sentMf} 个（新增 ${r.addedMf}）" else ""
                toast("已同步到电视")
                onDone(true)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                syncStatus = "同步失败：" + (e.message ?: "连不上电视，确认同一个 WiFi").take(80)
                toast(syncStatus)
                onDone(false)
            } finally { syncBusy = false }
        }
    }

    fun startBackground() {
        if (backgroundStarted) return
        backgroundStarted = true
        // 0.4.11：启动时查一次新版本（20 小时最多一次，后台查；播放页不弹）
        runCatching { checkUpdate(manual = false) }
        runCatching { com.linas.zxys.ui.cast.CastReceiver.ensure(this) }
        // 0.4.1：非安卓端不显示 jar/py 源（照旧版），「电视当引擎」保活也不用开
        if (repo.spider is com.linas.zxys.cast.TvBackedSpiderEngine && com.linas.zxys.data.PlatformProfile.showsEngineSources) {
            runCatching { com.linas.zxys.cast.Cast.startEngineKeeper() }
            scope.launch {
                var last = com.linas.zxys.cast.Cast.engineAvailable.value
                com.linas.zxys.cast.Cast.engineAvailable.collect { ok ->
                    if (ok != last) {
                        last = ok
                        vod.onEngineChanged()
                        if (ok) toast("已连上电视：jar/py 源可借电视运行")
                    }
                }
            }
        }
        scope.launch {
            com.linas.zxys.platform.DeepLinks.pending.collect { url ->
                if (url != null) {
                    com.linas.zxys.platform.DeepLinks.pending.value = null
                    handleDeepLink(url)
                }
            }
        }
    }

    /** zxys://connect?h=IP&p=9958&a=5555&n=名字 */
    private fun handleDeepLink(url: String) {
        // 0.4.7：iOS 模拟器版面探针（只由 Swift LayoutProbe 在带 -zxysLayoutProbe 启动参数时发出；系统不会打开这个 scheme）
        if (url.startsWith("zxys-probe:play?u=")) {
            val u = url.substringAfter("?u=")
            val ch = com.linas.zxys.data.LiveChannel("Probe", u)
            push(Route.Player(com.linas.zxys.ui.player.LiveArgs("probe", listOf(com.linas.zxys.data.MergedChannel("Probe", "", "probe", listOf(ch))), 0, listOf(ch), listOf("probe"))))
            return
        }
        if (!url.startsWith("zxys://")) return
        // 0.4.20：zxys://sync?h=IP&p=端口&t=令牌（旧扫码深链兼容，直接把本机源推过去）
        if (url.startsWith("zxys://sync")) { sendSyncTo(url); return }
        val q = url.substringAfter('?', "").split('&').associate { it.substringBefore('=') to it.substringAfter('=', "") }
        val h = q["h"]?.takeIf { com.linas.zxys.net.LanScan.isIpv4(it) } ?: return
        val p = q["p"]?.toIntOrNull() ?: com.linas.zxys.cast.CAST_PORT
        q["a"]?.toIntOrNull()?.let { a -> com.linas.zxys.adb.TvToolbox.remember(com.linas.zxys.adb.AdbDevice(h, a)) }
        scope.launch {
            val d = com.linas.zxys.cast.Cast.addManual("$h:$p")
            if (d == null) toast("没连上 $h（手机和电视要在同一个 WiFi）") else { toast("已找到电视 ${d.name}"); openCast() }
        }
    }

    /** 0.2.1：崩溃日志弹窗内容（null = 不显示）。启动时有没看过的崩溃就弹。 */
    // 2027-01-01 用户：不要「上次闪退日志 / 发给开发者」弹窗（前台被划掉 / 被系统清掉也会误报）；日志照写文件，只是不弹
    var crashText by mutableStateOf<String?>(null)

    /** 按断点里的源 api 认源（同 api 多个源时取第一个启用的）。 */
    fun sourceByApi(api: String): VodSource? {
        val all = stores.loadVodSources()
        return all.firstOrNull { it.api == api && it.enabled } ?: all.firstOrNull { it.api == api } ?: all.firstOrNull { it.id == api }
    }

    fun continueEntries(): List<ContinueEntry> = try {
        stores.loadProgress()
            // 0.4.34：资源库文件的断点只给资源库自己续播用，首页「继续观看」不列（它进不了详情页）
            .filter { it.key.startsWith("vod:") && it.sourceApi.isNotBlank() && !it.sourceApi.startsWith("lib:") }
            .sortedByDescending { it.updatedAt }
            .distinctBy { it.sourceApi + "|" + it.vodId }
            .take(12)
            .map { ContinueEntry(it, picFor(it.sourceApi, it.vodId), sourceByApi(it.sourceApi)) }
    } catch (_: Throwable) {
        emptyList()
    }

}

val LocalApp = staticCompositionLocalOf<AppModel> { error("AppModel 未提供") }

/**
 * 点播浏览状态：当前源 / 分类 / 海报墙分页（来源旧版 VodViewModel.browse/fetchTypes 的界面部分）。
 * 12.20：没指定分类时恢复上次的（last_vod.json）；12.12：当前源被删就退回第一个源。
 */
class VodModel(private val app: AppModel) {
    var sources by mutableStateOf<List<VodSource>>(emptyList())
        private set
    var current by mutableStateOf<VodSource?>(null)
        private set
    var types by mutableStateOf<List<Pair<String, String>>>(emptyList())
        private set
    var type by mutableStateOf("")
        private set
    // Lin 2026-12-24：分类与年份双状态独立选中、查询叠加（点年份不再把分类顶掉）
    var year by mutableStateOf("")
        private set
    val items = mutableStateListOf<VodItem>()
    var loading by mutableStateOf(false)
        private set
    var error by mutableStateOf("")
        private set
    var endReached by mutableStateOf(false)
        private set
    /** 分类行还在拉（切源后分类胶囊先空着时给指示，不留空白带装死）。 */
    var typesLoading by mutableStateOf(false)
        private set
    /** 当前海报墙是上一次的旧内容（切源/分类加载中或失败时），界面压暗 + 提示，不冒充新结果。 */
    var itemsStale by mutableStateOf(false)
        private set
    private var page = 1
    private var job: Job? = null
    private var typesJob: Job? = null
    private var started = false

    /** 首页「热门」：当前源“全部”第一页（和浏览页的分类互不影响）。 */
    val homeItems = mutableStateListOf<VodItem>()
    var homeLoading by mutableStateOf(false)
        private set
    /** 首页热门拉失败原因（有源但拉不到时给重试，不误报「还没有片源」）。 */
    var homeError by mutableStateOf("")
        private set
    private var homeFor = ""

    fun ensureStarted() {
        try { ensureStartedInner() } catch (e: CancellationException) { throw e } catch (e: Throwable) {
            // 0.2.1：读源/恢复分类出错只提示，不崩
            error = "加载点播源出错：" + (e.message ?: e::class.simpleName ?: "")
            loading = false
        }
    }

    private fun ensureStartedInner() {
        refreshSources()
        if (!started) {
            started = true
            val src = current ?: return
            val (lastId, lastType) = app.stores.loadLastVod()
            // 旧版把年份 type_id(10000+年份) 存在 type 里，恢复时拆回年份状态
            val restored = if (lastId == src.id) lastType else ""
            val restoredYear = yearOfTypeId(restored)
            type = if (restoredYear.isEmpty()) restored else ""
            year = restoredYear
            loadTypes(src)
            browse(1)
        }
        loadHome()
    }

    fun refreshSources() {
        // 0.2.1：同 id 的源（旧数据迁移可能带重复 id）去重，源条 LazyRow 的 key 也改成带下标
        sources = try { app.repo.browsableSources().distinctBy { it.id } } catch (e: CancellationException) { throw e } catch (_: Throwable) { emptyList() }
        val cur = current
        if (cur == null || sources.none { it.id == cur.id }) {
            val (lastId, _) = app.stores.loadLastVod()
            current = sources.firstOrNull { it.id == lastId && app.repo.isRunnable(it) }
                ?: sources.firstOrNull { app.repo.isRunnable(it) } ?: sources.firstOrNull()
            // 0.4.2：以前只在「换掉已有的当前源」时重置；空装机第一次导入（cur == null → 有源）不重置，
            // started 早被置 true，分类不拉、影视页一直停在「还没有点播源」——iPhone 上「点分类不出片」就是这个。
            if (cur != null || current != null) { started = false; homeFor = "" }
            if (current == null) { types = emptyList(); items.clear() }
        }
    }

    fun selectSource(src: VodSource) {
        if (src.id == current?.id && items.isNotEmpty()) return // 焦点跟随重复停同一源不重拉
        if (!app.repo.isRunnable(src)) {
            app.toast("${src.name}：${app.repo.spider.unavailableReason}")
            return
        }
        current = src
        type = ""
        year = ""
        app.stores.saveLastVod(src.id, "")
        types = emptyList()
        loadTypes(src)
        browse(1)
        homeFor = ""
        loadHome()
    }

    /** 0.4.20：导入后自动把第一个真能出海报的源定为首页源（手动选过的不动）。 */
    fun autoPickHomeSource() {
        refreshSources()
        val (lastId, _) = app.stores.loadLastVod()
        if (lastId.isNotBlank() && sources.any { it.id == lastId }) return
        val targets = sources.filter { app.repo.isRunnable(it) }
        if (targets.isEmpty()) return
        app.scope.launch {
            val picked = try {
                com.linas.zxys.data.HomeSourcePicker.pick(targets) { src ->
                    val items = app.repo.browse(src, "", 1).getOrNull().orEmpty()
                    items.isNotEmpty() && com.linas.zxys.data.HomeSourcePicker.sourceHasPosters(items)
                }
            } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
            if (picked != null && picked.id != current?.id) selectSource(picked)
        }
    }

    fun selectType(t: String) {
        val y = yearOfTypeId(t)
        if (y.isNotEmpty()) { selectYear(y); return }
        if (t == type && items.isNotEmpty()) return
        type = t
        // 12-31：切分类记一步足迹，闪退后崩溃日志能看出死在哪一步
        try { com.linas.zxys.data.CrashLog.trail("切分类 type=" + t + " year=" + year) } catch (_: Throwable) { }
        current?.let { app.stores.saveLastVod(it.id, t) }
        browse(1)
    }

    /** 年份独立选中：点「全部年份」只清年份，点分类不清年份。 */
    fun selectYear(y: String) {
        if (y == year && items.isNotEmpty()) return
        year = y
        browse(1)
    }

    companion object {
        /** 采集站年份 type_id=10000+年份 → 年份串；非年份 id 回空。 */
        fun yearOfTypeId(id: String): String {
            val n = id.toIntOrNull() ?: return ""
            return if (n >= 10000) (n - 10000).toString() else ""
        }
    }

    private fun loadTypes(src: VodSource) {
        typesJob?.cancel()
        typesLoading = true
        typesJob = app.scope.launch {
            try {
                // 分类 id 去重兜底：源站分类表可能同 id 重复（电影出现两次），胶囊 key 撞上直接闪退
                types = try { app.repo.types(src).distinctBy { it.first } } catch (e: CancellationException) { throw e } catch (_: Throwable) { emptyList() }
            } finally { typesLoading = false }
        }
    }

    fun browse(p: Int) {
        if (p > 1 && (loading || endReached)) return
        val src = current ?: run {
            error = noSourceHint() ?: "还没有点播源，去「设置 → 源与导入 → 点播」导入"
            return
        }
        if (!app.repo.isRunnable(src)) {
            error = "${src.name}：${app.repo.spider.unavailableReason}"
            items.clear()
            return
        }
        job?.cancel()
        job = app.scope.launch {
            loading = true
            if (p == 1) { error = ""; endReached = false; if (items.isNotEmpty()) itemsStale = true }
            val r = try { app.repo.browse(src, type, p, year) } catch (e: CancellationException) { throw e } catch (e: Throwable) { Result.failure(e) }
            loading = false
            try { r.onSuccess { list ->
                if (p == 1) { items.clear(); itemsStale = false }
                // 去重：同 id 不重复进；片名+年份+类型(+季别)相同的展示重复也不进（同名不同季保留）
                val seenIds = items.map { it.id }.toHashSet()
                val seenKeys = items.map { VodClient.displayDedupKey(it) }.toHashSet()
                val fresh = list.filter { seenIds.add(it.id) && (it.name.isBlank() || seenKeys.add(VodClient.displayDedupKey(it))) }
                items.addAll(fresh)
                page = p
                if (fresh.isEmpty()) endReached = true
                if (p == 1 && list.isEmpty()) error = "这个分类没有内容"
            }.onFailure { e ->
                // 第一页失败：有旧海报先留着（标 stale，界面提示+重试），不一闪变空；没旧的才走空状态
                if (p == 1) { error = VodClient.describeFailure(e); if (items.isEmpty()) itemsStale = false } else endReached = true
            } } catch (e: Throwable) {
                if (p == 1) error = "加载出错：" + (e.message ?: "")
                endReached = true
            }
        }
    }

    fun loadMore() = browse(page + 1)

    /**
     * 0.4.2：没有本端能用的点播源时给的说明（null = 有可用源）。
     * 非安卓端配置里全是 jar/py 爬虫源（如 fty.json）时说清楚，而不是让用户点进去看到「没搜到相关影片」。
     */
    fun noSourceHint(): String? = try {
        val runnable = app.repo.browsableSources().any { app.repo.isRunnable(it) }
        if (runnable) null else com.linas.zxys.data.noVodSourceHint(app.stores.loadVodSources(), app.stores.loadImportHistory().isNotEmpty(), com.linas.zxys.data.ImportStore.engineSkippedCount(app.stores))
    } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }

    /** 4期：「电视当引擎」连上 / 断开：重读源列表；当前源变得能用了就重新加载。 */
    fun onEngineChanged() {
        refreshSources()
        val src = current ?: return
        if (app.repo.isRunnable(src) && items.isEmpty()) {
            if (!started) ensureStarted() else { loadTypes(src); browse(1) }
            homeFor = ""
            loadHome()
        }
    }

    fun loadHome() {
        val src = current ?: return
        if (homeFor == src.id && (homeItems.isNotEmpty() || homeLoading)) return
        homeFor = src.id
        if (!app.repo.isRunnable(src)) return
        app.scope.launch {
            homeLoading = true
            val r = try { app.repo.browse(src, "", 1) } catch (e: CancellationException) { throw e } catch (e: Throwable) { Result.failure(e) }
            homeLoading = false
            r.onSuccess { list ->
                homeError = ""
                homeItems.clear()
                homeItems.addAll(VodClient.dedupForDisplay(list.distinctBy { it.sourceId + "|" + it.id }).take(30))
                if (homeItems.isEmpty()) homeError = "这个源暂时没有热门内容"
            }.onFailure { e ->
                // 拉失败不清空已有热门；没热门时记原因，首页给「重试」而不是误报没片源
                homeError = VodClient.describeFailure(e)
            }
        }
    }

    /** 首页热门重试（失败/空时用户点重试）：绕过 homeFor 缓存重拉。 */
    fun retryHome() {
        homeFor = ""
        homeError = ""
        loadHome()
    }
}
