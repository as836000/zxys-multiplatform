package com.linas.zxys.ui.home

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.linas.zxys.data.FavoriteLive
import com.linas.zxys.data.LiveChannel
import com.linas.zxys.data.MergedChannel
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.ui.LocalApp
import com.linas.zxys.ui.Route
import com.linas.zxys.ui.kit.*
import com.linas.zxys.ui.player.LiveArgs
import com.linas.zxys.ui.player.PlayerArgs

/** 影视：源选择 + 分类 + 海报墙（分页）。点海报 = 0.4.32 一次直接进详情（后台聚合搜补换源；源打不开退聚合搜索）。 */
@Composable
fun BrowseTab() {
    val app = LocalApp.current
    val vod = app.vod
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val grid = rememberLazyGridState()
    val pad = if (tv) 96.dp else 16.dp
    LaunchedEffect(Unit) { runCatching { vod.ensureStarted() } }
    // Lin 2026-12-18：海报半透明全屏背景先用第一条，焦点卡换图；电视进页焦点落第一张卡（只一次）
    val firstFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    var focusAsked by remember { mutableStateOf(false) }
    // 0.4.32：遥控最后停的海报（源|分类|年份|下标），存在页面可保存状态里——从详情返回落回这张（网格滚动位置一起恢复）
    val listTag = "${vod.current?.id}|${vod.type}|${vod.year}"
    var lastFocus by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    val focusIdx = gridFocusTarget(lastFocus, listTag, vod.items.size)
    LaunchedEffect(vod.items.firstOrNull()?.id) {
        vod.items.firstOrNull()?.let { app.updatePosterBg(it.backdrop.ifBlank { com.linas.zxys.data.PosterUrl.hdChain(it.pic) }) }
        if (tv && !focusAsked && vod.items.isNotEmpty()) {
            focusAsked = true
            kotlinx.coroutines.delay(150)
            // 0.4.33：从顶部导航切过来（焦点还在导航上）就不把焦点抢进海报墙，按「下」再进
            if (TopNavFocus.holding) return@LaunchedEffect
            if (!requestFocusSafely(firstFocus)) { kotlinx.coroutines.delay(200); if (!requestFocusSafely(firstFocus)) { lastFocus = ""; runCatching { grid.scrollToItem(0) }; kotlinx.coroutines.delay(120); requestFocusSafely(firstFocus) } }
        }
    }
    // 滚到底自动翻页
    val nearEnd by remember { derivedStateOf { val l = grid.layoutInfo; l.totalItemsCount > 0 && (l.visibleItemsInfo.lastOrNull()?.index ?: 0) >= l.totalItemsCount - 6 } }
    LaunchedEffect(nearEnd, vod.items.size) { if (nearEnd && vod.items.isNotEmpty()) vod.loadMore() }

    Column(Modifier.fillMaxSize().padding(top = if (tv) 132.dp else 0.dp)) {
        if (!tv) PhoneHeader("影视", aggToggle = true)
        // 0.4.33：电视上源 / 分类 / 年份三行「遥控焦点停哪个就切哪个」（约 280ms 防抖，只切最后停住的）；手机照旧点了才切
        val srcFollow = rememberFocusFollowRow()
        val catFollow = rememberFocusFollowRow()
        val yearFollow = rememberFocusFollowRow()
        // 源
        ZxLazyRow(contentPadding = PaddingValues(horizontal = pad), horizontalArrangement = Arrangement.spacedBy(if (tv) 14.dp else 8.dp), modifier = Modifier.padding(vertical = if (tv) 10.dp else 4.dp).then(if (tv) Modifier.focusFollowRow(srcFollow) else Modifier)) {
            itemsIndexed(vod.sources, key = { i, s -> "$i:${s.id}" }) { _, s ->
                val runnable = app.repo.isRunnable(s)
                ZxChip(
                    s.name, s.id == vod.current?.id, { vod.selectSource(s) },
                    tail = if (!runnable) "不可用" else if (s.isEngineKind) s.kind.uppercase() else "",
                    check = true, dimmed = !runnable,
                    // 不可用的源经过时不切（切了只会弹「不可用」提示），按 OK 仍提示
                    focusFollow = if (tv) srcFollow else null, followAction = if (runnable) ({ vod.selectSource(s) }) else null,
                )
            }
        }
        // 分类 + 年份行（Lin 2026-12-22 年份单独一行；2026-12-24 改双状态叠加：
        // 点分类不清年份、点「全部年份」只清年份，如电影+2026 只出 2026 电影）
        val yearTypes = vod.types.filter { (id, _) -> (id.toIntOrNull() ?: 0) >= 10000 }
        val catTypes = vod.types.filter { (id, _) -> (id.toIntOrNull() ?: 0) < 10000 }
        if (catTypes.isNotEmpty()) ZxLazyRow(
            contentPadding = PaddingValues(horizontal = pad), horizontalArrangement = Arrangement.spacedBy(if (tv) 12.dp else 8.dp),
            modifier = Modifier.padding(vertical = if (tv) 8.dp else 4.dp).then(if (tv) Modifier.focusFollowRow(catFollow) else Modifier)
        ) {
            val f = if (tv) catFollow else null
            item { ZxChip("全部", vod.type == "", { vod.selectType("") }, focusFollow = f) }
            itemsIndexed(catTypes) { _, (id, name) -> ZxChip(name, vod.type == id, { vod.selectType(id) }, focusFollow = f) }
        }
        if (yearTypes.isNotEmpty()) ZxLazyRow(
            contentPadding = PaddingValues(horizontal = pad), horizontalArrangement = Arrangement.spacedBy(if (tv) 12.dp else 8.dp),
            modifier = Modifier.padding(vertical = if (tv) 8.dp else 4.dp).then(if (tv) Modifier.focusFollowRow(yearFollow) else Modifier)
        ) {
            val f = if (tv) yearFollow else null
            item { ZxChip("全部年份", vod.year == "", { vod.selectYear("") }, focusFollow = f) }
            itemsIndexed(yearTypes) { _, (id, name) ->
                val y = com.linas.zxys.ui.VodModel.yearOfTypeId(id)
                ZxChip(name, vod.year == y && y.isNotEmpty(), { vod.selectYear(y) }, focusFollow = f)
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                vod.items.isEmpty() && vod.loading -> Loading(Modifier.align(Alignment.Center), "正在加载…")
                vod.items.isEmpty() -> Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                    EmptyHint(vod.error.ifBlank { "这里还没有内容" })
                    if (vod.sources.isEmpty()) ZxButton("导入配置", onClick = { app.openImport() })
                    else ZxButton("重试", primary = false, onClick = { vod.browse(1) })
                }
                else -> LazyVerticalGrid(
                    columns = if (tv) GridCells.Fixed(7) else GridCells.Adaptive(104.dp),
                    state = grid,
                    modifier = Modifier.gentleWheel(grid),
                    flingBehavior = rememberZxFling(),
                    contentPadding = PaddingValues(start = pad, end = pad, top = if (tv) 24.dp else 10.dp, bottom = if (tv) 60.dp else 120.dp),
                    horizontalArrangement = Arrangement.spacedBy(if (tv) 34.dp else 12.dp),
                    verticalArrangement = Arrangement.spacedBy(if (tv) 34.dp else 16.dp),
                ) {
                    itemsIndexed(vod.items, key = { i, it -> "$i:${it.sourceId}:${it.id}" }) { i, it ->
                        PosterCard(
                            it.name, listOf(it.typeName, it.year).filter { s -> s.isNotBlank() }.joinToString(" · "),
                            it.pic, it.remarks, Dp.Unspecified, onClick = { openVod(app, it) },
                            focusRequester = if (i == focusIdx) firstFocus else null,
                            onFocus = { lastFocus = "$listTag|$i"; app.updatePosterBg(it.backdrop.ifBlank { com.linas.zxys.data.PosterUrl.hdChain(it.pic) }) }
                        )
                    }
                    if (vod.loading) item(span = { GridItemSpan(maxLineSpan) }) { Loading(Modifier.fillMaxWidth().padding(16.dp)) }
                }
            }
        }
    }
}

