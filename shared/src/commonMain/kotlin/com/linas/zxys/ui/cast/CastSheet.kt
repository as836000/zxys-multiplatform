package com.linas.zxys.ui.cast

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.linas.zxys.cast.Cast
import com.linas.zxys.cast.CastMedia
import com.linas.zxys.cast.TvDevice
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.ui.LocalApp
import com.linas.zxys.ui.Route
import com.linas.zxys.ui.kit.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 投屏请求：[build] 按电视能力（能否跑 jar/py）打包当前片源；null = 只打开遥控 / 设备列表（首页投屏按钮）。
 * [onCasted] 投出去之后（播放页用来暂停本机）。
 */
class CastRequest(val build: ((tvEngine: Boolean) -> CastMedia?)? = null, val onCasted: (() -> Unit)? = null)

private enum class Phase { Devices, Connecting, Remote }

/** 4期：「投到电视」面板——设备列表（mDNS / 记住的 / 扫局域网 / 手输 IP）→ 配对 → 遥控。 */
@Composable
fun CastSheet(req: CastRequest, onClose: () -> Unit) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val scope = rememberCoroutineScope()
    val session by Cast.session.collectAsState()
    val devices by Cast.devices.collectAsState()
    val scanning by Cast.scanning.collectAsState()
    var phase by remember { mutableStateOf(if (req.build == null && session?.isOpen == true) Phase.Remote else Phase.Devices) }
    var connectingName by remember { mutableStateOf("") }
    var pairCode by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var scanText by remember { mutableStateOf("") }
    var manual by remember { mutableStateOf("") }
    val firstFocus = remember { FocusRequester() }
    var dlna by remember { mutableStateOf<List<com.linas.zxys.cast.DlnaDevice>>(emptyList()) }
    var dlnaScanning by remember { mutableStateOf(false) }
    var dlnaActive by remember { mutableStateOf<com.linas.zxys.cast.DlnaDevice?>(null) }

    /** DLNA 后备：只推当前集直链。 */
    fun castDlna(dev: com.linas.zxys.cast.DlnaDevice) {
        val build = req.build ?: run { app.toast("在播放页或详情页点「投到电视」才有可推的片源"); return }
        scope.launch {
            try {
                val m = build(false) ?: run { error = "当前没有可投的内容"; return@launch }
                val ep = m.episodes.getOrNull(m.index) ?: run { error = "没有可推的集"; return@launch }
                var url = ep.url
                var headers = m.headers
                val src = m.source?.toVodSource()
                if (src != null && src.isEngineKind && !(url.startsWith("http") && com.linas.zxys.data.MediaUrls.looksLikeMediaUrl(url))) {
                    val r = app.repo.resolvePlay(src, m.lines.getOrNull(m.lineIndex)?.name ?: "", url).getOrThrow()
                    url = r.first; headers = r.second
                }
                val problem = com.linas.zxys.cast.Dlna.problemOf(url, headers)
                if (problem != null && !url.startsWith("http") || problem?.contains("本机代理") == true) { error = problem ?: "推不了"; return@launch }
                com.linas.zxys.cast.Dlna.play(dev, url, listOf(m.title, ep.name).filter { it.isNotBlank() }.distinct().joinToString(" "))
                dlnaActive = dev
                req.onCasted?.invoke()
                app.toast("已推到 ${dev.name}" + (problem?.let { "（$it）" } ?: ""))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                error = "DLNA：" + (e.message ?: "推送失败")
            }
        }
    }

    DisposableEffect(Unit) {
        Cast.startDiscovery()
        onDispose { Cast.stopDiscovery() }
    }
    ZxBackHandler(enabled = true) { if (phase == Phase.Remote && req.build != null) onClose() else onClose() }

    fun connect(d: TvDevice) {
        error = ""
        pairCode = ""
        connectingName = d.name
        phase = Phase.Connecting
        scope.launch {
            try {
                val s = Cast.connect(d) { code -> pairCode = code }
                val build = req.build
                if (build != null) {
                    val m = build(s.tv.engine)
                    if (m == null) error = "当前没有可投的内容" else {
                        s.cast(m)
                        req.onCasted?.invoke()
                        app.toast("已投到 ${s.tv.name}")
                    }
                }
                phase = Phase.Remote
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                error = e.message ?: "连接失败"
                phase = Phase.Devices
            }
        }
    }

    SheetFrame(onClose) {
        when (phase) {
            Phase.Devices -> {
                SheetTitle("投到电视", "同一 WiFi 下打开电视上的壳（设置里「允许被投屏」，TV 默认开）")
                if (error.isNotBlank()) Text(error, color = Color(0xFFFF8A80), fontSize = if (tv) 17.sp else 13.sp, modifier = Modifier.padding(bottom = 10.dp))
                val online = devices
                if (online.isEmpty()) {
                    Text(if (scanning) "正在找电视…" else "还没发现电视。试试「扫描局域网」，或手动输入电视上显示的 IP。", color = c.text3, fontSize = if (tv) 17.sp else 13.sp, modifier = Modifier.padding(vertical = 12.dp))
                }
                Column(verticalArrangement = Arrangement.spacedBy(if (tv) 10.dp else 8.dp)) {
                    online.forEachIndexed { i, d ->
                        val cur = session?.let { it.isOpen && it.tv.id == d.id } == true
                        DeviceRow(
                            title = d.name,
                            sub = listOfNotNull(
                                d.host + if (d.port != com.linas.zxys.cast.CAST_PORT) ":${d.port}" else "",
                                if (d.online) "在线" else "离线/未确认",
                                if (d.paired) "已配对" else "首次需在电视上确认",
                                if (d.engine && com.linas.zxys.data.PlatformProfile.showsEngineSources) "可借电视跑 jar/py" else null,
                            ).joinToString(" · "),
                            action = if (cur) "已连接 ›" else "连接",
                            fr = if (i == 0) firstFocus else null,
                            onLong = { Cast.forget(d); app.toast("已忘记 ${d.name}") },
                        ) { if (cur && req.build == null) phase = Phase.Remote else connect(d) }
                    }
                }
                Spacer(Modifier.height(14.dp))
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    ZxButton(if (scanning) "扫描中 $scanText" else "扫描局域网", Icons.Outlined.Radar, primary = online.isEmpty(), focusRequester = if (online.isEmpty()) firstFocus else null, onClick = {
                        if (scanning) return@ZxButton
                        scope.launch {
                            val n = Cast.scanLan { d, t -> scanText = "$d/$t" }
                            scanText = ""
                            if (n == 0) error = "局域网里没扫到壳电视（电视和这台设备要在同一个 WiFi 网段）"
                        }
                    })
                    ZxButton("电视工具箱", Icons.Outlined.Build, primary = false, onClick = { onClose(); app.push(Route.Toolbox) })
                    if (session?.isOpen == true) ZxButton("遥控", Icons.Outlined.SettingsRemote, primary = false, onClick = { phase = Phase.Remote })
                }
                Spacer(Modifier.height(14.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    val act1: () -> Unit = act1@{
                        val t = manual
                        if (t.isBlank()) return@act1
                        scope.launch {
                            val d = Cast.addManual(t)
                            if (d == null) error = "$t 上没有找到壳（电视上要打开「允许被投屏」）" else { manual = ""; connect(d) }
                        }
                    }
                    GlassField(manual, { manual = it }, "手动输入电视 IP，如 192.168.1.20", Modifier.weight(1f), onDone = act1)
                    ZxButton("添加", primary = false, onClick = act1)
                }
                // ---- DLNA 后备 ----
                Text("没装壳的电视（DLNA，只推当前集地址，不能换集）", color = c.text3, fontSize = if (tv) 15.sp else 12.sp, modifier = Modifier.padding(top = 18.dp, bottom = 8.dp))
                dlnaActive?.let { dv ->
                    @OptIn(ExperimentalLayoutApi::class)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(bottom = 8.dp)) {
                        Text("DLNA · ${dv.name}", color = c.accent, fontSize = if (tv) 17.sp else 13.sp, modifier = Modifier.align(Alignment.CenterVertically))
                        ZxChip("播放", false, { scope.launch { runCatching { com.linas.zxys.cast.Dlna.resume(dv) }.onFailure { app.toast(it.message ?: "") } } })
                        ZxChip("暂停", false, { scope.launch { runCatching { com.linas.zxys.cast.Dlna.pause(dv) }.onFailure { app.toast(it.message ?: "") } } })
                        ZxChip("停止", false, { scope.launch { runCatching { com.linas.zxys.cast.Dlna.stop(dv) }; dlnaActive = null } })
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(if (tv) 10.dp else 8.dp)) {
                    dlna.forEach { dv -> DeviceRow(dv.name, "DLNA · " + dv.location.substringAfter("://").substringBefore('/'), "推送") { castDlna(dv) } }
                }
                Spacer(Modifier.height(8.dp))
                ZxButton(if (dlnaScanning) "正在找 DLNA…" else "找 DLNA 电视", Icons.Outlined.CastConnected, primary = false, onClick = {
                    if (dlnaScanning) return@ZxButton
                    scope.launch {
                        dlnaScanning = true
                        dlna = runCatching { com.linas.zxys.cast.Dlna.discover() }.getOrDefault(emptyList())
                        dlnaScanning = false
                        if (dlna.isEmpty()) app.toast("没找到 DLNA 电视（iOS 不支持 DLNA 发现）")
                    }
                })
                Text("长按设备可忘记；电视上「设置 → 投屏与电视」可显示二维码，手机相机扫一下直接连。", color = c.text3, fontSize = if (tv) 14.sp else 11.sp, modifier = Modifier.padding(top = 12.dp))
            }
            Phase.Connecting -> {
                SheetTitle("正在连接 $connectingName", "")
                if (pairCode.isNotBlank()) {
                    Text("请在电视上点「允许」", color = c.text, fontSize = if (tv) 26.sp else 18.sp, fontWeight = FontWeight.Bold)
                    Text("配对码", color = c.text3, fontSize = if (tv) 16.sp else 12.sp, modifier = Modifier.padding(top = 14.dp))
                    Text(pairCode, color = c.accent, fontSize = if (tv) 64.sp else 44.sp, fontWeight = FontWeight.Black, letterSpacing = 12.sp)
                    Text("电视上显示的配对码应与这里一致；只需确认一次，之后自动连接。", color = c.text3, fontSize = if (tv) 15.sp else 12.sp)
                } else Loading(text = "连接中…")
                Spacer(Modifier.height(18.dp))
                ZxButton("取消", primary = false, onClick = { phase = Phase.Devices }, focusRequester = firstFocus)
            }
            Phase.Remote -> RemotePanel(
                onDevices = { phase = Phase.Devices },
                onRecast = req.build?.let { b ->
                    {
                        val s = session
                        if (s != null) scope.launch {
                            runCatching { b(s.tv.engine)?.let { m -> s.cast(m); req.onCasted?.invoke() } }
                                .onFailure { app.toast(it.message ?: "投屏失败") }
                        }
                    }
                },
                firstFocus = firstFocus,
            )
        }
    }
    LaunchedEffect(phase) { delay(150); runCatching { firstFocus.requestFocus() } }
}

