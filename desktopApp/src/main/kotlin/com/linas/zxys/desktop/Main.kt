package com.linas.zxys.desktop

import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.graphics.asSkiaBitmap
import okio.Path.Companion.toPath
import androidx.compose.ui.window.Window
import androidx.compose.foundation.gestures.detectDragGestures
import kotlinx.coroutines.launch
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.draganddrop.awtTransferable
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.linas.zxys.App
import com.linas.zxys.ui.kit.applySpec
import com.linas.zxys.platform.BackBridge
import com.linas.zxys.platform.DeviceControls
import com.linas.zxys.platform.ZxysDesktop
import java.awt.AWTEvent
import java.awt.Toolkit
import java.awt.event.AWTEventListener
import java.awt.event.MouseEvent

/**
 * 0.4.3：CI 冒烟用。设了环境变量 ZXYS_SMOKE_FILE 时，把 JVM 信息写进该文件（能写出来 = JVM 初始化成功），
 * 窗口画出第一帧后再追加 WINDOW_OK；再设 ZXYS_SMOKE_EXIT=1 则 3 秒后自动退出。普通用户不受影响。
 */
private val smokeFile: java.io.File? = System.getenv("ZXYS_SMOKE_FILE")?.takeIf { it.isNotBlank() }?.let { java.io.File(it) }

private fun smoke(line: String) {
    val f = smokeFile ?: return
    runCatching { f.appendText(line + "\n") }
}

/**
 * 0.4.9：Windows 默认改回显卡渲染（Direct3D），显卡起不来时 Skiko 自动按 Direct3D → OpenGL → 软件 往下退。
 * 0.4.7 改成默认软件渲染（CPU 光栅）后，CPU 每帧要把整窗重画一遍；0.4.8 的整窗背景图（每帧三次插值放大）+ 剧照淡出层
 * 在 CPU 上一帧要几百毫秒（CI Windows 首页横滑 0.4.8 每帧 ~820ms，同一页 Mac Metal 33ms）→ 用户说的「卡成狗」。
 * 0.4.9 先选了 OpenGL（0.4.7 量过画面逐像素一致），但 CI 首页横滑实测 OpenGL 窗口一滚就被 Skiko 退成软件渲染（~280–320ms/帧），
 * 同一页 Direct3D 31ms/帧、界面线程基本空闲 → 默认改 Direct3D（= Skiko 在 Windows 上的原生默认）。Direct3D 已知：约半像素采样偏移、
 * 视频冒烟画出帧比例低于 OpenGL（CI 69%，Hyper-V 虚拟显卡），真机待确认；想用 OpenGL / 软件可设 SKIKO_RENDER_API。
 * 用户或 .bat 显式设了 SKIKO_RENDER_API / -Dskiko.renderApi 时尊重用户（「ZXYS-软件渲染.bat」= SOFTWARE，「ZXYS-硬件加速.bat」= DIRECT3D）。
 * 实际用上的渲染方式窗口出来后再读（window.renderApi）；落到软件渲染时图片缩放降到双线性（见 [applyActualRenderApi]）。macOS 不动（Metal）。
 */
internal fun chooseRenderApi(): String {
    val env = System.getenv("SKIKO_RENDER_API")?.trim().orEmpty()
    val prop = System.getProperty("skiko.renderApi")?.trim().orEmpty()
    if (env.isNotEmpty() || prop.isNotEmpty()) return "user:" + prop.ifEmpty { env }
    val os = System.getProperty("os.name").orEmpty().lowercase()
    if (os.contains("win")) {
        // OpenGL 原生闪退降级（一次性）：只认上次启动 2 分钟内死在 OpenGL 渲染，命中这次走软件渲染，
        // 不落盘锁——下次启动自动重试硬件，正常退出也清标记。旧版落盘锁 3 天会循环误判（2026-12-23 实测拖动卡），
        // 存量标记启动时直接作废。显式设了环境变量/属性的走上面分支，不受这里影响。
        try {
            com.linas.zxys.data.CrashLog.clearRenderSoftwareMark()
            if (com.linas.zxys.data.CrashLog.lastCrashWasOpenGlRender()) {
                System.setProperty("skiko.renderApi", "SOFTWARE")
                return "crash-openGL-fallback:SOFTWARE"
            }
        } catch (_: Throwable) { }
        System.setProperty("skiko.renderApi", "DIRECT3D")
        return "default:DIRECT3D"
    }
    return "default:platform"
}

