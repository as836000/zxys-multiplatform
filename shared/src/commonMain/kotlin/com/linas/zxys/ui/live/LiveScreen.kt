package com.linas.zxys.ui.live

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
                // 12.30：先认 last_live.json；源被删了落第一个
                source = repo.initialSource(r.channels)
                group = groups.keys.firstOrNull() ?: ""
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
    val chanKeys = remember(chans) { FocusKeys.dedup(chans.map { it.name }) }
    val pad = if (tv) 96.dp else 16.dp

    fun open(ch: MergedChannel) {
        val flat = groups.values.flatten()
        if (flat.isEmpty()) return
        val idx = flat.indexOf(ch).coerceIn(0, flat.size - 1)
        app.push(Route.Player(LiveArgs(st.source, flat, idx, st.all, st.sourceNames)))
    }

    Column(Modifier.fillMaxSize().padding(top = if (tv) 132.dp else 0.dp)) {
        if (!tv) PhoneHeader("直播")
        if (st.loading && st.all.isEmpty()) { Loading(Modifier.fillMaxSize(), "正在拉直播订阅…"); return@Column }
        if (st.all.isEmpty()) {
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                EmptyHint(st.error.ifBlank { "还没有直播台" }, detail = st.failed.take(5).joinToString("\n") { "${it.first}：${it.second}" })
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
            itemsIndexed(st.sourceNames) { _, s -> ZxChip(s, s == st.source, { st.selectSource(s) }, check = true, focusFollow = f) }
            // 0.2.8：刷新时有反馈（以前点了没任何变化，台多时要等好几秒）
            item { ZxChip(if (st.loading) "刷新中…" else "刷新", false, { if (!st.loading) st.reload() }, dimmed = st.loading, focusFollow = f, followAction = null) }
        }
        if (tv) {
            Row(Modifier.weight(1f).padding(start = pad, end = pad, top = 18.dp), horizontalArrangement = Arrangement.spacedBy(36.dp)) {
                val gl = androidx.compose.foundation.lazy.rememberLazyListState()
                // 分组栏调小给频道网格让地方（Lin 2026-12-17）：280→220dp
                LazyColumn(Modifier.width(220.dp).gentleWheel(gl), state = gl, flingBehavior = rememberZxFling(), verticalArrangement = Arrangement.spacedBy(6.dp), contentPadding = PaddingValues(top = 10.dp, bottom = 40.dp, start = 6.dp, end = 6.dp)) {
                    itemsIndexed(groups.keys.toList(), key = { _, g -> g }) { gi, g ->
                        if (gi == 0 && !focusAsked) LaunchedEffect(groups.size) {
                            focusAsked = true
                            kotlinx.coroutines.delay(150)
                            // 0.4.33：从顶部导航切过来（焦点还在导航上）不抢进分组栏
                            if (!TopNavFocus.holding) runCatching { groupFocus.requestFocus() }
                        }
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
                val gg = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
                LazyVerticalGrid(GridCells.Fixed(3), Modifier.weight(1f).gentleWheel(gg), state = gg, flingBehavior = rememberZxFling(), contentPadding = PaddingValues(bottom = 60.dp, top = 16.dp, start = 12.dp, end = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(24.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                    itemsIndexed(chans, key = { i, _ -> chanKeys[i] }) { _, ch -> ChannelCard(ch, st.epg, tv) { open(ch) } }
                }
            }
        } else {
            ZxLazyRow(contentPadding = PaddingValues(horizontal = pad), horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 4.dp)) {
                itemsIndexed(groups.keys.toList()) { _, g -> ZxChip(g, g == curGroup, { st.group = g }) }
            }
            val pl = androidx.compose.foundation.lazy.rememberLazyListState()
            LazyColumn(Modifier.weight(1f).gentleWheel(pl), state = pl, flingBehavior = rememberZxFling(), contentPadding = PaddingValues(start = pad, end = pad, top = 8.dp, bottom = 120.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                itemsIndexed(chans, key = { i, _ -> chanKeys[i] }) { _, ch -> ChannelCard(ch, st.epg, tv) { open(ch) } }
            }
        }
    }
}

@Composable
private fun ChannelCard(ch: MergedChannel, epg: Map<String, List<EpgProg>>, tv: Boolean, onClick: () -> Unit) {
    val c = ZxTheme.colors
    val shape = RoundedCornerShape(if (tv) 18.dp else 14.dp)
    val (now, next) = remember(epg, ch.name) { EpgStore.nowAndNext(EpgStore.progsFor(epg, ch.name)) }
    var lit by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().zxFocusable(shape, onClick, 1.06f, onHighlight = { lit = it })
            .liquidGlass(shape, GlassLevel.Regular)
            .padding(horizontal = if (tv) 24.dp else 16.dp, vertical = if (tv) 20.dp else 12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ChannelLogo(ch.name, ch.logo, Modifier.size(width = if (tv) 64.dp else 46.dp, height = if (tv) 38.dp else 28.dp))
            Spacer(Modifier.width(if (tv) 14.dp else 10.dp))
            Text(ch.name, color = if (lit) ZxFocusAmber else c.text, fontSize = if (tv) 23.sp else 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (ch.lines.size > 1) Text("${ch.lines.size} 线", color = c.accent, fontSize = if (tv) 14.sp else 11.sp)
        }
        Text(now?.title ?: "暂无节目单", color = c.text2, fontSize = if (tv) 16.sp else 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp))
        if (now != null) {
            val frac = ((nowMs() - now.startMs).toFloat() / (now.endMs - now.startMs).coerceAtLeast(1)).coerceIn(0f, 1f)
            GoldProgress(frac, Modifier.fillMaxWidth().padding(vertical = 8.dp), height = 3.dp)
        }
        if (next != null) Text("下一个 " + next.title, color = c.text3, fontSize = if (tv) 14.sp else 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