@Composable
private fun RemotePanel(onDevices: () -> Unit, onRecast: (() -> Unit)?, firstFocus: FocusRequester) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val scope = rememberCoroutineScope()
    val s = Cast.session.collectAsState().value
    if (s == null || !s.isOpen) {
        SheetTitle("和电视的连接断了", "")
        ZxButton("重新选择电视", primary = true, onClick = onDevices, focusRequester = firstFocus)
        return
    }
    val st by s.status.collectAsState()
    val eps by s.episodes.collectAsState()
    fun ctl(action: String, value: Long = 0, f: Float = 0f) {
        scope.launch { runCatching { s.control(action, value, f) }.onFailure { app.toast(it.message ?: "发送失败") } }
    }
    val status = st
    val idle = status == null || status.state == "idle"
    // ---- 正在播放卡片（效果图 ph_cast）----
    Row(
        Modifier.fillMaxWidth().liquidGlass(RoundedCornerShape(22.dp), GlassLevel.Regular).padding(if (tv) 20.dp else 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!idle && status!!.pic.isNotBlank()) {
            ZxImage(status.pic, Modifier.width(if (tv) 110.dp else 72.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(12.dp)), placeholderText = status.title.take(1))
            Spacer(Modifier.width(if (tv) 20.dp else 14.dp))
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Cast, null, tint = c.accent, modifier = Modifier.size(if (tv) 20.dp else 15.dp))
                Spacer(Modifier.width(6.dp))
                Text((if (idle) "已连接 " else "正在 ") + s.tv.name + (if (idle) "" else " 上播放"), color = c.accent, fontSize = if (tv) 17.sp else 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (idle) {
                Text("电视上还没在播放", color = c.text2, fontSize = if (tv) 18.sp else 14.sp, modifier = Modifier.padding(top = 6.dp))
            } else {
                Text(status!!.title, color = c.text, fontSize = if (tv) 26.sp else 19.sp, fontWeight = FontWeight.Black, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
                val stateText = when (status.state) { "playing" -> ""; "paused" -> " · 已暂停"; "loading" -> " · 缓冲中…"; "error" -> " · 出错"; else -> "" }
                Text(status.epName + stateText + if (status.hint.isNotBlank()) " · ${status.hint}" else "", color = c.text2, fontSize = if (tv) 16.sp else 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (!status.live && status.durationMs > 0) Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(formatTime(status.positionMs), color = c.text2, fontSize = if (tv) 14.sp else 11.sp)
                    GoldProgress((status.positionMs.toFloat() / status.durationMs).coerceIn(0f, 1f), Modifier.weight(1f).padding(horizontal = 10.dp), height = 5.dp)
                    Text(formatTime(status.durationMs), color = c.text2, fontSize = if (tv) 14.sp else 11.sp)
                }
            }
        }
    }
    if (!idle) {
        val live = status!!.live
        Spacer(Modifier.height(if (tv) 22.dp else 16.dp))
        // ---- 遥控：上一集 / 快退 / 大播放键 / 快进 / 下一集 ----
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            RoundKey(Icons.Outlined.SkipPrevious) { ctl("prev") }
            if (!live) RoundKey(Icons.Outlined.Replay10) { ctl("seekBy", -10_000) }
            RoundKey(if (status.state == "paused") Icons.Filled.PlayArrow else Icons.Filled.Pause, big = true, fr = firstFocus) { ctl("toggle") }
            if (!live) RoundKey(Icons.Outlined.Forward30) { ctl("seekBy", 30_000) }
            RoundKey(Icons.Outlined.SkipNext) { ctl("next") }
        }
        Spacer(Modifier.height(12.dp))
        @OptIn(ExperimentalLayoutApi::class)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            RemoteKey(Icons.Outlined.VolumeDown, "音量-") { ctl("volumeBy", f = -0.07f) }
            RemoteKey(Icons.Outlined.VolumeUp, "音量+" + if (status.volume >= 0) " ${(status.volume * 100).toInt()}%" else "") { ctl("volumeBy", f = 0.07f) }
        }
        if (eps.size > 1) {
            Text(if (live) "台单" else "选集", color = c.text3, fontSize = if (tv) 16.sp else 12.sp, modifier = Modifier.padding(top = 16.dp, bottom = 8.dp))
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                eps.take(300).forEachIndexed { i, name ->
                    ZxChip(name, selected = i == status.index, onClick = { ctl("episode", i.toLong()) })
                }
            }
        }
    }
    Spacer(Modifier.height(16.dp))
    @OptIn(ExperimentalLayoutApi::class)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (onRecast != null) ZxButton("重新投送", Icons.Outlined.Cast, primary = idle, onClick = onRecast,
            focusRequester = if (idle) firstFocus else null)
        if (!idle) ZxButton("停止播放", Icons.Outlined.StopCircle, primary = false, onClick = { ctl("stop") })
        // idle 且无重新投送时 firstFocus 落这里，不然初始焦点请求落空
        ZxButton("换设备", Icons.Outlined.Tv, primary = false, onClick = onDevices,
            focusRequester = if (idle && onRecast == null) firstFocus else null)
        ZxButton("断开", Icons.Outlined.LinkOff, primary = false, onClick = { Cast.disconnect(); onDevices() })
    }
}