/** 0.4.9：窗口出来后看实际渲染方式；CPU（软件）渲染时把图片缩放从三次插值降到双线性（CPU 上三次插值每帧整窗重算最贵）。 */
internal fun applyActualRenderApi(api: String) {
    if (api.startsWith("SOFTWARE")) {
        com.linas.zxys.ui.kit.PerfFlags.defaultImageQuality = androidx.compose.ui.graphics.FilterQuality.Low
        com.linas.zxys.ui.kit.PerfFlags.imageQuality = androidx.compose.ui.graphics.FilterQuality.Low
        com.linas.zxys.ui.kit.PerfFlags.defaultFadeOffscreen = false
        com.linas.zxys.ui.kit.PerfFlags.fadeOffscreen = false
    }
    // 冒烟：逐项开关在默认值定好后再套一次
    System.getenv("ZXYS_PERF")?.takeIf { it.isNotBlank() }?.let { com.linas.zxys.ui.kit.PerfFlags.applySpec(it) }
}

fun main() {
    // 0.4.8：macOS 菜单栏应用名「壳」（Dock 名来自 Info.plist）
    System.setProperty("apple.awt.application.name", "壳")
    val api = chooseRenderApi()
    smoke("RENDER_API_CHOICE $api")
    smoke("JVM_OK java.version=${System.getProperty("java.version")} java.home=${System.getProperty("java.home")} " +
        "resources.dir=${System.getProperty("compose.application.resources.dir")} file.encoding=${System.getProperty("file.encoding")}")
    zxysMain()
}

