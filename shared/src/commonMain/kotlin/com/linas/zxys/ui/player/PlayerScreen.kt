package com.linas.zxys.ui.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.linas.zxys.data.localTimeLabel
import com.linas.zxys.data.stripSourceDomainPrefix
import com.linas.zxys.platform.DeviceControls
import com.linas.zxys.platform.PlayerEngines
import com.linas.zxys.platform.PlayerSurface
import com.linas.zxys.platform.VideoScale
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.ui.LocalApp
import com.linas.zxys.ui.kit.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

/** 截图测试注入的假引擎（非空时不起播，画面区画影片图）。 */
val LocalPreviewEngine = androidx.compose.runtime.staticCompositionLocalOf<com.linas.zxys.platform.PlayerEngine?> { null }

private enum class Panel { Episodes, Lines, Speed, Scale, Channels, Kernel, Subtitles, More }

private val RATES = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f)

/**
 * 播放页：PlayerSurface + 上下渐变控制层（金色进度/缓冲轨、快捷胶囊、顶部提示胶囊、自动收起）。
 * TV 遥控：左右 ±10 秒、确认 暂停（直播 = 台单）、上下 直播换台 / 点播呼出胶囊、菜单 呼出胶囊、数字键选台。
 * 手机：单击显隐、双击暂停、左右滑进度、左半边上下滑亮度、右半边上下滑音量。
 */