@Composable
private fun RoundKey(icon: ImageVector, big: Boolean = false, fr: FocusRequester? = null, onClick: () -> Unit) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val size = if (big) (if (tv) 96.dp else 68.dp) else (if (tv) 68.dp else 50.dp)
    Box(
        Modifier.size(size).zxFocusable(androidx.compose.foundation.shape.CircleShape, onClick, BUTTON_FOCUS_SCALE, fr)
            .clip(androidx.compose.foundation.shape.CircleShape)
            .then(if (big) Modifier.background(c.accentGradient) else Modifier.liquidGlass(androidx.compose.foundation.shape.CircleShape, GlassLevel.Regular)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, null, tint = if (big) c.accentInk else c.text, modifier = Modifier.size(size * 0.46f))
    }
}

@Composable
private fun RemoteKey(icon: ImageVector, label: String, fr: FocusRequester? = null, onClick: () -> Unit) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val shape = RoundedCornerShape(18.dp)
    Column(
        Modifier.width(if (tv) 112.dp else 74.dp).zxFocusable(shape, onClick, BUTTON_FOCUS_SCALE, fr)
            .liquidGlass(shape, GlassLevel.Regular).padding(vertical = if (tv) 14.dp else 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, tint = c.text, modifier = Modifier.size(if (tv) 30.dp else 22.dp))
        Text(label, color = c.text2, fontSize = if (tv) 14.sp else 11.sp, maxLines = 1, modifier = Modifier.padding(top = 4.dp))
    }
}

