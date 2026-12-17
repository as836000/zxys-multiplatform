package com.linas.zxys.ui.home

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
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
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.ui.HomeTab
import com.linas.zxys.ui.LocalApp
import com.linas.zxys.ui.Route
import com.linas.zxys.ui.kit.*
import kotlinx.coroutines.delay

/** 首页数据（收藏 / 热门），TV 与手机共用。继续观看整块已去掉（Lin 2026-12-17）。 */
@Composable
private fun rememberHomeData(): HomeData {
    val app = LocalApp.current
    return remember { HomeData(app) }
}

private class HomeData(app: com.linas.zxys.ui.AppModel) {
    var favs by mutableStateOf(app.favorites())
}

/**
 * 首页背景图选图：优先挑带真高清横版大图（backdrop 字段）的那条，没有的片跳过看下一条；
 * 全都没有才退回第一条的海报（hdChain 升级版在前），再退收藏海报。
 */
private fun homeBackdrop(hot: List<VodItem>, favs: List<com.linas.zxys.data.FavoriteVod>): String =
    hot.firstOrNull { it.backdrop.isNotBlank() }?.backdrop
        ?: hot.firstOrNull()?.let { com.linas.zxys.data.PosterUrl.hdChain(it.pic) }
        ?: favs.firstOrNull()?.let { com.linas.zxys.data.PosterUrl.hdChain(it.pic) }
        ?: ""

/** 12.49：点海报不直接进当前源详情（源一坏就全坏）——带片名去聚合搜索，各源版本列出来再挑。 */
fun openBySearch(app: com.linas.zxys.ui.AppModel, item: VodItem) {
    if (item.name.isNotBlank()) app.push(Route.Search(prefill = item.name, origin = item))
}

fun openFavorite(app: com.linas.zxys.ui.AppModel, f: com.linas.zxys.data.FavoriteVod) {
    val src = app.sourceByApi(f.sourceApi) ?: run {
        // 源已删：按片名聚合搜索
        app.push(Route.Search(prefill = f.title)); return
    }
    app.push(Route.Detail(src, VodItem(f.vodId, f.title, f.pic, sourceName = src.name, sourceId = src.id)))
}

/* =============================== TV 首页 =============================== */

@Composable
fun TvHome() {
    val app = LocalApp.current
    val data = rememberHomeData()
    val hot = app.vod.homeItems
    val firstFocus = remember { FocusRequester() }

    if (hot.isEmpty() && data.favs.isEmpty()) {
        Box(Modifier.fillMaxSize()) {
            Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                if (app.vod.homeLoading) Loading(text = "正在加载首页…")
                else {
                    EmptyHint(if (app.vod.sources.isEmpty() && app.stores.loadImportHistory().isNotEmpty()) "没有可用的点播源" else "还没有片源", detail = app.vod.noSourceHint() ?: "先导入一份配置（点播源 / 直播订阅）")
                    ZxButton("导入配置", onClick = { app.openImport() }, focusRequester = firstFocus)
                    LaunchedEffect(Unit) { delay(150); runCatching { firstFocus.requestFocus() } }
                }
            }
        }
        return
    }
    // 大图海报作背景铺底保留（无继续观看文字/按钮/横排），暗罩保证导航和推荐可读；导航与热门压在大图上
    val c = ZxTheme.colors
    val bgPic = homeBackdrop(hot, data.favs)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        Crossfade(targetState = bgPic, animationSpec = if (PerfFlags.animations) tween(450) else androidx.compose.animation.core.snap(), label = "homeBg") { pic ->
            Box(Modifier.fillMaxSize()) {
                if (pic.isNotBlank()) HeroImage(
                    pic, Modifier.align(Alignment.TopEnd).fillMaxWidth(0.68f).fillMaxHeight(0.82f),
                    // maxUpscale 压回 1.6：采集站只有 270px 竖海报时不再放大 4 倍铺半屏（糊+发白，Lin 实机），
                    // 小图按 1.6 倍封顶靠右显示、边缘淡出；真高清横版图本身够大，不受影响照样铺满。
                    alignment = Alignment.TopEnd, alpha = 1f, fadeEnabled = c.page.alpha < 1f, fadeLeft = 0.28f, fadeBottom = 0.25f, maxUpscale = 1.6f
                )
            }
        }
        // 罩子减淡：右边大图区不加雾，只在左侧文字区和底部热门行处压暗
        Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(0f to c.veil, 0.30f to c.veil, 0.52f to c.veil.copy(alpha = c.veil.alpha * 0.32f), 0.72f to Color.Transparent, 1f to Color.Transparent)))
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to c.veil.copy(alpha = c.veil.alpha * 0.35f), 0.14f to Color.Transparent, 0.55f to Color.Transparent, 0.85f to c.veil.copy(alpha = c.veil.alpha * 0.72f), 1f to c.veil)))
        // 热门行下推到下部，上半留给大图展示（Lin 2026-12-17）；按屏高 40% 算，矮屏至少 240dp、高屏封顶 430dp。
        // 中间没有可聚焦元素，遥控从导航按「下」几何焦点直达热门卡，路径不断。
        val topPad = (maxHeight * 0.40f).coerceIn(240.dp, 430.dp)
        TvHomeRows(data, hot, firstFocus, Modifier.fillMaxSize().padding(top = topPad))
    }
    var focusAsked by remember { mutableStateOf(false) }
    LaunchedEffect(hot.isNotEmpty(), data.favs.isNotEmpty()) {
        if (!focusAsked && (hot.isNotEmpty() || data.favs.isNotEmpty())) {
            focusAsked = true
            delay(150); runCatching { firstFocus.requestFocus() }
        }
    }
}

