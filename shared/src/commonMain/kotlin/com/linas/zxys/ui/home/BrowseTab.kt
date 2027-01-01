package com.linas.zxys.ui.home

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.ui.draw.clip
import com.linas.zxys.ui.Route
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.ui.LocalApp
import com.linas.zxys.ui.kit.*

/** 影视：源选择 + 分类 + 年份 + 海报墙（分页）。点海报 = 0.4.32 一次直接进详情（后台聚合搜补换源；源打不开退聚合搜索）。 */
@Composable
fun BrowseTab() {
    val app = LocalApp.current
    val vod = app.vod
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val grid = rememberLazyGridState()
    val pad = if (tv) 96.dp else 16.dp
    val bottomInset = LocalBottomBarInset.current
    LaunchedEffect(Unit) { runCatching { vod.ensureStarted() } }
    // Lin 2026-12-18：海报半透明全屏背景先用第一条，焦点卡换图；电视进页焦点落第一张卡（只一次）
    val firstFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    var focusAsked by remember { mutableStateOf(false) }
    // 0.4.32：遥控最后停的海报（源|分类|年份|下标），存在页面可保存状态里——从详情返回落回这张（网格滚动位置一起恢复）
    val listTag = "${vod.current?.id}|${vod.type}|${vod.year}"
    var lastFocus by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    // 12-31 分类闪退排查：组合期把列表快照成普通 List 一次，数量/key/内容三读数同源；
    // 直接读 SnapshotStateList 时后台 clear+addAll 夹在两次读之间会下标越界/数量对不上
    val snapshot = vod.items.toList()
    val sourcesSnapshot = vod.sources.toList()
    val typesSnapshot = vod.types.toList()
    val focusIdx = gridFocusTarget(lastFocus, listTag, snapshot.size)
    // 列表 key 不带下标：源+片 id（重复补序号），翻页/刷新插片不串焦点
    LaunchedEffect(snapshot.firstOrNull()?.id) {
        snapshot.firstOrNull()?.let { app.updatePosterBg(it.backdrop.ifBlank { com.linas.zxys.data.PosterUrl.hdChain(it.pic) }) }
        if (tv && !focusAsked && snapshot.isNotEmpty()) {
            focusAsked = true
            kotlinx.coroutines.delay(150)
            // 0.4.33：从顶部导航切过来（焦点还在导航上）就不把焦点抢进海报墙，按「下」再进
            if (TopNavFocus.holding) return@LaunchedEffect
            if (!requestFocusSafely(firstFocus)) { kotlinx.coroutines.delay(200); if (!requestFocusSafely(firstFocus)) { lastFocus = ""; runCatching { grid.scrollToItem(0) }; kotlinx.coroutines.delay(120); requestFocusSafely(firstFocus) } }
        }
    }
    // 滚到底自动翻页
    val nearEnd by remember { derivedStateOf { val l = grid.layoutInfo; l.totalItemsCount > 0 && (l.visibleItemsInfo.lastOrNull()?.index ?: 0) >= l.totalItemsCount - 6 } }
    LaunchedEffect(nearEnd, snapshot.size) { if (nearEnd && snapshot.isNotEmpty()) vod.loadMore() }

    Column(Modifier.fillMaxSize().padding(top = if (tv) 132.dp else 0.dp)) {
        if (!tv) PhoneHeader("影视")
        // 0.4.38：影视页顶部醒目搜索入口（点进现有搜索页，输入框自动获焦；电视端同样可聚焦到达）
        Row(
            Modifier.fillMaxWidth().padding(horizontal = pad, vertical = if (tv) 2.dp else 8.dp)
                .clip(RoundedCornerShape(50))
                .then(if (tv) Modifier.zxFocusable(RoundedCornerShape(50), { app.push(Route.Search()) }, BUTTON_FOCUS_SCALE, glow = false) else Modifier.clickable { app.push(Route.Search()) })
                .liquidGlass(RoundedCornerShape(50), GlassLevel.Regular)
                .padding(horizontal = if (tv) 24.dp else 18.dp, vertical = if (tv) 15.dp else 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Outlined.Search, null, tint = c.text2, modifier = Modifier.size(if (tv) 24.dp else 18.dp))
            Spacer(Modifier.width(12.dp))
            Text("搜索片名", color = c.text2, fontSize = if (tv) 19.sp else 15.sp)
        }
        // 0.4.33：电视上源 / 分类 / 年份三行「遥控焦点停哪个就切哪个」（约 280ms 防抖，只切最后停住的）；手机照旧点了才切
        val srcFollow = rememberFocusFollowRow()
        val catFollow = rememberFocusFollowRow()
        val yearFollow = rememberFocusFollowRow()
        // 三行胶囊带小标签（源/分类/年份）一眼分清；行高收紧，源为空整行不出现、不留空带
        @Composable
        fun RowLabel(text: String) {
            Text(
                text, color = c.text3, fontSize = if (tv) 15.sp else 12.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.width(if (tv) 52.dp else 36.dp)
            )
        }
        // 胶囊行 key 全过 dedup 并加前缀（源 id / 分类 id 重复、或和行首标签 key 撞上都抛重复 key 崩）
        if (sourcesSnapshot.isNotEmpty()) ZxLazyRow(
            contentPadding = PaddingValues(horizontal = pad), horizontalArrangement = Arrangement.spacedBy(if (tv) 14.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(vertical = if (tv) 6.dp else 3.dp).then(if (tv) Modifier.focusFollowRow(srcFollow) else Modifier)
        ) {
            item("srcLabel") { RowLabel("源") }
            val (srcList, srcKeys) = FocusKeys.snapshot(vod.sources) { "src:" + it.id }
            items(srcList.size, key = { srcKeys[it] }) { i ->
                val s = srcList[i]
                val runnable = app.repo.isRunnable(s)
                ZxChip(
                    com.linas.zxys.data.stripSourceDomainPrefix(s.name), s.id == vod.current?.id, { vod.selectSource(s) },
                    tail = if (!runnable) "不可用" else if (s.isEngineKind) s.kind.uppercase() else "",
                    check = true, dimmed = !runnable,
                    // 不可用的源经过时不切（切了只会弹「不可用」提示），按 OK 仍提示
                    focusFollow = if (tv) srcFollow else null, followAction = if (runnable) ({ vod.selectSource(s) }) else null,
                )
            }
        }
        // 分类 + 年份行（Lin 2026-12-22 年份单独一行；2026-12-24 改双状态叠加：
        // 点分类不清年份、点「全部年份」只清年份，如电影+2026 只出 2026 电影）
        val yearTypes = typesSnapshot.filter { (id, _) -> (id.toIntOrNull() ?: 0) >= 10000 }
        val catTypes = typesSnapshot.filter { (id, _) -> (id.toIntOrNull() ?: 0) < 10000 }
        if (catTypes.isNotEmpty()) ZxLazyRow(
            contentPadding = PaddingValues(horizontal = pad), horizontalArrangement = Arrangement.spacedBy(if (tv) 12.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(vertical = if (tv) 6.dp else 3.dp).then(if (tv) Modifier.focusFollowRow(catFollow) else Modifier)
        ) {
            val f = if (tv) catFollow else null
            item("catLabel") { RowLabel("分类") }
            item("catAll") { ZxChip("全部", vod.type == "", { vod.selectType("") }, focusFollow = f) }
            val (catList, catKeys) = FocusKeys.snapshot(vod.types.filter { (id, _) -> (id.toIntOrNull() ?: 0) < 10000 }) { "cat:" + it.first }
            items(catList.size, key = { catKeys[it] }) { i -> val (id, name) = catList[i]; ZxChip(name, vod.type == id, { vod.selectType(id) }, focusFollow = f) }
        } else if (vod.typesLoading && sourcesSnapshot.isNotEmpty()) Row(
            Modifier.padding(horizontal = pad, vertical = if (tv) 10.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            RowLabel("分类")
            CircularProgressIndicator(color = c.accent, strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
            Text("分类加载中…", color = c.text3, fontSize = if (tv) 15.sp else 12.sp)
        }
        if (yearTypes.isNotEmpty()) ZxLazyRow(
            contentPadding = PaddingValues(horizontal = pad), horizontalArrangement = Arrangement.spacedBy(if (tv) 12.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(vertical = if (tv) 6.dp else 3.dp).then(if (tv) Modifier.focusFollowRow(yearFollow) else Modifier)
        ) {
            val f = if (tv) yearFollow else null
            item("yearLabel") { RowLabel("年份") }
            item("yearAll") { ZxChip("全部年份", vod.year == "", { vod.selectYear("") }, focusFollow = f) }
            val (yearList, yearKeys) = FocusKeys.snapshot(vod.types.filter { (id, _) -> (id.toIntOrNull() ?: 0) >= 10000 }) { "year:" + it.first }
            items(yearList.size, key = { yearKeys[it] }) { i ->
                val (id, name) = yearList[i]
                val y = com.linas.zxys.ui.VodModel.yearOfTypeId(id)
                ZxChip(name, vod.year == y && y.isNotEmpty(), { vod.selectYear(y) }, focusFollow = f)
            }
        }
        // 切源/分类失败但还留着旧海报：明说这是上次内容 + 重试，不冒充新结果
        if (snapshot.isNotEmpty() && vod.error.isNotBlank() && !vod.loading) Row(
            Modifier.fillMaxWidth().padding(horizontal = pad, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                "加载失败（${vod.error}），下面是上次内容", color = c.text2,
                fontSize = if (tv) 16.sp else 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            ZxChip("重试", false, { vod.browse(1) })
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                snapshot.isEmpty() && vod.loading -> Loading(Modifier.align(Alignment.Center), "正在加载…")
                snapshot.isEmpty() -> Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                    EmptyHint(vod.error.ifBlank { "这里还没有内容" })
                    if (sourcesSnapshot.isEmpty()) ZxButton("导入配置", onClick = { app.openImport() })
                    else ZxButton("重试", primary = false, onClick = { vod.browse(1) })
                }
                else -> {
                    LazyVerticalGrid(
                        columns = if (tv) GridCells.Fixed(7) else GridCells.Adaptive(104.dp),
                        state = grid,
                        modifier = Modifier.gentleWheel(grid),
                        flingBehavior = rememberZxFling(),
                        contentPadding = PaddingValues(start = pad, end = pad, top = if (tv) 24.dp else 10.dp, bottom = if (tv) 60.dp else bottomInset + 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(if (tv) 34.dp else 12.dp),
                        verticalArrangement = Arrangement.spacedBy(if (tv) 34.dp else 16.dp),
                    ) {
                        val (list, itemKeys) = FocusKeys.snapshot(vod.items) { it.sourceId + ":" + it.id }
                        items(list.size, key = { itemKeys[it] }) { i ->
                            val it = list[i]
                            PosterCard(
                                it.name, listOf(it.typeName, it.year).filter { s -> s.isNotBlank() }.joinToString(" · "),
                                it.pic, it.remarks, Dp.Unspecified, onClick = { openVod(app, it) },
                                focusRequester = if (i == focusIdx) firstFocus else null,
                                onFocus = { lastFocus = "$listTag|$i"; app.updatePosterBg(it.backdrop.ifBlank { com.linas.zxys.data.PosterUrl.hdChain(it.pic) }) }
                            )
                        }
                        when {
                            vod.loading -> item("moreLoading", span = { GridItemSpan(maxLineSpan) }) { Loading(Modifier.fillMaxWidth().padding(16.dp)) }
                            vod.endReached -> item("end", span = { GridItemSpan(maxLineSpan) }) {
                                Text(
                                    "已经到底了 · 共 ${snapshot.size} 部", color = c.text3,
                                    fontSize = if (tv) 16.sp else 13.sp,
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 18.dp).wrapContentWidth(Alignment.CenterHorizontally)
                                )
                            }
                        }
                    }
                    // 切源/分类加载中：黑色 scrim 盖住旧海报压暗（不闪空），不用整网格 alpha——alpha 会逼整层离屏合成
                    if (vod.loading && vod.itemsStale) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)))
                    if (vod.loading && vod.itemsStale) Row(
                        Modifier.align(Alignment.TopCenter).padding(top = 10.dp)
                            .liquidGlass(androidx.compose.foundation.shape.RoundedCornerShape(50), GlassLevel.Thick)
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CircularProgressIndicator(color = c.accent, strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
                        Text("正在加载…", color = c.text, fontSize = if (tv) 16.sp else 13.sp)
                    }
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
