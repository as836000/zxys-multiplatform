package com.linas.zxys.ui.live

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.linas.zxys.data.EpgProg
import com.linas.zxys.data.EpgStore
import com.linas.zxys.data.LiveChannel
import com.linas.zxys.data.LiveRepository
import com.linas.zxys.data.MergedChannel
import com.linas.zxys.data.PlaylistParser
import com.linas.zxys.data.nowMs
import com.linas.zxys.theme.ZxTheme
import androidx.compose.ui.graphics.Color
import com.linas.zxys.ui.AppModel
import com.linas.zxys.ui.LocalApp
import com.linas.zxys.ui.Route
import com.linas.zxys.ui.home.LocalBottomBarInset
import com.linas.zxys.ui.home.PhoneHeader
import com.linas.zxys.ui.kit.*
import com.linas.zxys.ui.player.LiveArgs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** 直播页状态（跨 tab 保留，避免每次切回来都重拉订阅）。 */
class LiveState(private val app: AppModel) {
    var loading by mutableStateOf(false)
    var all by mutableStateOf<List<LiveChannel>>(emptyList())
    var sourceNames by mutableStateOf<List<String>>(emptyList())
    var source by mutableStateOf("")
    var group by mutableStateOf("")
    var error by mutableStateOf("")
    var failed by mutableStateOf<List<Pair<String, String>>>(emptyList())
    var epg by mutableStateOf<Map<String, List<EpgProg>>>(emptyMap())
    /** 刚播的台（从播放页返回时焦点落回它、列表滚到它）。 */
    var lastPlayedName by mutableStateOf("")
    var lastPlayedGroup by mutableStateOf("")
    private var loaded = false

    // 0.2.1：合并/分组结果缓存（以前每次重组都把几千个台重新合并分组，大订阅在模拟器上卡死/内存吃紧）
    private var cacheAll: List<LiveChannel>? = null
    private var cacheSource: String? = null
    private var cacheMerged: List<MergedChannel> = emptyList()
    private var cacheGroups: Map<String, List<MergedChannel>> = emptyMap()
    private fun ensureCache() {
        val a = all
        val s = source
        if (a === cacheAll && s == cacheSource) return
        cacheMerged = try { PlaylistParser.mergeForSource(a, s) } catch (_: Throwable) { emptyList() }
        cacheGroups = try { PlaylistParser.groupMerged(cacheMerged) } catch (_: Throwable) { emptyMap() }
        cacheAll = a
        cacheSource = s
    }
    val merged: List<MergedChannel> get() { ensureCache(); return cacheMerged }
    val groups: Map<String, List<MergedChannel>> get() { ensureCache(); return cacheGroups }

    fun ensureLoaded() { if (!loaded) reload() }

    fun reload() {
        loaded = true
        // 刷新保现场：记住当前源/分组，拉完还在就恢复，不跳回第一个
        val prevSource = source
        val prevGroup = group
        val repo = LiveRepository(app.stores)
        app.scope.launch {
            loading = true
            error = ""
            // 0.2.1：Throwable 全接（大订阅 OOM 之类的 Error 以前直接打崩进程）
            val r = try { repo.loadAll { chans ->
                if (all.isEmpty() && chans.isNotEmpty()) {
                    all = chans
                    sourceNames = repo.sourceNames(chans).distinct()
                    source = repo.initialSource(chans)
                    group = groups.keys.firstOrNull() ?: ""
                }
            } } catch (e: CancellationException) { throw e } catch (e: Throwable) {
                LiveRepository.LoadResult(emptyList(), emptyList(), "加载失败：" + (e.message ?: e::class.simpleName ?: ""))
            }
            try {
                all = r.channels
                failed = r.failed
                error = r.error
                sourceNames = repo.sourceNames(r.channels).distinct()
                // 刷新保源/保分组；源没了才认 last_live.json / 第一个，分组没了落第一个
                source = prevSource.takeIf { it in sourceNames } ?: repo.initialSource(r.channels)
                group = prevGroup.takeIf { it in groups } ?: groups.keys.firstOrNull() ?: ""
            } catch (e: CancellationException) { throw e } catch (e: Throwable) {
                error = "整理台单出错：" + (e.message ?: "")
            }
            loading = false
            epg = try { EpgStore.load() } catch (e: CancellationException) { throw e } catch (_: Throwable) { emptyMap() }
        }
    }