/** TV 首页的行（热门 / 收藏）。纵向一次对齐一整行；横向行看得见就不滚、要滚就留边。 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun TvHomeRows(
    data: HomeData,
    hot: List<VodItem>,
    firstFocus: FocusRequester,
    modifier: Modifier,
) {
    val app = LocalApp.current
    val layout = LocalZxLayout.current
    val list = androidx.compose.foundation.lazy.rememberLazyListState()
    val rowSpec = rememberZxBringIntoView(120.dp)
    // 卡片顶端到行顶端 ≈ 标题 32 + 间距 6 + 行内上边距 18；钉在 4dp，行标题始终露出
    val colSpec = rememberZxBringIntoView(60.dp, pinTop = true)
    @Composable
    fun Section(title: String, sub: String = "", content: @Composable () -> Unit) {
        Column {
            SectionTitle(title, sub, Modifier.padding(start = 96.dp, bottom = 6.dp))
            CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides rowSpec) { content() }
        }
    }
    // 行内上下留 18dp：焦点放大 1.12 + 柔光不再被行的边界裁掉
    val rowPad = PaddingValues(horizontal = 96.dp, vertical = 18.dp)
    CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides colSpec) {
        LazyColumn(
            modifier.gentleWheel(list),
            state = list,
            flingBehavior = rememberZxFling(),
            contentPadding = PaddingValues(bottom = 60.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (hot.isNotEmpty()) item("hot") {
                Section("热门推荐", listOfNotNull(app.vod.current?.name, "点开聚合搜索").joinToString(" · ")) {
                    ZxLazyRow(contentPadding = rowPad, horizontalArrangement = Arrangement.spacedBy(30.dp)) {
                        itemsIndexed(hot, key = { i, it -> "$i:${it.id}" }) { i, it ->
                            PosterCard(
                                it.name, listOf(it.typeName, it.year).filter { s -> s.isNotBlank() }.joinToString(" · "),
                                it.pic, it.remarks, 208.dp,
                                onClick = { openBySearch(app, it) },
                                focusRequester = if (i == 0) firstFocus else null,
                            )
                        }
                    }
                }
            }
            if (data.favs.isNotEmpty()) item("fav") {
                Section("我的收藏") {
                    ZxLazyRow(contentPadding = rowPad, horizontalArrangement = Arrangement.spacedBy(30.dp)) {
                        itemsIndexed(data.favs, key = { i, f -> "$i:${f.sourceApi}:${f.vodId}" }) { i, f ->
                            PosterCard(
                                f.title, app.sourceByApi(f.sourceApi)?.name.orEmpty(), f.pic, "", 208.dp,
                                onClick = { openFavorite(app, f) },
                                focusRequester = if (hot.isEmpty() && i == 0) firstFocus else null,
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
    val data = rememberHomeData()
    val hot = app.vod.homeItems
    // 0.2.8：甩动初速打折封顶 + 滚轮一格一格平滑滚；每个 item 只有一个根（Column），横向行只认横向手势
    val list = androidx.compose.foundation.lazy.rememberLazyListState()
    // 0.4.5：「热门推荐」列数按宽度（手机 3 列；iPad 竖屏 / 大屏手机横放以前也是 3 列，海报大得离谱）——每列约 ≥120dp
    val density = androidx.compose.ui.platform.LocalDensity.current
    var hotCols by remember { mutableStateOf(3) }
    // 大图海报作背景铺底保留（无轮播卡/继续观看），暗罩保证导航和推荐可读
    val bgPic = homeBackdrop(hot, data.favs)
    Box(Modifier.fillMaxSize()) {
        if (bgPic.isNotBlank()) HeroImage(
            bgPic, Modifier.align(Alignment.TopCenter).fillMaxWidth().height(430.dp),
            // 同 TV：小海报不放大 4 倍（糊），1.6 倍封顶；真高清图照样铺满
            alignment = Alignment.TopCenter, alpha = 1f, fadeEnabled = c.page.alpha < 1f, fadeLeft = 0.12f, fadeBottom = 0.35f, maxUpscale = 1.6f
        )
        Box(Modifier.fillMaxWidth().height(430.dp).background(Brush.verticalGradient(0f to c.veil.copy(alpha = c.veil.alpha * 0.30f), 0.40f to Color.Transparent, 0.78f to c.veil.copy(alpha = c.veil.alpha * 0.55f), 1f to c.veil)))
    LazyColumn(
        Modifier.fillMaxSize().gentleWheel(list)
            .onSizeChanged { sz -> hotCols = (with(density) { sz.width.toDp() }.value - 40f).let { w -> ((w + 12f) / 132f).toInt().coerceIn(3, 8) } },
        state = list, flingBehavior = rememberZxFling(),
        contentPadding = PaddingValues(bottom = 110.dp)
    ) {
        item("header") { PhoneHeader() }
        item("types") {
            ZxLazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(vertical = 6.dp)) {
                item {
                    // 首页推荐只是当前分区标题，没有可用筛选；不用可点击胶囊伪装成按钮。
                    Text(
                        "推荐", color = c.accent, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 8.dp).heightIn(min = 20.dp)
                    )
                }
                itemsIndexed(app.vod.types.take(12)) { _, (id, name) ->
                    ZxChip(name, false, { app.vod.selectType(id); app.tab = HomeTab.Vod })
                }
            }
        }
        // 热门/收藏下推，上半留给大图展示（同 TV，Lin 2026-12-17）；没片时不留空
        if (hot.isNotEmpty() || data.favs.isNotEmpty()) item("heroSpace") { Spacer(Modifier.height(150.dp)) }
        if (data.favs.isNotEmpty()) item("favs") {
            Column {
                SectionTitle("我的收藏", modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 4.dp))
                ZxLazyRow(
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
                    flingBehavior = rememberZxFling()
                ) {
                    itemsIndexed(data.favs, key = { i, f -> "$i:${f.sourceApi}:${f.vodId}" }) { _, f ->
                        PosterCard(f.title, "", f.pic, "", 112.dp, onClick = { openFavorite(app, f) })
                    }
                }
            }
        }
        if (hot.isNotEmpty()) {
            item("hotTitle") {
                SectionTitle(
                    "热门推荐", app.vod.current?.name.orEmpty(), Modifier.padding(start = 20.dp, end = 12.dp, top = 20.dp, bottom = 4.dp),
                    // 0.2.8：「更多」以前只有字那么大（~20dp），加大到 44dp 触控区
                    trailing = {
                        Text(
                            "更多 ›", color = c.text2, fontSize = 14.sp,
                            modifier = Modifier.zxFocusable(androidx.compose.foundation.shape.RoundedCornerShape(50), { app.tab = HomeTab.Vod }, glow = false)
                                .heightIn(min = 44.dp).wrapContentHeight().padding(horizontal = 12.dp)
                        )
                    }
                )
            }
            val cols = hotCols
            val rows = hot.chunked(cols)
            items(rows.size, key = { "hot$cols:$it" }) { r ->
                Row(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    rows[r].forEach { it ->
                        PosterCard(
                            it.name, it.typeName, it.pic, it.remarks, androidx.compose.ui.unit.Dp.Unspecified, onClick = { openBySearch(app, it) },
                            modifier = Modifier.weight(1f).widthIn(min = 0.dp)
                        )
                    }
                    repeat(cols - rows[r].size) { Spacer(Modifier.weight(1f)) }
                }
            }
        } else if (data.favs.isEmpty()) item("empty") {
            Column(Modifier.fillMaxWidth().padding(top = 60.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (app.vod.homeLoading) Loading(text = "正在加载…") else {
                    EmptyHint(if (app.vod.sources.isEmpty() && app.stores.loadImportHistory().isNotEmpty()) "没有可用的点播源" else "还没有片源", detail = app.vod.noSourceHint() ?: "先导入一份配置（点播源 / 直播订阅）")
                    ZxButton("导入配置", onClick = { app.openImport() })
                }
            }
        }
    }
    }
}