/* ---------------- 共用小件（投屏面板 / 工具箱 / 配对框） ---------------- */

/**
 * 0.4.15：电视（遥控器）上弹窗放进独立窗口（同 fix16 的 Dialog）。
 * 以前弹层只是叠在页面上的同一棵树：遥控方向键能跑回弹窗背后的设置页、删一条后焦点也会掉回背后（「删一下回去一下」），
 * 天猫魔盒上表现为「导入摇控无法落到弹窗那里」。独立窗口天然把焦点关在弹窗里；返回键交给本应用的返回栈（弹窗自己的 ZxBackHandler）。
 * 手机 / 平板 / 桌面不变（仍是同树叠层）。
 */
@Composable
internal fun TvOverlayWindow(onClose: () -> Unit, content: @Composable (inWindow: Boolean) -> Unit) {
    val layout = LocalZxLayout.current
    if (!layout.isTvDevice) { content(false); return }
    val back = com.linas.zxys.ui.kit.LocalBack.current
    val density = androidx.compose.ui.platform.LocalDensity.current
    val close by rememberUpdatedState(onClose)
    androidx.compose.ui.window.Dialog(
        onDismissRequest = { if (!back.dispatch()) close() },
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)
    ) {
        // 独立窗口会重新给一份系统密度：这里换回设计稿缩放后的密度，弹窗大小与原来一致
        androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides density) {
            content(true)
        }
    }
}

