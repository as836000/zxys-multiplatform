package com.linas.zxys.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.linas.zxys.data.VodItem
import com.linas.zxys.data.stripSourceDomainPrefix
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.ui.HomeTab
import com.linas.zxys.ui.LocalApp
import com.linas.zxys.ui.Route
import com.linas.zxys.ui.kit.*
import kotlinx.coroutines.delay

/**
 * 首页背景图选图：优先挑带真高清横版大图（backdrop 字段）的那条，没有的片跳过看下一条；
 * 全都没有才退回第一条的海报（hdChain 升级版在前）。
 */
private fun homeBackdrop(hot: List<VodItem>): String =
    hot.firstOrNull { it.backdrop.isNotBlank() }?.backdrop
        ?: hot.firstOrNull()?.let { com.linas.zxys.data.PosterUrl.hdChain(it.pic) }
        ?: ""

/** 12.49：点海报不直接进当前源详情（源一坏就全坏）——带片名去聚合搜索，各源版本列出来再挑。 */
fun openBySearch(app: com.linas.zxys.ui.AppModel, item: VodItem) {
    if (item.name.isNotBlank()) app.push(Route.Search(prefill = item.name, origin = item))
}

/**
 * 0.4.32（用户：首页选片老要再确认一下才进）：点海报 / 遥控 OK 一次直接进这部片的详情（海报所在的源），
 * 不再先停在聚合搜索结果页让人再按一次。12.49 的顾虑（源一坏就全坏）保留兜底：
 * 详情页后台照样聚合搜同名片填「换源」/ 播放兜底（[Route.Detail.fromPoster]），这个源打不开这部就自动换成聚合搜索页。
 * 找不到海报所在的源 / 本端跑不了 → 仍走聚合搜索。
 */
fun openVod(app: com.linas.zxys.ui.AppModel, item: VodItem) {
    if (item.name.isBlank() && item.id.isBlank()) return
    val src = (app.vod.current?.takeIf { it.id == item.sourceId } ?: posterSource(item, app.vod.sources))?.takeIf { app.repo.isRunnable(it) }
    if (src == null || item.id.isBlank()) openBySearch(app, item)
    else app.push(Route.Detail(src, item, fromPoster = true))
}

/** 海报所在的源（首页 / 影视页的条目都带 sourceId / sourceName）。 */
fun posterSource(item: VodItem, sources: List<com.linas.zxys.data.VodSource>): com.linas.zxys.data.VodSource? =
    com.linas.zxys.data.SearchFilter.findSourceFor(item, sources)

/**
 * 首页空状态分诊（纯文案选择）：真没源才说「还没有片源」；
 * 有源但热门拉失败/拉空说加载失败并给重试，不误报没片源。
 * 返回 (标题, 说明, 是否给重试钮)；给导入钮时重试为 false。
 */
internal fun homeEmptyState(hasUsableSource: Boolean, homeError: String, noSourceHint: String?): Triple<String, String, Boolean> = when {
    !hasUsableSource -> Triple("还没有片源", noSourceHint ?: "先导入一份配置（点播源 / 直播订阅）", false)
    homeError.isNotBlank() -> Triple("热门加载失败", homeError, true)
    else -> Triple("暂时没有热门内容", "换个源或稍后再试", true)
}

/* =============================== TV 首页 =============================== */

@Composable
fun TvHome() {
    val app = LocalApp.current
    val hot = app.vod.homeItems
    val firstFocus = remember { FocusRequester() }
    // 0.4.32：遥控最后停的卡（"hot:下标"），存在页面可保存状态里——从详情返回首页焦点落回这张卡
    var lastFocus by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }

    if (hot.isEmpty()) {
        Box(Modifier.fillMaxSize()) {
            Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                if (app.vod.homeLoading) Loading(text = "正在加载首页…")
                else {
                    val (title, detail, retry) = homeEmptyState(
                        hasUsableSource = app.vod.noSourceHint() == null,
                        homeError = app.vod.homeError,
                        noSourceHint = app.vod.noSourceHint(),
                    )
                    EmptyHint(title, detail = detail)
                    if (retry) ZxButton("重试", onClick = { app.vod.retryHome() }, focusRequester = firstFocus)
                    else ZxButton("导入配置", onClick = { app.openImport() }, focusRequester = firstFocus)
                    LaunchedEffect(Unit) { delay(150); runCatching { firstFocus.requestFocus() } }
                }
            }
        }
        return
    }
    // 大图海报作背景铺底保留，暗罩保证导航和推荐可读；导航与热门压在大图上
    val c = ZxTheme.colors
    val bgPic = homeBackdrop(hot)
    // Lin 2026-12-18：海报半透明全屏背景（App 根部铺），焦点卡换图；这里只留暗罩（收淡，背景光晕不抢戏）
    LaunchedEffect(bgPic) { app.updatePosterBg(bgPic) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(0f to c.veil.copy(alpha = c.veil.alpha * 0.82f), 0.30f to c.veil.copy(alpha = c.veil.alpha * 0.82f), 0.52f to c.veil.copy(alpha = c.veil.alpha * 0.26f), 0.72f to Color.Transparent, 1f to Color.Transparent)))
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to c.veil.copy(alpha = c.veil.alpha * 0.28f), 0.14f to Color.Transparent, 0.55f to Color.Transparent, 0.85f to c.veil.copy(alpha = c.veil.alpha * 0.62f), 1f to c.veil)))
        // 热门行适度下推给大图留展示（约屏高 25%，矮屏至少 150dp、高屏封顶 300dp），不再空掉上半屏
        val topPad = (maxHeight * 0.25f).coerceIn(150.dp, 300.dp)
        TvHomeRows(hot, firstFocus, lastFocus, { lastFocus = it }, Modifier.fillMaxSize().padding(top = topPad))
    }
    var focusAsked by remember { mutableStateOf(false) }
    LaunchedEffect(hot.isNotEmpty()) {
        if (!focusAsked && hot.isNotEmpty()) {
            focusAsked = true
            delay(150)
            if (TopNavFocus.holding) return@LaunchedEffect // 0.4.33：从顶部导航切回首页，焦点留在导航上
            if (!requestFocusSafely(firstFocus)) { delay(200); if (!requestFocusSafely(firstFocus)) { lastFocus = ""; delay(120); requestFocusSafely(firstFocus) } }
        }
    }
}