private fun zxysMain() = application {
    // 0.2.1：全局崩溃捕获（堆栈写 crash/last_crash.txt，下次启动弹窗）
    com.linas.zxys.data.installCrashHandler()
    // 3期：vlcj 播放器工厂、扫码推送、播放器音量
    ZxysDesktop.init()
    // 0.4.9：桌面也记「会话还活着」，上次没正常退出（原生崩溃 / 被杀）下次启动能弹出来（带 hs_err 日志）
    runCatching { com.linas.zxys.data.CrashLog.onAppStart(); com.linas.zxys.data.CrashLog.sessionForeground() }
    Runtime.getRuntime().addShutdownHook(Thread { runCatching { com.linas.zxys.data.CrashLog.sessionBackground() } })
    // 0.4.8：CI 横向行滚动帧时冒烟（只在 ZXYS_SMOKE_SCROLL=1 时）
    ScrollSmoke.prepare(::smoke)
    val state = rememberWindowState(
        width = 1280.dp, height = 800.dp,
        // 0.4.7：渲染冒烟铺满屏幕（片源 1080p 缩放到屏幕大小，看缩放画质）
        placement = if (smokeFile != null && System.getenv("ZXYS_SMOKE_RENDER") == "1") WindowPlacement.Maximized else WindowPlacement.Floating
    )
    // 播放页 F / F11 / 「全屏」胶囊切换；离开播放页自动退出全屏（进播放页不自动全屏）
    DeviceControls.toggleFullscreen = {
        state.placement = if (state.placement == WindowPlacement.Fullscreen) WindowPlacement.Floating else WindowPlacement.Fullscreen
    }
    DeviceControls.fullscreen = { on -> if (!on && state.placement == WindowPlacement.Fullscreen) state.placement = WindowPlacement.Floating }

    /** 0.4.2：返回 = 关浮层 / 退出当前页（播放页退出时顺带退全屏）；已经在首页时若还在全屏就退全屏。 */
    fun goBack(): Boolean {
        val done = try { BackBridge.dispatch?.invoke() ?: false } catch (_: Throwable) { false }
        if (!done && state.placement == WindowPlacement.Fullscreen) { state.placement = WindowPlacement.Floating; return true }
        return done
    }

    val appIcon = androidx.compose.runtime.remember {
        runCatching {
            Thread.currentThread().contextClassLoader.getResourceAsStream("app_icon.png")!!.use { javax.imageio.ImageIO.read(it) }
                .let { androidx.compose.ui.graphics.painter.BitmapPainter(it.toComposeImageBitmap()) }
        }.getOrNull()
    }
    // Lin 2026-12-18：Windows 原生标题栏是白条、和深色界面不搭 → Windows 改无边框 + 自绘深色标题栏（见下 WinTitleBar），Mac 不动
    val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")
    Window(
        onCloseRequest = { runCatching { com.linas.zxys.data.CrashLog.sessionBackground() }; exitApplication() },
        title = "壳",
        undecorated = isWindows,
        // 0.4.8：窗口 / 任务栏图标（统一图标）
        icon = appIcon,
        state = state,
        // 0.4.2：Esc 放到窗口级处理（不依赖页面里有没有拿到焦点）——Windows / Mac 直播页以前退不出来
        onPreviewKeyEvent = {
            if (it.key == Key.Escape || it.key == Key.Back) {
                if (it.type == KeyEventType.KeyUp) goBack()
                true
            } else false
        },
    ) {
        // 0.4.9：实际渲染方式（Skiko 可能已从 Direct3D 自动退到 OpenGL / 软件）
        androidx.compose.runtime.LaunchedEffect(Unit) {
            val actual = runCatching { window.renderApi.toString() }.getOrDefault("?")
            applyActualRenderApi(actual)
            smoke("RENDER_API_ACTUAL $actual")
            com.linas.zxys.data.CrashLog.trail("渲染 $actual @${com.linas.zxys.data.nowMs()}")
            // 会话心跳：证明进程活了多久，异常退出时渲染降级判定靠它区分「刚启动就崩」和「用了很久被强杀」
            while (true) {
                kotlinx.coroutines.delay(30_000)
                runCatching { com.linas.zxys.data.CrashLog.sessionHeartbeat() }
            }
        }
        // 0.4.2：鼠标侧键「后退」（Windows XButton1 / Mac 第 4 键 = AWT button 4）= 返回
        DisposableEffect(Unit) {
            val listener = AWTEventListener { e ->
                if (e is MouseEvent && e.id == MouseEvent.MOUSE_RELEASED && e.button == 4) {
                    e.consume()
                    goBack()
                }
            }
            Toolkit.getDefaultToolkit().addAWTEventListener(listener, AWTEvent.MOUSE_EVENT_MASK)
            onDispose { Toolkit.getDefaultToolkit().removeAWTEventListener(listener) }
        }
        if (smokeFile != null && System.getenv("ZXYS_SMOKE_RENDER") == "1") {
            // 0.4.7：渲染冒烟——整窗只放播放画面，播 20 秒，记实际渲染 API / 收到帧数 / 画了几帧 / CPU，最后截屏
            RenderSmoke(window, ::smoke) { exitApplication() }
            return@Window
        }
        if (smokeFile != null) {
            androidx.compose.runtime.LaunchedEffect(Unit) {
                smoke("WINDOW_OK vlc=${com.linas.zxys.engine.VlcjRuntime.bundledDirs().joinToString()}")
                // 0.4.5：ZXYS_SMOKE_PLAY=1 → 真导入一个直播台单 + 一个采集接口，再用打包好的 VLC 播第一个台 12 秒，记帧数 / 缓冲 / 比例，存一帧画面
                if (System.getenv("ZXYS_SMOKE_PLAY") == "1") runCatching { smokePlay(::smoke) }.onFailure { smoke("PLAY_EXCEPTION $it") }
                // 0.4.9：系统原生内核冒烟（Media Foundation / AVPlayer）：直接用原生内核 + 双内核（看会不会自动换备用）
                if (System.getenv("ZXYS_SMOKE_NATIVE") == "1") runCatching { nativeSmoke(::smoke) }.onFailure { smoke("NATIVE_EXCEPTION $it") }
                if (System.getenv("ZXYS_SMOKE_EXIT") == "1") { kotlinx.coroutines.delay(3000); exitApplication() }
            }
        }
        ScrollSmoke.Driver(window, ::smoke) { exitApplication() }
        // 0.4.9：把 .apk / .zip 拖进窗口 → 工具箱页「安装本机 APK」（不在工具箱页时不处理）
        val dropTarget = androidx.compose.runtime.remember {
            object : androidx.compose.ui.draganddrop.DragAndDropTarget {
                @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
                override fun onDrop(event: androidx.compose.ui.draganddrop.DragAndDropEvent): Boolean {
                    val cb = com.linas.zxys.platform.FilePicker.onDropped ?: return false
                    val t = runCatching { event.awtTransferable }.getOrNull() ?: return false
                    if (!t.isDataFlavorSupported(java.awt.datatransfer.DataFlavor.javaFileListFlavor)) return false
                    val files = runCatching { t.getTransferData(java.awt.datatransfer.DataFlavor.javaFileListFlavor) as List<*> }.getOrNull() ?: return false
                    val f = files.filterIsInstance<java.io.File>().firstOrNull { it.name.endsWith(".apk", true) || it.name.endsWith(".zip", true) } ?: return false
                    cb {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.linas.zxys.adb.TvToolbox.fromFile(f.absolutePath.toPath()) }
                    }
                    return true
                }
            }
        }
        androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.fillMaxSize()) {
            if (isWindows && state.placement != WindowPlacement.Fullscreen) {
                WinTitleBar(
                    maximized = state.placement == WindowPlacement.Maximized,
                    onMinimize = { state.isMinimized = true },
                    onToggleMaximize = {
                        state.placement = if (state.placement == WindowPlacement.Maximized) WindowPlacement.Floating else WindowPlacement.Maximized
                    },
                    onClose = { runCatching { com.linas.zxys.data.CrashLog.sessionBackground() }; exitApplication() },
                )
            }
            @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
            androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.weight(1f).dragAndDropTarget(
                shouldStartDragAndDrop = { com.linas.zxys.platform.FilePicker.onDropped != null },
                target = dropTarget,
            )) {
                App(isTv = false)
            }
        }
    }
}

