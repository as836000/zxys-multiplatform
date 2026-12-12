package com.linas.zxys.desktop

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.Density
import com.linas.zxys.AppRoot
import com.linas.zxys.data.Episode
import com.linas.zxys.data.PlayLine
import com.linas.zxys.data.Stores
import com.linas.zxys.data.VodItem
import com.linas.zxys.data.VodSource
import com.linas.zxys.platform.StubPlayerEngine
import com.linas.zxys.ui.AppModel
import com.linas.zxys.ui.Route
import com.linas.zxys.ui.kit.LocalImageOverride
import com.linas.zxys.ui.kit.Toaster
import com.linas.zxys.ui.player.LocalPreviewEngine
import com.linas.zxys.ui.player.VodArgs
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
 * headless 截图（TV 1920x1080）：首页 / 详情 / 播放页。用法：gradle :desktopApp:shots -PshotsDir=… -PmockImg=…
 * 本机起一个假 CMS 接口（127.0.0.1），走真实数据层；海报用效果图素材（LocalImageOverride）。
 */
private val TITLES = listOf("云海问剑", "霓虹雨夜", "凤临天下", "落日海岸", "雾都追凶", "环之彼岸", "灯火狐仙", "雪线之上")
private val TYPES = listOf("武侠", "科幻", "古装", "爱情", "犯罪", "科幻", "动画", "冒险")