@Composable
internal fun SheetFrame(onClose: () -> Unit, widthTv: Float = 0.62f, content: @Composable ColumnScope.() -> Unit) = TvOverlayWindow(onClose) { inWindow ->
    val tv = LocalZxLayout.current.tv
    // 0.4.4（iOS：导入时键盘盖住「确定」）：抽屉整体垫在键盘上方（imePadding）；键盘开着时点空白处 / 点遮罩先收键盘，不直接关弹窗
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    val kb = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val density = androidx.compose.ui.platform.LocalDensity.current
    val imeOpen = WindowInsets.ime.getBottom(density) > 0
    fun hideKeyboard() { focus.clearFocus(); kb?.hide() }
    val imeOpenNow by rememberUpdatedState(imeOpen)
    // TV / 宽屏：居中玻璃卡；手机：底部抽屉（效果图 ph_cast）
    Box(
        // 独立窗口自带系统暗罩，这里不再叠一层
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = if (inWindow) 0.12f else 0.72f))
            // 触摸点遮罩关闭保留，但不用 clickable：clickable 本身是焦点目标，电视上方向键会落到这块看不见的遮罩上
            .pointerInput(Unit) { detectTapGestures { if (imeOpenNow) hideKeyboard() else onClose() } }
            .imePadding(),
        contentAlignment = if (tv) Alignment.Center else Alignment.BottomCenter
    ) {
        Column(
            Modifier.fillMaxWidth(if (tv) widthTv else 1f).heightIn(max = if (tv) 900.dp else 720.dp)
                .liquidGlass(if (tv) RoundedCornerShape(22.dp) else RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp), GlassLevel.Thick, 0.94f)
                // 同上：整卡 clickable 会抢遥控焦点（OK 只会收键盘）；改 pointerInput 只处理触摸，不进焦点链
                .pointerInput(Unit) { detectTapGestures { hideKeyboard() } }
                .verticalScroll(rememberScrollState())
                .padding(if (tv) 32.dp else 18.dp).then(if (tv) Modifier else Modifier.navigationBarsPadding()),
            content = content,
        )
    }
}