@Composable
fun PlayerScreen(args: PlayerArgs, previewEngine: com.linas.zxys.platform.PlayerEngine? = LocalPreviewEngine.current) {
    val app = LocalApp.current
    val layout = LocalZxLayout.current
    val tv = layout.tv
    val c = ZxTheme.colors
    val scope = rememberCoroutineScope()
    val engine = remember { previewEngine ?: PlayerEngines.create(live = args is LiveArgs) }
    val ctl = remember { PlayerController(args, app, engine, scope) }
    // 音乐（zxmusic://）：同一引擎 / 控制器，只换界面（封面 + 歌词），不再黑屏走视频控制层
    val isMusic = remember(args) {
        (args as? VodArgs)?.episodes?.any { com.linas.zxys.ui.library.LazyPlay.isMusic(it.url) } == true
    }
    // 0.2.8：遥控长按左右加速快进（10 秒 → 30 秒 → 60 秒），松开再按从 10 秒起
    val seekStep = remember { SeekAccel() }

    var controls by remember { mutableStateOf(true) }
    var tick by remember { mutableIntStateOf(0) }
    var panel by remember { mutableStateOf<Panel?>(null) }
    var childFocused by remember { mutableStateOf(false) }
    // 0.4.19：胶囊行显式遥控导航（-1 = 不在胶囊行）。根节点全屏可聚焦时，
    // Compose 焦点搜索从胶囊按右会把焦点截回根节点（变快进），魔盒实测选集移不过去；
    // 改成选中下标 + 根节点按键拦截，不靠焦点搜索。
    var pillSel by remember { mutableIntStateOf(-1) }
    var pillActions by remember { mutableStateOf<List<() -> Unit>>(emptyList()) }
    // 打开面板前胶囊停在哪一颗：关面板回到那颗，左右键继续在胶囊行走，不误变快进
    var pillReturn by remember { mutableIntStateOf(-1) }
    val rootFocus = remember { FocusRequester() }
    fun poke() { controls = true; tick++ }

    LaunchedEffect(Unit) {
        DeviceControls.keepScreenOn?.invoke(true)
        DeviceControls.fullscreen?.invoke(true)
        // 等一帧让画面（VLCVideoLayout）挂好再起播
        withFrameNanos { }
        if (previewEngine == null) ctl.start() else ctl.preview()
        // 音乐页焦点落在播放钮上（MusicPlayerUi 自己请求），根节点别抢
        if (!isMusic) runCatching { rootFocus.requestFocus() }
    }
    DisposableEffect(Unit) {
        // 4期：电视端遥控 / 状态回传找当前播放页
        if (previewEngine == null) com.linas.zxys.ui.cast.CastBridge.player = ctl
        onDispose {
            if (com.linas.zxys.ui.cast.CastBridge.player === ctl) com.linas.zxys.ui.cast.CastBridge.player = null
            if (previewEngine == null) ctl.dispose()
            DeviceControls.keepScreenOn?.invoke(false)
            DeviceControls.fullscreen?.invoke(false)
            DeviceControls.restoreBrightness?.invoke()
        }
    }
    // 12.30：无操作自动收起（TV 8 秒 / 手机 4 秒）；面板开着不收
    LaunchedEffect(controls, tick, panel) {
        if (controls && panel == null) {
            delay(if (tv) 8000L else 4000L)
            controls = false
        }
    }
    LaunchedEffect(controls) { if (!controls) pillSel = -1; if (!controls && panel == null && !isMusic) runCatching { rootFocus.requestFocus() } }

    fun closePanel() {
        panel = null
        // 回到打开面板的那颗胶囊（虚拟光标）；没从胶囊打开的（菜单键 / 点画面）才回根节点
        if (pillReturn >= 0) {
            pillSel = pillReturn.coerceAtMost((pillActions.size - 1).coerceAtLeast(0))
            poke()
        }
        runCatching { rootFocus.requestFocus() }
    }
    ZxBackHandler(enabled = panel != null) { closePanel() }
    ZxBackHandler(enabled = panel == null && pillSel >= 0) { pillSel = -1; poke() }

    // 数字键选台（1.5 秒内连按拼两位数，停 0.8 秒执行）
    var digitBuf by remember { mutableIntStateOf(0) }
    var digitAt by remember { mutableLongStateOf(0L) }
    LaunchedEffect(digitAt) {
        if (digitAt == 0L) return@LaunchedEffect
        delay(800)
        val n = digitBuf
        digitBuf = 0
        if (n in 1..ctl.channels.size) ctl.selectChannel(n - 1)
    }

    var lastSwitchAt by remember { mutableLongStateOf(0L) }
    fun onRootKey(e: KeyEvent): Boolean {
        if (e.type != KeyEventType.KeyDown) return false
        val k = e.key
        if (k == Key.MediaPlayPause || k == Key.MediaPlay || k == Key.MediaPause) { ctl.togglePause(); poke(); return true }
        if (k == Key.Menu) {
            if (isMusic) return true // 音乐页没有胶囊行 / 面板，按钮本身可聚焦
            if (ctl.isVod) { poke(); pillSel = 0 } else { pillReturn = -1; panel = Panel.Channels }
            return true
        }
        if (!ctl.isVod) {
            val digit = when (k) {
                Key.Zero, Key.NumPad0 -> 0; Key.One, Key.NumPad1 -> 1; Key.Two, Key.NumPad2 -> 2; Key.Three, Key.NumPad3 -> 3
                Key.Four, Key.NumPad4 -> 4; Key.Five, Key.NumPad5 -> 5; Key.Six, Key.NumPad6 -> 6; Key.Seven, Key.NumPad7 -> 7
                Key.Eight, Key.NumPad8 -> 8; Key.Nine, Key.NumPad9 -> 9; else -> -1
            }
            if (digit >= 0 && panel == null) {
                digitBuf = if (com.linas.zxys.data.nowMs() - digitAt < 1500) digitBuf * 10 + digit else digit
                digitAt = com.linas.zxys.data.nowMs()
                return true
            }
        }
        // 3期（桌面）：空格暂停、F / F11 全屏、+/- 音量（只在注入了对应能力的平台生效）
        if (k == Key.Spacebar && panel == null) { ctl.togglePause(); poke(); return true }
        if ((k == Key.F || k == Key.F11) && DeviceControls.toggleFullscreen != null) { DeviceControls.toggleFullscreen?.invoke(); return true }
        if (panel == null && DeviceControls.setVolume != null && DeviceControls.toggleFullscreen != null &&
            (k == Key.Plus || k == Key.Equals || k == Key.NumPadAdd || k == Key.Minus || k == Key.NumPadSubtract)
        ) {
            nudgeVolume(ctl, if (k == Key.Minus || k == Key.NumPadSubtract) -0.05f else 0.05f)
            return true
        }
        if (panel == null && pillSel >= 0) {
            poke()
            when (k) {
                Key.DirectionLeft -> pillSel = (pillSel - 1).coerceAtLeast(0)
                Key.DirectionRight -> pillSel = (pillSel + 1).coerceAtMost((pillActions.size - 1).coerceAtLeast(0))
                Key.DirectionUp -> pillSel = -1
                Key.DirectionDown -> {}
                Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                    val act = pillActions.getOrNull(pillSel)
                    pillSel = -1
                    act?.invoke()
                }
                else -> return false
            }
            return true
        }
        if (childFocused || panel != null) { tick++; return false }
        when (k) {
            Key.DirectionLeft, Key.DirectionRight -> {
                if (ctl.isVod) { ctl.seekBy(seekStep.next(k == Key.DirectionLeft)); poke(); return true }
                // 直播左右键进胶囊行（不消费会让焦点落进子控件，上下换台/OK台单全失效）
                poke(); pillSel = 0; return true
            }
            Key.DirectionUp, Key.DirectionDown, Key.ChannelUp, Key.ChannelDown -> {
                if (isMusic) {
                    // 焦点不在按钮上时的兜底：上 = 上一首，下 = 下一首
                    if (k == Key.DirectionUp || k == Key.ChannelUp) {
                        if (ctl.curIdx > 0) ctl.playAt(ctl.curIdx - 1, 0, force = true)
                    } else if (ctl.curIdx < ctl.playList.lastIndex) {
                        ctl.playAt(ctl.curIdx + 1, 0, force = true)
                    }
                    return true
                }
                if (!ctl.isVod) {
                    // 审查第 4 条：长按连发不连续换台（共享层读不到 repeatCount，按 450ms 节流）
                    val now = com.linas.zxys.data.nowMs()
                    if (now - lastSwitchAt >= 450) {
                        lastSwitchAt = now
                        ctl.switchChannel(if (k == Key.DirectionUp || k == Key.ChannelDown) -1 else 1)
                    }
                    poke(); return true
                }
                poke(); pillSel = 0; return true
            }
            Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                if (!ctl.isVod) { pillReturn = -1; panel = Panel.Channels } else { ctl.togglePause(); poke() }
                return true
            }
        }
        return false
    }

    Box(
        Modifier.fillMaxSize().background(Color.Black)
            .onPreviewKeyEvent { onRootKey(it) }
            .focusRequester(rootFocus)
            .focusable()
            .then(
                // 3期（桌面）：滚轮调音量
                if (DeviceControls.toggleFullscreen != null && DeviceControls.setVolume != null) Modifier.pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val e = awaitPointerEvent()
                            if (e.type == androidx.compose.ui.input.pointer.PointerEventType.Scroll && panel == null && e.changes.none { it.isConsumed }) {
                                val dy = e.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                                if (dy != 0f) nudgeVolume(ctl, if (dy < 0f) 0.05f else -0.05f)
                            }
                        }
                    }
                } else Modifier
            )
    ) {
        if (previewEngine == null) PlayerSurface(engine, Modifier.fillMaxSize())
        else ZxImage((args as? VodArgs)?.pic.orEmpty(), Modifier.fillMaxSize())
        if (isMusic) {
            Box(Modifier.fillMaxSize().onFocusChanged { childFocused = it.hasFocus && !it.isFocused }) {
                MusicPlayerUi(
                    ctl,
                    // fallbackCover 随当前曲目走，别固定首点那首的封面（args.pic 是点进来那首）
                    ctl.playList.getOrNull(ctl.curIdx)
                        ?.let { com.linas.zxys.ui.library.LazyPlay.parseMusic(it.url)?.cover }
                        .orEmpty(),
                ) { app.pop() }
            }
        }
        if (!isMusic) GestureLayer(ctl, onTap = {
            // 0.4.2：只有真电视（遥控器）点画面开台单；电脑 / 手机横屏（宽屏也算 tv 布局）点画面是显隐控制层，
            // 以前 Windows 直播点画面只会弹台单、控制层里又没有返回钮 → 退不出直播
            if (layout.isTvDevice && !ctl.isVod && panel == null) { pillReturn = -1; panel = Panel.Channels }
            else { controls = !controls; tick++ }
        })

        // 中央：缓冲转圈 / 暂停大图标（12.49；音乐页自带加载提示）
        if (!isMusic && ctl.buffering && !ctl.userPaused) CircularProgressIndicator(
            color = c.accent, strokeWidth = 4.dp, modifier = Modifier.align(Alignment.Center).size(if (tv) 64.dp else 44.dp)
        )
        if (!isMusic && ctl.userPaused && !controls && panel == null) Box(
            Modifier.align(Alignment.Center).size(if (tv) 120.dp else 76.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.45f)),
            contentAlignment = Alignment.Center
        ) { Icon(Icons.Filled.Pause, null, tint = c.text, modifier = Modifier.size(if (tv) 64.dp else 40.dp)) }

        // 面板开着时藏控制层：台名/胶囊透过面板和台单文字叠在一起（Lin 2026-12-17 实机）
        AnimatedVisibility(!isMusic && controls && panel == null, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().onFocusChanged { childFocused = it.hasFocus && !it.isFocused }) {
                ControlsOverlay(ctl, tv, pillSel, { pillActions = it }, onPillReturn = { pillReturn = it }, onPanel = { panel = it; tick++ }, onPoke = { tick++ })
            }
        }
        TopPill(ctl.hint, Modifier.align(Alignment.TopCenter).padding(top = if (tv) 56.dp else 20.dp), Icons.Outlined.Shield.takeIf { ctl.hint?.startsWith("已去除") == true })

        // 0.2.8：面板开着时，点面板外任意处关闭（以前点外面只会显隐控制层，面板关不掉只能按返回）
        // 不用 clickable 当遮罩：它本身是焦点目标，遥控方向键会落到看不见的遮罩上（同弹窗修法）
        if (panel != null) Box(
            Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.25f))
                .pointerInput(Unit) { detectTapGestures { closePanel() } }
        )
        // 右侧面板
        AnimatedVisibility(
            panel != null, enter = slideInHorizontally { it } + fadeIn(), exit = slideOutHorizontally { it } + fadeOut(),
            modifier = Modifier.align(if (panel == Panel.Channels) Alignment.CenterStart else Alignment.CenterEnd)
        ) {
            Box(Modifier.zxFocusTrap().onFocusChanged { if (it.hasFocus) childFocused = true }) {
                when (panel) {
                    Panel.Episodes -> EpisodePanel(ctl, tv) { closePanel() }
                    Panel.Lines -> ListPanel("线路", "播不了自动换线，再换下一个源（每次10秒）", ctl.lines.map { stripSourceDomainPrefix(it.name) + "  ·  " + it.episodes.size + " 集" }, ctl.lines.indexOfFirst { it.name == ctl.currentLineName }, tv) { i ->
                        ctl.selectLine(ctl.lines[i].name); closePanel()
                    }
                    Panel.Speed -> ListPanel("倍速", "", RATES.map { formatSpeed(it) }, RATES.indexOf(ctl.speed), tv) { i -> ctl.changeSpeed(RATES[i]); closePanel() }
                    Panel.Scale -> ListPanel("画面", "", VideoScale.entries.map { it.label }, ctl.scale.ordinal, tv) { i -> ctl.changeScale(VideoScale.entries[i]); closePanel() }
                    Panel.Kernel -> ListPanel("播放内核", "首选内核播不了会自动换另一个内核", com.linas.zxys.platform.PlayerKernel.entries.map {
                        it.label + "（" + (if (it == com.linas.zxys.platform.PlayerKernel.Native) com.linas.zxys.platform.nativePlayerName() else com.linas.zxys.platform.backupPlayerName()) + "）"
                    }, ctl.kernel.ordinal, tv) { i ->
                        ctl.changeKernel(com.linas.zxys.platform.PlayerKernel.entries[i]); closePanel()
                    }
                    Panel.Subtitles -> SubtitlePanel(ctl, tv) { closePanel() }
                    Panel.More -> MorePanel(ctl, tv, onPanel = { panel = it }, onDone = { closePanel() })
                    Panel.Channels -> ChannelDrawer(ctl, tv, onPick = { closePanel() })
                    null -> {}
                }
            }
        }
    }
}