/** 0.4.5：CI 冒烟（Windows runner）：导入 + 播放。只报告，不影响出包。 */
private suspend fun smokePlay(log: (String) -> Unit) {
    val stores = com.linas.zxys.data.Stores(java.nio.file.Files.createTempDirectory("zxsmoke").toString().toPath())
    val inputs = (System.getenv("ZXYS_SMOKE_IMPORTS") ?: "http://8.137.121.66:20241/|https://cj.lziapi.com/api.php/provide/vod/").split('|').filter { it.isNotBlank() }
    for (u in inputs) {
        val r = runCatching { com.linas.zxys.data.ImportStore.importSourceText(stores, u) }.getOrElse { com.linas.zxys.data.ImportOutcome.Fail("异常 $it") }
        log("IMPORT 「$u」→ ${r::class.simpleName} ${r.message}")
    }
    val live = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.linas.zxys.data.LiveRepository(stores).loadAll() }
    log("LIVE ${live.channels.size} 个台 失败=${live.failed} 前三=${live.channels.take(3).map { it.name }}")
    val vod = stores.loadVodSources().firstOrNull()
    val vodUrl = if (vod != null) runCatching {
        val items = com.linas.zxys.data.VodClient.browse(vod.api, vod.name, "", 1, vod.id, vod.isXmlCms).getOrThrow()
        val d = com.linas.zxys.data.VodClient.detail(vod.api, items.first().id, vod.isXmlCms).getOrThrow()
        log("VOD 首页 ${items.size} 条，详情「${items.first().name}」线路 ${d.lines.map { it.name + "·" + it.episodes.size }}")
        d.lines.firstOrNull()?.episodes?.firstOrNull()?.url
    }.getOrElse { log("VOD 失败 $it"); null } else null
    // 0.4.6：点播再测一遍不去广告（区分「去广告本地列表」与「流本身 / 网络」）；每路都记音频状态，最后测一次原地重开后是否仍有声（以前重开会把整个进程的音频会话静音）
    val targets = listOfNotNull(
        live.channels.firstOrNull()?.let { Triple("live", it.url, false) },
        vodUrl?.let { Triple("vod", it, true) },
        vodUrl?.let { Triple("vod-noad", it, true) }
    )
    vodUrl?.let { log("VOD url host=${it.substringAfter("://").substringBefore('/')} ext=${it.substringBefore('?').substringAfterLast('.')}") }
    for ((tag, url, isVod) in targets) {
        val eng = if (System.getProperty("os.name").lowercase().contains("win")) com.linas.zxys.engine.MpvDesktopEngine(if (isVod) com.linas.zxys.engine.VlcjProfile.VOD else com.linas.zxys.engine.VlcjProfile.LIVE) else com.linas.zxys.engine.VlcjPlayerEngine(if (isVod) com.linas.zxys.engine.VlcjProfile.VOD else com.linas.zxys.engine.VlcjProfile.LIVE)
        val engFrames = when (eng) { is com.linas.zxys.engine.MpvDesktopEngine -> eng.frames; is com.linas.zxys.engine.VlcjPlayerEngine -> eng.frames; else -> error("engine") }
        eng.play(com.linas.zxys.platform.PlayRequest(url = url, vod = isVod, adFilter = tag == "vod"))
        var bufAfter = 0; var ticks = 0; var firstAt = -1
        for (i in 0 until 40) {
            kotlinx.coroutines.delay(500)
            if (firstAt < 0 && eng.hasStarted && engFrames.frameCount > 0) firstAt = i
            if (firstAt >= 0) { ticks++; if (eng.isBuffering) bufAfter++ }
            if (i % 6 == 0) log("PLAY[$tag] t=${i / 2}s state=${eng.state.value} pos=${eng.positionMs} frames=${engFrames.frameCount} isBuffering=${eng.isBuffering} img=${engFrames.image?.width}x${engFrames.image?.height} sar=${engFrames.sampleAspect} vis=${engFrames.visibleW}x${engFrames.visibleH} aspect=${engFrames.displayAspect}")
        }
        log("PLAY_RESULT[$tag] firstFrameAt=${if (firstAt < 0) "none" else "${firstAt / 2}s"} frames=${engFrames.frameCount} bufferingAfterFirstFrame=$bufAfter/$ticks")
        log("AUDIO[$tag] ${when (eng) { is com.linas.zxys.engine.MpvDesktopEngine -> eng.audioDiag(); is com.linas.zxys.engine.VlcjPlayerEngine -> eng.audioDiag(); else -> "" }}")
        if (firstAt >= 0) {
            // 换集 / 起播重试走的就是这条路（stopCurrent → 新播放器）
            val reopened = when (eng) { is com.linas.zxys.engine.MpvDesktopEngine -> eng.reopenAtCurrent(true); is com.linas.zxys.engine.VlcjPlayerEngine -> eng.reopenAtCurrent(true); else -> false }
            kotlinx.coroutines.delay(6000)
            log("AUDIO_AFTER_REOPEN[$tag] reopened=$reopened state=${eng.state.value}")
        }
        engFrames.image?.let { img ->
            runCatching {
                val out = java.io.File(smokeFile!!.parentFile, "frame-$tag.png")
                val data = org.jetbrains.skia.Image.makeFromBitmap(img.asSkiaBitmap()).encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)
                if (data != null) { out.writeBytes(data.bytes); log("FRAME $out") }
            }.onFailure { log("FRAME_FAIL $it") }
        }
        eng.release()
    }
    // 整个窗口截一张（导入后的首页）
    runCatching {
        val r = java.awt.Rectangle(java.awt.Toolkit.getDefaultToolkit().screenSize)
        javax.imageio.ImageIO.write(java.awt.Robot().createScreenCapture(r), "png", java.io.File(smokeFile!!.parentFile, "screen.png"))
        log("SCREEN ok")
    }.onFailure { log("SCREEN_FAIL $it") }
}

