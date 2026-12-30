package com.linas.zxys.ui.library

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.linas.zxys.data.Episode
import com.linas.zxys.data.LIBRARY_KIND
import com.linas.zxys.data.PlayLine
import com.linas.zxys.data.VodSource
import com.linas.zxys.music.LxEngine
import com.linas.zxys.music.LxPlatforms
import com.linas.zxys.music.MfEngine
import com.linas.zxys.music.MusicKind
import com.linas.zxys.music.MusicStore
import com.linas.zxys.music.MusicTrack
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.ui.LocalApp
import com.linas.zxys.ui.Route
import com.linas.zxys.ui.home.requestFocusSafely
import com.linas.zxys.ui.kit.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * 0.4.37 资源库「音乐」：洛雪音乐 / MusicFree 一页（照旧 Windows MusicView + ScriptManagerWindow 的流程）：
 * 上面搜歌（洛雪按已启用源声明的平台、MF 按已启用且能搜的插件，胶囊可点掉不搜）；结果点一下从这首起播（下一首照常走）；
 * 下面「管理音源 / 插件」：链接导入（MF 支持订阅 JSON）、启用 / 停用、测试、删除。
 * 不做旧版没有的功能；歌词显示这版没做（见 notes）。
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
    var importText by remember { mutableStateOf("") }
    var importing by remember { mutableStateOf(false) }
    var testMsg by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var confirmDel by remember { mutableStateOf("") }
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { app.updatePosterBg("") }
    LaunchedEffect(Unit) { if (tv) { kotlinx.coroutines.delay(150); requestFocusSafely(first) } }
    // 洛雪：进页先把启用的源初始化一遍，平台胶囊才出得来
    LaunchedEffect(kind) {
        if (kind == MusicKind.LX && store.lxEnabled().any { it.initState != "initialized" }) {
            runCatching { LxEngine.initializeAllEnabled(store) }
            tick++
        }
    }
    val chips: List<Pair<String, String>> = remember(tick) {
        if (kind == MusicKind.LX) store.lxAvailablePlatforms().map { it to LxPlatforms.name(it) }
        else store.mfEnabled().filter { it.hasSearch }.map { it.id to it.name }
    }

    fun doSearch() {
        val q = query.trim()
        if (q.isEmpty() || searching) return
        searching = true
        status = "搜索中…"
        scope.launch {
            val errors = ArrayList<String>()
            val tracks = ArrayList<MusicTrack>()
            try {
                if (kind == MusicKind.LX) {
                    var platforms = store.lxAvailablePlatforms().filter { it !in off }
                    if (platforms.isEmpty() && store.lxEnabled().isNotEmpty()) {
                        LxEngine.initializeAllEnabled(store); tick++
                        platforms = store.lxAvailablePlatforms().filter { it !in off }
                    }
                    if (platforms.isEmpty()) { status = "请先在下面导入并启用洛雪音源脚本"; return@launch }
                    coroutineScope {
                        platforms.map { p -> async { p to runCatching { LxEngine.searchPlatform(store, p, q) } } }.awaitAll()
                    }.forEach { (p, res) ->
                        res.onSuccess { tracks += it }.onFailure { if (it is CancellationException) throw it; errors += "${LxPlatforms.name(p)}：${(it.message ?: "").take(40)}" }
                    }
                } else {
                    val plugins = store.mfEnabled().filter { it.hasSearch && it.id !in off }
                    if (plugins.isEmpty()) { status = "请先在下面导入并启用 MusicFree 插件"; return@launch }
                    coroutineScope {
                        plugins.map { p -> async { p to runCatching { MfEngine.search(store, p.id, q) } } }.awaitAll()
                    }.forEach { (p, res) ->
                        res.onSuccess { tracks += it }.onFailure { if (it is CancellationException) throw it; errors += "${p.name}：${(it.message ?: "").take(40)}" }
                    }
                }
                results = tracks
                status = when {
                    tracks.isEmpty() && errors.isNotEmpty() -> "搜索出错：" + errors.joinToString("；")
                    tracks.isEmpty() -> "没有搜到「$q」"
                    else -> "搜到 ${tracks.size} 首，点一下播放" + (if (errors.isNotEmpty()) "（部分失败：" + errors.joinToString("；") + "）" else "")
                }
            } finally {
                searching = false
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
                    title = eps[idx].name, pic = list[idx].cover, src = src, vodId = "music",
                    lines = listOf(PlayLine(kind.label, eps)), lineIndex = 0, episodes = eps, index = idx, resumeMs = 0L,
                )
            )
        )
    }

    fun doImport() {
        val t = importText.trim()
        if (t.isEmpty() || importing) return
        importing = true
        status = "正在导入…"
        scope.launch {
            try {
                status = if (kind == MusicKind.LX) {
                    val s = if (t.startsWith("http://") || t.startsWith("https://")) LxEngine.importFromUrl(store, t) else LxEngine.importScript(store, t)
                    val init = runCatching { LxEngine.initialize(store, s.id) }
                    "已导入「${s.name}」" + init.fold({ "，支持：" + it.keys.joinToString("、") { p -> LxPlatforms.name(p) }.ifEmpty { "（未声明平台）" } }, { "，但初始化失败：" + (it.message ?: "").take(60) })
                } else {
                    if (t.startsWith("http://") || t.startsWith("https://")) MfEngine.importAuto(store, t).joinToString("；")
                    else MfEngine.importPlugin(store, t).let { "${it.name}：已安装 v${it.version}" }
                }
                importText = ""
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                status = "导入失败：" + (e.message ?: "").take(120)
            } finally {
                importing = false
                tick++
                app.importTick++
            }
        }
    }

    val pad = if (tv) 96.dp else 16.dp
    val listState = rememberLazyListState()
    Column(Modifier.fillMaxSize().padding(top = if (tv) 48.dp else 0.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = pad, end = pad, top = 12.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            if (!tv) { IconCircle(Icons.Outlined.ArrowBackIosNew, { app.pop() }); Spacer(Modifier.width(12.dp)) }
            Column(Modifier.weight(1f)) {
                Text(kind.label, color = c.text, fontSize = if (tv) 30.sp else 20.sp, fontWeight = FontWeight.Black)
                Text(if (kind == MusicKind.LX) "洛雪音乐自定义源（.js）：导入后按平台搜歌" else "MusicFree 插件（.js / 订阅 JSON）：导入后搜歌",
                    color = c.text3, fontSize = if (tv) 15.sp else 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        LazyColumn(
            Modifier.fillMaxSize().gentleWheel(listState), state = listState, flingBehavior = rememberZxFling(),
            contentPadding = PaddingValues(start = pad, end = pad, bottom = if (tv) 60.dp else 120.dp),
            verticalArrangement = Arrangement.spacedBy(if (tv) 14.dp else 10.dp),
        ) {
            item(key = "search") {
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    LibField("歌名 / 歌手", query, { query = it }, Modifier.weight(1f), focusRequester = first)
                    ZxButton(if (searching) "搜索中…" else "搜索", Icons.Outlined.Search, primary = true, onClick = { doSearch() }, modifier = Modifier.padding(bottom = 5.dp))
                }
            }
            if (chips.isNotEmpty()) item(key = "chips") {
                ZxLazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    itemsIndexed(chips, key = { _, p -> p.first }) { _, (k, n) ->
                        ZxChip(n, k !in off, { off = if (k in off) off - k else off + k }, check = true)
                    }
                }
            }
            if (status.isNotEmpty()) item(key = "status") { Text(status, color = c.text2, fontSize = if (tv) 16.sp else 12.sp) }
            itemsIndexed(results, key = { i, t -> "r$i:${t.source}:${t.title}" }) { i, t -> TrackRow(t, onClick = { play(i) }) }

            // ---- 管理音源 / 插件 ----
            item(key = "mgr-title") { SectionTitle(if (kind == MusicKind.LX) "管理音源" else "管理插件", "链接导入；启用、测试、删除") }
            item(key = "import") {
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    LibField(if (kind == MusicKind.LX) "脚本链接（https://…/xxx.js）或粘贴脚本" else "插件 / 订阅链接（.js 或 JSON）或粘贴脚本", importText, { importText = it }, Modifier.weight(1f))
                    ZxButton(if (importing) "导入中…" else "导入", Icons.Outlined.Add, primary = false, onClick = { doImport() }, modifier = Modifier.padding(bottom = 5.dp))
                }
            }
            if (kind == MusicKind.LX) {
                val list = store.lxAll().let { l -> if (tick >= 0) l else l }
                if (list.isEmpty()) item(key = "lx-empty") { Text("还没有洛雪音源。导入 LX Music 自定义源脚本（.js 链接）。", color = c.text3, fontSize = if (tv) 15.sp else 12.sp) }
                itemsIndexed(list, key = { _, s -> "lx:" + s.id }) { _, s ->
                    SourceRow(
                        title = s.name + (if (s.version.isNotEmpty()) " v${s.version}" else ""),
                        sub = (if (s.enabled) s.stateLabel else "已停用") + " · " + s.platformsSummary + (testMsg[s.id]?.let { " · $it" } ?: ""),
                        enabled = s.enabled,
                        deleting = confirmDel == s.id,
                        onToggle = {
                            store.lxUpdate(s.id) { it.copy(enabled = !it.enabled, initState = if (!it.enabled) "uninitialized" else it.initState) }
                            if (s.enabled) LxEngine.unload(s.id)
                            tick++; app.importTick++
                        },
                        onTest = {
                            testMsg = testMsg + (s.id to "测试中…")
                            scope.launch { val m = LxEngine.test(store, s); testMsg = testMsg + (s.id to m); tick++ }
                        },
                        onDelete = {
                            if (confirmDel != s.id) confirmDel = s.id
                            else { LxEngine.unload(s.id); store.lxDelete(s.id); confirmDel = ""; tick++; app.importTick++ }
                        },
                    )
                }
            } else {
                val list = store.mfAll().let { l -> if (tick >= 0) l else l }
                if (list.isEmpty()) item(key = "mf-empty") { Text("还没有 MusicFree 插件。导入插件（.js 链接或订阅 JSON）。", color = c.text3, fontSize = if (tv) 15.sp else 12.sp) }
                itemsIndexed(list, key = { _, p -> "mf:" + p.id }) { _, p ->
                    SourceRow(
                        title = p.name + " v${p.version}",
                        sub = (if (p.enabled) "已启用" else "已停用") + (if (!p.hasSearch) " · 不支持搜索" else "") + (if (p.author.isNotEmpty()) " · ${p.author}" else "") +
                            (testMsg[p.id]?.let { " · $it" } ?: ""),
                        enabled = p.enabled,
                        deleting = confirmDel == p.id,
                        onToggle = { store.mfUpdate(p.id) { it.copy(enabled = !it.enabled) }; MfEngine.unload(p.id); tick++; app.importTick++ },
                        onTest = {
                            testMsg = testMsg + (p.id to "测试中…")
                            scope.launch { testMsg = testMsg + (p.id to MfEngine.test(store, p.id)) }
                        },
                        onDelete = {
                            if (confirmDel != p.id) confirmDel = p.id
                            else { MfEngine.unload(p.id); store.mfDelete(p.id); confirmDel = ""; tick++; app.importTick++ }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun TrackRow(t: MusicTrack, onClick: () -> Unit) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val shape = RoundedCornerShape(if (tv) 16.dp else 12.dp)
    Row(
        Modifier.fillMaxWidth().zxFocusable(shape, onClick, 1.02f, null, glow = false).liquidGlass(shape, GlassLevel.Regular)
            .padding(horizontal = if (tv) 20.dp else 12.dp, vertical = if (tv) 12.dp else 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Outlined.MusicNote, null, tint = c.text3, modifier = Modifier.size(if (tv) 26.dp else 20.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(t.title, color = c.text, fontSize = if (tv) 19.sp else 14.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${t.artist}  [${t.sourceName}]" + (if (t.album.isNotEmpty()) " · ${t.album}" else ""), color = c.text3, fontSize = if (tv) 14.sp else 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (t.durationText.isNotEmpty()) Text(t.durationText, color = c.text3, fontSize = if (tv) 15.sp else 12.sp)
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
