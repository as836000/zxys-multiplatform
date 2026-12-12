package com.linas.zxys.desktop

import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.fillMaxSize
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

    Window(
        onCloseRequest = ::exitApplication,
        title = "ZXYS",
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

/** 0.4.7：渲染冒烟（CI Windows / Mac）：比较不同 Skiko 渲染 API 下视频画面的流畅度与截屏。 */
@androidx.compose.runtime.Composable
private fun RenderSmoke(window: androidx.compose.ui.awt.ComposeWindow, log: (String) -> Unit, exit: () -> Unit) {
    val eng = androidx.compose.runtime.remember { com.linas.zxys.engine.VlcjPlayerEngine(com.linas.zxys.engine.VlcjProfile.LIVE) }
    com.linas.zxys.platform.PlayerSurface(eng, androidx.compose.ui.Modifier.fillMaxSize())
    androidx.compose.runtime.LaunchedEffect(Unit) {
        val url = System.getenv("ZXYS_SMOKE_RENDER_URL")?.takeIf { it.isNotBlank() } ?: "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8"
        log("RENDER start api=${runCatching { window.renderApi }.getOrNull()} window=${window.width}x${window.height} scale=${window.graphicsConfiguration?.defaultTransform?.scaleX} url=$url")
        eng.play(com.linas.zxys.platform.PlayRequest(url = url, vod = true, adFilter = false))
        val os = java.lang.management.ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean
        val cpu0 = os?.processCpuTime ?: 0L
        val wall0 = System.nanoTime()
        var lastF = 0; var lastD = 0L; var lastN = 0L
        var started = -1L
        for (i in 1..12) {
            kotlinx.coroutines.delay(2000)
            val f = eng.frames.frameCount; val d = com.linas.zxys.platform.SurfaceStats.draws; val n = com.linas.zxys.platform.SurfaceStats.drawNanos
            if (started < 0 && f > 0) started = i.toLong()
            log("RENDER t=${i * 2}s api=${runCatching { window.renderApi }.getOrNull()} frames+${f - lastF} draws+${d - lastD} drawMs/avg=${if (d > lastD) "%.2f".format((n - lastN) / 1e6 / (d - lastD)) else "-"} img=${eng.frames.image?.width}x${eng.frames.image?.height} canvas=${window.contentPane.width}x${window.contentPane.height} cpu=${os?.let { "%.0f%%".format(it.processCpuLoad * 100) }}")
            lastF = f; lastD = d; lastN = n
        }
        val cpuSec = ((os?.processCpuTime ?: 0L) - cpu0) / 1e9; val wallSec = (System.nanoTime() - wall0) / 1e9
        log("RENDER_RESULT api=${runCatching { window.renderApi }.getOrNull()} framesTotal=${eng.frames.frameCount} drawsTotal=${com.linas.zxys.platform.SurfaceStats.draws} " +
            "cpuCores=${"%.2f".format(cpuSec / wallSec)} (process CPU seconds / wall seconds, ${Runtime.getRuntime().availableProcessors()} cores)")
        runCatching {
            val r = java.awt.Rectangle(window.locationOnScreen.x, window.locationOnScreen.y, window.width, window.height)
            val name = "render-" + (System.getenv("ZXYS_SMOKE_RENDER_TAG") ?: "default") + ".png"
            javax.imageio.ImageIO.write(java.awt.Robot().createScreenCapture(r), "png", java.io.File(smokeFile!!.parentFile, name))
            log("RENDER_SCREEN $name")
        }.onFailure { log("RENDER_SCREEN_FAIL $it") }
        eng.frames.image?.let { img ->
            runCatching {
                val data = org.jetbrains.skia.Image.makeFromBitmap(img.asSkiaBitmap()).encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)
                if (data != null) java.io.File(smokeFile!!.parentFile, "render-frame-" + (System.getenv("ZXYS_SMOKE_RENDER_TAG") ?: "default") + ".png").writeBytes(data.bytes)
            }
        }
        eng.release()
        kotlinx.coroutines.delay(500)
        exit()
    }
}