/** 0.4.7：测试图（1920×1080）：1px 黑白竖线 / 横线 / 棋盘、细斜线、彩色渐变——缩放时采样好坏一眼可见。 */
private fun makePattern(): androidx.compose.ui.graphics.ImageBitmap {
    val w = 1920; val h = 1080
    val bmp = org.jetbrains.skia.Bitmap()
    bmp.allocPixels(org.jetbrains.skia.ImageInfo(w, h, org.jetbrains.skia.ColorType.BGRA_8888, org.jetbrains.skia.ColorAlphaType.OPAQUE))
    val px = ByteArray(w * h * 4)
    for (y in 0 until h) for (x in 0 until w) {
        val v: Int = when {
            y < 270 -> if (x % 2 == 0) 255 else 0                       // 1px 竖线
            y < 540 -> if (y % 2 == 0) 255 else 0                       // 1px 横线
            y < 810 -> if ((x / 3 + y / 3) % 2 == 0) 255 else 0         // 3px 棋盘
            else -> if ((x + y) % 8 < 2) 255 else 40                    // 细斜线
        }
        val i = (y * w + x) * 4
        val r = if (x > 1440) (x - 1440) * 255 / 480 else v
        px[i] = v.toByte(); px[i + 1] = v.toByte(); px[i + 2] = r.toByte(); px[i + 3] = 255.toByte()
    }
    bmp.installPixels(px)
    return bmp.asComposeImageBitmap()
}

/** 与 PlayerSurface 同一画法（适应、FilterQuality.Low、居中）。 */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawFit(im: androidx.compose.ui.graphics.ImageBitmap) {
    val cw = size.width; val ch = size.height; val ar = im.width.toFloat() / im.height
    val (w, h) = if (cw / ch > ar) (ch * ar) to ch else cw to (cw / ar)
    drawImage(im, androidx.compose.ui.unit.IntOffset.Zero, androidx.compose.ui.unit.IntSize(im.width, im.height),
        androidx.compose.ui.unit.IntOffset(((cw - w) / 2f).toInt(), ((ch - h) / 2f).toInt()),
        androidx.compose.ui.unit.IntSize(w.toInt(), h.toInt()), filterQuality = androidx.compose.ui.graphics.FilterQuality.Low)
}

