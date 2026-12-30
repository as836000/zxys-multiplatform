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
import androidx.compose.runtime.saveable.rememberSaveable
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
import com.linas.zxys.data.library.Library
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
@Composable
fun LibBrowseScreen(r: Route.LibBrowse) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val server = remember(r.serverId) { app.libStore.get(r.serverId) }
    var reloadTick by remember { mutableStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf("") }
    var listing by remember { mutableStateOf<Library.Listing?>(null) }
    var lastFocus by rememberSaveable { mutableStateOf(0) }
    val target = remember { FocusRequester() }
    val retryFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { app.updatePosterBg("") }
    LaunchedEffect(reloadTick) {
        if (server == null) { loading = false; error = "这个资源已被删除"; return@LaunchedEffect }
        loading = true; error = ""
        try {
            listing = Library.list(app.libStore, server, r.loc)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            error = e.message ?: "连接失败"
        }
        loading = false
        if (tv) {
            kotlinx.coroutines.delay(150)
            if (error.isNotEmpty()) requestFocusSafely(retryFocus)
            else if (!requestFocusSafely(target)) { lastFocus = 0; kotlinx.coroutines.delay(150); requestFocusSafely(target) }
        }
    }
    val pad = if (tv) 96.dp else 16.dp
    Column(Modifier.fillMaxSize().padding(top = if (tv) 48.dp else 0.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = pad, end = pad, top = 12.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            if (!tv) { IconCircle(Icons.Outlined.ArrowBackIosNew, { app.pop() }); Spacer(Modifier.width(12.dp)) }
            server?.let { KindBadge(it.kind, if (tv) 40.dp else 30.dp); Spacer(Modifier.width(12.dp)) }
            Column(Modifier.weight(1f)) {
                Text(r.title, color = c.text, fontSize = if (tv) 30.sp else 20.sp, fontWeight = FontWeight.Black, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val sub = server?.let { s -> if (s.kind.isMediaServer || s.kind == com.linas.zxys.data.library.LibKind.Plex || s.kind.isDrive) s.displayName else s.displayName + (if (r.loc.isNotEmpty()) " / " + r.loc else "") }.orEmpty()
                if (sub.isNotEmpty()) Text(sub, color = c.text3, fontSize = if (tv) 15.sp else 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        val l = listing
        when {
            loading && l == null -> Loading(Modifier.fillMaxSize(), "正在连接…")
            error.isNotEmpty() -> Column(Modifier.fillMaxSize().padding(horizontal = pad), horizontalAlignment = Alignment.CenterHorizontally) {
                Spacer(Modifier.height(if (tv) 80.dp else 48.dp))
                EmptyHint(error, Modifier.fillMaxWidth(), "检查地址、端口、账号；设备要和服务器在同一网络")
                Spacer(Modifier.height(16.dp))
                ZxButton("重试", Icons.Outlined.Refresh, primary = true, onClick = { reloadTick++ }, focusRequester = retryFocus)
            }
            l == null || server == null -> {}
            l.entries.isEmpty() -> EmptyHint("这里没有文件夹或视频", Modifier.fillMaxSize(), "只列文件夹和常见视频格式")
            server.kind.isMediaServer || server.kind == com.linas.zxys.data.library.LibKind.Plex -> PosterGrid(server, r, l.entries, lastFocus, target) { lastFocus = it }
            else -> FileList(server, r, l, lastFocus, target) { lastFocus = it }
        }
    }
}

@Composable
private fun PosterGrid(s: LibServer, r: Route.LibBrowse, entries: List<LibEntry>, lastFocus: Int, target: FocusRequester, onFocus: (Int) -> Unit) {
    val app = LocalApp.current
    val tv = LocalZxLayout.current.tv
    val pad = if (tv) 96.dp else 16.dp
    val grid = rememberLazyGridState()
    val focusIdx = lastFocus.coerceIn(0, (entries.size - 1).coerceAtLeast(0))
    LazyVerticalGrid(
        columns = if (tv) GridCells.Fixed(7) else GridCells.Adaptive(104.dp),
        state = grid,
        modifier = Modifier.gentleWheel(grid),
        flingBehavior = rememberZxFling(),
        contentPadding = PaddingValues(start = pad, end = pad, top = if (tv) 16.dp else 4.dp, bottom = if (tv) 60.dp else 120.dp),
        horizontalArrangement = Arrangement.spacedBy(if (tv) 34.dp else 12.dp),
        verticalArrangement = Arrangement.spacedBy(if (tv) 30.dp else 16.dp),
    ) {
        itemsIndexed(entries, key = { i, e -> "$i:${e.loc}" }) { i, e ->
            PosterCard(
                e.name,
                listOfNotNull(e.year.takeIf { it > 0 }?.toString(), if (e.isDir) "文件夹" else null).joinToString(" · "),
                e.poster, "", Dp.Unspecified,
                onClick = { openEntry(app, s, r.loc, r.title, entries, e) },
                focusRequester = if (i == focusIdx) target else null,
                onFocus = { onFocus(i) },
            )
        }
    }
}

@Composable
private fun FileList(s: LibServer, r: Route.LibBrowse, l: Library.Listing, lastFocus: Int, target: FocusRequester, onFocus: (Int) -> Unit) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val pad = if (tv) 96.dp else 16.dp
    val state = rememberLazyListState()
    val entries = l.entries
    val focusIdx = lastFocus.coerceIn(0, (entries.size - 1).coerceAtLeast(0))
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
        itemsIndexed(entries, key = { i, e -> "$i:${e.loc}" }) { i, e ->
            val shape = RoundedCornerShape(if (tv) 16.dp else 12.dp)
            var lit by remember { mutableStateOf(false) }
            Row(
                Modifier.fillMaxWidth()
                    .zxFocusable(shape, { openEntry(app, s, r.loc, r.title, entries, e) }, 1.02f, if (i == focusIdx) target else null, glow = false,
                        onHighlight = { lit = it; if (it) onFocus(i) })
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