/** 0.4.32：要焦点，节点没挂上不抛（同 fix16 requestFocusAfterLayout），返回是否要到了。 */
internal fun requestFocusSafely(fr: FocusRequester): Boolean = runCatching { fr.requestFocus() }.isSuccess

/**
 * 0.4.32：首页遥控落点（纯函数，单测锁住）：存的 "hot:i" 还在范围内就落那张，否则落热门第一张；都空返回 null。
 * [favSize] 收藏已删、恒传 0，仅为兼容既有单测签名保留。
 */
fun homeFocusTarget(saved: String, hotSize: Int, favSize: Int): Pair<String, Int>? {
    val row = saved.substringBefore(':', "")
    val idx = saved.substringAfter(':', "").toIntOrNull() ?: -1
    if (row == "hot" && idx in 0 until hotSize) return "hot" to idx
    if (row == "fav" && idx in 0 until favSize) return "fav" to idx
    return when {
        hotSize > 0 -> "hot" to 0
        favSize > 0 -> "fav" to 0
        else -> null
    }
}

/** TV 首页热门行。纵向一次对齐一整行；横向行看得见就不滚、要滚就留边。 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun TvHomeRows(
    hot: List<VodItem>,
    firstFocus: FocusRequester,
    lastFocus: String,
    onFocusKey: (String) -> Unit,
    modifier: Modifier,
) {
    val app = LocalApp.current
    val target = homeFocusTarget(lastFocus, hot.size, 0)
    val layout = LocalZxLayout.current
    val list = androidx.compose.foundation.lazy.rememberLazyListState()
    val rowSpec = rememberZxBringIntoView(120.dp)
    val colSpec = rememberZxBringIntoView(60.dp, pinTop = true)
    // 列表 key 不带下标：源+片 id（重复 id 补序号），刷新插片焦点不串
    val hotKeys = remember(hot.size, hot.firstOrNull()?.id, hot.lastOrNull()?.id) { FocusKeys.dedup(hot.map { it.sourceId + ":" + it.id }) }
    @Composable
    fun Section(title: String, sub: String = "", content: @Composable () -> Unit) {
        Column {
            SectionTitle(title, sub, Modifier.padding(start = 96.dp, bottom = 6.dp))
            CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides rowSpec) { content() }
        }
    }
    val rowPad = PaddingValues(horizontal = 96.dp, vertical = 26.dp)
    CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides colSpec) {
        LazyColumn(
            modifier.gentleWheel(list),
            state = list,
            flingBehavior = rememberZxFling(),
            contentPadding = PaddingValues(bottom = 60.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item("hot") {
                Section("热门推荐", stripSourceDomainPrefix(app.vod.current?.name.orEmpty())) {
                    ZxLazyRow(contentPadding = rowPad, horizontalArrangement = Arrangement.spacedBy(30.dp)) {
                        items(hot.size, key = { hotKeys[it] }) { i ->
                            val it = hot[i]
                            PosterCard(
                                it.name, listOf(it.typeName, it.year).filter { s -> s.isNotBlank() }.joinToString(" · "),
                                it.pic, it.remarks, 208.dp,
                                onClick = { openVod(app, it) },
                                focusRequester = if (target == ("hot" to i)) firstFocus else null,
                                onFocus = { onFocusKey("hot:$i"); app.updatePosterBg(it.backdrop.ifBlank { com.linas.zxys.data.PosterUrl.hdChain(it.pic) }) },
                            )
                        }
                    }
                }
            }
            if (layout.isTvDevice) item("hint") {
                Row(Modifier.fillMaxWidth().padding(end = 96.dp, top = 8.dp), horizontalArrangement = Arrangement.End) {
                    Row(horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                        KeyHint("OK", "播放")
                        KeyHint("←→", "浏览")
                    }
                }
            }
        }
    }
}

/* =============================== 手机首页 =============================== */