/** 0.4.7：渲染冒烟（CI Windows / Mac）：①测试图截屏，与同尺寸 CPU 光栅参考图比较（看当前渲染 API 的缩放画质是否与软件渲染一致）；②播放 24 秒记帧数 / 画了几帧 / CPU。 */
@androidx.compose.runtime.Composable
private fun RenderSmoke(window: androidx.compose.ui.awt.ComposeWindow, log: (String) -> Unit, exit: () -> Unit) {
    val tag = System.getenv("ZXYS_SMOKE_RENDER_TAG") ?: "default"
    val dir = smokeFile!!.parentFile
    val eng = androidx.compose.runtime.remember { if (System.getProperty("os.name").lowercase().contains("win")) com.linas.zxys.engine.MpvDesktopEngine(com.linas.zxys.engine.VlcjProfile.LIVE) else com.linas.zxys.engine.VlcjPlayerEngine(com.linas.zxys.engine.VlcjProfile.LIVE) }
    val pattern = androidx.compose.runtime.remember { makePattern() }
    var showPattern by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(true) }
    if (showPattern) {
        androidx.compose.foundation.Canvas(androidx.compose.ui.Modifier.fillMaxSize().then(androidx.compose.ui.Modifier.background(androidx.compose.ui.graphics.Color.Black))) { drawFit(pattern) }
    } else {
        com.linas.zxys.platform.PlayerSurface(eng, androidx.compose.ui.Modifier.fillMaxSize())
    }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        fun cpuMs() = ProcessHandle.current().info().totalCpuDuration().map { it.toMillis() }.orElse(-1L)
        val api0 = runCatching { window.renderApi.toString() }.getOrDefault("?")
        log("RENDER start api=$api0 window=${window.width}x${window.height} scale=${window.graphicsConfiguration?.defaultTransform?.scaleX}")
        kotlinx.coroutines.delay(3000)
        // ① 测试图：截内容区，与 CPU 光栅参考图逐像素比较
        runCatching {
            val cp = window.contentPane
            val loc = cp.locationOnScreen
            val sx = window.graphicsConfiguration?.defaultTransform?.scaleX ?: 1.0
            val pw = (cp.width * sx).toInt(); val ph = (cp.height * sx).toInt()
            val shot = java.awt.Robot().createScreenCapture(java.awt.Rectangle(loc.x, loc.y, cp.width, cp.height))
            javax.imageio.ImageIO.write(shot, "png", java.io.File(dir, "pattern-$tag.png"))
            val surf = org.jetbrains.skia.Surface.makeRasterN32Premul(shot.width, shot.height)
            val sc = surf.canvas.asComposeCanvas()
            androidx.compose.ui.graphics.drawscope.CanvasDrawScope().draw(androidx.compose.ui.unit.Density(1f), androidx.compose.ui.unit.LayoutDirection.Ltr, sc,
                androidx.compose.ui.geometry.Size(shot.width.toFloat(), shot.height.toFloat())) {
                drawRect(androidx.compose.ui.graphics.Color.Black); drawFit(pattern)
            }
            val ref = surf.makeImageSnapshot()
            ref.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)?.let { java.io.File(dir, "pattern-ref-$tag.png").writeBytes(it.bytes) }
            val rb = org.jetbrains.skia.Bitmap.makeFromImage(ref)
            var sum = 0L; var n = 0L; var big = 0L
            val bands = LongArray(4); val bandN = LongArray(4)
            for (y in 0 until shot.height step 2) for (x in 0 until shot.width step 2) {
                val a = shot.getRGB(x, y); val b = rb.getColor(x, y)
                val d = (kotlin.math.abs(((a shr 16) and 255) - ((b shr 16) and 255)) + kotlin.math.abs(((a shr 8) and 255) - ((b shr 8) and 255)) + kotlin.math.abs((a and 255) - (b and 255))) / 3
                sum += d; n++; if (d > 32) big++
                val band = (y * 4 / shot.height).coerceIn(0, 3); bands[band] += d; bandN[band]++
            }
            log("PATTERN api=$api0 shot=${shot.width}x${shot.height} (content ${pw}x$ph) meanAbsDiffVsRaster=${"%.2f".format(sum.toDouble() / n)} pixelsOver32=${"%.2f".format(big * 100.0 / n)}% " +
                "perBand[竖线,横线,棋盘,斜线]=${(0..3).joinToString { "%.1f".format(bands[it].toDouble() / bandN[it].coerceAtLeast(1)) }}")
        }.onFailure { log("PATTERN_FAIL $it") }
        // ② 播放
        showPattern = false
        val url = System.getenv("ZXYS_SMOKE_RENDER_URL")?.takeIf { it.isNotBlank() } ?: "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8"
        eng.play(com.linas.zxys.platform.PlayRequest(url = url, vod = true, adFilter = false))
        var lastF = 0; var lastD = 0L; var lastN = 0L; var lastC = cpuMs(); var lastT = System.nanoTime()
        var cpu0 = -1L; var t0 = 0L; var f0 = 0; var d0 = 0L
        for (i in 1..12) {
            kotlinx.coroutines.delay(2000)
            val f = when (eng) { is com.linas.zxys.engine.MpvDesktopEngine -> eng.frames.frameCount; is com.linas.zxys.engine.VlcjPlayerEngine -> eng.frames.frameCount; else -> 0 }; val d = com.linas.zxys.platform.SurfaceStats.draws; val nn = com.linas.zxys.platform.SurfaceStats.drawNanos
            val c = cpuMs(); val t = System.nanoTime()
            if (cpu0 < 0 && f > 30) { cpu0 = c; t0 = t; f0 = f; d0 = d }
            log("RENDER t=${i * 2}s frames+${f - lastF} draws+${d - lastD} drawMs/avg=${if (d > lastD) "%.2f".format((nn - lastN) / 1e6 / (d - lastD)) else "-"} " +
                "img=${when (eng) { is com.linas.zxys.engine.MpvDesktopEngine -> eng.frames.image?.width; is com.linas.zxys.engine.VlcjPlayerEngine -> eng.frames.image?.width; else -> null }}x${when (eng) { is com.linas.zxys.engine.MpvDesktopEngine -> eng.frames.image?.height; is com.linas.zxys.engine.VlcjPlayerEngine -> eng.frames.image?.height; else -> null }} canvas=${window.contentPane.width}x${window.contentPane.height} cpu=${"%.2f".format((c - lastC) / ((t - lastT) / 1e6))}cores")
            lastF = f; lastD = d; lastN = nn; lastC = c; lastT = t
        }
        val c1 = cpuMs(); val t1 = System.nanoTime()
        val f1 = when (eng) { is com.linas.zxys.engine.MpvDesktopEngine -> eng.frames.frameCount; is com.linas.zxys.engine.VlcjPlayerEngine -> eng.frames.frameCount; else -> 0 }; val d1 = com.linas.zxys.platform.SurfaceStats.draws
        log("RENDER_RESULT api=$api0 steady: videoFrames=${f1 - f0} drawn=${d1 - d0} drawnPct=${if (f1 > f0) (d1 - d0) * 100 / (f1 - f0) else -1}% " +
            "cpu=${if (cpu0 >= 0) "%.2f".format((c1 - cpu0) / ((t1 - t0) / 1e6)) else "?"}cores of ${Runtime.getRuntime().availableProcessors()}")
        runCatching {
            val r = java.awt.Rectangle(window.locationOnScreen.x, window.locationOnScreen.y, window.width, window.height)
            javax.imageio.ImageIO.write(java.awt.Robot().createScreenCapture(r), "png", java.io.File(dir, "render-$tag.png"))
            log("RENDER_SCREEN render-$tag.png")
        }.onFailure { log("RENDER_SCREEN_FAIL $it") }
        eng.release()
        kotlinx.coroutines.delay(500)
        exit()
    }
}


