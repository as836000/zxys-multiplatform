package com.linas.zxys.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.linas.zxys.data.library.LibEntry
import com.linas.zxys.data.library.LibKind
import com.linas.zxys.data.library.LibServer
import com.linas.zxys.data.library.Library
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.ui.AppModel
import com.linas.zxys.ui.HomeTab
import com.linas.zxys.ui.LocalApp
import com.linas.zxys.ui.Route
import com.linas.zxys.ui.cast.TvOverlayWindow
import com.linas.zxys.ui.home.requestFocusSafely
import com.linas.zxys.ui.kit.*
import com.linas.zxys.ui.settings.ImportMode
import com.linas.zxys.ui.settings.ImportSheetKind

/**
 * 0.4.34「资源库」页（底栏 / 电视顶部导航，替掉「收藏」入口；收藏数据与详情页收藏按钮不动）。
 * 参照用户截图：大标题「资源库」+ 右上「＋」添加；「媒体库」= 海报刮削与展示（这版用 Emby/Jellyfin 服务器自带海报）；
 * 下面是已添加的资源；「IPTV」复用现有直播（m3u / txt 订阅）入口，不另造直播逻辑。
 */
@Composable
fun LibraryTab() {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    var servers by remember { mutableStateOf(app.libStore.load()) }
    var plusOpen by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<LibEditReq?>(null) }
    var latest by remember { mutableStateOf<List<Pair<LibServer, LibEntry>>>(emptyList()) }
    var latestLoading by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { app.updatePosterBg("") }
    LaunchedEffect(servers) {
        val media = servers.filter { it.kind.isMediaServer }
        if (media.isEmpty()) { latest = emptyList(); return@LaunchedEffect }
        latestLoading = true
        latest = runCatching { Library.latest(app.libStore, media) }.getOrDefault(emptyList())
        latestLoading = false
    }
    val plusFocus = remember { FocusRequester() }
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        if (tv) {
            kotlinx.coroutines.delay(150)
            if (TopNavFocus.holding) return@LaunchedEffect // 0.4.33：从顶部导航切过来，焦点留在导航
            if (!requestFocusSafely(firstFocus)) requestFocusSafely(plusFocus)
        }
    }
    val pad = if (tv) 96.dp else 16.dp
    val list = rememberLazyListState()
    LazyColumn(
        Modifier.fillMaxSize().gentleWheel(list),
        state = list,
        flingBehavior = rememberZxFling(),
        contentPadding = PaddingValues(start = pad, end = pad, top = if (tv) 132.dp else 8.dp, bottom = if (tv) 60.dp else 120.dp),
        verticalArrangement = Arrangement.spacedBy(if (tv) 18.dp else 12.dp),
    ) {
        item(key = "head") {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = if (tv) 8.dp else 4.dp)) {
                Text("资源库", color = c.text, fontSize = if (tv) 34.sp else 30.sp, fontWeight = FontWeight.Black)
                Spacer(Modifier.weight(1f))
                IconCircle(Icons.Outlined.Add, { plusOpen = true }, focusRequester = plusFocus)
            }
        }
        // ---- 媒体库：海报刮削与展示 ----
        item(key = "media-title") { SectionTitle("媒体库", "海报刮削与展示") }
        item(key = "media") {
            when {
                latest.isNotEmpty() -> ZxLazyRow(horizontalArrangement = Arrangement.spacedBy(if (tv) 28.dp else 12.dp)) {
                    itemsIndexed(latest, key = { i, p -> "$i:${p.first.id}:${p.second.loc}" }) { i, (s, e) ->
                        PosterCard(
                            e.name, if (e.year > 0) "${e.year} · ${s.displayName}" else s.displayName, e.poster, "",
                            if (tv) 168.dp else 104.dp,
                            onClick = { openEntry(app, s, "", e.name, listOf(e), e) },
                            focusRequester = if (i == 0) firstFocus else null,
                        )
                    }
                }
                latestLoading -> Loading(Modifier.fillMaxWidth().height(if (tv) 160.dp else 120.dp), "正在读取海报…")
                else -> InfoCard(
                    if (servers.any { it.kind.isMediaServer }) "媒体服务器没有返回最近添加的影片"
                    else "添加 Emby / Jellyfin 后，这里按服务器刮削好的海报展示影片",
                    "WebDAV / SMB / FTP 进入后按文件名列出，文件夹里有 poster.jpg / folder.jpg 会当海报",
                )
            }
        }
        // ---- 已添加的资源 ----
        item(key = "srv-title") { SectionTitle("我的资源", if (servers.isEmpty()) "" else "OK 进入，右侧按钮编辑") }
        if (servers.isEmpty()) {
            item(key = "srv-empty") {
                Row(Modifier.fillMaxWidth()) {
                    ZxButton("添加资源", Icons.Outlined.Add, primary = true, onClick = { plusOpen = true }, focusRequester = if (latest.isEmpty()) firstFocus else null)
                }
            }
        }
        itemsIndexed(servers, key = { _, s -> "srv:" + s.id }) { i, s ->
            ServerRow(
                s,
                focusRequester = if (i == 0 && latest.isEmpty()) firstFocus else null,
                onOpen = {
                    if (!Library.supported(s.kind)) app.toast("这台设备暂不支持 ${s.kind.label}")
                    else app.push(Route.LibBrowse(s.id, "", s.displayName))
                },
                onEdit = { editing = LibEditReq(s.kind, s) },
            )
        }
        // ---- IPTV：复用直播 ----
        item(key = "iptv-title") { SectionTitle("IPTV", "直播源（m3u / txt 订阅）") }
        item(key = "iptv") {
            val subs = remember(app.importTick) { runCatching { app.stores.loadLiveSubs().size }.getOrDefault(0) }
            Column {
                Text(
                    if (subs > 0) "已有 $subs 个直播订阅，在「直播」里看" else "还没有直播订阅：添加 m3u / txt 地址后在「直播」里看",
                    color = c.text2, fontSize = if (tv) 17.sp else 13.sp,
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(if (tv) 18.dp else 10.dp)) {
                    ZxButton("打开直播", Icons.Outlined.LiveTv, primary = false, onClick = { app.tab = HomeTab.Live })
                    ZxButton("添加直播订阅", Icons.Outlined.Add, primary = false, onClick = { app.openImport(ImportSheetKind.Import, ImportMode.LIVE) })
                }
            }
        }
    }
    if (plusOpen) PlusMenu(onClose = { plusOpen = false }) { k -> plusOpen = false; editing = LibEditReq(k, null) }
    editing?.let { req ->
        key(req) {
            LibEditSheet(req, onClose = { editing = null }) { saved, deleted, isNew ->
                editing = null
                servers = app.libStore.load()
                if (saved != null && isNew) app.push(Route.LibBrowse(saved.id, "", saved.displayName))
                if (deleted) app.toast("已删除")
            }
        }
    }
}

