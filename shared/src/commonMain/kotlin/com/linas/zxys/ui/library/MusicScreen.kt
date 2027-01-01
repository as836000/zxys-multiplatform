package com.linas.zxys.ui.library

import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowBackIosNew
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.linas.zxys.data.Episode
import com.linas.zxys.data.LIBRARY_KIND
import com.linas.zxys.data.PlayLine
import com.linas.zxys.data.VodSource
import com.linas.zxys.music.LxEngine
import com.linas.zxys.music.LxPlatforms
import com.linas.zxys.music.LxSearch
import com.linas.zxys.music.MfEngine
import com.linas.zxys.music.MusicKind
import com.linas.zxys.music.MusicStore
import com.linas.zxys.music.MusicTopList
import com.linas.zxys.music.MusicTrack
import com.linas.zxys.platform.FilePicker
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.ui.LocalApp
import com.linas.zxys.ui.Route
import com.linas.zxys.ui.home.requestFocusSafely
import com.linas.zxys.ui.kit.FocusKeys
import com.linas.zxys.ui.kit.GlassLevel
import com.linas.zxys.ui.kit.IconCircle
import com.linas.zxys.ui.kit.ZxFocusAmber
import com.linas.zxys.ui.kit.LocalZxLayout
import com.linas.zxys.ui.kit.SectionTitle
import com.linas.zxys.ui.kit.ZxBackHandler
import com.linas.zxys.ui.kit.ZxButton
import com.linas.zxys.ui.kit.ZxChip
import com.linas.zxys.ui.kit.ZxImage
import com.linas.zxys.ui.kit.ZxLazyRow
import com.linas.zxys.ui.kit.gentleWheel
import com.linas.zxys.ui.kit.liquidGlass
import com.linas.zxys.ui.kit.rememberZxFling
import com.linas.zxys.ui.kit.zxFocusable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * 资源库「音乐」：洛雪音乐 / MusicFree 一页。
 * 主页面只留搜索 + 榜单 / 推荐 + 结果；音源 / 插件管理收进右上角「＋」弹窗。
 * 洛雪搜歌走播放器内置五平台（LxSearch，脚本只管取流），平台胶囊只出已启用脚本声明支持的；
 * MF 搜歌仍走插件本身。榜单只认 MF 插件真实现的 getTopLists；洛雪源没有榜单接口、插件没榜单时，
 * 只出标明「推荐」的热门关键词 / 歌手卡（点一下自动搜索），不拿假数据冒充榜单。
 */