@Composable
internal fun SheetTitle(title: String, sub: String) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    Text(title, color = c.text, fontSize = if (tv) 30.sp else 20.sp, fontWeight = FontWeight.Black, maxLines = 2, overflow = TextOverflow.Ellipsis)
    if (sub.isNotBlank()) Text(sub, color = c.text2, fontSize = if (tv) 16.sp else 12.sp, modifier = Modifier.padding(top = 6.dp))
    Spacer(Modifier.height(if (tv) 18.dp else 12.dp))
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun DeviceRow(title: String, sub: String, action: String, fr: FocusRequester? = null, selected: Boolean = false, onLong: (() -> Unit)? = null, onClick: () -> Unit) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val shape = RoundedCornerShape(if (tv) 18.dp else 14.dp)
    Row(
        Modifier.fillMaxWidth().zxFocusable(shape, onClick, 1.02f, fr, glow = false, onLongClick = onLong)
            .then(if (selected) Modifier.glassSelected(shape, c.accent.copy(alpha = 0.25f)) else Modifier.liquidGlass(shape, GlassLevel.Regular))
            .padding(horizontal = if (tv) 24.dp else 14.dp, vertical = if (tv) 16.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Outlined.Tv, null, tint = if (selected) c.accent else c.text2, modifier = Modifier.size(if (tv) 30.dp else 22.dp))
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = c.text, fontSize = if (tv) 20.sp else 15.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (sub.isNotBlank()) Text(sub, color = c.text3, fontSize = if (tv) 14.sp else 11.sp, maxLines = 2, modifier = Modifier.padding(top = 3.dp))
        }
        if (action.isNotBlank()) Text(action, color = c.accent, fontSize = if (tv) 17.sp else 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 12.dp))
    }
}

@Composable
internal fun GlassField(value: String, onChange: (String) -> Unit, placeholder: String, modifier: Modifier = Modifier, singleLine: Boolean = true, onDone: (() -> Unit)? = null) {
    val kb = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(14.dp)
    Box(
        modifier.liquidGlass(shape, GlassLevel.Regular)
            .then(if (focused) Modifier.border(3.dp, ZxFocusAmber, shape) else Modifier)
            .padding(horizontal = 14.dp, vertical = if (tv) 14.dp else 11.dp)
    ) {
        if (value.isEmpty()) Text(placeholder, color = c.text3, fontSize = if (tv) 17.sp else 13.sp, maxLines = 1)
        BasicTextField(
            value, onChange, singleLine = singleLine,
            textStyle = TextStyle(color = c.text, fontSize = if (tv) 18.sp else 14.sp, fontFamily = androidx.compose.material3.LocalTextStyle.current.fontFamily),
            cursorBrush = SolidColor(c.accent),
            // 0.4.4：键盘上的「完成」收起键盘并执行旁边的按钮动作
            keyboardOptions = KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Done),
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { kb?.hide(); onDone?.invoke() }),
            modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused },
        )
    }
}

