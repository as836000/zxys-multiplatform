package com.linas.zxys.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import com.linas.zxys.data.FavoriteVod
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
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
    ) : Route
    data class Player(val args: PlayerArgs) : Route
    data object Settings : Route
    data object Sources : Route
    /** 4期：电视工具箱（ADB）。 */
    data object Toolbox : Route
}

enum class HomeTab(val label: String) { Home("首页"), Vod("影视"), Live("直播"), Fav("收藏"), Mine("我的") }

/** 首页「继续观看」一条（来自断点 watch_progress.json）。 */
data class ContinueEntry(val p: WatchProgress, val pic: String, val src: VodSource?)

/** 全局状态（App 根部 remember，跨页面保留：当前 tab、浏览位置、搜索结果）。 */
class AppModel(val isTv: Boolean, val scope: CoroutineScope, val toaster: Toaster) {
    val stores = Stores()
    val repo = VodRepository(stores)

    val stack = mutableStateListOf<Route>(Route.Main)
    var tab by mutableStateOf(HomeTab.Home)

    val vod = VodModel(this)
    private var live: com.linas.zxys.ui.live.LiveState? = null
    fun liveState(): com.linas.zxys.ui.live.LiveState = live ?: com.linas.zxys.ui.live.LiveState(this).also { live = it }

    // ---- 界面偏好（ui_prefs.json） ----
    private fun prefsObj(): JsonObject = stores.readObject("ui_prefs.json")
    var focusOutline by mutableStateOf(prefsObj().optBoolean("focusOutline", true))
        private set
    // 0.4.18：去广告去掉（Lin 定）：恒关，不读旧偏好，播放原样播 m3u8
    val adFilterOn: Boolean = false

    /** 0.3.1：背景图亮度档 0 关 / 1 暗 / 2 标准（默认）/ 3 亮。 */
    var backdropLevel by mutableStateOf(prefsObj().optInt("backdrop", 2).coerceIn(0, 3))
        private set

    /** 0.4.9：默认播放内核（系统原生 / 备用）。 */
    var playerKernel by mutableStateOf(prefsObj().optString("kernel", "").let { k ->
        // 0.4.15：没选过 = 平台默认（安卓 6.0 以下 libVLC，同 fix16）；系统原生用不了时 PlayerEngines 本来就只给备用
        if (k.isBlank()) com.linas.zxys.platform.NativePlayers.defaultKernel
        else com.linas.zxys.platform.PlayerKernel.of(k)
    })
        private set
    init { com.linas.zxys.platform.NativePlayers.preferred = playerKernel }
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
    var crashText by mutableStateOf(try { com.linas.zxys.data.CrashLog.takeUnseen() } catch (_: Throwable) { null })

    /** 按断点/收藏里的源 api 认源（同 api 多个源时取第一个启用的）。 */
    fun sourceByApi(api: String): VodSource? {
        val all = stores.loadVodSources()
        return all.firstOrNull { it.api == api && it.enabled } ?: all.firstOrNull { it.api == api } ?: all.firstOrNull { it.id == api }
    }

    fun continueEntries(): List<ContinueEntry> = try {
        stores.loadProgress()
            .filter { it.key.startsWith("vod:") && it.sourceApi.isNotBlank() }
            .sortedByDescending { it.updatedAt }
            .distinctBy { it.sourceApi + "|" + it.vodId }
            .take(12)
            .map { ContinueEntry(it, picFor(it.sourceApi, it.vodId), sourceByApi(it.sourceApi)) }
    } catch (_: Throwable) {
        emptyList()
    }

    fun favorites(): List<FavoriteVod> = try { stores.loadFavVods() } catch (_: Throwable) { emptyList() }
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
    val items = mutableStateListOf<VodItem>()
    var loading by mutableStateOf(false)
        private set
    var error by mutableStateOf("")
        private set
    var endReached by mutableStateOf(false)
        private set
    private var page = 1
    private var job: Job? = null
    private var typesJob: Job? = null
    private var started = false

    /** 首页「热门」：当前源“全部”第一页（和浏览页的分类互不影响）。 */
    val homeItems = mutableStateListOf<VodItem>()
    var homeLoading by mutableStateOf(false)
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
            type = if (lastId == src.id) lastType else ""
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