    fun selectSource(name: String) {
        source = name
        app.stores.saveLastLiveSub(name)
        group = groups.keys.firstOrNull() ?: ""
    }
}

/** 直播：源 / 分组 / 频道（台名 + EPG 当前/下一个），点台进播放页（换台 / 死流自动换线换台在播放页）。 */
@Composable
fun LiveScreen() {
    val app = LocalApp.current
    val st = remember { app.liveState() }
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    LaunchedEffect(Unit) { runCatching { st.ensureLoaded() }; app.updatePosterBg("") }
    // 电视初始焦点落当前分组（只一次，台单拉到后）
    val groupFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    var focusAsked by remember { mutableStateOf(false) }
    val groups = st.groups
    val curGroup = st.group.takeIf { it in groups } ?: groups.keys.firstOrNull() ?: ""
    val chans = groups[curGroup].orEmpty()
    // 0.4.32：频道 key 不带下标（直播先到先显示，前面插台时焦点不丢）；同名台加序号
    val pad = if (tv) 96.dp else 16.dp
    val bottomInset = LocalBottomBarInset.current
    // 频道列表状态提到顶层：切分组回顶、返回定位刚播台都靠它
    val gridState = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val chanFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    val lastIdx = chans.indexOfFirst { it.name == st.lastPlayedName && curGroup == st.lastPlayedGroup }
    // 切分组回顶（首进/返回不回顶，返回要停在刚播台）
    var prevGroup by remember { mutableStateOf(curGroup) }
    LaunchedEffect(curGroup) {
        if (curGroup != prevGroup) {
            prevGroup = curGroup
            runCatching { gridState.scrollToItem(0) }
            runCatching { listState.scrollToItem(0) }
        }
    }
    // 电视初始焦点：有刚播台落刚播台（并滚到它），否则落当前分组；多试两次防节点未挂
    LaunchedEffect(groups.isNotEmpty()) {
        if (!tv || groups.isEmpty() || focusAsked) return@LaunchedEffect
        focusAsked = true
        kotlinx.coroutines.delay(150)
        if (TopNavFocus.holding) return@LaunchedEffect // 从顶部导航切过来不抢焦点
        if (lastIdx > 0) runCatching { gridState.scrollToItem(lastIdx) }
        val target = if (lastIdx >= 0) chanFocus else groupFocus
        if (!runCatching { target.requestFocus() }.isSuccess) {
            kotlinx.coroutines.delay(250)
            if (!runCatching { target.requestFocus() }.isSuccess && target !== groupFocus) runCatching { groupFocus.requestFocus() }
        }
    }
    // 手机返回定位刚播台
    LaunchedEffect(Unit) {
        if (!tv && lastIdx > 0) runCatching { listState.scrollToItem(lastIdx) }
    }

    fun open(ch: MergedChannel) {
        val flat = groups.values.flatten()
        if (flat.isEmpty()) return
        val idx = flat.indexOf(ch).coerceIn(0, flat.size - 1)
        st.lastPlayedName = ch.name
        st.lastPlayedGroup = curGroup
        app.push(Route.Player(LiveArgs(st.source, flat, idx, st.all, st.sourceNames)))
    }

    Column(Modifier.fillMaxSize().padding(top = if (tv) 132.dp else 0.dp)) {
        if (!tv) PhoneHeader("直播")
        if (st.loading && st.all.isEmpty()) { Loading(Modifier.fillMaxSize(), "正在拉直播订阅…"); return@Column }
        if (st.all.isEmpty()) {
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                EmptyHint(
                    st.error.ifBlank { if (st.sourceNames.isEmpty()) "还没有直播订阅" else "还没有直播台" },
                    detail = st.failed.take(5).joinToString("\n") { "${it.first}：${it.second}" }
                        .ifBlank { "导入一份直播订阅（m3u / txt）就能看" }
                )
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    ZxButton("重新加载", primary = false, onClick = { st.reload() })
                    ZxButton("导入订阅", onClick = { app.openImport(com.linas.zxys.ui.settings.ImportSheetKind.Import, com.linas.zxys.ui.settings.ImportMode.LIVE) })
                }
            }
            return@Column
        }
        // 源
        // 0.4.33：电视上直播源行「遥控焦点停哪个就切哪个」（防抖）；「刷新」不跟（只按 OK）
        val srcFollow = rememberFocusFollowRow()
        ZxLazyRow(contentPadding = PaddingValues(horizontal = pad), horizontalArrangement = Arrangement.spacedBy(if (tv) 14.dp else 8.dp), modifier = Modifier.padding(vertical = if (tv) 10.dp else 4.dp).then(if (tv) Modifier.focusFollowRow(srcFollow) else Modifier)) {
            val f = if (tv) srcFollow else null
            val (srcList, srcKeys) = FocusKeys.snapshot(st.sourceNames) { "src:$it" }
            items(srcList.size, key = { srcKeys[it] }) { i -> val s = srcList[i]; ZxChip(s, s == st.source, { st.selectSource(s) }, check = true, focusFollow = f) }
            // 0.2.8：刷新时有反馈（以前点了没任何变化，台多时要等好几秒）
            item { ZxChip(if (st.loading) "刷新中…" else "刷新", false, { if (!st.loading) st.reload() }, dimmed = st.loading, focusFollow = f, followAction = null) }
        }
        if (tv) {
            Row(Modifier.weight(1f).padding(start = pad, end = pad, top = 18.dp), horizontalArrangement = Arrangement.spacedBy(36.dp)) {
                val gl = androidx.compose.foundation.lazy.rememberLazyListState()
                // 分组栏调小给频道网格让地方（Lin 2026-12-17）：280→220dp
                LazyColumn(Modifier.width(220.dp).gentleWheel(gl), state = gl, flingBehavior = rememberZxFling(), verticalArrangement = Arrangement.spacedBy(6.dp), contentPadding = PaddingValues(top = 10.dp, bottom = 40.dp, start = 6.dp, end = 6.dp)) {
                    val (grpList, grpKeys) = FocusKeys.snapshot(st.groups.keys.toList()) { "grp:$it" }
                    items(grpList.size, key = { grpKeys[it] }) { i ->
                        val g = grpList[i]
                        val s = g == curGroup
                        val shape = RoundedCornerShape(14.dp)
                        Row(
                            Modifier.fillMaxWidth().zxFocusable(shape, { st.group = g }, 1.04f, focusRequester = if (g == curGroup) groupFocus else null, glow = false, onHighlight = { if (it) st.group = g })
                                .then(if (s) Modifier.glassSelected(shape, c.accent) else Modifier.liquidGlass(shape, GlassLevel.Clear)).padding(horizontal = 16.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(g, color = if (s) Color.White else c.text, fontSize = 17.sp, fontWeight = if (s) FontWeight.Bold else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            Text("${groups[g]?.size ?: 0}", color = if (s) Color.White.copy(alpha = 0.75f) else c.text3, fontSize = 14.sp)
                        }
                    }
                }
                if (chans.isEmpty()) Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    EmptyHint("这个分组没有台", detail = "换个分组或换个直播源试试")
                } else LazyVerticalGrid(GridCells.Fixed(3), Modifier.weight(1f).gentleWheel(gridState), state = gridState, flingBehavior = rememberZxFling(), contentPadding = PaddingValues(bottom = 60.dp, top = 16.dp, start = 12.dp, end = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(24.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                    val (chanList, chanKeys) = FocusKeys.snapshot(st.groups[curGroup].orEmpty()) { it.name }
                    items(chanList.size, key = { chanKeys[it] }) { i ->
                        ChannelCard(chanList[i], st.epg, tv, focusRequester = if (i == lastIdx) chanFocus else null) { open(chanList[i]) }
                    }
                }
            }
        } else {
            ZxLazyRow(contentPadding = PaddingValues(horizontal = pad), horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 4.dp)) {
                val (grpList, grpKeys) = FocusKeys.snapshot(st.groups.keys.toList()) { "grp:$it" }
                items(grpList.size, key = { grpKeys[it] }) { i -> val g = grpList[i]; ZxChip(g, g == curGroup, { st.group = g }) }
            }
            if (chans.isEmpty()) Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                EmptyHint("这个分组没有台", detail = "换个分组或换个直播源试试")
            } else LazyColumn(Modifier.weight(1f).gentleWheel(listState), state = listState, flingBehavior = rememberZxFling(), contentPadding = PaddingValues(start = pad, end = pad, top = 8.dp, bottom = bottomInset + 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val (chanList, chanKeys) = FocusKeys.snapshot(st.groups[curGroup].orEmpty()) { it.name }
                items(chanList.size, key = { chanKeys[it] }) { i -> ChannelCard(chanList[i], st.epg, tv) { open(chanList[i]) } }
            }
        }
    }
}

