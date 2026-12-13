package com.linas.zxys.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.awt.ComposeWindow
import com.linas.zxys.data.Stores
import com.linas.zxys.data.VodSource
import com.linas.zxys.ui.kit.ScrollTuning
import com.linas.zxys.ui.kit.applySpec
import kotlinx.coroutines.delay
import java.awt.EventQueue
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import javax.imageio.ImageIO
import javax.swing.SwingUtilities
import kotlin.concurrent.thread

/**
 * 0.4.8 CI 冒烟（只在 ZXYS_SMOKE_SCROLL=1 时）：真窗口 + 真 Coil 解码 + 真渲染（Windows 默认软件渲染 / Mac Metal）下量首页
 * 「热门推荐」横向行滚动时的帧间隔。本机起一个极简 HTTP 假采集接口（30 部片、海报是生成的 400x600 JPEG），
 * 鼠标停在行上，按 120Hz 投递 Shift+滚轮（= 横向，触控板式小数增量）2.4 秒，再停 1 秒。
 * ZXYS_SMOKE_SCROLL_OLD=1 → 0.4.7 行为对照（横向行默认滚轮处理 + 悬停立即换大图）。结果写 SCROLL_BENCH 行到冒烟日志。
 */
internal object ScrollSmoke {
    val enabled = System.getenv("ZXYS_SMOKE_SCROLL") == "1"
    private val old = System.getenv("ZXYS_SMOKE_SCROLL_OLD") == "1"
    /** 0.4.9：逐项开关（PerfFlags.applySpec 写法），量每一项在真窗口上的代价。 */
    private val perf = System.getenv("ZXYS_PERF").orEmpty()
    private var startProbe: EdtProbe? = null

    /** 窗口出来前：起假接口、写入片源。 */
    fun prepare(log: (String) -> Unit) {
        if (!enabled) return
        if (old) { ScrollTuning.rowWheelEnabled = false; ScrollTuning.heroDelayMs = 0 }
        com.linas.zxys.ui.kit.PerfFlags.applySpec(perf)
        if (old) ScrollTuning.rowWheelEnabled = false
        startProbe = EdtProbe("startup")
        val posters = (0 until 8).map { i ->
            val img = BufferedImage(400, 600, BufferedImage.TYPE_INT_RGB)
            val g = img.createGraphics()
            g.paint = java.awt.GradientPaint(0f, 0f, java.awt.Color.getHSBColor(i / 8f, 0.6f, 0.9f), 400f, 600f, java.awt.Color.getHSBColor(i / 8f + 0.3f, 0.8f, 0.3f))
            g.fillRect(0, 0, 400, 600)
            g.color = java.awt.Color.WHITE; g.font = g.font.deriveFont(120f); g.drawString("${i + 1}", 140, 340)
            g.dispose()
            ByteArrayOutputStream().also { ImageIO.write(img, "jpg", it) }.toByteArray()
        }
        val ss = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val base = "http://127.0.0.1:${ss.localPort}"
        thread(isDaemon = true) {
            while (true) {
                val s = runCatching { ss.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    runCatching {
                        s.use { sock ->
                            val r = sock.getInputStream().bufferedReader()
                            val line = r.readLine() ?: return@use
                            while (true) { val h = r.readLine() ?: break; if (h.isEmpty()) break }
                            val path = line.split(' ').getOrElse(1) { "/" }
                            val (type, body) = if (path.startsWith("/p/")) {
                                "image/jpeg" to posters[(path.removePrefix("/p/").substringBefore('.').toIntOrNull() ?: 0) % 8]
                            } else if (path.contains("ac=list") && !path.contains("pg=")) {
                                "application/json; charset=utf-8" to """{"code":1,"class":[{"type_id":"1","type_name":"电视剧"}]}""".toByteArray()
                            } else {
                                "application/json; charset=utf-8" to ("""{"code":1,"page":1,"pagecount":1,"list":[""" + (0 until 30).joinToString(",") { i ->
                                    """{"vod_id":"${i + 1}","vod_name":"测试影片${i + 1}","vod_pic":"$base/p/$i.jpg","vod_remarks":"更新至${i + 2}","vod_year":"2026","type_name":"科幻"}"""
                                } + "]}").toByteArray()
                            }
                            val o = sock.getOutputStream()
                            o.write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            o.write(body); o.flush()
                        }
                    }
                }
            }
        }
        val stores = Stores()
        stores.addVodSources(listOf(VodSource(id = "", name = "冒烟源", api = "$base/api.php/provide/vod/", kind = "api")))
        stores.saveLastVod(stores.loadVodSources().first().id, "")
        log("SCROLL_PREP server=$base old=$old")
    }