@Composable
fun MusicScreen(r: Route.Music) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val kind = MusicKind.of(r.kind)
    val store = remember { MusicStore(app.stores) }
    val scope = rememberCoroutineScope()
    var tick by remember { mutableStateOf(0) }
    var query by remember { mutableStateOf("") }
    var off by remember { mutableStateOf(setOf<String>()) }
    var results by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var status by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    var manageOpen by remember { mutableStateOf(false) }
    var topLists by remember { mutableStateOf<List<MusicTopList>>(emptyList()) }
    var topLoading by remember { mutableStateOf(false) }
    // 搜索代次 + 任务：新搜索取消旧的，旧结果绝不冒充新搜索（状态文案带关键词）
    var searchGen by remember { mutableStateOf(0) }
    var searchJob by remember { mutableStateOf<Job?>(null) }
    var focusFirstResult by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val searchFocus = remember { FocusRequester() }
    val resultFocus = remember { FocusRequester() }
    val plusFocus = remember { FocusRequester() }
    val isTvDevice = LocalZxLayout.current.isTvDevice
    val kb = LocalSoftwareKeyboardController.current
    val focusMgr = LocalFocusManager.current
    val density = LocalDensity.current
    val imeOpen = WindowInsets.ime.getBottom(density) > 0
    // 电视真机不清焦点（遥控焦点会被收走找不到落点），其余平台收键盘一并清焦点
    fun hideKeyboard() { if (!isTvDevice) { kb?.hide(); focusMgr.clearFocus() } }
    // 键盘开着时按返回先收键盘，不直接离开页面（管理弹窗的返回登记更晚、优先级更高，不受影响）
    ZxBackHandler(enabled = imeOpen && !isTvDevice) { hideKeyboard() }
    // 切页 / 离开页面收键盘，回来不自动弹
    DisposableEffect(Unit) { onDispose { if (!isTvDevice) kb?.hide() } }
    LaunchedEffect(Unit) { app.updatePosterBg("") }
    // 采集订阅 music 段自动跟新：进音乐页查一次（限频 6 小时，有变化弹窗确认，拉不到静默不挡页面）
    LaunchedEffect(Unit) { app.maybeCheckMusicSubscription() }
    // 电视进页初始焦点落「搜索」按钮，不落文本框（免得一进来就陷在输入框里）
    LaunchedEffect(Unit) { if (tv) { kotlinx.coroutines.delay(150); requestFocusSafely(searchFocus) } }
    // 新结果出来电视焦点落首条（只在刚搜完 / 刚打开榜单时，从播放页返回不抢）
    LaunchedEffect(results) {
        if (tv && focusFirstResult && results.isNotEmpty()) {
            focusFirstResult = false
            kotlinx.coroutines.delay(150)
            requestFocusSafely(resultFocus)
        }
    }
    // 洛雪：进页先把启用的源初始化一遍，平台胶囊才出得来（订阅新装的源靠 musicTick 重跑）
    LaunchedEffect(kind, app.musicTick) {
        if (kind == MusicKind.LX && store.lxEnabled().any { it.initState != "initialized" }) {
            runCatching { LxEngine.initializeAllEnabled(store) }
            tick++
        }
    }
    // MF 榜单探测：已启用插件挨个问 getTopLists（没实现的回空）；管理弹窗里启停 / 导入后 tick 变了重探
    LaunchedEffect(kind, tick, app.musicTick) {
        if (kind != MusicKind.MF) return@LaunchedEffect
        val plugins = store.mfEnabled()
        if (plugins.isEmpty()) { topLists = emptyList(); return@LaunchedEffect }
        topLoading = true
        try {
            topLists = coroutineScope {
                plugins.map { p ->
                    async {
                        try { MfEngine.topLists(store, p.id) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Throwable) { emptyList() }
                    }
                }.awaitAll()
            }.flatten().distinctBy { it.pluginId + "|" + it.group + "|" + it.title }
        } finally {
            topLoading = false
        }
    }
    val chips: List<Pair<String, String>> = remember(tick, app.musicTick) {
        if (kind == MusicKind.LX) store.lxAvailablePlatforms().map { it to LxPlatforms.name(it) }
        else store.mfEnabled().filter { it.hasSearch }.map { it.id to it.name }
    }
    // chips key 过 dedup：同 id 出现两次时裸 key 会撞、列表直接崩
    val hasSource = remember(tick, app.musicTick) {
        if (kind == MusicKind.LX) store.lxEnabled().isNotEmpty() else store.mfEnabled().isNotEmpty()
    }

    fun doSearch(q0: String? = null) {
        val q = (q0 ?: query).trim()
        if (q.isEmpty()) return
        hideKeyboard()
        if (q0 != null) query = q
        // 新搜索顶掉旧的：取消旧任务、清掉旧结果，状态带关键词，旧结果不冒充新搜索
        searchGen += 1
        val gen = searchGen
        searchJob?.cancel()
        searching = true
        results = emptyList()
        status = "正在搜「$q」…"
        scope.launch { runCatching { listState.scrollToItem(0) } }
        searchJob = scope.launch {
            val errors = ArrayList<String>()
            val tracks = ArrayList<MusicTrack>()
            try {
                if (kind == MusicKind.LX) {
                    // 搜歌走播放器内置五平台（脚本只管取流）；只搜已启用脚本声明支持的平台，搜到的才播得了
                    if (store.lxEnabled().isEmpty()) {
                        status = "请先点右上角 ＋ 导入并启用洛雪音源脚本"
                        return@launch
                    }
                    var available = store.lxAvailablePlatforms()
                    if (available.isEmpty()) {
                        LxEngine.initializeAllEnabled(store); tick++
                        available = store.lxAvailablePlatforms()
                    }
                    if (available.isEmpty()) {
                        status = "已启用的音源还没声明支持的平台，请到右上角 ＋ 测试一下或换个音源"
                        return@launch
                    }
                    val platforms = available.filter { it !in off }
                    if (platforms.isEmpty()) {
                        status = "平台都关了，点上面的平台胶囊打开至少一个再搜"
                        return@launch
                    }
                    coroutineScope {
                        platforms.map { p -> async { p to runCatching { LxSearch.search(p, q) } } }.awaitAll()
                    }.forEach { (p, res) ->
                        res.onSuccess { tracks += it }.onFailure {
                            if (it is CancellationException) throw it
                            errors += "${LxPlatforms.name(p)}：${(it.message ?: "").take(40)}"
                        }
                    }
                } else {
                    val enabled = store.mfEnabled()
                    if (enabled.isEmpty()) {
                        status = "请先点右上角 ＋ 导入并启用 MusicFree 插件"
                        return@launch
                    }
                    val searchable = enabled.filter { it.hasSearch }
                    if (searchable.isEmpty()) {
                        status = "已启用的插件都不支持搜索，请到右上角 ＋ 换个插件"
                        return@launch
                    }
                    val plugins = searchable.filter { it.id !in off }
                    if (plugins.isEmpty()) {
                        status = "插件都关了，点上面的胶囊打开至少一个再搜"
                        return@launch
                    }
                    coroutineScope {
                        plugins.map { p -> async { p to runCatching { MfEngine.search(store, p.id, q) } } }.awaitAll()
                    }.forEach { (p, res) ->
                        res.onSuccess { tracks += it }.onFailure {
                            if (it is CancellationException) throw it
                            errors += "${p.name}：${(it.message ?: "").take(40)}"
                        }
                    }
                }
                if (gen != searchGen) return@launch
                focusFirstResult = tracks.isNotEmpty()
                results = tracks
                status = when {
                    tracks.isEmpty() && errors.isNotEmpty() -> "搜「$q」出错：" + errors.joinToString("；")
                    tracks.isEmpty() -> "没有搜到「$q」"
                    else -> "「$q」搜到 ${tracks.size} 首，点一下播放" + (if (errors.isNotEmpty()) "（部分失败：" + errors.joinToString("；") + "）" else "")
                }
            } finally {
                if (gen == searchGen) searching = false
            }
        }
    }

    fun openTop(top: MusicTopList) {
        hideKeyboard()
        searchGen += 1
        val gen = searchGen
        searchJob?.cancel()
        searching = true
        results = emptyList()
        status = "正在打开榜单「${top.title}」…"
        scope.launch { runCatching { listState.scrollToItem(0) } }
        searchJob = scope.launch {
            try {
                val tracks = MfEngine.topListTracks(store, top)
                // 榜单卡本身没封面时，用打开后第一首有封面的歌回填卡片（回榜单列表时就有图了）
                if (top.cover.isBlank()) {
                    val firstCover = tracks.firstOrNull { it.cover.isNotBlank() }?.cover.orEmpty()
                    if (firstCover.isNotBlank()) {
                        topLists = topLists.map {
                            if (it.pluginId == top.pluginId && it.group == top.group && it.title == top.title) {
                                it.copy(cover = firstCover)
                            } else it
                        }
                    }
                }
                if (gen != searchGen) return@launch
                focusFirstResult = tracks.isNotEmpty()
                results = tracks
                status = if (tracks.isEmpty()) "榜单「${top.title}」没有返回歌曲" else "榜单「${top.title}」共 ${tracks.size} 首，点一下播放"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (gen == searchGen) status = "打开榜单失败：" + (e.message ?: "").take(80)
            } finally {
                if (gen == searchGen) searching = false
            }
        }
    }

    fun play(idx: Int) {
        val list = results
        if (idx !in list.indices) return
        val eps = list.map { Episode("${it.title} - ${it.artist}", LazyPlay.musicUrl(it)) }
        val src = VodSource(id = "music:" + kind.id, name = kind.label, api = "music:" + kind.id, kind = LIBRARY_KIND)
        app.push(
            Route.Player(
                com.linas.zxys.ui.player.VodArgs(
                    title = list[idx].title, pic = list[idx].cover, src = src, vodId = "music",
                    lines = listOf(PlayLine(kind.label, eps)), lineIndex = 0, episodes = eps, index = idx, resumeMs = 0L,
                )
            )
        )
    }

    val pad = if (tv) 96.dp else 16.dp
    Column(
        Modifier.fillMaxSize().imePadding()
            // 点空白收键盘（只处理触摸、不进焦点链，电视遥控不受影响；子控件的点击会被它们自己消费）
            .pointerInput(Unit) { detectTapGestures { hideKeyboard() } }
            .padding(top = if (tv) 48.dp else 0.dp)
    ) {
        Row(Modifier.fillMaxWidth().padding(start = pad, end = pad, top = 12.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            if (!isTvDevice) { IconCircle(Icons.Outlined.ArrowBackIosNew, { app.pop() }, size = if (tv) 60.dp else 44.dp); Spacer(Modifier.width(12.dp)) }
            Column(Modifier.weight(1f)) {
                Text(kind.label, color = c.text, fontSize = if (tv) 30.sp else 20.sp, fontWeight = FontWeight.Black)
                Text(
                    if (kind == MusicKind.LX) "搜歌、点推荐卡听歌；音源管理在右上角 ＋"
                    else "搜歌、看榜单、点推荐卡听歌；插件管理在右上角 ＋",
                    color = c.text3, fontSize = if (tv) 15.sp else 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(12.dp))
            IconCircle(Icons.Outlined.Add, { hideKeyboard(); manageOpen = true }, size = if (tv) 60.dp else 44.dp, focusRequester = plusFocus)
        }
        LazyColumn(
            Modifier.fillMaxSize().gentleWheel(listState), state = listState, flingBehavior = rememberZxFling(),
            contentPadding = PaddingValues(start = pad, end = pad, bottom = if (tv) 60.dp else 120.dp),
            verticalArrangement = Arrangement.spacedBy(if (tv) 14.dp else 10.dp),
        ) {
            item(key = "search") {
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    LibField("歌名 / 歌手", query, { query = it }, Modifier.weight(1f))
                    ZxButton(
                        if (searching) "搜索中…" else "搜索", Icons.Outlined.Search, primary = true,
                        onClick = { doSearch() }, modifier = Modifier.padding(bottom = 5.dp), focusRequester = searchFocus,
                    )
                }
            }
            if (chips.isNotEmpty()) item(key = "chips") {
                ZxLazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    val (chipList, chipKeys) = FocusKeys.snapshot(chips) { it.first }
                    itemsIndexed(chipList, key = { i, _ -> chipKeys[i] }) { _, (k, n) ->
                        ZxChip(n, k !in off, { hideKeyboard(); off = if (k in off) off - k else off + k }, check = true)
                    }
                }
            }
            if (status.isNotEmpty()) item(key = "status") { Text(status, color = c.text2, fontSize = if (tv) 16.sp else 12.sp) }

            if (results.isNotEmpty()) {
                item(key = "back-rec") {
                    ZxChip("← 榜单 / 推荐", false, {
                        hideKeyboard(); results = emptyList(); status = ""
                        if (tv) scope.launch { kotlinx.coroutines.delay(150); requestFocusSafely(searchFocus) }
                    })
                }
                itemsIndexed(results, key = { i, t -> "r$i:${t.source}:${t.title}" }) { i, t ->
                    TrackRow(t, onClick = { hideKeyboard(); play(i) }, focusRequester = if (i == 0) resultFocus else null)
                }
            } else if (!searching) {
                if (!hasSource) item(key = "no-source") {
                    val shape = RoundedCornerShape(if (tv) 18.dp else 14.dp)
                    Column(
                        Modifier.fillMaxWidth().zxFocusable(shape, { hideKeyboard(); manageOpen = true }, 1.02f, null, glow = false)
                            .liquidGlass(shape, GlassLevel.Regular)
                            .padding(horizontal = if (tv) 22.dp else 16.dp, vertical = if (tv) 18.dp else 14.dp)
                    ) {
                        Text(
                            if (kind == MusicKind.LX) "还没有洛雪音源" else "还没有 MusicFree 插件",
                            color = c.text, fontSize = if (tv) 20.sp else 16.sp, fontWeight = FontWeight.Bold,
                        )
                        Text(
                            if (kind == MusicKind.LX) "点这里或右上角 ＋，导入 LX Music 自定义源脚本（.js 链接）后就能搜歌听歌。"
                            else "点这里或右上角 ＋，导入插件（.js 链接或订阅 JSON）后就能搜歌、看榜单。",
                            color = c.text3, fontSize = if (tv) 15.sp else 12.sp, modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }
                if (kind == MusicKind.MF && (topLoading || topLists.isNotEmpty())) {
                    item(key = "top-title") {
                        SectionTitle("榜单", if (topLoading) "正在问已启用插件…" else "来自已启用插件，点一张榜看歌")
                    }
                    if (topLists.isNotEmpty()) item(key = "top-row") {
                        ZxLazyRow(horizontalArrangement = Arrangement.spacedBy(if (tv) 16.dp else 10.dp)) {
                            itemsIndexed(topLists, key = { i, t -> "top$i:${t.pluginId}:${t.group}:${t.title}" }) { _, top ->
                                TopListCard(top, onClick = { openTop(top) })
                            }
                        }
                    }
                }
                item(key = "rec-title") {
                    SectionTitle(
                        "推荐",
                        when {
                            kind == MusicKind.LX -> "洛雪音源没有榜单接口，点卡自动搜索"
                            topLists.isNotEmpty() -> "点卡自动搜索"
                            topLoading -> "点卡自动搜索"
                            hasSource -> "已启用插件没有榜单，点卡自动搜索"
                            else -> "导入音源后点卡自动搜索"
                        },
                    )
                }
                item(key = "rec-row") {
                    ZxLazyRow(horizontalArrangement = Arrangement.spacedBy(if (tv) 16.dp else 10.dp)) {
                        itemsIndexed(RECOMMENDS, key = { _, r -> "rec:" + r.first }) { _, (title, sub, q) ->
                            RecommendCard(title, sub, onClick = { doSearch(q) })
                        }
                    }
                }
            }
        }
    }
    if (manageOpen) {
        MusicManageSheet(kind, store, onClose = { manageOpen = false }, onChanged = { tick++; app.importTick++ })
    }
}

/** 推荐卡（标明是推荐、不是榜单）：热门关键词 + 歌手，点一下自动搜索。 */
private val RECOMMENDS = listOf(
    Triple("热门歌曲", "推荐搜索", "热门歌曲"),
    Triple("经典老歌", "推荐搜索", "经典老歌"),
    Triple("周杰伦", "歌手推荐", "周杰伦"),
    Triple("林俊杰", "歌手推荐", "林俊杰"),
    Triple("邓紫棋", "歌手推荐", "邓紫棋"),
    Triple("陈奕迅", "歌手推荐", "陈奕迅"),
    Triple("薛之谦", "歌手推荐", "薛之谦"),
    Triple("李荣浩", "歌手推荐", "李荣浩"),
    Triple("毛不易", "歌手推荐", "毛不易"),
    Triple("王菲", "歌手推荐", "王菲"),
)

@Composable
private fun RecommendCard(title: String, sub: String, onClick: () -> Unit) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val shape = RoundedCornerShape(if (tv) 20.dp else 16.dp)
    Column(
        Modifier.width(if (tv) 220.dp else 150.dp)
            .zxFocusable(shape, onClick, 1.04f, null, glow = false)
            .liquidGlass(shape, GlassLevel.Regular)
            .padding(horizontal = if (tv) 20.dp else 14.dp, vertical = if (tv) 20.dp else 14.dp)
    ) {
        Icon(Icons.Outlined.MusicNote, null, tint = c.accent2, modifier = Modifier.size(if (tv) 34.dp else 26.dp))
        Spacer(Modifier.height(if (tv) 14.dp else 10.dp))
        Text(title, color = c.text, fontSize = if (tv) 23.sp else 17.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(sub, color = c.text3, fontSize = if (tv) 15.sp else 12.sp, modifier = Modifier.padding(top = 4.dp))
    }
}

@Composable
private fun TopListCard(top: MusicTopList, onClick: () -> Unit) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val shape = RoundedCornerShape(if (tv) 20.dp else 16.dp)
    Column(
        Modifier.width(if (tv) 240.dp else 160.dp)
            .zxFocusable(shape, onClick, 1.04f, null, glow = false)
            .liquidGlass(shape, GlassLevel.Regular)
            .padding(if (tv) 16.dp else 12.dp)
    ) {
        Box(Modifier.fillMaxWidth().height(if (tv) 150.dp else 100.dp).clip(RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) {
            if (top.cover.isNotBlank()) {
                ZxImage(top.cover, Modifier.fillMaxSize(), placeholderText = top.title)
            } else {
                // 无封面占位：同 ZxImage 的渐变底 + 榜名大字（打开榜单后会用第一首封面回填）
                Box(
                    Modifier.fillMaxSize().background(
                        Brush.linearGradient(listOf(Color(0xFF2A2418), Color(0xFF111217)))
                    ),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(horizontal = 12.dp)) {
                        Icon(Icons.Outlined.MusicNote, null, tint = c.accent.copy(alpha = 0.55f), modifier = Modifier.size(if (tv) 34.dp else 26.dp))
                        Text(
                            top.title, color = c.accent.copy(alpha = 0.85f),
                            fontSize = if (tv) 26.sp else 19.sp, fontWeight = FontWeight.Black,
                            maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(top.title, color = c.text, fontSize = if (tv) 21.sp else 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(
            listOfNotNull(top.pluginName, top.group.takeIf { it.isNotBlank() }).joinToString(" · "),
            color = c.text3, fontSize = if (tv) 14.sp else 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

@Composable
private fun TrackRow(t: MusicTrack, onClick: () -> Unit, focusRequester: FocusRequester? = null) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val shape = RoundedCornerShape(if (tv) 16.dp else 12.dp)
    Row(
        Modifier.fillMaxWidth().zxFocusable(shape, onClick, 1.02f, focusRequester, glow = false).liquidGlass(shape, GlassLevel.Regular)
            .padding(horizontal = if (tv) 20.dp else 12.dp, vertical = if (tv) 12.dp else 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val coverSize = if (tv) 56.dp else 44.dp
        Box(Modifier.size(coverSize).clip(RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) {
            if (t.cover.isNotBlank()) ZxImage(t.cover, Modifier.fillMaxSize(), placeholderText = t.title)
            else Icon(Icons.Outlined.MusicNote, null, tint = c.text3, modifier = Modifier.size(if (tv) 28.dp else 22.dp))
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(t.title, color = c.text, fontSize = if (tv) 19.sp else 14.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${t.artist}  [${t.sourceName}]" + (if (t.album.isNotEmpty()) " · ${t.album}" else ""), color = c.text3, fontSize = if (tv) 14.sp else 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (t.durationText.isNotEmpty()) Text(t.durationText, color = c.text3, fontSize = if (tv) 15.sp else 12.sp)
    }
}

/** 右上角 ＋ 打开的管理弹窗：链接导入、启用 / 停用、测试、删除（原摊在主页下半截的内容）。 */
@Composable
private fun MusicManageSheet(kind: MusicKind, store: MusicStore, onClose: () -> Unit, onChanged: () -> Unit) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val scope = rememberCoroutineScope()
    var tick by remember { mutableStateOf(0) }
    var importText by remember { mutableStateOf("") }
    var importing by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf("") }
    var testMsg by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var confirmDel by remember { mutableStateOf("") }
    val firstFocus = remember { FocusRequester() }
    val isTvDevice = LocalZxLayout.current.isTvDevice
    val kb = LocalSoftwareKeyboardController.current
    val focusMgr = LocalFocusManager.current
    fun hideKeyboard() { if (!isTvDevice) { kb?.hide(); focusMgr.clearFocus() } }
    ZxBackHandler { onClose() }
    LaunchedEffect(Unit) { if (tv) { kotlinx.coroutines.delay(150); requestFocusSafely(firstFocus) } }

    fun changed() { tick++; onChanged() }

    fun doImport() {
        val t = importText.trim()
        if (t.isEmpty() || importing) return
        hideKeyboard()
        importing = true
        msg = "正在导入…"
        scope.launch {
            try {
                msg = if (kind == MusicKind.LX) {
                    val s = if (t.startsWith("http://") || t.startsWith("https://")) LxEngine.importFromUrl(store, t) else LxEngine.importScript(store, t)
                    val init = runCatching { LxEngine.initialize(store, s.id) }
                    "已导入「${s.name}」" + init.fold({ "，支持：" + it.keys.joinToString("、") { p -> LxPlatforms.name(p) }.ifEmpty { "（未声明平台）" } }, { "，但初始化失败：" + (it.message ?: "").take(60) })
                } else {
                    if (t.startsWith("http://") || t.startsWith("https://")) MfEngine.importAuto(store, t).joinToString("；")
                    else MfEngine.importSubscriptionText(store, t)?.joinToString("；")
                        ?: MfEngine.importPlugin(store, t).let { "${it.name}：已安装 v${it.version}" }
                }
                importText = ""
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                msg = "导入失败：" + (e.message ?: "").take(120)
            } finally {
                importing = false
                changed()
            }
        }
    }

    // 本地文件导入（老版方法）：多选逐个导，哪个坏了只记那一行、不中断其余；导完初始化（洛雪）并刷新列表。
    fun doImportFromFiles() {
        if (importing) return
        hideKeyboard()
        val picker = FilePicker.pickScriptFiles
        if (picker == null) {
            msg = "此平台暂不支持从文件导入，请粘贴链接或脚本"
            return
        }
        importing = true
        msg = "正在打开文件选择器…"
        scope.launch {
            try {
                val files = picker()
                if (files.isNullOrEmpty()) {
                    msg = ""
                    return@launch
                }
                msg = "正在导入 ${files.size} 个文件…"
                var ok = 0
                val lines = ArrayList<String>()
                val failed = ArrayList<String>()
                for (f in files) {
                    val name = f.name.ifBlank { "未命名文件" }
                    val ext = name.substringAfterLast('.', "").lowercase()
                    if (f.error.isNotEmpty()) {
                        failed += "$name：${f.error}"
                        continue
                    }
                    if (f.text.isBlank()) {
                        failed += "$name：读不出来（内容为空）"
                        continue
                    }
                    try {
                        if (kind == MusicKind.LX) {
                            if (ext != "js") {
                                failed += "$name：跳过，洛雪只认 .js 文件"
                                continue
                            }
                            val s = LxEngine.importScript(store, f.text, name)
                            try {
                                val sup = LxEngine.initialize(store, s.id)
                                ok++
                                lines += "${s.name}：已导入，支持：" +
                                    sup.keys.joinToString("、") { p -> LxPlatforms.name(p) }.ifEmpty { "（未声明平台）" }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                failed += "$name（${s.name}）：已导入但初始化失败：${(e.message ?: "").take(60)}"
                            }
                        } else {
                            when (ext) {
                                "js" -> {
                                    val m = MfEngine.importPlugin(store, f.text)
                                    ok++
                                    lines += "${m.name}：已安装 v${m.version}（$name）"
                                }
                                "json" -> {
                                    val results = MfEngine.importSubscriptionText(store, f.text)
                                        ?: throw IllegalArgumentException("不是订阅 JSON（要含 plugins 数组或插件数组）")
                                    for (line in results) {
                                        if (line.contains("：已安装 v")) {
                                            ok++
                                            lines += line
                                        } else {
                                            failed += "$name → $line"
                                        }
                                    }
                                }
                                else -> failed += "$name：跳过，MusicFree 只认 .js / .json 文件"
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        failed += "$name：导入失败，${(e.message ?: "").take(80)}"
                    }
                }
                msg = buildString {
                    if (ok == 0) append("都没导进来")
                    else append("导进来 $ok 个")
                    if (failed.isNotEmpty()) append("，失败 ${failed.size} 个")
                    for (line in lines) append("\n").append(line)
                    for (line in failed) append("\n").append(line)
                }
                changed()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                msg = "从文件导入失败：" + (e.message ?: "").take(120)
            } finally {
                importing = false
            }
        }
    }

    com.linas.zxys.ui.cast.SheetFrame(onClose, widthTv = 0.72f) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    if (kind == MusicKind.LX) "管理音源" else "管理插件",
                    color = c.text, fontSize = if (tv) 30.sp else 20.sp, fontWeight = FontWeight.Black,
                )
                Text(
                    if (kind == MusicKind.LX) "洛雪音乐自定义源（.js）：链接 / 文件导入；启用、测试、删除"
                    else "MusicFree 插件（.js / 订阅 JSON）：链接 / 文件导入；启用、测试、删除",
                    color = c.text3, fontSize = if (tv) 15.sp else 12.sp, modifier = Modifier.padding(top = 6.dp),
                )
            }
            IconCircle(Icons.Outlined.Close, onClose, size = if (tv) 56.dp else 44.dp)
        }
        Spacer(Modifier.height(if (tv) 20.dp else 14.dp))
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            // 多行粘贴框：整段脚本 / 订阅 JSON 直接粘进来（单行框粘长脚本看不见也改不了）
            PasteField(
                if (kind == MusicKind.LX) "脚本链接（https://…/xxx.js）或粘贴整段脚本" else "插件 / 订阅链接（.js 或 JSON）或粘贴整段脚本",
                importText, { importText = it }, Modifier.weight(1f), focusRequester = firstFocus,
            )
            ZxButton(if (importing) "导入中…" else "导入", Icons.Outlined.Add, primary = true, onClick = { doImport() }, modifier = Modifier.padding(bottom = 5.dp))
        }
        Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ZxButton(
                if (importing) "导入中…" else if (kind == MusicKind.LX) "从文件导入（.js，可多选）" else "从文件导入（.js / .json，可多选）",
                Icons.Outlined.Add, primary = false, onClick = { doImportFromFiles() },
            )
            Text(
                if (kind == MusicKind.LX) "一次可多选，只认 .js，其他的跳过"
                else ".js 当插件、.json 当订阅逐条导入，单条失败不中断其余",
                color = c.text3, fontSize = if (tv) 15.sp else 12.sp,
            )
        }
        if (msg.isNotEmpty()) Text(msg, color = c.text2, fontSize = if (tv) 16.sp else 12.sp, modifier = Modifier.padding(top = 10.dp))
        Spacer(Modifier.height(if (tv) 20.dp else 14.dp))
        if (kind == MusicKind.LX) {
            val list = store.lxAll().let { l -> if (tick >= 0) l else l }
            if (list.isEmpty()) Text("还没有洛雪音源。导入 LX Music 自定义源脚本（.js 链接或文件）。", color = c.text3, fontSize = if (tv) 15.sp else 12.sp)
            list.forEach { s ->
                SourceRow(
                    title = s.name + (if (s.version.isNotEmpty()) " v${s.version}" else ""),
                    sub = (if (s.enabled) s.stateLabel else "已停用") + " · " + s.platformsSummary + (testMsg[s.id]?.let { " · $it" } ?: ""),
                    enabled = s.enabled,
                    deleting = confirmDel == s.id,
                    onToggle = {
                        store.lxUpdate(s.id) { it.copy(enabled = !it.enabled, initState = if (!it.enabled) "uninitialized" else it.initState) }
                        if (s.enabled) LxEngine.unload(s.id)
                        changed()
                    },
                    onTest = {
                        testMsg = testMsg + (s.id to "测试中…")
                        scope.launch { val m = LxEngine.test(store, s); testMsg = testMsg + (s.id to m); changed() }
                    },
                    onDelete = {
                        if (confirmDel != s.id) confirmDel = s.id
                        else { LxEngine.unload(s.id); store.lxDelete(s.id); confirmDel = ""; changed() }
                    },
                )
                Spacer(Modifier.height(if (tv) 14.dp else 10.dp))
            }
        } else {
            val list = store.mfAll().let { l -> if (tick >= 0) l else l }
            if (list.isEmpty()) Text("还没有 MusicFree 插件。导入插件（.js / 订阅 JSON 链接或文件）。", color = c.text3, fontSize = if (tv) 15.sp else 12.sp)
            list.forEach { p ->
                SourceRow(
                    title = p.name + " v${p.version}",
                    sub = (if (p.enabled) "已启用" else "已停用") + (if (!p.hasSearch) " · 不支持搜索" else "") + (if (p.author.isNotEmpty()) " · ${p.author}" else "") +
                        (testMsg[p.id]?.let { " · $it" } ?: ""),
                    enabled = p.enabled,
                    deleting = confirmDel == p.id,
                    onToggle = { store.mfUpdate(p.id) { it.copy(enabled = !it.enabled) }; MfEngine.unload(p.id); changed() },
                    onTest = {
                        testMsg = testMsg + (p.id to "测试中…")
                        scope.launch { testMsg = testMsg + (p.id to MfEngine.test(store, p.id)) }
                    },
                    onDelete = {
                        if (confirmDel != p.id) confirmDel = p.id
                        else { MfEngine.unload(p.id); store.mfDelete(p.id); confirmDel = ""; changed() }
                    },
                )
                Spacer(Modifier.height(if (tv) 14.dp else 10.dp))
            }
        }
    }
}

/**
 * 多行粘贴框（管理弹窗导入用）：链接一行、整段脚本多行都能粘，长文本靠 BasicTextField 自带滚动。
 * 不再外套同向 verticalScroll：同向滚动嵌套会抢手势、测量互相打架。
 * 电视规矩同 LibField：焦点经过不弹输入法，按 OK 才弹；上下键移焦点不陷在框里。
 */
@Composable
private fun PasteField(
    label: String, value: String, onChange: (String) -> Unit,
    modifier: Modifier = Modifier, focusRequester: FocusRequester? = null,
) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val remote = LocalZxLayout.current.isTvDevice
    val kb = LocalSoftwareKeyboardController.current
    val fm = LocalFocusManager.current
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(14.dp)
    Column(modifier.padding(vertical = 5.dp)) {
        Text(label, color = c.text3, fontSize = if (tv) 15.sp else 12.sp, modifier = Modifier.padding(start = 4.dp, bottom = 4.dp))
        Box(
            Modifier.fillMaxWidth()
                .liquidGlass(shape, GlassLevel.Regular)
                .then(if (focused) Modifier.border(3.dp, ZxFocusAmber, shape) else Modifier)
                .padding(horizontal = 14.dp, vertical = if (tv) 14.dp else 11.dp)
        ) {
            if (value.isEmpty()) {
                Text(
                    "粘贴链接或整段脚本…", color = c.text3,
                    fontSize = if (tv) 17.sp else 13.sp, maxLines = 1,
                )
            }
            BasicTextField(
                value, onChange, singleLine = false,
                textStyle = TextStyle(
                    color = c.text, fontSize = if (tv) 17.sp else 13.sp,
                    fontFamily = androidx.compose.material3.LocalTextStyle.current.fontFamily,
                ),
                cursorBrush = SolidColor(c.accent),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Text,
                    imeAction = ImeAction.Default,
                    showKeyboardOnFocus = !remote,
                    autoCorrectEnabled = false,
                ),
                keyboardActions = KeyboardActions(),
                modifier = Modifier
                    .onPreviewKeyEvent {
                        when {
                            tv && it.type == KeyEventType.KeyDown && it.key == Key.DirectionDown -> fm.moveFocus(FocusDirection.Down)
                            tv && it.type == KeyEventType.KeyDown && it.key == Key.DirectionUp -> fm.moveFocus(FocusDirection.Up)
                            remote && (it.key == Key.DirectionCenter || it.key == Key.Enter || it.key == Key.NumPadEnter) -> {
                                if (it.type == KeyEventType.KeyUp) kb?.show()
                                true
                            }
                            else -> false
                        }
                    }
                    .fillMaxWidth()
                    .heightIn(min = if (tv) 96.dp else 72.dp, max = if (tv) 240.dp else 180.dp)
                    .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
                    .onFocusChanged { focused = it.isFocused },
            )
        }
    }
}

@Composable
private fun SourceRow(title: String, sub: String, enabled: Boolean, deleting: Boolean, onToggle: () -> Unit, onTest: () -> Unit, onDelete: () -> Unit) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val shape = RoundedCornerShape(if (tv) 18.dp else 14.dp)
    Column(Modifier.fillMaxWidth().clip(shape).liquidGlass(shape, GlassLevel.Regular).padding(horizontal = if (tv) 20.dp else 14.dp, vertical = if (tv) 14.dp else 10.dp)) {
        Text(title, color = if (enabled) c.text else c.text3, fontSize = if (tv) 19.sp else 15.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(sub, color = c.text3, fontSize = if (tv) 14.sp else 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 3.dp))
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ZxChip(if (enabled) "已启用" else "已停用", enabled, onToggle, check = true)
            ZxChip("测试", false, onTest)
            ZxChip(if (deleting) "再按一次删除" else "删除", false, onDelete)
        }
    }
}
