package com.linas.zxys.ui.home

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Cast
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.linas.zxys.data.VodClient
import com.linas.zxys.data.VodDetail
import com.linas.zxys.data.VodItem
import com.linas.zxys.data.VodSource
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.ui.ContinueEntry
import com.linas.zxys.ui.HomeTab
import com.linas.zxys.ui.LocalApp
import com.linas.zxys.ui.Route
import com.linas.zxys.ui.kit.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** 首页大图区的内容：随焦点影片换（背景淡入淡出）。 */
data class Hero(
    val key: String,
    val title: String,
    val pic: String,
    val kicker: String,
    val meta: List<String>,
    val badge: String,
    val desc: String,
    val primary: String,
    val onPrimary: () -> Unit,
    val onDetail: (() -> Unit)?,
    /** 需要补详情（简介/地区/演员）的 CMS 片：源 + id。 */
    val detailOf: Pair<VodSource, String>? = null,
)

/** 首页数据（继续观看 / 收藏 / 热门）＋ 打开方式，TV 与手机共用。 */
@Composable
private fun rememberHomeData(): HomeData {
    val app = LocalApp.current
    return remember { HomeData(app) }
}

private class HomeData(private val app: com.linas.zxys.ui.AppModel) {
    var cont by mutableStateOf(app.continueEntries())
    var favs by mutableStateOf(app.favorites())
    fun removeContinue(e: ContinueEntry) {
        // 继续观看里移除 = 删这部片在该源的全部断点
        app.stores.loadProgress().filter { it.sourceApi == e.p.sourceApi && it.vodId == e.p.vodId }.forEach { app.stores.removeProgress(it.key) }
        cont = app.continueEntries()
        app.toast("已从继续观看移除「${e.p.title}」")
    }
}

/** 「继续观看」：进该源详情并自动按断点续播（换源不丢断点）。 */
fun openContinue(app: com.linas.zxys.ui.AppModel, e: ContinueEntry, autoPlay: Boolean) {
    val src = e.src ?: run { app.toast("这个源已经删掉了"); return }
    app.push(
        Route.Detail(
            src, VodItem(e.p.vodId, e.p.title, e.pic, sourceName = src.name, sourceId = src.id),
            autoPlay = autoPlay, focusEp = e.p.epName, focusPos = e.p.positionMs
        )
    )
}

/** 12.49：点海报不直接进当前源详情（源一坏就全坏）——带片名去聚合搜索，各源版本列出来再挑。 */
fun openBySearch(app: com.linas.zxys.ui.AppModel, item: VodItem) {
    if (item.name.isNotBlank()) app.push(Route.Search(prefill = item.name, origin = item))
}

fun continueSub(e: ContinueEntry): String {
    val ep = e.p.epName.ifBlank { "" }
    val r = remainText(e.p.positionMs, e.p.durationMs)
    return listOf(ep, r).filter { it.isNotBlank() }.joinToString(" · ")
}

fun continueFraction(e: ContinueEntry): Float =
    if (e.p.durationMs > 0) (e.p.positionMs.toFloat() / e.p.durationMs).coerceIn(0f, 1f) else 0f

private fun itemMeta(it: VodItem): List<String> = listOf(it.year, it.typeName, it.sourceName).filter { s -> s.isNotBlank() }

/* =============================== TV 首页 =============================== */

