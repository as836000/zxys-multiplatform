package com.linas.zxys.desktop

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import com.linas.zxys.AppRoot
import com.linas.zxys.data.Stores
import com.linas.zxys.data.VodSource
import com.linas.zxys.ui.AppModel
import com.linas.zxys.ui.kit.LocalImageOverride
import com.linas.zxys.ui.kit.ScrollTuning
import com.linas.zxys.ui.kit.Toaster
import com.linas.zxys.ui.kit.applySpec
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files

/**
 * 0.4.8：首页「热门推荐」横向行滚动帧时（headless，CPU 光栅）。
 * 鼠标停在行上，模拟触控板横滑（每帧 2 个小数增量事件，约 120Hz）+ 停下，逐帧量 scene.render 用时，
 * 对照：0.4.7 行为（横向行默认滚轮处理 + 悬停立即换大图） vs 0.4.8（rowWheel 按帧合并 + 换大图停留 220ms）。
 * 再出背景图自查截图（横 / 竖窗口）。用法：gradle :desktopApp:scrollbench -PbenchDir=<输出> -PmockImg=<海报目录>
 */
@OptIn(ExperimentalComposeUiApi::class)
fun main(args: Array<String>) {
    val out = File(args.getOrElse(0) { "bench" }).apply { mkdirs() }
    val imgDir = File(args.getOrElse(1) { "img" })
    System.setProperty("user.home", Files.createTempDirectory("zxbench").toString())
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val titles = (1..30).map { "测试影片$it" }
    server.createContext("/api.php/provide/vod") { ex ->
        val q = ex.requestURI.rawQuery ?: ""
        val body = if (q.contains("ac=list") && !q.contains("pg=")) """{"code":1,"class":[{"type_id":"1","type_name":"电视剧"},{"type_id":"2","type_name":"电影"}]}"""
        else """{"code":1,"page":1,"pagecount":1,"list":[${titles.indices.joinToString(",") { i -> """{"vod_id":"${i + 1}","vod_name":"${titles[i]}","vod_pic":"mock://p${i % 8 + 1}","vod_remarks":"更新至${i + 3}","vod_year":"2026","type_name":"科幻"}""" }}]}"""
        val b = body.toByteArray()
        ex.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
        ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
    }
    server.start()
    val api = "http://127.0.0.1:${server.address.port}/api.php/provide/vod/"
    val stores = Stores()
    stores.addVodSources(listOf(VodSource(id = "", name = "测试源", api = api, kind = "api")))
    stores.saveLastVod(stores.loadVodSources().first().id, "")
    val painters = HashMap<String, Painter>()
    for (i in 1..8) File(imgDir, "p$i.jpg").takeIf { it.exists() }?.let { painters["mock://p$i"] = BitmapPainter(Image.makeFromEncoded(it.readBytes()).toComposeImageBitmap()) }
    val report = StringBuilder("ZXYS 0.4.8 scroll bench (headless Skia CPU raster, 1600x900 TV layout, trackpad-like horizontal scroll over 热门推荐 row)\n")

    fun scene(w: Int, h: Int, d: Float, tv: Boolean): Pair<ImageComposeScene, AppModel> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val app = AppModel(isTv = tv, scope = scope, toaster = Toaster(scope))
        val sc = ImageComposeScene(w, h, Density(d)) {
            CompositionLocalProvider(LocalImageOverride provides { url -> painters[url] }) { AppRoot(app) }
        }
        return sc to app
    }

    fun warm(sc: ImageComposeScene, frames: Int = 30): Long {
        var t = 0L
        repeat(frames) { Snapshot.sendApplyNotifications(); sc.render(t); t += 100_000_000L; Thread.sleep(100) }
        return t
    }

    fun bench(tag: String, rowWheel: Boolean, heroDelay: Long) {
        ScrollTuning.rowWheelEnabled = rowWheel
        ScrollTuning.heroDelayMs = heroDelay
        ScrollTuning.heroSwaps = 0
        val (sc, _) = scene(1600, 900, 1f, false)
        var t = warm(sc)
        // 找「热门推荐」行：TV 版式下方第二行，卡片 208dp 宽；鼠标停在行中间偏左
        val y = 900f - 170f
        val x = 500f
        sc.sendPointerEvent(PointerEventType.Move, Offset(x, y))
        repeat(10) { Snapshot.sendApplyNotifications(); sc.render(t); t += 16_666_667L }
        ScrollTuning.heroSwaps = 0
        val times = ArrayList<Double>()
        val frameNs = 16_666_667L
        // 1.2 秒持续横滑（触控板），之后 0.8 秒系统惯性衰减，再静止 0.5 秒
        for (f in 0 until 150) {
            val sec = f / 60.0
            val dx = when {
                sec < 1.2 -> 0.35f
                sec < 2.0 -> (0.35f * (1 - (sec - 1.2) / 0.8)).toFloat()
                else -> 0f
            }
            if (dx > 0.01f) repeat(2) { sc.sendPointerEvent(PointerEventType.Scroll, Offset(x, y), scrollDelta = Offset(dx, 0f), timeMillis = (t / 1_000_000L)) }
            Snapshot.sendApplyNotifications()
            val s0 = System.nanoTime()
            sc.render(t)
            times += (System.nanoTime() - s0) / 1e6
            t += frameNs
        }
        val img = sc.render(t)
        File(out, "bench_$tag.png").writeBytes(img.encodeToData(EncodedImageFormat.PNG)!!.bytes)
        sc.close()
        val sorted = times.sorted()
        val line = String.format(
            "%-26s frames=%d mean=%.1fms p50=%.1f p95=%.1f max=%.1f  >33ms:%d  heroSwaps=%d",
            tag, times.size, times.average(), sorted[sorted.size / 2], sorted[(sorted.size * 95) / 100], sorted.last(), times.count { it > 33.3 }, ScrollTuning.heroSwaps
        )
        println(line); report.append(line).append('\n')
        File(out, "frames_$tag.csv").writeText(times.joinToString("\n") { String.format("%.2f", it) })
    }

    // 预热 JIT 一轮（不计）
    bench("warmup", true, 220)
    System.getenv("ZX_PROFILE_ONLY")?.let { cfgs ->
        // 0.4.9：逐项关掉量代价（; 分隔多组，每组是 PerfFlags.applySpec 的写法）
        for (cfg in cfgs.split(';')) {
            com.linas.zxys.ui.kit.PerfFlags.applySpec(cfg)
            bench("perf[" + cfg.ifBlank { "default" } + "]", com.linas.zxys.ui.kit.ScrollTuning.rowWheelEnabled, 220)
        }
        File(out, "bench.txt").writeText(report.toString())
        server.stop(0); kotlin.system.exitProcess(0)
    }
    bench("0.4.7_behaviour", rowWheel = false, heroDelay = 0)
    bench("0.4.8", rowWheel = true, heroDelay = 220)
    bench("0.4.7_behaviour_2", rowWheel = false, heroDelay = 0)
    bench("0.4.8_2", rowWheel = true, heroDelay = 220)
    File(out, "bench.txt").writeText(report.toString())

    // 背景图自查：横 / 竖窗口
    ScrollTuning.rowWheelEnabled = true; ScrollTuning.heroDelayMs = 220
    for ((name, w, h, d, tv) in listOf(
        Shot5("bg_desktop_1280x800", 1280, 800, 1f, false),
        Shot5("bg_tv_1920x1080", 1920, 1080, 1f, true),
        Shot5("bg_phone_portrait_1080x2340", 1080, 2340, 2.625f, false),
        Shot5("bg_phone_landscape_2340x1080", 2340, 1080, 2.625f, false),
        Shot5("bg_window_portrait_900x1300", 900, 1300, 1f, false),
        Shot5("bg_ultrawide_3440x1440", 3440, 1440, 1f, false),
    )) {
        val (sc, _) = scene(w, h, d, tv)
        val t = warm(sc, 25)
        File(out, "$name.png").writeBytes(sc.render(t + 1_000_000_000L).encodeToData(EncodedImageFormat.PNG)!!.bytes)
        sc.close()
        println("wrote $name")
    }
    // 工具箱页（浮动遥控）
    com.linas.zxys.adb.TvToolbox.remember(com.linas.zxys.adb.AdbDevice("192.168.1.20", 5555, "客厅盒子", "MagicBox_M17"))
    for ((name, w, h, d, tv) in listOf(Shot5("toolbox_tv", 1920, 1080, 1f, true), Shot5("toolbox_phone", 1080, 2340, 2.625f, false))) {
        val (sc, app) = scene(w, h, d, tv)
        app.push(com.linas.zxys.ui.Route.Toolbox)
        val t = warm(sc, 25)
        File(out, "$name.png").writeBytes(sc.render(t + 1_000_000_000L).encodeToData(EncodedImageFormat.PNG)!!.bytes)
        sc.close()
        println("wrote $name")
    }
    server.stop(0)
    kotlin.system.exitProcess(0)
}

private data class Shot5(val name: String, val w: Int, val h: Int, val d: Float, val tv: Boolean)