@Composable
private fun ChannelCard(
    ch: MergedChannel, epg: Map<String, List<EpgProg>>, tv: Boolean,
    focusRequester: androidx.compose.ui.focus.FocusRequester? = null,
    onClick: () -> Unit,
) {
    val c = ZxTheme.colors
    val shape = RoundedCornerShape(if (tv) 18.dp else 14.dp)
    val (now, next) = remember(epg, ch.name) { EpgStore.nowAndNext(EpgStore.progsFor(epg, ch.name)) }
    var lit by remember { mutableStateOf(false) }
    Column(
        // 卡高定死：EPG 有无都不二次长高，网格行行对齐
        Modifier.fillMaxWidth().height(if (tv) 152.dp else 106.dp)
            .zxFocusable(shape, onClick, 1.06f, focusRequester = focusRequester, onHighlight = { lit = it })
            .liquidGlass(shape, GlassLevel.Regular)
            .padding(horizontal = if (tv) 24.dp else 16.dp, vertical = if (tv) 18.dp else 12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ChannelLogo(ch.name, ch.logo, Modifier.size(width = if (tv) 64.dp else 46.dp, height = if (tv) 38.dp else 28.dp))
            Spacer(Modifier.width(if (tv) 14.dp else 10.dp))
            Text(ch.name, color = if (lit) ZxFocusAmber else c.text, fontSize = if (tv) 23.sp else 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (ch.lines.size > 1) Text("${ch.lines.size} 线", color = c.accent, fontSize = if (tv) 14.sp else 11.sp)
        }
        // 没节目单不每张卡刷一句「暂无节目单」，留空白行占位保高
        Text(now?.title ?: " ", color = c.text2, fontSize = if (tv) 16.sp else 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp))
        Box(Modifier.fillMaxWidth().padding(vertical = 8.dp).height(3.dp)) {
            if (now != null) {
                val frac = ((nowMs() - now.startMs).toFloat() / (now.endMs - now.startMs).coerceAtLeast(1)).coerceIn(0f, 1f)
                GoldProgress(frac, Modifier.fillMaxWidth(), height = 3.dp)
            }
        }
        Text(if (next != null) "下一个 " + next.title else " ", color = c.text3, fontSize = if (tv) 14.sp else 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