/** 收藏：点播收藏（海报）+ 直播收藏（台）。长按取消收藏。 */
@Composable
fun FavoritesTab() {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    var favs by remember { mutableStateOf(app.favorites()) }
    // 海报背景 + 电视初始焦点（第一张收藏卡，只一次）
    val firstFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    // 0.4.32：同影视页，从详情返回落回刚才那张收藏
    var lastFocus by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    val focusIdx = gridFocusTarget(lastFocus, "fav", favs.size)
    LaunchedEffect(favs.firstOrNull()?.vodId) {
        val f = favs.firstOrNull()
        app.updatePosterBg(if (f == null) "" else com.linas.zxys.data.PosterUrl.hdChain(f.pic))
        if (tv && f != null) {
            kotlinx.coroutines.delay(150)
            if (TopNavFocus.holding) return@LaunchedEffect // 0.4.33：焦点留在顶部导航
            if (!requestFocusSafely(firstFocus)) { kotlinx.coroutines.delay(200); if (!requestFocusSafely(firstFocus)) { lastFocus = ""; kotlinx.coroutines.delay(120); requestFocusSafely(firstFocus) } }
        }
    }
    var lives by remember { mutableStateOf(app.stores.loadFavLives()) }
    val pad = if (tv) 96.dp else 16.dp
    Column(Modifier.fillMaxSize().padding(top = if (tv) 132.dp else 0.dp)) {
        if (!tv) PhoneHeader("收藏")
        if (favs.isEmpty() && lives.isEmpty()) {
            EmptyHint("还没有收藏", Modifier.fillMaxSize(), "详情页点「收藏」；直播页台单里选中台按「收藏」")
            return@Column
        }
        val favGrid = rememberLazyGridState()
        LazyVerticalGrid(
            columns = if (tv) GridCells.Fixed(7) else GridCells.Adaptive(104.dp),
            state = favGrid,
            modifier = Modifier.gentleWheel(favGrid),
            flingBehavior = rememberZxFling(),
            contentPadding = PaddingValues(start = pad, end = pad, top = if (tv) 24.dp else 8.dp, bottom = if (tv) 60.dp else 120.dp),
            horizontalArrangement = Arrangement.spacedBy(if (tv) 34.dp else 12.dp),
            verticalArrangement = Arrangement.spacedBy(if (tv) 30.dp else 16.dp),
        ) {
            if (lives.isNotEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) { SectionTitle("直播收藏", "长按取消") }
                item(span = { GridItemSpan(maxLineSpan) }) {
                    ZxLazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        itemsIndexed(lives, key = { i, l -> "$i:${l.url}" }) { i, l ->
                            ZxChip(l.name, false, {
                                val chans = lives.map { f -> MergedChannel(f.name, f.group, "收藏", listOf(LiveChannel(f.name, f.url, f.group, "收藏", ua = f.ua, referer = f.referer))) }
                                app.push(Route.Player(LiveArgs("收藏", chans, i, emptyList(), emptyList())))
                            })
                        }
                    }
                }
            }
            if (favs.isNotEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) { SectionTitle("点播收藏", "长按取消收藏", Modifier.padding(top = 8.dp)) }
                itemsIndexed(favs, key = { i, f -> "$i:${f.sourceApi}:${f.vodId}" }) { i, f ->
                    PosterCard(
                        f.title, app.sourceByApi(f.sourceApi)?.name ?: "源已删除", f.pic, "", Dp.Unspecified,
                        onClick = { openFavorite(app, f) },
                        focusRequester = if (i == focusIdx) firstFocus else null,
                        onFocus = { lastFocus = "fav|$i"; app.updatePosterBg(com.linas.zxys.data.PosterUrl.hdChain(f.pic)) },
                        onLongClick = {
                            app.stores.toggleFavVod(f)
                            favs = app.favorites()
                            app.toast("已取消收藏「${f.title}」")
                        }
                    )
                }
            }
        }
    }
}

/** 0.4.32：网格遥控落点（纯函数，单测锁住）：存的 "<列表标签>|i" 标签对得上、下标在范围内就落那张，否则第一张。 */
fun gridFocusTarget(saved: String, tag: String, size: Int): Int {
    if (size <= 0) return 0
    val cut = saved.lastIndexOf('|')
    if (cut < 0 || saved.substring(0, cut) != tag) return 0
    val i = saved.substring(cut + 1).toIntOrNull() ?: return 0
    return if (i in 0 until size) i else 0
}
