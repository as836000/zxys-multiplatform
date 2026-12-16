package com.linas.zxys

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.*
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
    // 0.4.15：播放器护栏拦下的崩溃 → 弹闪退日志窗（进程不退）
    LaunchedEffect(app) {
        com.linas.zxys.platform.PlayerCrashGuard.caught.collect { t ->
            if (t != null) { app.crashText = t; com.linas.zxys.platform.PlayerCrashGuard.caught.value = null }
        }
    }
    AppRoot(app)
}

/** 根：主题 + 设计稿坐标缩放 + 页面栈 + 返回键 + 顶部提示。截图测试直接调它。 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun AppRoot(app: AppModel) {
    val back = remember { BackDispatcher() }
    val iosShell = remember { com.linas.zxys.data.platformIsIos() }
    ZxysTheme(ZxUiPrefs(focusOutline = app.focusOutline, backdrop = app.backdropLevel)) {
        CompositionLocalProvider(LocalApp provides app, LocalBack provides back, LocalToaster provides app.toaster) {
            PlatformBackHandler(enabled = back.active) { back.dispatch() }
            DisposableEffect(back) {
                com.linas.zxys.platform.BackBridge.dispatch = { back.dispatch() }
                onDispose { com.linas.zxys.platform.BackBridge.dispatch = null }
            }
            BoxWithConstraints(
                Modifier
                    .fillMaxSize()
                    .background(ZxTheme.colors.bg)
                    .onPreviewKeyEvent {
                        // 桌面 Esc = 返回（安卓返回键 / 遥控返回走 PlatformBackHandler）
                        if (it.type == KeyEventType.KeyUp && it.key == Key.Escape) back.dispatch() else false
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
                        // 0.4.6：iOS 外壳改为铺满整屏（忽略安全区，播放页横屏画面不再让出刘海那一条 → 左边一块黑）；
                        // 非播放页仍按安全区排版（等同以前 SwiftUI 外壳只在安全区内显示 Compose），播放页全屏、控制层自己避开刘海
                        val top0 = app.stack.last()
                        Box(
                            Modifier.fillMaxSize().then(
                                if (iosShell && top0 !is Route.Player) Modifier.windowInsetsPadding(WindowInsets.safeDrawing.exclude(WindowInsets.ime))
                                else Modifier
                            )
                        ) {
                        when (val top = top0) {
                            Route.Main -> MainScreen()
                            is Route.Search -> key(top) { SearchScreen(top) }
                            is Route.Detail -> key(top) { DetailScreen(top) }
                            is Route.Player -> key(top) { PlayerScreen(top.args) }
                            Route.Settings -> SettingsScreen(standalone = true)
                            Route.Sources -> SettingsScreen(standalone = true)
                            Route.Toolbox -> com.linas.zxys.ui.tools.ToolboxScreen()
                        }
                        app.castSheet?.let { r -> com.linas.zxys.ui.cast.CastSheet(r) { app.castSheet = null } }
                        app.castPair?.let { p -> com.linas.zxys.ui.cast.PairDialog(p) }
                        app.syncConfirm?.let { p -> com.linas.zxys.ui.settings.SyncConfirmDialog(p) }
                        app.importSheet?.let { r -> key(r) { com.linas.zxys.ui.settings.ImportSheetHost(r) { app.importSheet = null } } }
                        app.crashText?.let { t -> com.linas.zxys.ui.settings.CrashDialog(t) { app.crashText = null } }
                        // 0.4.11：有新版本——播放中不弹，退出播放页再弹
                        if (top0 !is Route.Player && app.crashText == null) app.updateOffer?.let { f -> key(f) { com.linas.zxys.ui.settings.UpdateDialog(f) { app.updateOffer = null } } }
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
