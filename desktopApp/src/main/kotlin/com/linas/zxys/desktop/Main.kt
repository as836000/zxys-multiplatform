package com.linas.zxys.desktop

import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.background
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.graphics.asSkiaBitmap
import okio.Path.Companion.toPath
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.linas.zxys.App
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
 * 0.4.7：Windows 默认用 Skiko 软件渲染（同「ZXYS-软件渲染.bat」）。用户实测 0.4.6 用软件渲染画面明显更好；
 * GPU（Direct3D / OpenGL 回退）路径在部分显卡 / 驱动上（老 Intel 核显、Boot Camp 驱动、驱动强制 FXAA/抗锯齿）
 * 会把每帧上传成纹理再由驱动合成，画面发糊 / 有伪影。视频帧本来就是 CPU 拷贝出来的位图，软件渲染不多一次上传。
 * 用户或 .bat 显式设了 SKIKO_RENDER_API / -Dskiko.renderApi 时尊重用户（「ZXYS-硬件加速.bat」= DIRECT3D）。
 * macOS 不动（Metal）。
 */
internal fun chooseRenderApi(): String {
    val env = System.getenv("SKIKO_RENDER_API")?.trim().orEmpty()
    val prop = System.getProperty("skiko.renderApi")?.trim().orEmpty()
    if (env.isNotEmpty() || prop.isNotEmpty()) return "user:" + prop.ifEmpty { env }
    val os = System.getProperty("os.name").orEmpty().lowercase()
    if (os.contains("win")) {
        System.setProperty("skiko.renderApi", "SOFTWARE")
        return "default:SOFTWARE"
    }
    return "default:platform"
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
    Window(
        onCloseRequest = ::exitApplication,
        title = "壳",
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
                if (System.getenv("ZXYS_SMOKE_EXIT") == "1") { kotlinx.coroutines.delay(3000); exitApplication() }
            }
        }
        ScrollSmoke.Driver(window, ::smoke) { exitApplication() }
        App(isTv = false)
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
        val eng = com.linas.zxys.engine.VlcjPlayerEngine(if (isVod) com.linas.zxys.engine.VlcjProfile.VOD else com.linas.zxys.engine.VlcjProfile.LIVE)
        eng.play(com.linas.zxys.platform.PlayRequest(url = url, vod = isVod, adFilter = tag == "vod"))
        var bufAfter = 0; var ticks = 0; var firstAt = -1
        for (i in 0 until 40) {
            kotlinx.coroutines.delay(500)
            if (firstAt < 0 && eng.hasStarted && eng.frames.frameCount > 0) firstAt = i
            if (firstAt >= 0) { ticks++; if (eng.isBuffering) bufAfter++ }
            if (i % 6 == 0) log("PLAY[$tag] t=${i / 2}s state=${eng.state.value} pos=${eng.positionMs} frames=${eng.frames.frameCount} isBuffering=${eng.isBuffering} img=${eng.frames.image?.width}x${eng.frames.image?.height} sar=${eng.frames.sampleAspect} vis=${eng.frames.visibleW}x${eng.frames.visibleH} aspect=${eng.frames.displayAspect}")
        }
        log("PLAY_RESULT[$tag] firstFrameAt=${if (firstAt < 0) "none" else "${firstAt / 2}s"} frames=${eng.frames.frameCount} bufferingAfterFirstFrame=$bufAfter/$ticks")
        log("AUDIO[$tag] ${eng.audioDiag()}")
        if (firstAt >= 0) {
            // 换集 / 起播重试走的就是这条路（stopCurrent → 新播放器）
            val reopened = eng.reopenAtCurrent(true)
            kotlinx.coroutines.delay(6000)
            log("AUDIO_AFTER_REOPEN[$tag] reopened=$reopened state=${eng.state.value} ${eng.audioDiag()}")
        }
        eng.frames.image?.let { img ->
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
    val eng = androidx.compose.runtime.remember { com.linas.zxys.engine.VlcjPlayerEngine(com.linas.zxys.engine.VlcjProfile.LIVE) }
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
            val f = eng.frames.frameCount; val d = com.linas.zxys.platform.SurfaceStats.draws; val nn = com.linas.zxys.platform.SurfaceStats.drawNanos
            val c = cpuMs(); val t = System.nanoTime()
            if (cpu0 < 0 && f > 30) { cpu0 = c; t0 = t; f0 = f; d0 = d }
            log("RENDER t=${i * 2}s frames+${f - lastF} draws+${d - lastD} drawMs/avg=${if (d > lastD) "%.2f".format((nn - lastN) / 1e6 / (d - lastD)) else "-"} " +
                "img=${eng.frames.image?.width}x${eng.frames.image?.height} canvas=${window.contentPane.width}x${window.contentPane.height} cpu=${"%.2f".format((c - lastC) / ((t - lastT) / 1e6))}cores")
            lastF = f; lastD = d; lastN = nn; lastC = c; lastT = t
        }
        val c1 = cpuMs(); val t1 = System.nanoTime()
        val f1 = eng.frames.frameCount; val d1 = com.linas.zxys.platform.SurfaceStats.draws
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