/** 电视上的配对确认框（方案五：立即播放（本次允许）/ 总是允许此设备 / 拒绝）。 */
@Composable
fun PairDialog(p: PairPrompt) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val allow = remember { FocusRequester() }
    SheetFrame(onClose = { p.answer.complete(com.linas.zxys.cast.PairDecision.Deny) }, widthTv = 0.56f) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(if (tv) 52.dp else 40.dp).liquidGlass(androidx.compose.foundation.shape.CircleShape, GlassLevel.Regular), contentAlignment = Alignment.Center) {
                Icon(Icons.Outlined.PhoneAndroid, null, tint = c.accent, modifier = Modifier.size(if (tv) 26.dp else 20.dp))
            }
            Spacer(Modifier.width(14.dp))
            Text(p.name, color = c.text, fontSize = if (tv) 22.sp else 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            Text(" 想投屏到这台电视", color = c.text2, fontSize = if (tv) 22.sp else 16.sp, maxLines = 1)
        }
        Spacer(Modifier.height(if (tv) 26.dp else 16.dp))
        Text("配对码", color = c.text3, fontSize = if (tv) 16.sp else 12.sp)
        Text(p.code, color = c.accent, fontSize = if (tv) 64.sp else 44.sp, fontWeight = FontWeight.Black, letterSpacing = 12.sp)
        Text("核对与对方屏幕上显示的一致。允许后对方可以推片、暂停、拖进度、换集" + (if (com.linas.zxys.data.PlatformProfile.showsEngineSources) "，并可借这台电视运行 jar/py 源。" else "。"), color = c.text3, fontSize = if (tv) 15.sp else 12.sp, modifier = Modifier.padding(top = 4.dp, bottom = if (tv) 28.dp else 18.dp))
        @OptIn(ExperimentalLayoutApi::class)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(if (tv) 22.dp else 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            ZxButton("立即播放", Icons.Filled.PlayArrow, primary = true, focusRequester = allow, onClick = { p.answer.complete(com.linas.zxys.cast.PairDecision.Once) })
            ZxButton("总是允许此设备", primary = false, onClick = { p.answer.complete(com.linas.zxys.cast.PairDecision.Always) })
            ZxButton("拒绝", primary = false, onClick = { p.answer.complete(com.linas.zxys.cast.PairDecision.Deny) })
        }
        Text("「立即播放」只允许这一次；「总是允许」之后免确认（设置 → 投屏与电视 可清除）", color = c.text3, fontSize = if (tv) 14.sp else 11.sp, modifier = Modifier.padding(top = 14.dp))
    }
    ZxBackHandler(enabled = true) { p.answer.complete(com.linas.zxys.cast.PairDecision.Deny) }
    LaunchedEffect(p) { delay(150); runCatching { allow.requestFocus() } }
}

/** 二维码弹窗（电视「扫码连接」）。 */
@Composable
fun QrSheet(title: String, sub: String, matrix: Array<BooleanArray>?, onClose: () -> Unit) {
    val tv = LocalZxLayout.current.tv
    val close = remember { FocusRequester() }
    ZxBackHandler(enabled = true) { onClose() }
    SheetFrame(onClose, widthTv = 0.5f) {
        SheetTitle(title, sub)
        if (matrix != null) com.linas.zxys.ui.settings.QrCode(matrix, Modifier.size(if (tv) 360.dp else 240.dp).align(Alignment.CenterHorizontally))
        else Text("拿不到局域网地址，二维码生成不了", color = ZxTheme.colors.text3)
        Spacer(Modifier.height(16.dp))
        ZxButton("关闭", primary = true, onClick = onClose, focusRequester = close)
    }
    LaunchedEffect(Unit) { delay(150); runCatching { close.requestFocus() } }
}