fun main(args: Array<String>) {
    val out = File(args.getOrElse(0) { "shots" }).apply { mkdirs() }
    val imgDir = File(args.getOrElse(1) { "img" })
    // 0.4.0：-PshotsOnly=前缀1,前缀2 只出部分截图
    val only = args.getOrElse(2) { "" }.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    System.setProperty("user.home", Files.createTempDirectory("zxshot").toString())

    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/api.php/provide/vod") { ex ->
        val q = ex.requestURI.rawQuery ?: ""
        val body = if (q.contains("ac=detail")) {
            val eps = (1..24).joinToString("#") { "第${it}集\$https://example.com/v/$it/index.m3u8" }
            val eps2 = (1..24).joinToString("#") { "第${it}集\$https://example.org/b/$it.m3u8" }
            """{"code":1,"list":[{"vod_id":"1","vod_name":"云海问剑","vod_pic":"mock://hero","vod_year":"2026","vod_area":"中国大陆","vod_remarks":"更新至24集",
            "vod_actor":"陈默,苏晚,韩青","vod_director":"林远","vod_content":"退隐剑客沈孤舟为寻失散的师妹重出江湖。云海之上一场二十年前的旧约，牵出当年灭门案的真相，也逼他重新拔出那把封存的剑。",
            "vod_play_from":"HD中字$$${'$'}备用","vod_play_url":"$eps$$${'$'}$eps2"}]}"""
        } else if (q.contains("ac=list")) {
            """{"code":1,"class":[{"type_id":"1","type_name":"电视剧"},{"type_id":"2","type_name":"电影"},{"type_id":"3","type_name":"动漫"},{"type_id":"4","type_name":"综艺"}]}"""
        } else {
            val list = TITLES.indices.joinToString(",") { i ->
                """{"vod_id":"${i + 1}","vod_name":"${TITLES[i]}","vod_pic":"mock://p${i + 1}","vod_remarks":"${if (i == 2) "更新至32" else if (i % 3 == 2) "4K" else ""}","vod_year":"2026","type_name":"${TYPES[i]}"}"""
            }
            """{"code":1,"page":1,"pagecount":1,"list":[$list]}"""
        }
        val bytes = body.toByteArray()
        ex.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }
    // 0.4.5：直播台单（用户那份的格式：#EXTM3U 头带 x-tvg-url / catchup-source）
    server.createContext("/live") { ex ->
        val body = "#EXTM3U x-tvg-url=\"http://127.0.0.1/none.xml\" catchup=\"append\" catchup-source=\"?playbackbegin=\${(b)yyyyMMddHHmmss}\"\n" +
            listOf("央视" to "CCTV1综合", "央视" to "CCTV2财经", "央视" to "CCTV5体育", "央视" to "CCTV13新闻", "卫视" to "湖南卫视", "卫视" to "浙江卫视", "卫视" to "东方卫视", "地方" to "北京新闻")
                .mapIndexed { i, (g, n) -> "#EXTINF:-1 tvg-id=\"$n\" tvg-name=\"$n\" group-title=\"$g\",$n\nhttp://127.0.0.1:1/${600 + i}" }.joinToString("\n")
        val bytes = body.toByteArray()
        ex.responseHeaders.add("Content-Type", "text/plain;charset=UTF-8")
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }
    server.start()
    val api = "http://127.0.0.1:${server.address.port}/api.php/provide/vod/"

    // 假数据：一个源、继续观看、收藏
    val stores = Stores()
    stores.addVodSources(listOf(VodSource(id = "", name = "奶酪", api = api, kind = "api")))
    val src = stores.loadVodSources().first()
    stores.saveLastVod(src.id, "")
    val cont = listOf(2 to "第7集", 5 to "第2集", 3 to "第12集", 6 to "第1集", 8 to "第3集")
    cont.forEachIndexed { k, (i, ep) ->
        stores.saveProgress("vod:$api:$i:$ep", TITLES[i - 1], "u", 1_200_000L + k * 500_000L, 2_700_000L, api, "$i", ep)
    }
    stores.saveProgress("vod:$api:1:第3集", "云海问剑", "u", 2_538_000L, 4_325_000L, api, "1", "第3集")

    val painters = HashMap<String, Painter>()
    fun load(name: String, file: String) {
        val f = File(imgDir, file)
        if (f.exists()) painters[name] = BitmapPainter(Image.makeFromEncoded(f.readBytes()).toComposeImageBitmap())
    }
    load("mock://hero", "hero.jpg")
    for (i in 1..8) load("mock://p$i", "p$i.jpg")

    fun shot(name: String, stack: List<Route>, frames: Int = 40, tv: Boolean = true, w: Int = 1920, h: Int = 1080, dens: Float = 1f, setup: (AppModel) -> Unit = {}) {
        if (only.isNotEmpty() && only.none { name.startsWith(it) }) return
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val app = AppModel(isTv = tv, scope = scope, toaster = Toaster(scope))
        for ((i, _) in cont) app.rememberPic(api, "$i", "mock://p$i")
        app.rememberPic(api, "1", "mock://hero")
        stack.forEach { app.push(it) }
        setup(app)
        val engine = object : StubPlayerEngine("preview") {
            override val positionMs: Long get() = 2_538_000L
            override val durationMs: Long get() = 4_325_000L
        }
        val scene = ImageComposeScene(w, h, Density(dens)) {
            CompositionLocalProvider(LocalImageOverride provides { url -> painters[url] }, LocalPreviewEngine provides engine) {
                AppRoot(app)
            }
        }
        var t = 0L
        repeat(frames) {
            Snapshot.sendApplyNotifications()
            scene.render(t)
            t += 100_000_000L
            Thread.sleep(100)
        }
        Snapshot.sendApplyNotifications()
        val img = scene.render(t + 1_000_000_000L)
        File(out, "$name.png").writeBytes(img.encodeToData(EncodedImageFormat.PNG)!!.bytes)
        scene.close()
        println("wrote $name.png")
    }

    shot("tv_home", emptyList())
    shot("tv_detail", listOf(Route.Detail(src, VodItem("1", "云海问剑", "mock://hero", "更新至24集", "2026", "奶酪", "武侠", src.id))))
    val eps = (1..24).map { Episode("第${it}集", "https://example.com/v/$it/index.m3u8") }
    shot(
        "tv_player",
        listOf(Route.Player(VodArgs("云海问剑", "mock://hero", src, "1", listOf(PlayLine("HD中字", eps), PlayLine("备用", eps)), 0, eps, 2, 2_538_000L)))
    )
    // 0.2.8：手机版式（1080x2340 @2.625 ≈ 411dp 宽）+ 设置页，自查重叠 / 玻璃效果
    shot("phone_home", emptyList(), tv = false, w = 1080, h = 2340, dens = 2.625f)
    shot("phone_detail", listOf(Route.Detail(src, VodItem("1", "云海问剑", "mock://hero", "更新至24集", "2026", "奶酪", "武侠", src.id))), tv = false, w = 1080, h = 2340, dens = 2.625f)
    shot(
        "phone_player",
        listOf(Route.Player(VodArgs("云海问剑", "mock://hero", src, "1", listOf(PlayLine("HD中字", eps), PlayLine("备用", eps)), 0, eps, 2, 2_538_000L))),
        tv = false, w = 2340, h = 1080, dens = 2.625f
    )
    shot("tv_settings", listOf(Route.Settings))
    // 0.3.1：背景图下手机设置页 / 搜索页可读性
    shot("phone_settings", listOf(Route.Settings), tv = false, w = 1080, h = 2340, dens = 2.625f)
    // 平板 / 蓝叠横屏：TV 版式但只有 ~900 设计高（0.2.7 下方行会盖住大图区按钮）
    shot("tablet_home_1600x900", emptyList(), tv = false, w = 1600, h = 900, dens = 1f)
    // 0.4.0：投屏面板 / 配对框 / 电视工具箱
    val castSetup: (AppModel) -> Unit = { app ->
        com.linas.zxys.cast.Cast.store.remember(com.linas.zxys.cast.TvInfo(id = "tv1", name = "客厅 小米电视", engine = true), "192.168.1.20", 9958, "tok")
        com.linas.zxys.cast.Cast.store.remember(com.linas.zxys.cast.TvInfo(id = "tv2", name = "卧室 当贝盒子"), "192.168.1.31", 9958, "")
        com.linas.zxys.cast.Cast.init(com.linas.zxys.cast.Cast.store, "ZXYS · 测试")
        com.linas.zxys.adb.TvToolbox.remember(com.linas.zxys.adb.AdbDevice("192.168.1.20", 5555, "客厅盒子", "MagicBox_M17"))
        app.openCast()
    }
    shot("tv_cast", emptyList(), setup = castSetup)
    shot("phone_cast", listOf(Route.Settings), tv = false, w = 1080, h = 2340, dens = 2.625f, setup = castSetup)
    shot("tv_pair", emptyList()) { app -> app.castPair = com.linas.zxys.ui.cast.PairPrompt("ZXYS · 小米 14", "4821", kotlinx.coroutines.CompletableDeferred()) }
    shot("tv_toolbox", listOf(Route.Toolbox), setup = { com.linas.zxys.adb.TvToolbox.remember(com.linas.zxys.adb.AdbDevice("192.168.1.20", 5555, "客厅盒子", "MagicBox_M17")) })
    shot("phone_toolbox", listOf(Route.Toolbox), tv = false, w = 1080, h = 2340, dens = 2.625f)
    // 0.4.2：fix16 式导入（设置两行 + 导入弹窗 + 🏠 + ⟲）、桌面宽窗直播/点播播放页（返回钮）
    stores.recordImportHistory("https://qist.wyfc.qzz.io/fty.json")
    stores.recordImportSourceMapping("https://qist.wyfc.qzz.io/fty.json", emptyList(), listOf("http://x/live.m3u"))
    stores.recordImportHistory(api)
    stores.recordImportSourceMapping(api, listOf(src.id), emptyList())
    stores.saveLiveSubs(listOf(com.linas.zxys.data.LiveSubscription(id = "l1", name = "央视卫视", url = "http://x/live.m3u")))
    val imp = com.linas.zxys.ui.settings.ImportSheetKind.Import
    val home = com.linas.zxys.ui.settings.ImportSheetKind.Home
    val hist = com.linas.zxys.ui.settings.ImportSheetKind.History
    val VOD = com.linas.zxys.ui.settings.ImportMode.VOD
    val LIVE = com.linas.zxys.ui.settings.ImportMode.LIVE
    shot("x042_tv_settings", listOf(Route.Settings))
    shot("x042_phone_settings", listOf(Route.Settings), tv = false, w = 1080, h = 2340, dens = 2.625f)
    shot("x042_desk_settings", listOf(Route.Settings), tv = false, w = 1280, h = 800, dens = 1f)
    shot("x042_tv_import", listOf(Route.Settings)) { it.openImport(imp, VOD) }
    shot("x042_phone_import", listOf(Route.Settings), tv = false, w = 1080, h = 2340, dens = 2.625f) { it.openImport(imp, LIVE) }
    shot("x042_desk_home_vod", listOf(Route.Settings), tv = false, w = 1280, h = 800, dens = 1f) { it.openImport(home, VOD) }
    shot("x042_phone_home_live", listOf(Route.Settings), tv = false, w = 1080, h = 2340, dens = 2.625f) { it.openImport(home, LIVE) }
    shot("x042_tv_history", listOf(Route.Settings)) { it.openImport(hist, VOD) }
    val chans = listOf(com.linas.zxys.data.LiveChannel("CCTV-1 综合", "http://x/1.m3u8", "央视"), com.linas.zxys.data.LiveChannel("CCTV-2 财经", "http://x/2.m3u8", "央视"))
    val merged = com.linas.zxys.data.PlaylistParser.mergeForSource(chans, "")
    shot("x042_desk_live_player", listOf(Route.Player(com.linas.zxys.ui.player.LiveArgs("", merged, 0, chans, emptyList()))), tv = false, w = 1280, h = 800, dens = 1f)
    shot("x042_iphone_land_player", listOf(Route.Player(VodArgs("云海问剑", "mock://hero", src, "1", listOf(PlayLine("HD中字", eps)), 0, eps, 2, 2_538_000L))), tv = false, w = 2532, h = 1170, dens = 3f)
    // 0.4.5：全屏自查矩阵（a045_<屏>_<尺寸>）：各端常见尺寸 × 主要页面
    stores.saveLiveSubs(listOf(com.linas.zxys.data.LiveSubscription(id = "l1", name = "测试台单", url = "http://127.0.0.1:${server.address.port}/live")))
    stores.saveLastLiveSub("测试台单")
    data class Sz(val tag: String, val w: Int, val h: Int, val d: Float, val tv: Boolean)
    val sizes = listOf(
        Sz("iphone_p", 1170, 2532, 3f, false), Sz("iphone_l", 2532, 1170, 3f, false),
        Sz("aphone_p", 1080, 2400, 2.75f, false), Sz("ipad_l", 2732, 2048, 2f, false), Sz("ipad_p", 1640, 2360, 2f, false),
        Sz("win1080x150", 1920, 1080, 1.5f, false), Sz("win4k", 3840, 2160, 2f, false), Sz("ultrawide", 3440, 1440, 1f, false),
        Sz("tv", 1920, 1080, 1f, true)
    )
    val chans045 = listOf("CCTV1综合", "CCTV2财经", "湖南卫视").mapIndexed { i, n -> com.linas.zxys.data.LiveChannel(n, "http://127.0.0.1:1/${600 + i}", if (i < 2) "央视" else "卫视", "测试台单") }
    val merged045 = com.linas.zxys.data.PlaylistParser.mergeForSource(chans045, "测试台单")
    val det = Route.Detail(src, VodItem("1", "云海问剑", "mock://hero", "更新至24集", "2026", "奶酪", "武侠", src.id))
    val vodPlay = Route.Player(VodArgs("云海问剑", "mock://hero", src, "1", listOf(PlayLine("HD中字", eps), PlayLine("备用", eps)), 0, eps, 2, 2_538_000L))
    val livePlay = Route.Player(com.linas.zxys.ui.player.LiveArgs("测试台单", merged045, 0, chans045, listOf("测试台单")))
    // a045_skip=已出过的尺寸（逗号分隔），沙箱内存紧时分批跑
    val skip = (System.getenv("A045_SKIP") ?: "").split(',').map { it.trim() }.filter { it.isNotEmpty() }
    for (z in sizes) {
        if (z.tag in skip) continue
        fun sh(screen: String, stack: List<Route>, setup: (AppModel) -> Unit = {}) =
            shot("a045_${screen}_${z.tag}", stack, tv = z.tv, w = z.w, h = z.h, dens = z.d, setup = setup)
        sh("home", emptyList())
        if (z.tag.startsWith("iphone")) sh("vodtab", emptyList()) { it.tab = com.linas.zxys.ui.HomeTab.Vod }
        sh("livetab", emptyList()) { it.tab = com.linas.zxys.ui.HomeTab.Live }
        if (z.tag.startsWith("iphone") || z.tag == "tv") sh("search", listOf(Route.Search("云海")))
        sh("detail", listOf(det))
        sh("playvod", listOf(vodPlay))
        sh("playlive", listOf(livePlay))
        sh("settings", listOf(Route.Settings))
        sh("import", listOf(Route.Settings)) { it.openImport(imp, VOD) }
    }
    server.stop(0)
    kotlin.system.exitProcess(0)
}