@Composable
private fun InfoCard(title: String, sub: String) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    Column(
        Modifier.fillMaxWidth().liquidGlass(RoundedCornerShape(if (tv) 22.dp else 18.dp), GlassLevel.Regular)
            .padding(horizontal = if (tv) 26.dp else 16.dp, vertical = if (tv) 22.dp else 14.dp)
    ) {
        Text(title, color = c.text, fontSize = if (tv) 19.sp else 14.sp, fontWeight = FontWeight.Bold)
        if (sub.isNotBlank()) Text(sub, color = c.text3, fontSize = if (tv) 15.sp else 12.sp, modifier = Modifier.padding(top = 6.dp))
    }
}

/** 类型小图标（彩色圆角方块 + 图形；不用各家商标图）。 */
@Composable
internal fun KindBadge(k: LibKind, size: Dp) {
    val (color, icon) = kindLook(k)
    Box(Modifier.size(size).clip(RoundedCornerShape(size * 0.26f)).background(color), contentAlignment = Alignment.Center) {
        Icon(icon, null, tint = Color.White, modifier = Modifier.size(size * 0.58f))
    }
}

internal fun kindLook(k: LibKind): Pair<Color, ImageVector> = when (k) {
    LibKind.WebDav -> Color(0xFF4CAF50) to Icons.Outlined.Folder
    LibKind.Smb -> Color(0xFFE5435A) to Icons.Outlined.Folder
    LibKind.Ftp -> Color(0xFFF0883E) to Icons.Outlined.Folder
    LibKind.Emby -> Color(0xFF52B54B) to Icons.Outlined.PlayArrow
    LibKind.Jellyfin -> Color(0xFF7B5BD6) to Icons.Outlined.Movie
}

