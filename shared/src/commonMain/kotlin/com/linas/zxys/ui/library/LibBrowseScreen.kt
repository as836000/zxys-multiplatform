package com.linas.zxys.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.linas.zxys.data.library.LibEntry
import com.linas.zxys.data.library.LibServer
import com.linas.zxys.data.library.LibKind
import com.linas.zxys.data.library.Library
import com.linas.zxys.data.nowMs
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.ui.LocalApp
import com.linas.zxys.ui.Route
import com.linas.zxys.ui.home.requestFocusSafely
import com.linas.zxys.ui.kit.*
import kotlinx.coroutines.CancellationException

/**
 * 0.4.34 资源库目录页：Emby / Jellyfin 用服务器海报排成海报墙；WebDAV / SMB / FTP 按文件名列表
 *（文件夹在前、视频在后，有同名 jpg / poster.jpg 就显示）。遥控每一行 / 每张卡都能聚焦（琥珀框），OK 进目录或播放。
 */
// 目录页会话缓存：页面栈只画栈顶，进子目录 / 播放后本页整棵销毁；
// listing / 滚动 / 焦点按 服务器+目录 记在这里，返回原样恢复、不重拉（点刷新才重拉，30 分钟后自动重拉但先显示旧的）。
private class LibBrowseCacheEntry(
    var listing: Library.Listing,
    var focusKey: String = "",
    var scrollIndex: Int = 0,
    var scrollOffset: Int = 0,
    var atMs: Long = 0L,
)

private object LibBrowseCache {
    private val map = LinkedHashMap<String, LibBrowseCacheEntry>()
    fun get(key: String): LibBrowseCacheEntry? = map[key]
    fun put(key: String, entry: LibBrowseCacheEntry) {
        map.remove(key)
        map[key] = entry
        while (map.size > 24) map.remove(map.keys.first())
    }
    fun dropServer(serverId: String) {
        map.keys.filter { it.startsWith(serverId + "\u0000") }.forEach { map.remove(it) }
    }
}

