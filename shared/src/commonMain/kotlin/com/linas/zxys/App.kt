package com.linas.zxys

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.*
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.compose.setSingletonImageLoaderFactory
import coil3.network.ktor3.KtorNetworkFetcherFactory
import coil3.request.crossfade
import com.linas.zxys.platform.PlatformBackHandler
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.theme.ZxUiPrefs
import com.linas.zxys.theme.ZxysTheme
import com.linas.zxys.ui.AppModel
import com.linas.zxys.ui.LocalApp
import com.linas.zxys.ui.Route
import com.linas.zxys.ui.detail.DetailScreen
import com.linas.zxys.ui.home.MainScreen
import com.linas.zxys.ui.kit.*
import com.linas.zxys.ui.player.PlayerScreen
import com.linas.zxys.ui.search.SearchScreen
import com.linas.zxys.ui.settings.SettingsScreen

/**
 * 四端共用入口。
 * @param isTv 安卓 TV（leanback）传 true：TV 版式 + 遥控焦点；桌面/平板宽屏也用 TV 版式（鼠标悬停 = 焦点）。
 */
@Composable
fun App(isTv: Boolean = false) {
    setSingletonImageLoaderFactory { ctx ->
        ImageLoader.Builder(ctx)
            .components { add(KtorNetworkFetcherFactory(httpClient = { com.linas.zxys.data.Http.imageClient })) } // 0.4.20：海报走和片源同一套网络（TlsTrust / 默认 UA）
            .crossfade(true)
            .build()
    }
    // 0.2.1：协程里漏出来的异常不再打崩进程——记日志 + 顶部提示（fix16 各页 try/catch 的统一兜底）
    val toasterRef = remember { arrayOfNulls<Toaster>(1) }
    val scope = rememberCoroutineScope {
        kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
            try { com.linas.zxys.data.CrashLog.recordNonFatal(e) } catch (_: Throwable) { }
            try { toasterRef[0]?.show("出错了（已拦下）：" + (e.message ?: e::class.simpleName ?: "未知").take(60)) } catch (_: Throwable) { }
        }
    }
    val toaster = remember { Toaster(scope).also { toasterRef[0] = it } }
    val app = remember { AppModel(isTv, scope, toaster) }
    // 4期：投屏接收服务 / 电视当引擎保活 / 扫码深链
    LaunchedEffect(app) { app.startBackground() }
    // 0.4.15：播放器护栏拦下的崩溃（进程不退）。2027-01-01 用户不要闪退日志弹窗：日志已写文件，这里只清掉不弹
    LaunchedEffect(app) {
        com.linas.zxys.platform.PlayerCrashGuard.caught.collect { t ->
            if (t != null) com.linas.zxys.platform.PlayerCrashGuard.caught.value = null
        }
    }
    AppRoot(app)
}