/** 0.4.9 CI：系统原生内核冒烟。每个测试地址：① 只用系统原生内核播 15 秒；② 用播放页同款双内核播 15 秒（原生不行会自动换备用）。 */
private suspend fun nativeSmoke(log: (String) -> Unit) {
    log("NATIVE_LIB ${if (com.linas.zxys.engine.ZxNative.get() != null) "loaded" else "missing: " + com.linas.zxys.engine.ZxNative.loadError} factory=${com.linas.zxys.platform.NativePlayers.factory != null}")
    val urls = (System.getenv("ZXYS_SMOKE_NATIVE_URLS") ?: (
        "hls|https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8;" +
        "mp4|https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/BigBuckBunny.mp4;" +
        "flv|http://127.0.0.1:9/sample.flv"
    )).split(';').mapNotNull { it.split('|').takeIf { p -> p.size == 2 } }
    for ((tag, url) in urls) {
        if (tag != "flv" && com.linas.zxys.engine.ZxNative.get() != null) {
            val e = com.linas.zxys.engine.DesktopNativePlayerEngine(false)
            val t0 = System.currentTimeMillis()
            var first = -1L; var err = ""
            val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
                e.events.collect { ev -> if (ev is com.linas.zxys.platform.PlayerEvent.Error) err = ev.detail }
            }
            e.play(com.linas.zxys.platform.PlayRequest(url = url, vod = true, adFilter = false))
            for (i in 0 until 30) {
                kotlinx.coroutines.delay(500)
                if (first < 0 && e.hasStarted) first = System.currentTimeMillis() - t0
                if (err.isNotBlank()) break
            }
            log("NATIVE_ONLY[$tag] firstFrameMs=${if (first < 0) "none" else first} frames=${e.frames.frameCount} img=${e.frames.image?.width}x${e.frames.image?.height} pos=${e.positionMs} dur=${e.durationMs} info=${e.info} err=${err.ifBlank { "-" }}")
            job.cancel()
            e.release()
        }
        val sw = com.linas.zxys.platform.PlayerEngines.create(false)
        val t1 = System.currentTimeMillis()
        var switched = ""
        val job2 = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
            sw.events.collect { ev -> if (ev is com.linas.zxys.platform.PlayerEvent.KernelSwitched) switched = "${ev.kernel}(${ev.reason})" }
        }
        sw.play(com.linas.zxys.platform.PlayRequest(url = url, vod = true, adFilter = false))
        var first2 = -1L
        for (i in 0 until 40) {
            kotlinx.coroutines.delay(500)
            if (first2 < 0 && sw.hasStarted) { first2 = System.currentTimeMillis() - t1; break }
        }
        log("DUAL[$tag] kernel=${sw.name} switched=${switched.ifBlank { "no" }} firstFrameMs=${if (first2 < 0) "none" else first2} frames=${(sw as? com.linas.zxys.data.WatchdogTarget)?.displayedFrames() ?: -1}")
        job2.cancel()
        sw.release()
    }
}