@Composable
fun PhoneHome() {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val hot = app.vod.homeItems
    val list = androidx.compose.foundation.lazy.rememberLazyListState()
    // 「热门推荐」列数按宽度（手机 3 列；大屏按每列约 ≥120dp 加列）
    val density = androidx.compose.ui.platform.LocalDensity.current
    var hotCols by remember { mutableStateOf(3) }
    val bgPic = homeBackdrop(hot)
    LaunchedEffect(bgPic) { app.updatePosterBg(bgPic) }
    val bottomInset = LocalBottomBarInset.current
    // 分类 / 热门行 key 过 dedup（typeId、行首片重复都不能撞 key）；提到 LazyColumn 外算，DSL 里不能 remember
    val catTypes = remember(app.vod.types) { app.vod.types.filter { (id, _) -> (id.toIntOrNull() ?: 0) < 10000 }.take(12) }
    val catKeys = remember(catTypes) { FocusKeys.dedup(catTypes.map { "cat:" + it.first }) }
    val rows = remember(hot, hotCols) { hot.chunked(hotCols) }
    val rowKeys = remember(rows) { FocusKeys.dedup(rows.map { row -> "hotrow:" + (row.firstOrNull()?.let { it.sourceId + ":" + it.id } ?: "empty") }) }
    Box(Modifier.fillMaxSize()) {
        // 背景渐变收口：上淡下实、到热门区完全收进页面底色，不留一条硬边
        Box(Modifier.fillMaxWidth().height(360.dp).background(Brush.verticalGradient(0f to c.veil.copy(alpha = c.veil.alpha * 0.22f), 0.38f to Color.Transparent, 0.72f to c.veil.copy(alpha = c.veil.alpha * 0.48f), 1f to c.veil)))
        LazyColumn(
            Modifier.fillMaxSize().gentleWheel(list)
                .onSizeChanged { sz -> hotCols = (with(density) { sz.width.toDp() }.value - 32f).let { w -> ((w + 12f) / 132f).toInt().coerceIn(3, 8) } },
            state = list, flingBehavior = rememberZxFling(),
            contentPadding = PaddingValues(bottom = bottomInset + 18.dp)
        ) {
            item("header") { PhoneHeader() }
            item("types") {
                // 分类行只出真分类，年份 type_id(≥10000) 不混进来（年份在影视页单独一行）
                ZxLazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 6.dp)) {
                    item {
                        // 「推荐」是当前分区：选中态胶囊，和分类胶囊同形同高，不再是光秃秃一行字
                        ZxChip("推荐", true, { })
                    }
                    items(catTypes.size, key = { catKeys[it] }) { i ->
                        val (id, name) = catTypes[i]
                        ZxChip(name, false, { app.vod.selectType(id); app.tab = HomeTab.Vod })
                    }
                }
            }
            // hero 空白收小：只留 40dp 给大图透气（以前 150dp，首屏大半是空的）；没片不留
            if (hot.isNotEmpty()) item("heroSpace") { Spacer(Modifier.height(40.dp)) }
            if (hot.isNotEmpty()) {
                item("hotTitle") {
                    SectionTitle(
                        "热门推荐", stripSourceDomainPrefix(app.vod.current?.name.orEmpty()),
                        Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 4.dp),
                        trailing = {
                            Text(
                                "更多 ›", color = c.text2, fontSize = 14.sp, fontWeight = FontWeight.Bold,
                                modifier = Modifier.zxFocusable(androidx.compose.foundation.shape.RoundedCornerShape(50), { app.tab = HomeTab.Vod }, glow = false)
                                    .heightIn(min = 44.dp).wrapContentHeight().padding(horizontal = 12.dp)
                            )
                        }
                    )
                }
                // 行 key 用行首片的源+id 并过 dedup，不用行下标（刷新后焦点/滚动不串行，行首重复不撞 key）
                items(rows.size, key = { rowKeys[it] }) { i ->
                    val row = rows[i]
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        row.forEach { it ->
                            PosterCard(
                                it.name, listOf(it.typeName, it.year).filter { s -> s.isNotBlank() }.joinToString(" · "),
                                it.pic, it.remarks, androidx.compose.ui.unit.Dp.Unspecified, onClick = { openVod(app, it) },
                                modifier = Modifier.weight(1f).widthIn(min = 0.dp)
                            )
                        }
                        repeat(hotCols - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            } else item("empty") {
                Column(Modifier.fillMaxWidth().padding(top = 48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    if (app.vod.homeLoading) Loading(text = "正在加载…") else {
                        val (title, detail, retry) = homeEmptyState(
                            hasUsableSource = app.vod.noSourceHint() == null,
                            homeError = app.vod.homeError,
                            noSourceHint = app.vod.noSourceHint(),
                        )
                        EmptyHint(title, detail = detail)
                        if (retry) ZxButton("重试", onClick = { app.vod.retryHome() })
                        else ZxButton("导入配置", onClick = { app.openImport() })
                    }
                }
            }
        }
    }
}