    @Composable
    fun Driver(window: ComposeWindow, log: (String) -> Unit, done: () -> Unit) {
        if (!enabled) return
        LaunchedEffect(Unit) {
            delay(9000) // 等首页 + 海报加载
            startProbe?.finish(log, "startup9s")
            val api = runCatching { window.renderApi.toString() }.getOrDefault("?")
            val root = window.contentPane
            val w = root.width; val h = root.height
            // TV 版式（宽窗）首页：下方「继续观看 / 热门推荐」行；没有继续观看时热门推荐是第一行，在窗口下部约 78% 高处
            val x = (w * 0.35).toInt(); val y = (h * 0.80).toInt()
            fun target() = SwingUtilities.getDeepestComponentAt(root, x, y) ?: root
            fun post(e: java.awt.AWTEvent) = EventQueue.invokeLater { (e.source as java.awt.Component).dispatchEvent(e) }
            val c0 = target()
            val p = SwingUtilities.convertPoint(root, x, y, c0)
            post(MouseEvent(c0, MouseEvent.MOUSE_MOVED, System.currentTimeMillis(), 0, p.x, p.y, 0, false))
            delay(1500)
            ScrollTuning.heroSwaps = 0
            val probe = EdtProbe("scroll")
            val intervals = ArrayList<Double>()
            var last = withFrameNanos { it }
            val start = System.nanoTime()
            var sent = 0
            while (System.nanoTime() - start < 3_400_000_000L) {
                val el = (System.nanoTime() - start) / 1e9
                // 120Hz 投递：触控板式小数增量（前 1.6 秒匀速，之后 0.8 秒衰减，再停）
                val want = (el * 120).toInt()
                while (sent < want && el < 2.4) {
                    val r = if (el < 1.6) 0.35 else 0.35 * (1 - (el - 1.6) / 0.8)
                    val c = target(); val q = SwingUtilities.convertPoint(root, x, y, c)
                    post(MouseWheelEvent(c, MouseEvent.MOUSE_WHEEL, System.currentTimeMillis(), InputEvent.SHIFT_DOWN_MASK, q.x, q.y, q.x, q.y, 0, false,
                        MouseWheelEvent.WHEEL_UNIT_SCROLL, 1, if (r > 0) 1 else 0, r))
                    sent++
                }
                val now = withFrameNanos { it }
                intervals += (now - last) / 1e6
                last = now
            }
            probe.finish(log, "scroll[$api|${perf.ifBlank { "default" }}]")
            val s = intervals.sorted()
            val line = String.format(
                "SCROLL_BENCH api=$api perf=${perf.ifBlank { "default" }} bake=${com.linas.zxys.ui.kit.PerfFlags.bakeBackdrop} q=${com.linas.zxys.ui.kit.PerfFlags.imageQuality} mode=%s frames=%d mean=%.1fms p50=%.1f p95=%.1f p99=%.1f max=%.1f over25ms=%d over50ms=%d heroSwaps=%d events=%d",
                if (old) "0.4.7" else "0.4.9", s.size, s.average(), s[s.size / 2], s[(s.size * 95) / 100], s[(s.size * 99) / 100], s.last(),
                s.count { it > 25 }, s.count { it > 50 }, ScrollTuning.heroSwaps, sent
            )
            log(line)
            delay(500)
            done()
        }
    }
}