@Composable
fun TvHome() {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val data = rememberHomeData()
    val hot = app.vod.homeItems
    val primaryFocus = remember { FocusRequester() }

    fun heroOfContinue(e: ContinueEntry) = Hero(
        key = "c:" + e.p.key, title = e.p.title, pic = e.pic,
        kicker = "继续观看 · " + e.p.epName,
        meta = listOfNotNull(e.src?.name, remainText(e.p.positionMs, e.p.durationMs).ifBlank { null }),
        badge = "", desc = "",
        primary = "继续播放 " + e.p.epName,
        onPrimary = { openContinue(app, e, autoPlay = true) },
        onDetail = { openContinue(app, e, autoPlay = false) },
        detailOf = e.src?.takeIf { it.kind == "api" }?.let { it to e.p.vodId },
    )

    fun heroOfItem(it: VodItem, kicker: String) = Hero(
        key = "i:" + it.sourceId + it.id, title = it.name, pic = it.pic, kicker = kicker,
        meta = itemMeta(it), badge = it.remarks, desc = "",
        primary = "搜索播放",
        onPrimary = { openBySearch(app, it) },
        onDetail = null,
        detailOf = app.vod.current?.takeIf { s -> s.kind == "api" && s.id == it.sourceId }?.let { s -> s to it.id },
    )

    val defaultHero: Hero? = data.cont.firstOrNull()?.let { heroOfContinue(it) }
        ?: hot.firstOrNull()?.let { heroOfItem(it, "今日推荐") }
    var focusHero by remember { mutableStateOf<Hero?>(null) }
    // 0.4.8：焦点 / 鼠标悬停换大图要停留 220ms 才换。桌面触控板横滑时卡片从静止的鼠标下面一张张划过，
    // 以前每划过一张就换一次大图（原图解码 + 两层离屏淡入淡出 450ms），滑动时整页掉帧；TV 按住方向键连跳同理。
    var pendingHero by remember { mutableStateOf<Hero?>(null) }
    LaunchedEffect(pendingHero) {
        val p = pendingHero ?: return@LaunchedEffect
        if (ScrollTuning.heroDelayMs > 0) delay(ScrollTuning.heroDelayMs)
        focusHero = p
        ScrollTuning.heroSwaps++
    }
    val hero = focusHero ?: defaultHero

    // 焦点影片补详情（CMS 一次请求：简介/地区/演员），停留 500ms 才拉，缓存
    val detailCache = remember { mutableStateMapOf<String, VodDetail>() }
    LaunchedEffect(hero?.key) {
        val h = hero ?: return@LaunchedEffect
        val (src, id) = h.detailOf ?: return@LaunchedEffect
        if (detailCache.containsKey(h.key)) return@LaunchedEffect
        delay(500)
        try {
            VodClient.detail(src.api, id, src.isXmlCms).getOrNull()?.let { detailCache[h.key] = it }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
        }
    }
    val d = hero?.let { detailCache[it.key] }

    Box(Modifier.fillMaxSize()) {
        // ---- 背景大图：随焦点淡入淡出，右侧铺满，左/下渐暗 ----
        Crossfade(targetState = hero?.pic.orEmpty(), animationSpec = if (com.linas.zxys.ui.kit.PerfFlags.animations) tween(450) else androidx.compose.animation.core.snap(), label = "heroBg") { pic ->
            Box(Modifier.fillMaxSize()) {
                if (pic.isNotBlank()) HeroImage(
                    pic, Modifier.align(Alignment.TopEnd).fillMaxWidth(0.62f).fillMaxHeight(0.78f),
                    alignment = Alignment.TopEnd, alpha = 0.95f, fadeEnabled = c.page.alpha < 1f, fadeLeft = 0.4f, fadeBottom = 0.35f
                )
            }
        }
        Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(0f to c.veil, 0.40f to c.veil, 0.62f to c.veil.copy(alpha = c.veil.alpha * 0.55f), 1f to Color.Transparent)))
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to c.veil.copy(alpha = c.veil.alpha * 0.55f), 0.16f to Color.Transparent, 0.48f to Color.Transparent, 0.72f to c.veil, 1f to c.veil)))

        if (hero == null) {
            Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                if (app.vod.homeLoading) Loading(text = "正在加载首页…")
                else {
                    EmptyHint(if (app.vod.sources.isEmpty() && app.stores.loadImportHistory().isNotEmpty()) "没有可用的点播源" else "还没有片源", detail = app.vod.noSourceHint() ?: "先导入一份配置（点播源 / 直播订阅）")
                    ZxButton("导入配置", onClick = { app.openImport() }, focusRequester = primaryFocus)
                    LaunchedEffect(Unit) { runCatching { primaryFocus.requestFocus() } }
                }
            }
            return@Box
        }

        // ---- 0.2.8：大图区 + 下方行改成上下排布（以前下方行是贴底的固定 452 高浮层，
        // 屏幕不是 1080 设计高时——蓝叠 / 平板按 1600 宽缩放后只有 ~900 高——会盖住大图区的「继续播放 / 详情」按钮，点不到）。
        // 大图区高度固定（片名、简介都占固定行高），鼠标悬停换片时下方行不会跟着上下跳。
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val compact = maxHeight < 1000.dp
            val heroTop = if (compact) 132.dp else 196.dp
            val heroH = if (compact) 300.dp else 400.dp
            Column(Modifier.fillMaxSize()) {
                Column(Modifier.padding(start = 96.dp, top = heroTop).width(900.dp).height(heroH)) {
                    Text(hero.kicker, color = c.accent, fontSize = 18.sp, fontWeight = FontWeight.Bold, letterSpacing = 5.sp, maxLines = 1)
                    Spacer(Modifier.height(if (compact) 8.dp else 14.dp))
                    val big = if (compact) 64.sp else 92.sp
                    val small = if (compact) 52.sp else 68.sp
                    Box(Modifier.height(if (compact) 78.dp else 112.dp), contentAlignment = Alignment.CenterStart) {
                        Text(
                            hero.title, color = c.text, fontSize = if (hero.title.length > 8) small else big, fontWeight = FontWeight.Black,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, letterSpacing = 2.sp
                        )
                    }
                    Spacer(Modifier.height(if (compact) 6.dp else 10.dp))
                    Row(Modifier.height(32.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        val meta = (listOf(d?.year.orEmpty(), d?.area.orEmpty()) + hero.meta).filter { it.isNotBlank() }.distinct().take(4)
                        meta.forEachIndexed { i, m ->
                            if (i > 0) Text("·", color = c.text3, fontSize = 20.sp)
                            Text(m, color = c.text2, fontSize = 20.sp, maxLines = 1)
                        }
                        if (hero.badge.isNotBlank()) Text(
                            hero.badge, color = c.text2, fontSize = 14.sp, maxLines = 1,
                            modifier = Modifier.liquidGlass(RoundedCornerShape(50), GlassLevel.Clear).padding(horizontal = 12.dp, vertical = 4.dp)
                        )
                    }
                    val desc = d?.content?.takeIf { it.isNotBlank() } ?: hero.desc
                    if (desc.isNotBlank()) Text(
                        desc, color = c.text2, fontSize = 20.sp, lineHeight = 32.sp, maxLines = if (compact) 1 else 2, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = if (compact) 8.dp else 14.dp).width(660.dp)
                    )
                    Spacer(Modifier.weight(1f))
                    Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                        ZxButton(hero.primary, Icons.Filled.PlayArrow, primary = true, onClick = hero.onPrimary, focusRequester = primaryFocus)
                        hero.onDetail?.let { ZxButton("详情", Icons.Outlined.Info, primary = false, onClick = it) }
                        ZxButton("投到电视", Icons.Outlined.Cast, primary = false, onClick = { app.openCast() })
                    }
                }
                Spacer(Modifier.height(if (compact) 14.dp else 22.dp))
                TvHomeRows(data, hot, Modifier.weight(1f).fillMaxWidth(), { pendingHero = it }, ::heroOfContinue, ::heroOfItem)
            }
        }
        LaunchedEffect(Unit) { delay(150); runCatching { primaryFocus.requestFocus() } }
    }
}