@Composable
fun LibBrowseScreen(r: Route.LibBrowse) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val server = remember(r.serverId) { app.libStore.get(r.serverId) }
    val cacheKey = r.serverId + "\u0000" + r.loc
    val cached = remember(cacheKey) { LibBrowseCache.get(cacheKey) }
    var reloadTick by remember { mutableStateOf(0) }
    var loading by remember { mutableStateOf(cached == null) }
    var error by remember { mutableStateOf("") }
    var listing by remember { mutableStateOf(cached?.listing) }
    var lastFocusKey by remember { mutableStateOf(cached?.focusKey.orEmpty()) }
    val target = remember { FocusRequester() }
    val retryFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { app.updatePosterBg("") }
    LaunchedEffect(reloadTick) {
        if (server == null) {
            LibBrowseCache.dropServer(r.serverId)
            loading = false; error = "这个资源已被删除"; return@LaunchedEffect
        }
        // 有缓存且没点刷新、没过期：直接用，不重拉；只把电视焦点送回离开时那一项
        val hit = LibBrowseCache.get(cacheKey)
        if (reloadTick == 0 && hit != null && nowMs() - hit.atMs < 30 * 60_000L) {
            listing = hit.listing; loading = false; error = ""
            if (tv) {
                kotlinx.coroutines.delay(150)
                if (hit.listing.entries.isEmpty()) requestFocusSafely(retryFocus) else requestFocusSafely(target)
            }
            return@LaunchedEffect
        }
        loading = true; error = ""
        try {
            val fresh = Library.list(app.libStore, server, r.loc)
            listing = fresh
            val entry = hit ?: LibBrowseCacheEntry(fresh).also { LibBrowseCache.put(cacheKey, it) }
            entry.listing = fresh; entry.atMs = nowMs()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // 有旧列表时刷新失败不把页面打空：留着旧的，只提示
            if (listing == null) error = e.message ?: "连接失败" else app.toast("刷新失败，显示的是上次的列表")
        }
        loading = false
        if (tv) {
            kotlinx.coroutines.delay(150)
            if (error.isNotEmpty() || listing?.entries?.isEmpty() == true) requestFocusSafely(retryFocus)
            else if (listing != null && !requestFocusSafely(target)) { lastFocusKey = ""; kotlinx.coroutines.delay(150); requestFocusSafely(target) }
        }
    }
    fun rememberFocus(key: String) {
        lastFocusKey = key
        LibBrowseCache.get(cacheKey)?.focusKey = key
    }
    val pad = if (tv) 96.dp else 16.dp
    Column(
        Modifier.fillMaxSize()
            .then(if (!tv) Modifier.windowInsetsPadding(WindowInsets.statusBars) else Modifier)
            .padding(top = if (tv) 48.dp else 0.dp)
    ) {
        Row(Modifier.fillMaxWidth().padding(start = pad, end = pad, top = 12.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            if (!LocalZxLayout.current.isTvDevice) { IconCircle(Icons.Outlined.ArrowBackIosNew, { app.pop() }, size = if (tv) 60.dp else 44.dp); Spacer(Modifier.width(12.dp)) }
            server?.let { KindBadge(it.kind, if (tv) 40.dp else 30.dp); Spacer(Modifier.width(12.dp)) }
            Column(Modifier.weight(1f)) {
                Text(r.title, color = c.text, fontSize = if (tv) 30.sp else 20.sp, fontWeight = FontWeight.Black, maxLines = 1, overflow = TextOverflow.Ellipsis)
                // 副标题去重复：标题已经是服务器名（根目录）时不再重复一遍；子目录只显示服务器名，不拼一长串路径
                val sub = server?.displayName?.takeIf { it.isNotBlank() && it != r.title }.orEmpty()
                if (sub.isNotEmpty()) Text(sub, color = c.text3, fontSize = if (tv) 15.sp else 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (loading && listing != null) {
                androidx.compose.material3.CircularProgressIndicator(color = c.accent, strokeWidth = 2.dp, modifier = Modifier.size(if (tv) 24.dp else 18.dp))
                Spacer(Modifier.width(12.dp))
            }
            IconCircle(Icons.Outlined.Refresh, { if (!loading) reloadTick++ })
        }
        val l = listing
        when {
            loading && l == null -> Loading(Modifier.fillMaxSize(), "正在连接…")
            error.isNotEmpty() -> Column(Modifier.fillMaxSize().padding(horizontal = pad), horizontalAlignment = Alignment.CenterHorizontally) {
                Spacer(Modifier.height(if (tv) 80.dp else 48.dp))
                EmptyHint(error, Modifier.fillMaxWidth(), errorHint(server?.kind))
                Spacer(Modifier.height(16.dp))
                ZxButton("重试", Icons.Outlined.Refresh, primary = true, onClick = { reloadTick++ }, focusRequester = retryFocus)
            }
            l == null || server == null -> {}
            l.entries.isEmpty() -> Column(Modifier.fillMaxSize().padding(horizontal = pad), horizontalAlignment = Alignment.CenterHorizontally) {
                Spacer(Modifier.height(if (tv) 80.dp else 48.dp))
                EmptyHint("这里没有文件夹或视频", Modifier.fillMaxWidth(), "只列文件夹和常见视频格式；刚加的文件点重试刷新")
                Spacer(Modifier.height(16.dp))
                ZxButton("重试", Icons.Outlined.Refresh, primary = true, onClick = { reloadTick++ }, focusRequester = retryFocus)
            }
            server.kind.isMediaServer || server.kind == LibKind.Plex -> PosterGrid(server, r, l.entries, lastFocusKey, cached, target) { rememberFocus(it) }
            else -> FileList(server, r, l, lastFocusKey, cached, target) { rememberFocus(it) }
        }
    }
}

// 错误提示按类型说：云盘没有地址 / 端口 / 同一网络，别拿服务器那套误导
private fun errorHint(kind: LibKind?): String = when {
    kind == null -> ""
    kind.isDrive -> "检查账号登录状态和网络；登录过期就回资源库编辑里重新登录"
    kind == LibKind.Plex -> "检查服务器地址和 Token；设备要能连到这台 Plex 服务器"
    else -> "检查地址、端口、账号；设备要和服务器在同一网络"
}

@Composable
private fun PosterGrid(s: LibServer, r: Route.LibBrowse, entries: List<LibEntry>, lastFocusKey: String, cached: LibBrowseCacheEntry?, target: FocusRequester, onFocus: (String) -> Unit) {
    val app = LocalApp.current
    val tv = LocalZxLayout.current.tv
    val pad = if (tv) 96.dp else 16.dp
    // 首次进来 cached 还是空的（列表刚拉回来才建缓存条目），这里再查一次拿到条目存滚动
    val entry = cached ?: remember(s.id, r.loc) { LibBrowseCache.get(s.id + "\u0000" + r.loc) }
    val grid = rememberLazyGridState(
        initialFirstVisibleItemIndex = entry?.scrollIndex?.coerceIn(0, (entries.size - 1).coerceAtLeast(0)) ?: 0,
        initialFirstVisibleItemScrollOffset = entry?.scrollOffset ?: 0,
    )
    LaunchedEffect(grid) {
        androidx.compose.runtime.snapshotFlow { grid.firstVisibleItemIndex to grid.firstVisibleItemScrollOffset }
            .collect { (i, o) -> entry?.let { it.scrollIndex = i; it.scrollOffset = o } }
    }
    val keys = remember(entries) { FocusKeys.dedup(entries.map { it.loc.ifBlank { it.name } }) }
    val focusIdx = keys.indexOf(lastFocusKey).takeIf { it >= 0 } ?: 0
    LaunchedEffect(Unit) {
        if (tv && entries.isNotEmpty()) {
            kotlinx.coroutines.delay(200)
            if (!requestFocusSafely(target)) {
                runCatching { grid.scrollToItem(focusIdx) }
                kotlinx.coroutines.delay(120)
                requestFocusSafely(target)
            }
        }
    }
    LazyVerticalGrid(
        columns = if (tv) GridCells.Fixed(7) else GridCells.Adaptive(104.dp),
        state = grid,
        modifier = Modifier.gentleWheel(grid),
        flingBehavior = rememberZxFling(),
        contentPadding = PaddingValues(start = pad, end = pad, top = if (tv) 16.dp else 4.dp, bottom = if (tv) 60.dp else 120.dp),
        horizontalArrangement = Arrangement.spacedBy(if (tv) 34.dp else 12.dp),
        verticalArrangement = Arrangement.spacedBy(if (tv) 30.dp else 16.dp),
    ) {
        val (entryList, entryKeys) = FocusKeys.snapshot(entries) { it.loc.ifBlank { it.name } }
        itemsIndexed(entryList, key = { i, _ -> entryKeys[i] }) { i, e ->
            PosterCard(
                e.name,
                listOfNotNull(e.year.takeIf { it > 0 }?.toString(), if (e.isDir) "文件夹" else null).joinToString(" · "),
                e.poster, "", Dp.Unspecified,
                onClick = { openEntry(app, s, r.loc, r.title, entries, e) },
                focusRequester = if (i == focusIdx) target else null,
                onFocus = { onFocus(entryKeys[i]) },
            )
        }
    }
}

@Composable
private fun FileList(s: LibServer, r: Route.LibBrowse, l: Library.Listing, lastFocusKey: String, cached: LibBrowseCacheEntry?, target: FocusRequester, onFocus: (String) -> Unit) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val pad = if (tv) 96.dp else 16.dp
    val entries = l.entries
    val headerCount = if (l.folderPoster.isNotEmpty()) 1 else 0
    val entry = cached ?: remember(s.id, r.loc) { LibBrowseCache.get(s.id + "\u0000" + r.loc) }
    val state = rememberLazyListState(
        initialFirstVisibleItemIndex = entry?.scrollIndex?.coerceIn(0, (entries.size + headerCount - 1).coerceAtLeast(0)) ?: 0,
        initialFirstVisibleItemScrollOffset = entry?.scrollOffset ?: 0,
    )
    LaunchedEffect(state) {
        androidx.compose.runtime.snapshotFlow { state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset }
            .collect { (i, o) -> entry?.let { it.scrollIndex = i; it.scrollOffset = o } }
    }
    val keys = remember(entries) { FocusKeys.dedup(entries.map { it.loc.ifBlank { it.name } }) }
    val focusIdx = keys.indexOf(lastFocusKey).takeIf { it >= 0 } ?: 0
    LaunchedEffect(Unit) {
        if (tv && entries.isNotEmpty()) {
            kotlinx.coroutines.delay(200)
            if (!requestFocusSafely(target)) {
                runCatching { state.scrollToItem(focusIdx + headerCount) }
                kotlinx.coroutines.delay(120)
                requestFocusSafely(target)
            }
        }
    }
    val headers = remember(s) { Library.requestHeaders(s) }
    LazyColumn(
        Modifier.fillMaxSize().gentleWheel(state),
        state = state,
        flingBehavior = rememberZxFling(),
        contentPadding = PaddingValues(start = pad, end = pad, top = 4.dp, bottom = if (tv) 60.dp else 120.dp),
        verticalArrangement = Arrangement.spacedBy(if (tv) 12.dp else 8.dp),
    ) {
        if (l.folderPoster.isNotEmpty()) item(key = "poster") {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 6.dp)) {
                LibImage(l.folderPoster, headers, Modifier.width(if (tv) 150.dp else 96.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(12.dp)), r.title)
                Spacer(Modifier.width(18.dp))
                Text(r.title, color = c.text, fontSize = if (tv) 24.sp else 17.sp, fontWeight = FontWeight.Bold, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
        }
        val (entryList, entryKeys) = FocusKeys.snapshot(entries) { it.loc.ifBlank { it.name } }
        itemsIndexed(entryList, key = { i, _ -> entryKeys[i] }) { i, e ->
            val shape = RoundedCornerShape(if (tv) 16.dp else 12.dp)
            var lit by remember { mutableStateOf(false) }
            Row(
                Modifier.fillMaxWidth()
                    .zxFocusable(shape, { openEntry(app, s, r.loc, r.title, entries, e) }, 1.02f, if (i == focusIdx) target else null, glow = false,
                        onHighlight = { lit = it; if (it) onFocus(entryKeys[i]) })
                    .liquidGlass(shape, GlassLevel.Clear)
                    .padding(horizontal = if (tv) 18.dp else 12.dp, vertical = if (tv) 12.dp else 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val thumbW = if (tv) 52.dp else 40.dp
                if (e.poster.isNotEmpty()) {
                    LibImage(e.poster, headers, Modifier.width(thumbW).aspectRatio(2f / 3f).clip(RoundedCornerShape(8.dp)), e.name)
                } else {
                    Box(Modifier.width(thumbW).aspectRatio(1f).clip(RoundedCornerShape(10.dp)).background(Color.White.copy(alpha = 0.08f)), contentAlignment = Alignment.Center) {
                        Icon(if (e.isDir) Icons.Outlined.Folder else Icons.Outlined.Movie, null, tint = if (e.isDir) c.accent else c.text2, modifier = Modifier.size(thumbW * 0.6f))
                    }
                }
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(e.name, color = if (lit) ZxFocusAmber else c.text, fontSize = if (tv) 20.sp else 15.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (!e.isDir && e.size > 0) Text(sizeLabel(e.size), color = c.text3, fontSize = if (tv) 14.sp else 11.sp, modifier = Modifier.padding(top = 2.dp))
                }
                if (e.isDir) Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, tint = c.text3, modifier = Modifier.size(if (tv) 28.dp else 22.dp))
                else Icon(Icons.Outlined.PlayArrow, null, tint = c.accent, modifier = Modifier.size(if (tv) 28.dp else 22.dp))
            }
        }
    }
}

fun sizeLabel(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return "${(kb * 10).toLong() / 10.0} KB"
    val mb = kb / 1024
    if (mb < 1024) return "${(mb * 10).toLong() / 10.0} MB"
    return "${(mb / 1024 * 100).toLong() / 100.0} GB"
}

/** 资源库图片：WebDAV 要带 Basic 认证头（PosterUrl 不认 Authorization），其余照常 ZxImage。 */
@Composable
internal fun LibImage(url: String, headers: Map<String, String>, modifier: Modifier, placeholder: String) {
    if (headers.isEmpty()) { ZxImage(url, modifier, placeholderText = placeholder); return }
    val c = ZxTheme.colors
    var failed by remember(url) { mutableStateOf(false) }
    Box(modifier.background(Brush.linearGradient(listOf(Color(0xFF2A2418), Color(0xFF111217)))), contentAlignment = Alignment.Center) {
        if (failed) Text(placeholder.take(1), color = c.accent.copy(alpha = 0.45f), fontSize = 22.sp, fontWeight = FontWeight.Black)
        else {
            val ctx = coil3.compose.LocalPlatformContext.current
            val req = remember(url, headers) { posterRequest(ctx, com.linas.zxys.data.PosterUrl.Candidate(url, headers)) }
            AsyncImage(req, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, onError = { failed = true })
        }
    }
}