// =============================== 控制层 ===============================

@Composable
private fun ControlsOverlay(
    ctl: PlayerController,
    tv: Boolean,
    pillSel: Int,
    onPillActions: (List<() -> Unit>) -> Unit,
    onPillReturn: (Int) -> Unit,
    onPanel: (Panel) -> Unit,
    onPoke: () -> Unit,
) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val layout = LocalZxLayout.current
    val padH = if (tv) 96.dp else 20.dp
    val operationHint = when {
        layout.isTvDevice && ctl.isVod -> "←/→快退进 · 确认暂停 · 菜单打开选项"
        layout.isTvDevice -> "↑/↓换台 · 确认/菜单打开台单"
        DeviceControls.toggleFullscreen != null && ctl.isVod -> "←/→快退进 · 空格暂停 · F/F11全屏 · +/-或滚轮音量"
        DeviceControls.toggleFullscreen != null -> "↑/↓换台 · 空格暂停 · F/F11全屏 · +/-或滚轮音量"
        DeviceControls.setBrightness != null && DeviceControls.setVolume != null -> if (ctl.isVod)
            "双击暂停 · 横向拖动快退进 · 左/右侧上下滑亮度/音量" else "双击暂停 · 左/右侧上下滑亮度/音量"
        DeviceControls.setBrightness != null -> if (ctl.isVod)
            "双击暂停 · 横向拖动快退进 · 左侧上下滑亮度" else "双击暂停 · 左侧上下滑亮度"
        else -> if (ctl.isVod) "双击暂停 · 横向拖动快退进" else "双击暂停"
    }
    Box(Modifier.fillMaxSize()) {
        // 控件边缘保留渐暗，画面中央不叠遮罩，避免牺牲视频亮度。
        Box(Modifier.fillMaxWidth().fillMaxHeight(0.28f).background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.56f), Color.Transparent))))
        Box(
            Modifier.fillMaxWidth().fillMaxHeight(0.42f).align(Alignment.BottomCenter)
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.72f))))
        )
        // 0.4.6：触屏（手机 / 平板）左上角整块透明返回热区：从屏幕角（含刘海 / 状态栏区域）到返回钮外侧 12dp 都能点返回。
        // 放在顶栏下面：顶栏里的返回钮照常收点击，其余空白处的点击落到这里。
        val touch = !LocalZxLayout.current.isTvDevice && DeviceControls.toggleFullscreen == null
        val scale = LocalUiScale.current.coerceAtLeast(0.3f)
        val backSize = if (touch) maxOf(if (tv) 60.dp else 44.dp, 48.dp / scale) else if (tv) 60.dp else 44.dp
        val topPad = if (tv) 56.dp else 16.dp
        if (touch) Box(
            Modifier.align(Alignment.TopStart)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { app.pop() }
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Start + WindowInsetsSides.Top))
                .size(width = padH + backSize + 12.dp / scale, height = topPad + backSize + 12.dp / scale)
        )
        // ---- 顶部：片名 + 集名；右上：源 · 线路 ----
        Row(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top)).padding(start = padH, end = padH, top = topPad), verticalAlignment = Alignment.Top) {
            // 0.4.2：返回钮只在真电视上不显示（遥控有返回键）；以前按「宽屏布局」判断，
            // Windows / Mac 窗口和 iPhone、安卓手机横屏播放都是宽屏 → 没有返回钮
            if (!LocalZxLayout.current.isTvDevice) {
                // 0.2.8：返回键 22dp → 44dp 玻璃圆钮
                // 0.4.6：手机横屏是「宽屏布局」，整屏按 1600 设计宽缩放（≈0.62×），60dp 的钮实际只有 ~37pt → 难点。
                // 触屏端按真实尺寸保证：圆钮 ≥ 48（≈iOS 44pt / 安卓 48dp），左上角整块还有透明返回热区（见下）
                IconCircle(Icons.Outlined.ArrowBackIosNew, { app.pop() }, Modifier.padding(end = if (tv) 20.dp else 12.dp), size = backSize)
            }
            Column(Modifier.weight(1f)) {
                Text(ctl.title, color = c.text, fontSize = if (tv) 40.sp else 20.sp, fontWeight = FontWeight.Black, maxLines = 1, overflow = TextOverflow.Ellipsis)
                // 直播节目信息只在底部显示一处（正在播 + 进度 + 下一个），顶部不再重复一份
                val sub = if (ctl.isVod) ctl.epName else ctl.currentChannel?.group.orEmpty()
                if (sub.isNotBlank()) Text(sub, color = c.text2, fontSize = if (tv) 20.sp else 14.sp, maxLines = 1, modifier = Modifier.padding(top = 8.dp))
            }
            // 投屏只留底部胶囊一个入口（遥控 / 触屏 / 鼠标都能到），右上不再重复放图标
        }

        // ---- 底部：播放键 + 时间 + 进度；胶囊行 ----
        Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)).padding(start = padH, end = padH, bottom = if (tv) 56.dp else 18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val size = if (tv) 96.dp else 52.dp
                Box(
                    Modifier.size(size).zxFocusable(CircleShape, { ctl.togglePause(); onPoke() }, BUTTON_FOCUS_SCALE, focusable = pillSel < 0)
                        .clip(CircleShape).background(c.accentGradient).border(2.dp, Color.White.copy(alpha = 0.6f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(if (ctl.userPaused) Icons.Filled.PlayArrow else Icons.Filled.Pause, null, tint = c.accentInk, modifier = Modifier.size(size * 0.45f))
                }
                if (ctl.isVod) {
                    var dragMs by remember { mutableStateOf<Long?>(null) }
                    Text(
                        formatTime(dragMs ?: ctl.positionMs), color = if (dragMs != null) c.accent2 else c.text, fontSize = if (tv) 22.sp else 13.sp,
                        modifier = Modifier.padding(start = if (tv) 26.dp else 12.dp, end = if (tv) 28.dp else 10.dp)
                    )
                    SeekBar(ctl, tv, Modifier.weight(1f), onPoke) { dragMs = it }
                    Text(formatTime(ctl.durationMs), color = c.text2, fontSize = if (tv) 22.sp else 13.sp, modifier = Modifier.padding(start = if (tv) 28.dp else 10.dp))
                } else {
                    val (now, next) = ctl.epgNowNext()
                    Column(Modifier.weight(1f).padding(start = if (tv) 28.dp else 12.dp)) {
                        Text(now?.title ?: "直播", color = c.text, fontSize = if (tv) 22.sp else 14.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                        if (now != null) {
                            val frac = ((com.linas.zxys.data.nowMs() - now.startMs).toFloat() / (now.endMs - now.startMs).coerceAtLeast(1)).coerceIn(0f, 1f)
                            GoldProgress(frac, Modifier.fillMaxWidth().padding(vertical = 10.dp), height = if (tv) 6.dp else 4.dp)
                        }
                        if (next != null) Text("下一个  " + next.title, color = c.text3, fontSize = if (tv) 16.sp else 13.sp, maxLines = 1)
                    }
                }
            }
            Spacer(Modifier.height(if (tv) 34.dp else 14.dp))
            // 0.4.19：胶囊按出现顺序编号，动作表回传根节点（遥控 OK 触发）；selected 画亮绿圈
            var pillIdx = 0
            val acts = mutableListOf<() -> Unit>()
            @Composable
            fun Pill(icon: ImageVector, label: String, value: String, highlight: Boolean = false, onClick: () -> Unit) {
                val i = pillIdx++
                val act: () -> Unit = { onPillReturn(i); onClick() }
                acts.add(act)
                QuickPill(icon, label, value, tv, highlight, selected = i == pillSel, virtual = pillSel >= 0, onClick = act)
            }
            // 底部只留选集/台单和「更多」；线路/倍速/字幕音轨/画面/内核/全屏收纳进菜单（Lin 2026-12-17）
            Row(horizontalArrangement = Arrangement.spacedBy(if (tv) 16.dp else 8.dp), modifier = Modifier.zxRowFocusPadding().horizontalScrollIfPhone(tv)) {
                if (ctl.isVod) {
                    Pill(Icons.Outlined.FormatListBulleted, "选集", "${ctl.curIdx + 1} / ${ctl.playList.size}") { onPanel(Panel.Episodes) }
                } else {
                    Pill(Icons.Outlined.FormatListBulleted, "台单", "${ctl.curCh + 1} / ${ctl.channels.size}") { onPanel(Panel.Channels) }
                }
                Pill(Icons.Outlined.MoreVert, "更多", "") { onPanel(Panel.More) }
                // 投屏也进胶囊行：右上图标遥控到不了（根节点吃方向键），胶囊行是遥控唯一路径
                Pill(Icons.Outlined.Cast, "投屏", "") {
                    app.openCast(com.linas.zxys.ui.cast.CastRequest(build = { eng -> ctl.castMedia(eng) }, onCasted = { ctl.pauseForCast() }))
                }
            }
            SideEffect { onPillActions(acts.toList()) }
            Spacer(Modifier.height(if (tv) 10.dp else 6.dp))
            Text(
                operationHint, color = c.text2, fontSize = if (tv) 15.sp else 12.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun Modifier.horizontalScrollIfPhone(tv: Boolean): Modifier =
    if (tv) this else this.horizontalScroll(androidx.compose.foundation.rememberScrollState())

/** 金色进度 + 缓冲轨；TV 获得焦点时左右键 ±10 秒；手机可点按/拖动。 */
@Composable
private fun SeekBar(ctl: PlayerController, tv: Boolean, modifier: Modifier, onPoke: () -> Unit, onDragMs: (Long?) -> Unit) {
    var w by remember { mutableStateOf(IntSize.Zero) }
    var dragFrac by remember { mutableStateOf<Float?>(null) }
    val dur = ctl.durationMs
    val frac = dragFrac ?: if (dur > 0) (ctl.positionMs.toFloat() / dur).coerceIn(0f, 1f) else 0f
    LaunchedEffect(dragFrac) { onDragMs(dragFrac?.let { (it * dur).toLong() }) }
    Box(
        modifier
            // 0.2.8：手机触控高度 28 → 44dp（细条本身不变），拖动时滑块放大、左边时间跟着变
            .height(if (tv) 40.dp else 44.dp)
            .onSizeChanged { w = it }
            // 0.4.18：进度条不抢焦点。以前它可聚焦且横跨整行，遥控在胶囊行按右，焦点被它截走、
            // 左右键被它消费成快进，胶囊行永远移不过去（魔盒实测卡在选集）。快进走根节点按键（无子焦点时）。
            .pointerInput(dur) {
                detectTapGestures { o -> if (dur > 0 && w.width > 0) { ctl.seekTo((o.x / w.width * dur).toLong()); onPoke() } }
            }
            .pointerInput(dur) {
                detectDragGestures(
                    onDragStart = { o -> if (w.width > 0) dragFrac = (o.x / w.width).coerceIn(0f, 1f) },
                    onDragEnd = { dragFrac?.let { f -> if (dur > 0) ctl.seekTo((f * dur).toLong()) }; dragFrac = null; onPoke() },
                    onDragCancel = { dragFrac = null },
                ) { ch, _ -> if (w.width > 0) dragFrac = (ch.position.x / w.width).coerceIn(0f, 1f); onPoke() }
            },
        contentAlignment = Alignment.CenterStart
    ) {
        // 0.4.11：缓冲轨 = 内核报的真实缓冲位置（ExoPlayer / AVPlayer / MPV / 桌面系统播放器）；给不出（VLC）就不画，不再画假的 +8%
        val buf = if (dragFrac != null) frac else com.linas.zxys.data.ProgressMath.bufferedFraction(ctl.positionMs, ctl.bufferedMs, dur).coerceAtLeast(frac)
        GoldProgress(frac, Modifier.fillMaxWidth(), buffered = buf, height = if (dragFrac != null) 8.dp else if (tv) 6.dp else 4.dp)
        val knob = if (tv) 24.dp else if (dragFrac != null) 24.dp else 16.dp
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            Box(
                Modifier.offset(x = (maxWidth - knob) * frac).size(knob).clip(CircleShape).background(Color.White)
                    .border(if (dragFrac != null) 3.dp else 0.dp, ZxTheme.colors.accent, CircleShape)
            )
        }
    }
}

@Composable
private fun QuickPill(
    icon: ImageVector, label: String, value: String, tv: Boolean,
    highlight: Boolean = false, selected: Boolean = false, virtual: Boolean = false, onClick: () -> Unit,
) {
    val c = ZxTheme.colors
    val shape = RoundedCornerShape(50)
    Row(
        // 虚拟光标在胶囊行时关掉真焦点 / 悬停高亮，只剩虚拟光标一圈，不双高亮
        Modifier.zxFocusable(shape, onClick, BUTTON_FOCUS_SCALE, focusable = !virtual)
            .liquidGlass(shape, GlassLevel.Regular)
            // 遥控选中（虚拟光标）：和全局一样的琥珀焦点框 + 轻放大
            .then(if (selected) Modifier.graphicsLayer { scaleX = BUTTON_FOCUS_SCALE; scaleY = BUTTON_FOCUS_SCALE }.zxFocusRing(shape, true) else Modifier)
            .then(if (tv) Modifier else Modifier.heightIn(min = 40.dp))
            .padding(horizontal = if (tv) 24.dp else 14.dp, vertical = if (tv) 13.dp else 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (tv) 12.dp else 6.dp)
    ) {
        Icon(icon, null, tint = if (highlight) c.accent else c.text2, modifier = Modifier.size(if (tv) 20.dp else 16.dp))
        Text(label, color = if (highlight) c.accent else c.text2, fontSize = if (tv) 18.sp else 13.sp)
        if (value.isNotBlank()) Text(value, color = if (highlight) c.accent2 else c.text, fontSize = if (tv) 18.sp else 13.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

/** 3期（桌面）：+/- 键、滚轮调播放器音量，顶部小胶囊提示。 */
private fun nudgeVolume(ctl: PlayerController, delta: Float) {
    val set = DeviceControls.setVolume ?: return
    val v = ((DeviceControls.getVolume?.invoke() ?: 1f) + delta).coerceIn(0f, 1f)
    set(v)
    ctl.showHint("音量 ${(v * 100).toInt()}%", 1200)
}

// =============================== 手势 ===============================

private enum class Drag { None, Seek, Bright, Volume }

@Composable
private fun GestureLayer(ctl: PlayerController, onTap: () -> Unit) {
    val c = ZxTheme.colors
    var size by remember { mutableStateOf(IntSize.Zero) }
    var mode by remember { mutableStateOf(Drag.None) }
    var seekTarget by remember { mutableLongStateOf(0L) }
    var seekFrom by remember { mutableLongStateOf(0L) }
    var level by remember { mutableStateOf(0f) }
    var acc by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    val canBright = DeviceControls.setBrightness != null
    val canVol = DeviceControls.setVolume != null
    Box(
        Modifier.fillMaxSize()
            .onSizeChanged { size = it }
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = { ctl.togglePause() },
                )
            }
            .pointerInput(ctl.isVod) {
                detectDragGestures(
                    onDragStart = { o ->
                        acc = androidx.compose.ui.geometry.Offset.Zero
                        mode = Drag.None
                        seekTarget = ctl.positionMs
                        seekFrom = seekTarget
                        level = if (o.x < size.width / 2) DeviceControls.getBrightness?.invoke() ?: 0.5f else DeviceControls.getVolume?.invoke() ?: 0.5f
                    },
                    onDragEnd = {
                        if (mode == Drag.Seek) ctl.seekTo(seekTarget)
                        if (mode == Drag.Bright) DeviceControls.onBrightnessDragEnd?.invoke()
                        mode = Drag.None
                    },
                    onDragCancel = { mode = Drag.None },
                ) { change, drag ->
                    acc += drag
                    if (mode == Drag.None && (abs(acc.x) > 24f || abs(acc.y) > 24f)) {
                        mode = if (abs(acc.x) > abs(acc.y)) { if (ctl.isVod && ctl.durationMs > 0) Drag.Seek else Drag.None }
                        else if (change.position.x < size.width / 2) { if (canBright) Drag.Bright else Drag.None }
                        else { if (canVol) Drag.Volume else Drag.None }
                    }
                    when (mode) {
                        Drag.Seek -> {
                            // 满屏宽 = 3 分钟（不超过片长）
                            val span = minOf(180_000L, ctl.durationMs)
                            seekTarget = (seekTarget + (drag.x / size.width.coerceAtLeast(1) * span).toLong()).coerceIn(0L, ctl.durationMs)
                        }
                        Drag.Bright -> { level = (level - drag.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f); DeviceControls.setBrightness?.invoke(level); level = DeviceControls.getBrightness?.invoke() ?: level }
                        Drag.Volume -> { level = (level - drag.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f); DeviceControls.setVolume?.invoke(level); level = DeviceControls.getVolume?.invoke() ?: level }
                        Drag.None -> {}
                    }
                }
            }
    ) {
        if (mode != Drag.None) {
            val text = when (mode) {
                Drag.Seek -> {
                    val delta = (seekTarget - seekFrom) / 1000
                    formatTime(seekTarget) + " / " + formatTime(ctl.durationMs) + "\n" + (if (delta >= 0) "+" else "−") + formatTime(abs(delta) * 1000)
                }
                Drag.Bright -> "亮度 ${(level * 100).toInt()}%"
                Drag.Volume -> "音量 ${(level * 100).toInt()}%"
                Drag.None -> ""
            }
            Text(
                text, color = c.text, fontSize = 20.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.Center).liquidGlass(RoundedCornerShape(18.dp), GlassLevel.Thick).padding(horizontal = 22.dp, vertical = 14.dp)
            )
        }
    }
}

// =============================== 面板 ===============================

@Composable
private fun PanelBox(title: String, sub: String, tv: Boolean, content: @Composable ColumnScope.() -> Unit) {
    val c = ZxTheme.colors
    val panelShape = RoundedCornerShape(topStart = 28.dp, bottomStart = 28.dp)
    // 小屏不溢出：面板宽不超过屏宽 92%（手机竖屏 / 小窗口）
    BoxWithConstraints {
        val panelWidth = minOf(if (tv) 560.dp else 320.dp, maxWidth * 0.92f)
        Column(
            Modifier.fillMaxHeight().width(panelWidth)
                .clip(panelShape).background(c.bg.copy(alpha = 0.97f))
                .liquidGlass(panelShape, GlassLevel.Thick, 0.9f)
                // 吃掉面板内空白处的点击（不穿透到外面的「点外面关闭」）；不用 clickable，免得整块面板抢遥控焦点
                .pointerInput(Unit) { detectTapGestures { } }
                .padding(horizontal = if (tv) 40.dp else 18.dp, vertical = if (tv) 40.dp else 16.dp)
        ) {
            Text(title, color = c.text, fontSize = if (tv) 30.sp else 20.sp, fontWeight = FontWeight.Black, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (sub.isNotBlank()) Text(sub, color = c.text2, fontSize = if (tv) 16.sp else 13.sp, modifier = Modifier.padding(top = 6.dp))
            Spacer(Modifier.height(if (tv) 22.dp else 12.dp))
            content()
            Spacer(Modifier.height(if (tv) 16.dp else 10.dp))
            Text(
                if (LocalZxLayout.current.isTvDevice) "按返回键关闭" else "点面板外或按返回关闭",
                color = c.text3, fontSize = if (tv) 14.sp else 11.sp,
            )
        }
    }
}

/** 面板空状态（没有可选项时明说，不留一片空白让人以为没加载出来）。 */
@Composable
private fun PanelEmpty(text: String, tv: Boolean) {
    Text(text, color = ZxTheme.colors.text3, fontSize = if (tv) 17.sp else 13.sp, modifier = Modifier.padding(vertical = 12.dp))
}

@Composable
private fun ListPanel(title: String, sub: String, items: List<String>, selected: Int, tv: Boolean, onPick: (Int) -> Unit) {
    val c = ZxTheme.colors
    val first = remember { FocusRequester() }
    PanelBox(title, sub, tv) {
        if (items.isEmpty()) PanelEmpty("暂无可选项", tv)
        val state = rememberLazyListState(selected.coerceAtLeast(0))
        LazyColumn(Modifier.weight(1f, fill = false).gentleWheel(state), state = state, contentPadding = PaddingValues(vertical = 10.dp, horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(if (tv) 10.dp else 6.dp)) {  // 留边，首末项焦点框不被裁
            itemsIndexed(items) { i, s ->
                val sel = i == selected
                val shape = RoundedCornerShape(14.dp)
                Row(
                    Modifier.fillMaxWidth().zxFocusable(shape, { onPick(i) }, 1.04f, if (i == selected.coerceAtLeast(0)) first else null, glow = false)
                        .then(if (sel) Modifier.glassSelected(shape, c.accent) else Modifier.liquidGlass(shape, GlassLevel.Clear)).padding(horizontal = 20.dp, vertical = if (tv) 16.dp else 13.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(s, color = if (sel) Color.White else c.text, fontSize = if (tv) 20.sp else 15.sp, fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    if (sel) Text("✓", color = Color.White, fontSize = if (tv) 20.sp else 15.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
    ZxInitialFocus(first, enabled = tv)
}

private fun subtitlePillValue(ctl: PlayerController): String {
    if (!ctl.tracksSupported) return "不支持"
    val texts = ctl.tracks.filter { it.kind == com.linas.zxys.platform.TrackKind.Text }
    val sel = texts.firstOrNull { it.selected }
    return sel?.label?.take(10) ?: if (texts.isEmpty()) "无字幕" else "已关"
}

@Composable
private fun TrackRow(text: String, selected: Boolean, tv: Boolean, fr: FocusRequester? = null, onClick: () -> Unit) {
    val c = ZxTheme.colors
    val shape = RoundedCornerShape(14.dp)
    Row(
        Modifier.fillMaxWidth().zxFocusable(shape, onClick, 1.04f, fr, glow = false)
            .then(if (selected) Modifier.glassSelected(shape, c.accent) else Modifier.liquidGlass(shape, GlassLevel.Clear))
            .padding(horizontal = 20.dp, vertical = if (tv) 16.dp else 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text, color = if (selected) Color.White else c.text, fontSize = if (tv) 20.sp else 15.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (selected) Text("✓", color = Color.White, fontSize = if (tv) 20.sp else 15.sp, fontWeight = FontWeight.Bold)
    }
}

/** 本期：字幕 / 音轨面板。引擎不支持时明说原因，不放假按钮。 */
@Composable
private fun SubtitlePanel(ctl: PlayerController, tv: Boolean, onDone: () -> Unit) {
    val c = ZxTheme.colors
    val scope = rememberCoroutineScope()
    val audios = ctl.tracks.filter { it.kind == com.linas.zxys.platform.TrackKind.Audio }
    val texts = ctl.tracks.filter { it.kind == com.linas.zxys.platform.TrackKind.Text }
    val selAudio = audios.firstOrNull { it.selected }
    val selText = texts.firstOrNull { it.selected }
    val first = remember { FocusRequester() }
    ZxInitialFocus(first, enabled = tv)
    PanelBox("字幕 / 音轨", if (ctl.tracksSupported) "选择按集记忆，换集自动套用" else "当前播放内核不支持", tv) {
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(vertical = 10.dp, horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(if (tv) 10.dp else 6.dp)) {
            if (!ctl.tracksSupported) {
                // 不支持的原因按平台说：只有安卓系统原生（ExoPlayer）能切字幕 / 音轨和挂外挂字幕
                val platform = com.linas.zxys.platform.platformName()
                Text(
                    when {
                        platform.startsWith("Android") ->
                            "当前播放内核（${ctl.engine.name}）不支持字幕 / 音轨切换。\n在「更多 → 播放内核」切到系统原生（${com.linas.zxys.platform.nativePlayerName()}）即可，外挂字幕也只有它能挂。"
                        platform.startsWith("iOS") ->
                            "iOS 的两个播放内核（AVPlayer / MPV）都不支持字幕 / 音轨切换，外挂字幕也挂不了；换内核没用。"
                        else ->
                            "桌面端两个播放内核（${com.linas.zxys.platform.nativePlayerName()} / ${com.linas.zxys.platform.backupPlayerName()}）都不支持字幕 / 音轨切换，外挂字幕也挂不了；换内核没用。"
                    },
                    color = c.text2, fontSize = if (tv) 18.sp else 14.sp, lineHeight = if (tv) 26.sp else 20.sp,
                    modifier = Modifier.padding(vertical = 8.dp)
                )
                TrackRow("关闭", false, tv, first) { onDone() }
            } else {
                Text("音轨", color = c.accent, fontSize = if (tv) 17.sp else 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 4.dp))
                TrackRow("自动（默认音轨）", selAudio == null, tv, first) { ctl.selectAudioTrack(null); onDone() }
                audios.forEach { t -> TrackRow(t.label, t.id == selAudio?.id, tv) { ctl.selectAudioTrack(t); onDone() } }
                if (audios.isEmpty()) Text("本片暂无可选音轨", color = c.text3, fontSize = if (tv) 16.sp else 13.sp)
                Text("字幕", color = c.accent, fontSize = if (tv) 17.sp else 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 10.dp))
                TrackRow("关闭字幕", selText == null, tv) { ctl.selectSubtitleTrack(null); onDone() }
                texts.forEach { t ->
                    val ext = ctl.externalSubtitle
                    val label = if (ext != null && (t.label == ext.name || t.id.endsWith(":zxys-ext"))) "${t.label}（外挂）" else t.label
                    TrackRow(label, t.id == selText?.id, tv) { ctl.selectSubtitleTrack(t); onDone() }
                }
                if (texts.isEmpty()) Text("本片暂无字幕轨，可选外挂字幕", color = c.text3, fontSize = if (tv) 16.sp else 13.sp)
                if (ctl.isVod) {
                    Text("外挂字幕", color = c.accent, fontSize = if (tv) 17.sp else 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 10.dp))
                    TrackRow(ctl.externalSubtitle?.name?.takeIf { it.isNotBlank() } ?: "选择字幕文件（srt / ass / vtt）", ctl.externalSubtitle != null, tv) {
                        scope.launch { ctl.pickExternalSubtitle() }
                    }
                    if (ctl.externalSubtitle != null) TrackRow("移除外挂字幕", false, tv) { ctl.clearExternalSubtitle() }
                }
                Text("字幕大小", color = c.accent, fontSize = if (tv) 17.sp else 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 10.dp))
                TrackRow("大小 ${ctl.subtitleFontScale}x（点按循环）", false, tv) { ctl.cycleSubtitleFontScale() }
                Text("字幕延迟", color = c.accent, fontSize = if (tv) 17.sp else 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 10.dp))
                val offNow = ctl.subtitleOffsetMs
                val offText = if (offNow == 0L) "同步" else if (offNow > 0) "延后 ${offNow / 1000.0} 秒" else "提前 ${-offNow / 1000.0} 秒"
                TrackRow("延后 0.5 秒（当前 $offText）", false, tv) { ctl.adjustSubtitleOffset(500) }
                TrackRow("提前 0.5 秒（当前 $offText）", false, tv) { ctl.adjustSubtitleOffset(-500) }
                TrackRow("延迟归零", offNow == 0L, tv) { ctl.resetSubtitleOffset() }
                Text("延后（正数）实时生效；提前（负数）受字幕到达时机限制，只能存档、效果有限。", color = c.text3, fontSize = if (tv) 15.sp else 12.sp, modifier = Modifier.padding(top = 4.dp))
            }
        }
    }
}

/** 收纳菜单：线路/倍速/字幕音轨/画面/内核/全屏（底部胶囊行收起来，Lin 2026-12-17）。遥控焦点落第一项。 */
@Composable
private fun MorePanel(ctl: PlayerController, tv: Boolean, onPanel: (Panel) -> Unit, onDone: () -> Unit) {
    val c = ZxTheme.colors
    val app = LocalApp.current
    val first = remember { FocusRequester() }
    val items = mutableListOf<Triple<String, String, () -> Unit>>()
    if (ctl.isVod) {
        items += Triple("线路", ctl.currentLineName.ifBlank { "—" }) {
            if (ctl.lines.size > 1) onPanel(Panel.Lines) else app.toast("这部片只有一条线路")
        }
        items += Triple("倍速", formatSpeed(ctl.speed)) { onPanel(Panel.Speed) }
        items += Triple("字幕/音轨", subtitlePillValue(ctl)) { onPanel(Panel.Subtitles) }
    } else {
        val n = ctl.currentChannel?.lines?.size ?: 0
        items += Triple("线路", if (n > 0) "${ctl.lineIdx + 1} / $n" else "—") {
            if (n > 1) { ctl.selectLiveLine((ctl.lineIdx + 1) % n); onDone() } else app.toast("这个台只有一条线路")
        }
        items += Triple("字幕/音轨", subtitlePillValue(ctl)) { onPanel(Panel.Subtitles) }
    }
    items += Triple("画面", ctl.scale.label) { onPanel(Panel.Scale) }
    // 0.4.38：画质增强从设置页搬来播放页菜单（同一存档、默认开；引擎起播时读，播中切了下次起播生效；面板不关，能看清状态）
    items += Triple("画质增强（超分/锐化）", if (app.videoEnhance) "已开" else "已关") {
        app.changeVideoEnhance(!app.videoEnhance)
        app.toast(if (app.videoEnhance) "画质增强已开，下次起播生效" else "画质增强已关")
    }
    if (ctl.hasKernels) items += Triple("播放内核", ctl.kernel.label) { onPanel(Panel.Kernel) }
    DeviceControls.toggleFullscreen?.let { toggle -> items += Triple("全屏", "F") { toggle(); onDone() } }
    PanelBox("菜单", "", tv) {
        val state = rememberLazyListState()
        LazyColumn(Modifier.weight(1f, fill = false).gentleWheel(state), state = state, contentPadding = PaddingValues(vertical = 10.dp, horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(if (tv) 10.dp else 6.dp)) {  // 留边，首末项焦点框不被裁
            itemsIndexed(items) { i, (label, value, act) ->
                val shape = RoundedCornerShape(14.dp)
                Row(
                    Modifier.fillMaxWidth().zxFocusable(shape, act, 1.04f, if (i == 0) first else null, glow = false)
                        .liquidGlass(shape, GlassLevel.Clear).padding(horizontal = 20.dp, vertical = if (tv) 16.dp else 13.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(label, color = c.text, fontSize = if (tv) 20.sp else 15.sp, fontWeight = FontWeight.Bold, maxLines = 1, modifier = Modifier.weight(1f))
                    if (value.isNotBlank()) Text(value, color = c.text3, fontSize = if (tv) 17.sp else 13.sp, maxLines = 1)
                    Text(" ›", color = c.text3, fontSize = if (tv) 20.sp else 15.sp)
                }
            }
        }
    }
    ZxInitialFocus(first, enabled = tv)
}

@Composable
private fun EpisodePanel(ctl: PlayerController, tv: Boolean, onDone: () -> Unit) {
    val c = ZxTheme.colors
    val first = remember { FocusRequester() }
    val app = LocalApp.current
    val a = ctl.args as VodArgs
    val progress = remember {
        app.stores.loadProgress().filter { it.vodId == a.vodId }.associate { it.epName to (if (it.durationMs > 0) it.positionMs.toFloat() / it.durationMs else 0f) }
    }
    PanelBox("选集", "${ctl.currentLineName} · 共 ${ctl.playList.size} 集", tv) {
        if (ctl.playList.isEmpty()) PanelEmpty("这条线路暂无集数，换条线路试试", tv)
        val grid = rememberLazyGridState((ctl.curIdx - 4).coerceAtLeast(0))
        LazyVerticalGrid(GridCells.Fixed(if (tv) 4 else 3), Modifier.weight(1f, fill = false).gentleWheel(grid), state = grid, contentPadding = PaddingValues(10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            itemsIndexed(ctl.playList) { i, ep ->
                val cur = i == ctl.curIdx
                val shape = RoundedCornerShape(12.dp)
                Box(
                    Modifier.height(if (tv) 64.dp else 46.dp)
                        .zxFocusable(shape, { ctl.selectEpisode(i); onDone() }, 1.08f, if (cur) first else null, glow = false)
                        .then(if (cur) Modifier.clip(shape).background(c.accent.copy(alpha = 0.18f)).border(1.5.dp, c.accent, shape) else Modifier.liquidGlass(shape, GlassLevel.Clear)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(ep.name, color = if (cur) c.accent2 else c.text, fontSize = if (tv) 18.sp else 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 6.dp))
                    val p = progress[ep.name] ?: 0f
                    if (p > 0f) GoldProgress(p, Modifier.align(Alignment.BottomCenter).padding(horizontal = 14.dp, vertical = 8.dp).fillMaxWidth(), height = 3.dp)
                }
            }
        }
    }
    ZxInitialFocus(first, enabled = tv)
}

/** 直播台单：源 / 分组 / 台（台名 + 当前节目）。 */
@Composable
private fun ChannelDrawer(ctl: PlayerController, tv: Boolean, onPick: () -> Unit) {
    val c = ZxTheme.colors
    val la = ctl.args as LiveArgs
    val groups = remember(ctl.channels) { ctl.channels.map { it.group.ifBlank { "全部" } }.distinct() }
    var group by remember(ctl.channels) { mutableStateOf(ctl.currentChannel?.group?.ifBlank { "全部" }?.takeIf { it in groups } ?: groups.firstOrNull() ?: "全部") }
    val inGroup = remember(ctl.channels, group) { ctl.channels.withIndex().filter { it.value.group.ifBlank { "全部" } == group } }
    val curFocus = remember { FocusRequester() }
    val listState = rememberLazyListState()
    // 切分组焦点稳定：只有刚打开台单时焦点落当前台；之后切分组只滚列表，焦点留在分组项上（按右进台列表）
    var drawerOpened by remember { mutableStateOf(false) }
    LaunchedEffect(group) {
        val i = inGroup.indexOfFirst { it.index == ctl.curCh }.coerceAtLeast(0)
        runCatching { listState.scrollToItem(i) }
        if (!drawerOpened) {
            drawerOpened = true
            if (tv) curFocus.requestFocusWhenReady()
        }
    }
    val drawerShape = RoundedCornerShape(topEnd = 28.dp, bottomEnd = 28.dp)
    BoxWithConstraints {
    Row(
        Modifier.fillMaxHeight().width(minOf(if (tv) 860.dp else 420.dp, maxWidth * 0.94f))
            // 近不透明实底：以前只有半透明玻璃，播放页台名/暂停钮透出来和台单文字叠在一起（Lin 实机）
            .clip(drawerShape).background(c.bg.copy(alpha = 0.97f))
            .liquidGlass(drawerShape, GlassLevel.Thick, 0.92f)
            .pointerInput(Unit) { detectTapGestures { } }
            .padding(vertical = if (tv) 48.dp else 14.dp)
    ) {
        // 左栏调小给频道列表让地方（Lin 2026-12-17）：260→200dp，内边距同步收
        Column(Modifier.width(if (tv) 200.dp else 112.dp).padding(start = if (tv) 28.dp else 10.dp, end = 10.dp)) {
            if (la.sourceNames.size > 1) {
                Text("源", color = c.text3, fontSize = if (tv) 15.sp else 11.sp, modifier = Modifier.padding(bottom = 8.dp))
                la.sourceNames.forEach { s ->
                    DrawerItem(s, s == ctl.liveSourceName, tv) { ctl.switchLiveSource(s) }
                }
                Spacer(Modifier.height(16.dp))
            }
            Text("分组", color = c.text3, fontSize = if (tv) 15.sp else 11.sp, modifier = Modifier.padding(bottom = 8.dp))
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(vertical = 10.dp, horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                itemsIndexed(groups) { _, g -> DrawerItem(g, g == group, tv) { group = g } }
            }
        }
        // 左右栏分隔，源/分组和频道列表分开不贴
        Box(Modifier.fillMaxHeight().width(1.dp).background(Color.White.copy(alpha = 0.08f)))
        Column(Modifier.weight(1f)) {
        if (inGroup.isEmpty()) PanelEmpty(if (ctl.channels.isEmpty()) "暂无频道，先在设置里导入直播订阅" else "这个分组暂无频道", tv)
        LazyColumn(state = listState, modifier = Modifier.weight(1f, fill = false).gentleWheel(listState).padding(start = if (tv) 20.dp else 10.dp, end = if (tv) 32.dp else 10.dp), contentPadding = PaddingValues(vertical = 10.dp, horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            itemsIndexed(inGroup, key = { _, iv -> iv.index }) { _, iv ->
                val ch = iv.value
                val cur = iv.index == ctl.curCh
                val (now, _) = com.linas.zxys.data.EpgStore.nowAndNext(com.linas.zxys.data.EpgStore.progsFor(ctl.epgMap, ch.name))
                val shape = RoundedCornerShape(14.dp)
                Row(
                    Modifier.fillMaxWidth().zxFocusable(shape, { ctl.selectChannel(iv.index); onPick() }, 1.03f, if (cur) curFocus else null, glow = false)
                        .clip(shape).background(if (cur) c.accent.copy(alpha = 0.16f) else Color.Transparent)
                        .padding(horizontal = 18.dp, vertical = if (tv) 14.dp else 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("${iv.index + 1}", color = c.text3, fontSize = if (tv) 16.sp else 12.sp, modifier = Modifier.width(if (tv) 44.dp else 30.dp))
                    ChannelLogo(ch.name, ch.logo, Modifier.size(width = if (tv) 64.dp else 44.dp, height = if (tv) 38.dp else 28.dp))
                    Spacer(Modifier.width(if (tv) 16.dp else 10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(ch.name, color = if (cur) c.accent2 else c.text, fontSize = if (tv) 21.sp else 15.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (now != null) Text(now.title, color = c.text3, fontSize = if (tv) 15.sp else 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (ch.lines.size > 1) Text("${ch.lines.size} 线", color = c.accent, fontSize = if (tv) 14.sp else 10.sp)
                }
            }
        }
        Text(
            if (LocalZxLayout.current.isTvDevice) "按返回键关闭" else "点面板外或按返回关闭",
            color = c.text3, fontSize = if (tv) 14.sp else 11.sp,
            modifier = Modifier.padding(start = if (tv) 24.dp else 12.dp, top = 8.dp),
        )
        }
    }
    }
}

@Composable
private fun DrawerItem(text: String, sel: Boolean, tv: Boolean, onClick: () -> Unit) {
    val c = ZxTheme.colors
    val shape = RoundedCornerShape(12.dp)
    Text(
        text, color = if (sel) Color.White else c.text2, fontSize = if (tv) 16.sp else 12.sp, fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
        maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp).zxFocusable(shape, onClick, 1.04f, glow = false)
            // 选中紫蓝底白字（以前背景用 c.text 近白色 + 白字 = 白块看不见字，Lin 2026-12-17 实机）
            .clip(shape).background(if (sel) c.accent else Color.Transparent).padding(horizontal = 12.dp, vertical = if (tv) 9.dp else 7.dp)
    )
}

/** 0.2.8：遥控左右键连按加速：0.5 秒内连按算一串，前 3 下 10 秒、到第 8 下 30 秒、之后 60 秒。 */
internal class SeekAccel {
    private var lastAt = 0L
    private var streak = 0
    fun next(back: Boolean): Long {
        val now = com.linas.zxys.data.nowMs()
        streak = if (now - lastAt < 500) streak + 1 else 0
        lastAt = now
        val step = when {
            streak < 3 -> 10_000L
            streak < 8 -> 30_000L
            else -> 60_000L
        }
        return if (back) -step else step
    }
}