@Composable
private fun ServerRow(s: LibServer, focusRequester: FocusRequester?, onOpen: () -> Unit, onEdit: () -> Unit) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val shape = RoundedCornerShape(if (tv) 18.dp else 14.dp)
    val ok = Library.supported(s.kind)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (tv) 16.dp else 10.dp)) {
        Row(
            Modifier.weight(1f).zxFocusable(shape, onOpen, 1.02f, focusRequester, glow = false)
                .liquidGlass(shape, GlassLevel.Regular)
                .padding(horizontal = if (tv) 22.dp else 14.dp, vertical = if (tv) 16.dp else 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            KindBadge(s.kind, if (tv) 44.dp else 36.dp)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(s.displayName, color = if (ok) c.text else c.text3, fontSize = if (tv) 20.sp else 15.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val who = if (s.anonymous || s.user.isBlank()) "匿名" else s.user
                Text(
                    s.kind.label + " · " + s.addressLabel + " · " + who + (if (ok) "" else " · 本机暂不支持"),
                    color = c.text3, fontSize = if (tv) 14.sp else 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 3.dp),
                )
            }
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, tint = c.text3, modifier = Modifier.size(if (tv) 28.dp else 22.dp))
        }
        IconCircle(Icons.Outlined.Edit, onEdit)
    }
}

/* ---------------- ＋ 菜单 ---------------- */