/**
 * Windows 自绘深色标题栏（Lin 2026-12-18：原生白条去掉）：整条可拖动窗口，双击最大化/还原，
 * 右侧最小化 / 最大化-还原 / 关闭（关闭悬停变红，同 Windows 习惯）。全屏时不显示（调用处控制）。
 */
@androidx.compose.runtime.Composable
private fun androidx.compose.ui.window.WindowScope.WinTitleBar(
    maximized: Boolean,
    onMinimize: () -> Unit,
    onToggleMaximize: () -> Unit,
    onClose: () -> Unit,
) {
    val barBg = androidx.compose.ui.graphics.Color(0xFF11151D)
    val fg = androidx.compose.ui.graphics.Color(0xFFD7DCE6)
    androidx.compose.foundation.layout.Row(
        androidx.compose.ui.Modifier.fillMaxWidth().height(36.dp).background(barBg),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        // 拖动区只占左侧（按钮在拖动区外，免得手势打架）；双击拖动区最大化/还原
        androidx.compose.foundation.layout.Box(
            androidx.compose.ui.Modifier.weight(1f).height(36.dp)
                .pointerInput(maximized) {
                    // 拖动必须用屏幕绝对坐标：用局部增量移窗口时，窗口一动指针的局部坐标就反向跳，
                    // 下一个事件把这跳也算成拖动增量，反馈放大窗口直接飞走（Lin 实测一拖就不见）。
                    var startMouse = java.awt.Point()
                    var startWindow = java.awt.Point()
                    detectDragGestures(
                        onDragStart = {
                            startMouse = java.awt.MouseInfo.getPointerInfo().location
                            startWindow = window.location
                        },
                        onDrag = { change, _ ->
                            change.consume()
                            if (maximized) return@detectDragGestures
                            val now = java.awt.MouseInfo.getPointerInfo().location
                            window.setLocation(
                                startWindow.x + (now.x - startMouse.x),
                                startWindow.y + (now.y - startMouse.y),
                            )
                        },
                    )
                }
                .androidxPointerDoubleTap(onToggleMaximize)
        ) {
            androidx.compose.foundation.layout.Row(
                androidx.compose.ui.Modifier.fillMaxSize(),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                androidx.compose.foundation.layout.Spacer(androidx.compose.ui.Modifier.width(14.dp))
                androidx.compose.foundation.text.BasicText("壳", style = androidx.compose.ui.text.TextStyle(color = fg, fontSize = 13.sp))
            }
        }
        WinCaptionButton("─", fg, barBg, onMinimize)
        WinCaptionButton(if (maximized) "❐" else "▢", fg, barBg, onToggleMaximize)
        WinCaptionButton("✕", fg, androidx.compose.ui.graphics.Color(0xFFE81123), onClose)
    }
}

@androidx.compose.runtime.Composable
private fun WinCaptionButton(label: String, fg: androidx.compose.ui.graphics.Color, hoverBg: androidx.compose.ui.graphics.Color, onClick: () -> Unit) {
    val source = androidx.compose.runtime.remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    androidx.compose.foundation.layout.Box(
        androidx.compose.ui.Modifier.width(46.dp).height(36.dp)
            .background(if (hovered) hoverBg.copy(alpha = if (hoverBg == androidx.compose.ui.graphics.Color(0xFFE81123)) 1f else 0.35f) else androidx.compose.ui.graphics.Color.Transparent)
            .hoverable(source)
            .clickable(source, null) { onClick() },
        contentAlignment = androidx.compose.ui.Alignment.Center,
    ) {
        androidx.compose.foundation.text.BasicText(label, style = androidx.compose.ui.text.TextStyle(color = if (hovered && hoverBg == androidx.compose.ui.graphics.Color(0xFFE81123)) androidx.compose.ui.graphics.Color.White else fg, fontSize = 12.sp))
    }
}

/** 标题栏双击 = 最大化/还原（拖动由 WindowDraggableArea 管，单击不拦截）。 */
private fun androidx.compose.ui.Modifier.androidxPointerDoubleTap(onDoubleTap: () -> Unit): androidx.compose.ui.Modifier =
    this.then(androidx.compose.ui.Modifier.pointerInput(onDoubleTap) {
        detectTapGestures(onDoubleTap = { onDoubleTap() })
    })
