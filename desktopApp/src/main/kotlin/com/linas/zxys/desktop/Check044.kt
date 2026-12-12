package com.linas.zxys.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import coil3.ImageLoader
import coil3.compose.setSingletonImageLoaderFactory
import coil3.network.ktor3.KtorNetworkFetcherFactory
import com.linas.zxys.AppRoot
import com.linas.zxys.data.Stores
import com.linas.zxys.data.VodItem
import com.linas.zxys.data.VodSource
import com.linas.zxys.theme.ZxUiPrefs
import com.linas.zxys.theme.ZxysTheme
import com.linas.zxys.ui.AppModel
import com.linas.zxys.ui.Route
import com.linas.zxys.ui.kit.AppBackdrop
import com.linas.zxys.ui.kit.Toaster
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files

/**
 * 0.4.4 自查截图（沙箱 headless）：gradle :desktopApp:check044 -Pc044Dir=<目录，里面放 poster.jpg>
 * 1) 背景图在各种窗口比例下（不再 Crop 放大）；2) 详情 / 首页大图用真 Coil 加载 300×420 小海报（Windows 150% 缩放），看还糊不糊。
 */
fun main(args: Array<String>) {
    val dir = File(args.getOrElse(0) { "c044" })
    val out = File(dir, "shots").apply { mkdirs() }
    System.setProperty("user.home", Files.createTempDirectory("zx044").toString())
    val poster = File(dir, "poster.jpg").readBytes()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val base = "http://127.0.0.1:${server.address.port}"
    server.createContext("/pic/") { ex ->
        ex.responseHeaders.add("Content-Type", "image/jpeg")
        ex.sendResponseHeaders(200, poster.size.toLong()); ex.responseBody.use { it.write(poster) }
    }
    server.createContext("/api.php/provide/vod") { ex ->
        val q = ex.requestURI.rawQuery ?: ""
        val body = if (q.contains("ac=detail")) {
            """{"code":1,"list":[{"vod_id":"1","vod_name":"云海问剑","vod_pic":"$base/pic/1.jpg","vod_year":"2026","vod_area":"中国大陆","vod_remarks":"更新至24集","vod_content":"测试简介","vod_play_from":"HD","vod_play_url":"第1集${'$'}https://example.com/1.m3u8"}]}"""
        } else if (q.contains("ac=list")) {
            """{"code":1,"class":[{"type_id":"1","type_name":"电视剧"}]}"""
        } else {
            """{"code":1,"page":1,"pagecount":1,"list":[{"vod_id":"1","vod_name":"云海问剑","vod_pic":"$base/pic/1.jpg","vod_remarks":"更新至24集","vod_year":"2026","type_name":"武侠"}]}"""
        }
        val b = body.toByteArray()
        ex.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
        ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
    }
    server.start()
    val api = "$base/api.php/provide/vod/"
    val stores = Stores()
    stores.addVodSources(listOf(VodSource(id = "", name = "测试", api = api, kind = "api")))
    val src = stores.loadVodSources().first()
    stores.saveLastVod(src.id, "")

    fun render(name: String, w: Int, h: Int, dens: Float, frames: Int = 50, content: @androidx.compose.runtime.Composable () -> Unit) {
        val scene = ImageComposeScene(w, h, Density(dens)) {
            setSingletonImageLoaderFactory { ctx -> ImageLoader.Builder(ctx).components { add(KtorNetworkFetcherFactory()) }.build() }
            content()
        }
        var t = 0L
        repeat(frames) {
            Snapshot.sendApplyNotifications(); scene.render(t); t += 100_000_000L; Thread.sleep(100)
        }
        Snapshot.sendApplyNotifications()
        val img = scene.render(t + 1_000_000_000L)
        File(out, "$name.png").writeBytes(img.encodeToData(EncodedImageFormat.PNG)!!.bytes)
        scene.close()
        println("wrote $name.png")
    }

    // 1) 背景图：16:9 / 16:10 / 5:4 / 21:9 / 竖屏手机
    for ((n, wh) in listOf("bg_1600x900" to (1600 to 900), "bg_1280x800" to (1280 to 800), "bg_1280x1024" to (1280 to 1024), "bg_2560x1080" to (2560 to 1080), "bg_phone_1170x2532" to (1170 to 2532))) {
        render(n, wh.first, wh.second, 1f, frames = 20) {
            ZxysTheme(ZxUiPrefs(focusOutline = true, backdrop = 2)) { Box(Modifier.fillMaxSize()) { AppBackdrop(2) } }
        }
    }
    // 2) 详情 / 首页：Windows 1920x1080 @150%
    fun app(): AppModel {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        return AppModel(isTv = false, scope = scope, toaster = Toaster(scope))
    }
    val item = VodItem("1", "云海问剑", "$base/pic/1.jpg", "更新至24集", "2026", "测试", "武侠", src.id)
    render("detail_win_1920x1080_150", 1920, 1080, 1.5f) { val a = androidx.compose.runtime.remember { app().also { it.push(Route.Detail(src, item)) } }; AppRoot(a) }
    render("home_win_1920x1080_150", 1920, 1080, 1.5f, frames = 70) { val a = androidx.compose.runtime.remember { app() }; AppRoot(a) }
    render("detail_phone_1170x2532", 1170, 2532, 3f) { val a = androidx.compose.runtime.remember { app().also { it.push(Route.Detail(src, item)) } }; AppRoot(a) }
    server.stop(0)
    kotlin.system.exitProcess(0)
}