/** 右上「＋」：只列本机能用的类型（iOS 没有 SMB / FTP）。Plex、网盘等这版不显示入口。 */
@Composable
private fun PlusMenu(onClose: () -> Unit, onPick: (LibKind) -> Unit) = TvOverlayWindow(onClose) { inWindow ->
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    ZxBackHandler { onClose() }
    val kinds = Library.supportedKinds()
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { kotlinx.coroutines.delay(80); requestFocusSafely(first) }
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = if (inWindow) 0.12f else 0.45f))
            .pointerInput(Unit) { detectTapGestures { onClose() } },
        contentAlignment = if (tv) Alignment.Center else Alignment.TopEnd,
    ) {
        Column(
            Modifier.padding(top = if (tv) 0.dp else 64.dp, end = if (tv) 0.dp else 14.dp)
                .widthIn(min = if (tv) 420.dp else 240.dp)
                .liquidGlass(RoundedCornerShape(if (tv) 26.dp else 24.dp), GlassLevel.Thick, 0.94f)
                .pointerInput(Unit) { detectTapGestures { } }
                .verticalScroll(rememberScrollState())
                .padding(vertical = if (tv) 16.dp else 8.dp, horizontal = if (tv) 14.dp else 8.dp),
        ) {
            Text("添加资源", color = c.text2, fontSize = if (tv) 16.sp else 12.sp, modifier = Modifier.padding(start = 14.dp, top = 4.dp, bottom = 6.dp))
            kinds.forEachIndexed { i, k ->
                if (i > 0 && k.isMediaServer && !kinds[i - 1].isMediaServer) {
                    Box(Modifier.padding(horizontal = 14.dp, vertical = 6.dp).fillMaxWidth().height(1.dp).background(Color.White.copy(alpha = 0.12f)))
                }
                val shape = RoundedCornerShape(if (tv) 16.dp else 14.dp)
                Row(
                    Modifier.fillMaxWidth().zxFocusable(shape, { onPick(k) }, 1.03f, if (i == 0) first else null, glow = false)
                        .clip(shape)
                        .padding(horizontal = 14.dp, vertical = if (tv) 12.dp else 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    KindBadge(k, if (tv) 46.dp else 36.dp)
                    Spacer(Modifier.width(16.dp))
                    Text(k.label, color = c.text, fontSize = if (tv) 24.sp else 19.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

/* ---------------- 添加 / 编辑 ---------------- */

data class LibEditReq(val kind: LibKind, val existing: LibServer?)

@Composable
private fun LibEditSheet(req: LibEditReq, onClose: () -> Unit, onDone: (saved: LibServer?, deleted: Boolean, isNew: Boolean) -> Unit) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val k = req.kind
    val e = req.existing
    var name by remember { mutableStateOf(e?.name ?: "") }
    var address by remember { mutableStateOf(e?.let { (if (it.https && it.kind.httpBased) "https://" else "") + it.host } ?: "") }
    var port by remember { mutableStateOf(e?.port?.takeIf { it > 0 }?.toString() ?: "") }
    var path by remember { mutableStateOf(e?.path ?: "") }
    var anonymous by remember { mutableStateOf(e?.anonymous ?: false) }
    var user by remember { mutableStateOf(e?.user ?: "") }
    var password by remember { mutableStateOf(e?.password ?: "") }
    var msg by remember { mutableStateOf("") }
    var confirmDelete by remember { mutableStateOf(false) }
    val firstFocus = remember { FocusRequester() }
    ZxBackHandler { onClose() }
    LaunchedEffect(Unit) { if (tv) { kotlinx.coroutines.delay(120); requestFocusSafely(firstFocus) } }
    com.linas.zxys.ui.cast.SheetFrame(onClose, widthTv = 0.62f) {
        com.linas.zxys.ui.cast.SheetTitle(
            (if (e == null) "添加 " else "编辑 ") + k.label,
            when (k) {
                LibKind.WebDav -> "地址可带协议，如 https://nas.local:5006；路径填 WebDAV 目录（可空）"
                LibKind.Smb -> "地址填 NAS 的 IP 或名字；路径第一段是共享名，如 movies 或 movies/电影（SMB2/3）"
                LibKind.Ftp -> "地址填 IP 或域名；路径是起始目录（可空）"
                LibKind.Emby, LibKind.Jellyfin -> "地址如 192.168.1.5 或 https://emby.example.com；默认端口 8096"
            },
        )
        LibField("名称（可空）", name, { name = it }, focusRequester = firstFocus)
        LibField("地址", address, { address = it })
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            LibField("端口（默认 ${if (k == LibKind.WebDav) "80/443" else k.defaultPort.toString()}）", port, { port = it.filter { ch -> ch.isDigit() }.take(5) }, Modifier.weight(0.4f), number = true)
            LibField(
                when (k) {
                    LibKind.Smb -> "共享名/子目录"
                    LibKind.WebDav -> "路径（可空，如 dav）"
                    LibKind.Ftp -> "起始目录（可空）"
                    else -> "子路径（反代才填）"
                },
                path, { path = it }, Modifier.weight(0.6f),
            )
        }
        if (!k.isMediaServer) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 6.dp)) {
                ZxChip("匿名访问", anonymous, { anonymous = !anonymous }, check = true)
                Spacer(Modifier.width(12.dp))
                Text(if (anonymous) "不填账号（游客 / anonymous）" else "需要账号就填下面两项", color = c.text3, fontSize = if (tv) 15.sp else 12.sp)
            }
        }
        if (!anonymous || k.isMediaServer) {
            LibField(if (k == LibKind.Smb) "用户名（域账号写 域\\用户）" else "用户名", user, { user = it })
            LibField("密码" + if (k.isMediaServer) "（没设可空）" else "", password, { password = it }, password = true)
        }
        if (msg.isNotBlank()) Text(
            msg, color = Color(0xFFFF8A80), fontSize = if (tv) 16.sp else 12.sp,
            modifier = Modifier.padding(top = 8.dp).fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Color.Black.copy(alpha = 0.25f)).padding(10.dp)
        )
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            ZxButton("保存", primary = true, onClick = {
                val s = LibServer.fromForm(e?.id ?: "", k, name, address, port, path, user, password, anonymous)
                msg = validate(s)
                if (msg.isEmpty()) {
                    app.libStore.upsert(s)
                    com.linas.zxys.data.library.EmbyClient.forget(s.id)
                    onDone(s, false, e == null)
                }
            })
            ZxButton("取消", primary = false, onClick = onClose)
            if (e != null) ZxButton(if (confirmDelete) "再按一次确认删除" else "删除", primary = false, onClick = {
                if (!confirmDelete) confirmDelete = true
                else {
                    app.libStore.delete(e.id)
                    com.linas.zxys.data.library.EmbyClient.forget(e.id)
                    onDone(null, true, false)
                }
            })
        }
        Text("账号密码只存在本机，不上传、不写进日志", color = c.text3, fontSize = if (tv) 14.sp else 11.sp, modifier = Modifier.padding(top = 12.dp))
    }
}

/** 表单校验（纯函数，单测用）：空串 = 通过。 */
fun validate(s: LibServer): String = when {
    s.host.isBlank() -> "请填地址"
    s.kind == LibKind.Smb && s.path.replace('\\', '/').trim('/').isBlank() -> "SMB 要在路径里填共享名"
    s.kind.isMediaServer && s.user.isBlank() -> "${s.kind.label} 需要用户名"
    else -> ""
}