/** 根：主题 + 设计稿坐标缩放 + 页面栈 + 返回键 + 顶部提示。截图测试直接调它。 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun AppRoot(app: AppModel) {
    val back = remember { BackDispatcher() }
    val routeStates = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    val routeKeyTracker = remember { com.linas.zxys.ui.RouteKeyTracker() }
    val iosShell = remember { com.linas.zxys.data.platformIsIos() }
    ZxysTheme(ZxUiPrefs(focusOutline = app.focusOutline, backdrop = app.backdropLevel)) {
        CompositionLocalProvider(LocalApp provides app, LocalBack provides back, LocalToaster provides app.toaster) {
            // 12-31 输入法全局收起：键盘开着时返回 / Esc 先收键盘，不退页（真电视的系统输入法自己吃返回，不拦）
            val ime = rememberZxIme()
            val imeOpen = zxImeOpen() && !app.isTv
            val imeOpenNow by rememberUpdatedState(imeOpen)
            // 切页收键盘（页内切标签由各页用 ZxHideImeOnChange）
            ZxHideImeOnChange(app.stack.lastOrNull(), ime)
            PlatformBackHandler(enabled = back.active || imeOpen) {
                if (imeOpenNow) ime.hide() else back.dispatch()
            }
            DisposableEffect(back) {
                com.linas.zxys.platform.BackBridge.dispatch = { back.dispatch() }
                onDispose { com.linas.zxys.platform.BackBridge.dispatch = null }
            }
            BoxWithConstraints(
                Modifier
                    .fillMaxSize()
                    .background(ZxTheme.colors.bg)
                    .onPreviewKeyEvent {
                        // 桌面 Esc = 返回（安卓返回键 / 遥控返回走 PlatformBackHandler）；键盘开着先收键盘
                        if (it.type == KeyEventType.KeyUp && it.key == Key.Escape) {
                            if (imeOpenNow) { ime.hide(); true } else back.dispatch()
                        } else false
                    }
            ) {
                val tvLayout = app.isTv || maxWidth >= 840.dp
                // TV：整屏按 1920 设计稿坐标（效果图的 px 即 dp）；桌面/平板宽屏按 1600 设计宽缩放；手机不缩放。
                val factor = when {
                    app.isTv -> maxWidth.value / 1920f
                    tvLayout -> (maxWidth.value / 1600f).coerceIn(0.62f, 1.25f)
                    else -> 1f
                }
                val base = LocalDensity.current
                val density = if (factor == 1f) base else Density(base.density * factor, fontScale = 1f)
                CompositionLocalProvider(
                    LocalDensity provides density,
                    LocalZxLayout provides ZxLayout(tv = tvLayout, isTvDevice = app.isTv),
                    LocalUiScale provides factor,
                    // 0.2.8：焦点滚动统一手感（安卓 TV 默认的「钉 30% + 125ms 猛跳」换成「看得见不动、要动留边距、300ms 缓动」）
                    androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides rememberZxBringIntoView(if (tvLayout) 48.dp else 24.dp),
                ) {
                    ZxBackHandler(enabled = app.stack.size > 1) { app.pop() }
                    Box(Modifier.fillMaxSize()) {
                        // 0.3.1：全局科幻背景图 + 渐变暗罩（设置 → 界面 → 背景图）；播放页自己铺黑底盖住
                        AppBackdrop(app.backdropLevel)
                        // Lin 2026-12-18：当前海报半透明铺满全屏（压在默认壁纸上）；没海报/播放页不铺，露出默认壁纸
                        // 焦点快速划过时防抖 300ms 再换图，免得逐卡解码（老盒子吃不消）
                        val posterShown by produceState(app.posterBg, app.posterBg) {
                            if (value != app.posterBg) { kotlinx.coroutines.delay(300); value = app.posterBg }
                        }
                        if (posterShown.isNotBlank() && app.stack.last() !is Route.Player) {
                            androidx.compose.animation.Crossfade(
                                targetState = posterShown,
                                animationSpec = if (PerfFlags.animations) androidx.compose.animation.core.tween(450) else androidx.compose.animation.core.snap(),
                                label = "posterBg",
                            ) { pic ->
                                Box(Modifier.fillMaxSize()) {
                                    if (pic.isNotBlank()) {
                                        HeroImage(pic, Modifier.fillMaxSize(), alignment = Alignment.Center, alpha = 0.36f,
                                            fadeEnabled = false, maxUpscale = 6f)
                                        // 半透明海报上再压一层暗罩，保证文字可读
                                        Box(Modifier.fillMaxSize().background(
                                            androidx.compose.ui.graphics.Brush.verticalGradient(
                                                0f to ZxTheme.colors.bg.copy(alpha = 0.55f),
                                                0.45f to ZxTheme.colors.bg.copy(alpha = 0.38f),
                                                1f to ZxTheme.colors.bg.copy(alpha = 0.72f),
                                            )))
                                    }
                                }
                            }
                        }
                        // 0.4.6：iOS 外壳改为铺满整屏（忽略安全区，播放页横屏画面不再让出刘海那一条 → 左边一块黑）；
                        // 非播放页仍按安全区排版（等同以前 SwiftUI 外壳只在安全区内显示 Compose），播放页全屏、控制层自己避开刘海
                        val top0 = app.stack.last()
                        // Lin 2026-12-18 焦点全过一遍：弹窗（更新/投屏/同步确认/导入/闪退）在时，
                        // 背景页整棵关掉焦点，遥控只能在弹窗里走，不会跳到看不见的背景元素上
                        val overlayOpen = app.castSheet != null || app.castPair != null || app.syncConfirm != null || app.musicConfirm != null ||
                            app.importSheet != null || app.crashText != null ||
                            (top0 !is Route.Player && app.updateOffer != null)
                        // 弹窗关掉后把焦点送回打开前遥控停的那一项（明确记下的 FocusRequester，逐帧重试送达）。
                        // 12-31：删掉以前「往下找一个」的几何兜底——落点不可预期，宁可等页面自己的初始焦点；
                        // 叠弹窗（投屏里再弹配对）只记第一层打开前的那一项，不被弹窗里的项覆盖。
                        var wasOverlay by remember { mutableStateOf(false) }
                        val pendingRestore = remember { arrayOfNulls<androidx.compose.ui.focus.FocusRequester>(1) }
                        if (overlayOpen && !wasOverlay && pendingRestore[0] == null) pendingRestore[0] = FocusMemory.last
                        LaunchedEffect(overlayOpen) {
                            if (wasOverlay && !overlayOpen && tvLayout) {
                                val back0 = pendingRestore[0]
                                pendingRestore[0] = null
                                back0?.requestFocusWhenReady()
                            }
                            wasOverlay = overlayOpen
                        }
                        Box(
                            Modifier.fillMaxSize()
                                .then(if (overlayOpen) Modifier.focusProperties { canFocus = false } else Modifier)
                                .then(
                                if (iosShell && top0 !is Route.Player) Modifier.windowInsetsPadding(WindowInsets.safeDrawing.exclude(WindowInsets.ime))
                                else Modifier
                            )
                                // 12-31：页面内容垫到键盘上方（播放页 / 真电视不垫）；页内再垫会被 insets 消费掉，不叠两份
                                .then(if (!app.isTv && top0 !is Route.Player) Modifier.zxImePadding() else Modifier)
                        ) {
                        // 0.4.32：每层页面各存一份可保存状态（列表滚动位置、遥控最后停的海报）——从详情返回首页 / 影视 / 收藏，
                        // 列表回到原位置、焦点落回刚才那张卡（以前整页重建，滚动归零、焦点跳回第一张）。弹掉的层把存的状态删掉。
                        val routeKeys = routeKeyTracker.keysFor(app.stack)
                        val knownKeys = remember { mutableSetOf<String>() }
                        LaunchedEffect(routeKeys) {
                            (knownKeys - routeKeys.toSet()).forEach { routeStates.removeState(it) }
                            knownKeys.clear(); knownKeys.addAll(routeKeys)
                        }
                        routeStates.SaveableStateProvider(routeKeys.last()) {
                        when (val top = top0) {
                            Route.Main -> MainScreen()
                            is Route.Search -> key(top) { SearchScreen(top) }
                            is Route.Detail -> key(top) { DetailScreen(top) }
                            is Route.Player -> key(top) { PlayerScreen(top.args) }
                            Route.Settings -> SettingsScreen(standalone = true)
                            Route.Sources -> SettingsScreen(standalone = true)
                            Route.Toolbox -> com.linas.zxys.ui.tools.ToolboxScreen()
                            is Route.LibBrowse -> key(top) { com.linas.zxys.ui.library.LibBrowseScreen(top) }
                            is Route.Music -> key(top) { com.linas.zxys.ui.library.MusicScreen(top) }
                        }
                        }
                        }
                        // 弹窗层与页面层分开：页面层关焦点时弹窗照样能走（见上 overlayOpen）
                        Box(
                            Modifier.fillMaxSize().then(
                                if (iosShell && top0 !is Route.Player) Modifier.windowInsetsPadding(WindowInsets.safeDrawing.exclude(WindowInsets.ime))
                                else Modifier
                            )
                        ) {
                        app.castSheet?.let { r -> com.linas.zxys.ui.cast.CastSheet(r) { app.castSheet = null } }
                        app.castPair?.let { p -> com.linas.zxys.ui.cast.PairDialog(p) }
                        app.syncConfirm?.let { p -> com.linas.zxys.ui.settings.SyncConfirmDialog(p) }
                        app.importSheet?.let { r -> key(r) { com.linas.zxys.ui.settings.ImportSheetHost(r) { app.importSheet = null } } }
                        // 音乐确认弹窗画在导入弹窗之上：导入触发的音乐确认不能被导入弹窗盖住
                        app.musicConfirm?.let { p -> com.linas.zxys.ui.settings.MusicConfirmDialog(p) }
                        app.crashText?.let { t -> com.linas.zxys.ui.settings.CrashDialog(t) { app.crashText = null } }
                        // 0.4.11：有新版本——播放中不弹，退出播放页再弹
                        // 更新弹窗不与其它弹窗叠：等其它弹窗关了再弹（叠着时焦点请求会落空）
                        if (top0 !is Route.Player && app.crashText == null && app.castSheet == null && app.castPair == null &&
                            app.syncConfirm == null && app.musicConfirm == null && app.importSheet == null)
                            app.updateOffer?.let { f -> key(f) { com.linas.zxys.ui.settings.UpdateDialog(f) { app.updateOffer = null } } }
                        }
                        TopPill(
                            app.toaster.message,
                            Modifier.align(Alignment.TopCenter).padding(top = if (tvLayout) 40.dp else 56.dp)
                        )
                    }
                }
            }
        }
    }
}