/** 0.2.8：TV 首页下方的行（继续观看 / 热门 / 收藏）。纵向一次对齐一整行；横向行看得见就不滚、要滚就留边。 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun TvHomeRows(
    data: HomeData,
    hot: List<VodItem>,
    modifier: Modifier,
    onHero: (Hero) -> Unit,
    heroOfContinue: (ContinueEntry) -> Hero,
    heroOfItem: (VodItem, String) -> Hero,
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
            if (data.cont.isNotEmpty()) item("cont") {
                Section("继续观看", if (layout.isTvDevice) "" else "长按移除") {
                    ZxLazyRow(contentPadding = rowPad, horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                        itemsIndexed(data.cont, key = { i, e -> "$i:${e.p.key}" }) { _, e ->
                            WideCard(
                                e.p.title, continueSub(e), e.pic, continueFraction(e), 340.dp,
                                onClick = { openContinue(app, e, autoPlay = true) },
                                onLongClick = { data.removeContinue(e) },
                                onFocus = { onHero(heroOfContinue(e)) },
                            )
                        }
                    }
                }
            }
            if (hot.isNotEmpty()) item("hot") {
                Section("热门推荐", listOfNotNull(app.vod.current?.name, "点开聚合搜索").joinToString(" · ")) {
                    ZxLazyRow(contentPadding = rowPad, horizontalArrangement = Arrangement.spacedBy(30.dp)) {
                        itemsIndexed(hot, key = { i, it -> "$i:${it.id}" }) { _, it ->
                            PosterCard(
                                it.name, listOf(it.typeName, it.year).filter { s -> s.isNotBlank() }.joinToString(" · "),
                                it.pic, it.remarks, 208.dp,
                                onClick = { openBySearch(app, it) },
                                onFocus = { onHero(heroOfItem(it, "焦点所在")) },
                            )
                        }
                    }
                }
            }
            if (data.favs.isNotEmpty()) item("fav") {
                Section("我的收藏") {
                    ZxLazyRow(contentPadding = rowPad, horizontalArrangement = Arrangement.spacedBy(30.dp)) {
                        itemsIndexed(data.favs, key = { i, f -> "$i:${f.sourceApi}:${f.vodId}" }) { _, f ->
                            PosterCard(
                                f.title, app.sourceByApi(f.sourceApi)?.name.orEmpty(), f.pic, "", 208.dp,
                                onClick = { openFavorite(app, f) },
                                onFocus = {
                                    onHero(
                                        Hero(
                                            "f:" + f.sourceApi + f.vodId, f.title, f.pic, "我的收藏", listOfNotNull(app.sourceByApi(f.sourceApi)?.name),
                                            "", "", "播放", { openFavorite(app, f) }, null,
                                            app.sourceByApi(f.sourceApi)?.takeIf { it.kind == "api" }?.let { it to f.vodId }
                                        )
                                    )
                                },
                            )
                        }
                    }
                }
            }
            if (layout.isTvDevice) item("hint") {
                Row(Modifier.fillMaxWidth().padding(end = 96.dp, top = 8.dp), horizontalArrangement = Arrangement.End) {
                    Row(horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                        KeyHint("OK", "播放")
                        KeyHint("长按", "移除继续观看")
                        KeyHint("←→", "浏览")
                    }
                }
            }
        }
    }
}

fun openFavorite(app: com.linas.zxys.ui.AppModel, f: com.linas.zxys.data.FavoriteVod) {
    val src = app.sourceByApi(f.sourceApi) ?: run {
        // 源已删：按片名聚合搜索
        app.push(Route.Search(prefill = f.title)); return
    }
    app.push(Route.Detail(src, VodItem(f.vodId, f.title, f.pic, sourceName = src.name, sourceId = src.id)))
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
        // 轮播大卡：继续观看优先，其次热门
        val banners: List<Triple<String, String, () -> Unit>> =
            data.cont.take(2).map { e -> Triple(e.p.title, e.pic, { openContinue(app, e, true) }) } +
                hot.take(4 - data.cont.take(2).size).map { it -> Triple(it.name, it.pic, { openBySearch(app, it) }) }
        if (banners.isNotEmpty()) item("banner") {
            val pager = rememberPagerState { banners.size }
            Column(Modifier.padding(top = 10.dp)) {
                HorizontalPager(pager, contentPadding = PaddingValues(horizontal = 20.dp), pageSpacing = 12.dp) { page ->
                    val (title, pic, open) = banners[page]
                    Box(
                        Modifier.fillMaxWidth().aspectRatio(1.7f).zxFocusable(RoundedCornerShape(26.dp), open, 1.02f, glow = false)
                            .clip(RoundedCornerShape(26.dp)).background(Color(0xFF1A1C22))
                    ) {
                        ZxImage(pic, Modifier.fillMaxSize(), placeholderText = title)
                        Box(Modifier.matchParentSize().glassRim(RoundedCornerShape(26.dp)))
                        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.45f to Color.Transparent, 1f to Color.Black.copy(alpha = 0.85f))))
                        Text(
                            title, color = c.text, fontSize = 30.sp, fontWeight = FontWeight.Black, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.align(Alignment.BottomStart).padding(start = 18.dp, bottom = 22.dp, end = 120.dp)
                        )
                        Row(
                            Modifier.align(Alignment.BottomEnd).padding(14.dp).clip(RoundedCornerShape(50)).background(c.accentGradient)
                                .padding(horizontal = 18.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            androidx.compose.material3.Icon(Icons.Filled.PlayArrow, null, tint = c.accentInk, modifier = Modifier.size(18.dp))
                            Text("播放", color = c.accentInk, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.Center) {
                    repeat(banners.size) { i ->
                        Box(
                            Modifier.padding(horizontal = 3.dp).height(6.dp).width(if (i == pager.currentPage) 18.dp else 6.dp)
                                .clip(CircleShape).background(if (i == pager.currentPage) c.accent else c.text3)
                        )
                    }
                }
            }
        }
        if (data.cont.isNotEmpty()) item("cont") {
            Column {
                SectionTitle("继续观看", "长按移除", modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 24.dp, bottom = 4.dp))
                ZxLazyRow(
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
                    flingBehavior = rememberZxFling()
                ) {
                    itemsIndexed(data.cont, key = { i, e -> "$i:${e.p.key}" }) { _, e ->
                        WideCard(e.p.title, continueSub(e), e.pic, continueFraction(e), 176.dp, onClick = { openContinue(app, e, true) }, onLongClick = { data.removeContinue(e) })
                    }
                }
            }
        }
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
                            modifier = Modifier.zxFocusable(RoundedCornerShape(50), { app.tab = HomeTab.Vod }, glow = false)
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
        } else if (data.cont.isEmpty()) item("empty") {
            Column(Modifier.fillMaxWidth().padding(top = 60.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (app.vod.homeLoading) Loading(text = "正在加载…") else {
                    EmptyHint(if (app.vod.sources.isEmpty() && app.stores.loadImportHistory().isNotEmpty()) "没有可用的点播源" else "还没有片源", detail = app.vod.noSourceHint() ?: "先导入一份配置（点播源 / 直播订阅）")
                    ZxButton("导入配置", onClick = { app.openImport() })
                }
            }
        }
    }
}