/** 电视友好输入框：焦点经过不弹输入法，按 OK 才弹；上下键直接移到上 / 下一项；琥珀框。 */
@Composable
internal fun LibField(
    label: String, value: String, onChange: (String) -> Unit, modifier: Modifier = Modifier,
    password: Boolean = false, number: Boolean = false, focusRequester: FocusRequester? = null,
) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val remote = LocalZxLayout.current.isTvDevice
    val kb = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val fm = androidx.compose.ui.platform.LocalFocusManager.current
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(14.dp)
    Column(modifier.padding(vertical = 5.dp)) {
        Text(label, color = c.text3, fontSize = if (tv) 15.sp else 12.sp, modifier = Modifier.padding(start = 4.dp, bottom = 4.dp))
        BasicTextField(
            value, onChange, singleLine = true,
            textStyle = TextStyle(color = c.text, fontSize = if (tv) 19.sp else 15.sp, fontFamily = androidx.compose.material3.LocalTextStyle.current.fontFamily),
            cursorBrush = SolidColor(c.accent),
            visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(
                keyboardType = when { password -> KeyboardType.Password; number -> KeyboardType.Number; else -> KeyboardType.Uri },
                imeAction = androidx.compose.ui.text.input.ImeAction.Next,
                showKeyboardOnFocus = !remote,
                autoCorrectEnabled = false,
            ),
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(onNext = { fm.moveFocus(FocusDirection.Down) }),
            modifier = Modifier
                .onPreviewKeyEvent {
                    when {
                        tv && it.type == KeyEventType.KeyDown && it.key == Key.DirectionDown -> fm.moveFocus(FocusDirection.Down)
                        tv && it.type == KeyEventType.KeyDown && it.key == Key.DirectionUp -> fm.moveFocus(FocusDirection.Up)
                        remote && (it.key == Key.DirectionCenter || it.key == Key.Enter || it.key == Key.NumPadEnter) -> {
                            if (it.type == KeyEventType.KeyUp) kb?.show()
                            true
                        }
                        else -> false
                    }
                }
                .fillMaxWidth()
                .liquidGlass(shape, GlassLevel.Regular)
                .then(if (focused) Modifier.border(3.dp, ZxFocusAmber, shape) else Modifier)
                .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
                .onFocusChanged { focused = it.isFocused }
                .padding(horizontal = 14.dp, vertical = if (tv) 14.dp else 11.dp),
        )
    }
}

/* ---------------- 打开条目（目录 / 播放） ---------------- */

/** 文件夹 → 进目录；视频 → 当前目录的视频组成播放列表，从点的那集起播（有断点接着看）。 */
internal fun openEntry(app: AppModel, s: LibServer, folderLoc: String, folderTitle: String, siblings: List<LibEntry>, e: LibEntry) {
    if (e.isDir) { app.push(Route.LibBrowse(s.id, e.loc, e.name)); return }
    val eps = Library.episodes(app.libStore, s, siblings.ifEmpty { listOf(e) })
    val idx = eps.indexOfFirst { it.first.loc == e.loc }
    if (idx < 0) { app.toast("这个文件现在打不开（服务器连接没准备好），返回再进一次试试"); return }
    val list = eps.map { it.second }
    val src = com.linas.zxys.data.VodSource(id = "lib:" + s.id, name = s.displayName, api = "lib:" + s.id, kind = com.linas.zxys.data.LIBRARY_KIND)
    val vodId = folderLoc.ifBlank { "/" }
    val p = runCatching { app.stores.progressFor("vod:lib:${s.id}:$vodId:${list[idx].name}") }.getOrNull()
    val resume = if (p == null || (p.durationMs > 0 && p.positionMs > p.durationMs - 30_000)) 0L else p.positionMs
    app.push(
        Route.Player(
            com.linas.zxys.ui.player.VodArgs(
                title = if (list.size > 1 && folderTitle.isNotBlank()) folderTitle else list[idx].name,
                pic = e.poster, src = src, vodId = vodId,
                lines = listOf(com.linas.zxys.data.PlayLine(s.kind.label, list)), lineIndex = 0,
                episodes = list, index = idx, resumeMs = resume, headers = Library.requestHeaders(s),
            )
        )
    )
}