    /** manual = 用户点的（源条 / 🏠 首页源）；0.4.20 自动选首页源时传 false，不记成手动。 */
    fun selectSource(src: VodSource, manual: Boolean = true) {
        if (!app.repo.isRunnable(src)) {
            if (manual) app.toast("${src.name}：${app.repo.spider.unavailableReason}")
            return
        }
        if (manual) try { app.stores.saveManualHomeVod(src.id) } catch (_: Throwable) { }
        current = src
        type = ""
        app.stores.saveLastVod(src.id, "")
        types = emptyList()
        loadTypes(src)
        browse(1)
        homeFor = ""
        loadHome()
    }

    fun selectType(t: String) {
        type = t
        current?.let { app.stores.saveLastVod(it.id, t) }
        browse(1)
    }

    private fun loadTypes(src: VodSource) {
        typesJob?.cancel()
        typesJob = app.scope.launch {
            types = try { app.repo.types(src) } catch (e: CancellationException) { throw e } catch (_: Throwable) { emptyList() }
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
            if (p == 1) { error = ""; endReached = false }
            val r = try { app.repo.browse(src, type, p) } catch (e: CancellationException) { throw e } catch (e: Throwable) { Result.failure(e) }
            loading = false
            try { r.onSuccess { list ->
                if (p == 1) items.clear()
                val seen = items.map { it.id }.toHashSet()
                val fresh = list.filter { seen.add(it.id) }
                items.addAll(fresh)
                page = p
                if (fresh.isEmpty()) endReached = true
                if (p == 1 && list.isEmpty()) error = "这个分类没有内容"
            }.onFailure { e ->
                if (p == 1) { items.clear(); error = VodClient.describeFailure(e) } else endReached = true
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

    private var autoPickJob: Job? = null

    /**
     * 0.4.20：导入后自动定首页源——按源列表顺序找第一个首页真能出海报的源（HomeSourcePicker）。
     * 用户手动选过首页源（且那个源还在）就不动；找不到就保持现在的。
     */
    fun autoPickHomeSource() {
        if (manualHomeId().let { m -> m.isNotEmpty() && sources.any { it.id == m } }) return
        val list = sources.filter { it.enabled && app.repo.isRunnable(it) }
        if (list.isEmpty()) return
        autoPickJob?.cancel()
        autoPickJob = app.scope.launch {
            val picked = com.linas.zxys.data.HomeSourcePicker.pick(list) { s ->
                val items = app.repo.browse(s, "", 1).getOrNull().orEmpty()
                com.linas.zxys.data.HomeSourcePicker.sourceHasPosters(items)
            } ?: return@launch
            // 探测期间用户自己选了源 → 以用户为准
            if (manualHomeId().let { m -> m.isNotEmpty() && sources.any { it.id == m } }) return@launch
            try { app.stores.saveManualHomeVod("") } catch (_: Throwable) { } // 记下「当前是自动选的」
            if (picked.id != current?.id) {
                val fresh = sources.firstOrNull { it.id == picked.id } ?: return@launch
                selectSource(fresh, manual = false)
                app.toast("首页源已自动定为「${fresh.name}」（第一个能出海报的源）")
            }
        }
    }

    /** 用户手动定的首页源 id（"" = 没有）。0.4.20 以前没记，按 last_vod.json（旧版只在用户点源 / 点分类时写）。 */
    private fun manualHomeId(): String = try {
        app.stores.loadManualHomeVod() ?: app.stores.loadLastVod().first
    } catch (e: CancellationException) { throw e } catch (_: Throwable) { "" }

    fun loadHome() {
        val src = current ?: return
        if (homeFor == src.id && (homeItems.isNotEmpty() || homeLoading)) return
        homeFor = src.id
        if (!app.repo.isRunnable(src)) return
        app.scope.launch {
            homeLoading = true
            val r = try { app.repo.browse(src, "", 1) } catch (e: CancellationException) { throw e } catch (e: Throwable) { Result.failure(e) }
            homeLoading = false
            homeItems.clear()
            homeItems.addAll(r.getOrNull().orEmpty().distinctBy { it.sourceId + "|" + it.id }.take(30))
        }
    }
}
