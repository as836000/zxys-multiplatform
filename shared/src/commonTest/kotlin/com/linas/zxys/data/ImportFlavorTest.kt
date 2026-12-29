package com.linas.zxys.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * 0.4.1：苹果（iOS/macOS，照旧 SwiftUI 版）与 Windows（照旧 WPF 版）的采集源导入 / 解析 / 直播台单。
 * 覆盖：单条接口地址（带 ?ac=list、拉不通、没有 api.php 但返回采集数据、XML）、JSON 配置（sites / 字典 / 数组、
 * 注释与尾逗号、type 0/1/3/4、相对地址）、Base64 包装、粘贴文本 / 多行批量、GBK、JSONP、m3u/txt 各种写法、失败提示。
 */
@OptIn(ExperimentalEncodingApi::class)
class ImportFlavorTest {
    private val fty: String by lazy {
        platformFileSystem().read("$TEST_RES_DIR/fty.json".toPath()) { readUtf8() }
    }

    private fun newStores() = Stores(("/t/" + randomId()).toPath(), FakeFileSystem())

    @AfterTest
    fun tearDown() {
        Http.clientOverride = null
        PlatformProfile.flavor = Flavor.Android
    }

    private fun mock(handler: suspend io.ktor.client.engine.mock.MockRequestHandleScope.(io.ktor.client.request.HttpRequestData) -> io.ktor.client.request.HttpResponseData) =
        HttpClient(MockEngine(handler)) { install(HttpTimeout) }

    private val cmsJson = """{"code":1,"msg":"数据列表","page":1,"pagecount":3,"list":[{"vod_id":11,"vod_name":"片一","vod_pic":"http://p/1.jpg","type_name":"动作片"},{"vod_id":12,"vod_name":"片二","type_name":"伦理片"}],"class":[{"type_id":1,"type_name":"电影"},{"type_id":2,"type_name":"伦理片"}]}"""

    private val cmsXml = """<?xml version="1.0" encoding="utf-8"?><rss version="5.1"><list page="1" pagecount="9" pagesize="20" recordcount="1"><video><id>7</id><name><![CDATA[片七]]></name><pic>http://p/7.jpg</pic><dl><dd flag="m3u8"><![CDATA[第1集${'$'}http://v/7.m3u8]]></dd></dl></video></list><class><ty id="1">电影</ty><ty id="2">伦理片</ty></class></rss>"""

    // ---------------- 配置 JSON ----------------

    @Test
    fun appleSkipsSpidersInUserConfigButKeepsLives() = runTest {
        PlatformProfile.flavor = Flavor.Apple
        val cfg = VodClient.parseImportedConfig(fty, "", "https://qist.wyfc.qzz.io/fty.json")
        assertEquals(0, cfg.sources.size)
        assertEquals(50, cfg.skippedSpider)
        val stores = newStores()
        val r = ImportStore.importJson(stores, fty, "https://qist.wyfc.qzz.io/fty.json", baseUrl = "https://qist.wyfc.qzz.io/fty.json")
        assertIs<ImportOutcome.Ok>(r)
        // 0.4.4：爬虫源静默跳过，不提示
        assertFalse(r.message.contains("爬虫"), r.message)
        assertFalse(r.message.contains("跳过"), r.message)
        assertEquals("直播订阅：导入 5 个", r.message)
        assertEquals(0, stores.loadVodSources().size)
        assertEquals(5, stores.loadLiveSubs().size)
    }

    @Test
    fun allSpiderConfigWithoutLivesIsSilentFail() {
        PlatformProfile.flavor = Flavor.Windows
        val r = ImportStore.importJson(newStores(), """{"sites":[{"key":"a","name":"A","type":3,"api":"csp_X"},{"name":"B","type":3,"api":"./lib/drpy2.min.js"}]}""", "x")
        assertIs<ImportOutcome.Fail>(r)
        assertFalse(r.message.contains("爬虫"), r.message)
        assertEquals("没有可导入的点播源或直播订阅", r.message)
    }

    @Test
    fun mixedTypesCommentsTrailingCommaRelative() {
        PlatformProfile.flavor = Flavor.Apple
        val text = """
            // 注释
            {"sites":[
              {"key":"k0","name":"XML 站","type":0,"api":"https://x.com/api.php/provide/vod/"},
              {"key":"k1","name":"","type":1,"api":"https://j.com/vod/"},  /* 名字空用 key */
              {"key":"k3","name":"爬","type":3,"api":"csp_Ali"},
              {"key":"k4","name":"远程","type":4,"api":"https://r.com/api"},
              {"key":"rel","name":"相对","type":1,"api":"./cms/api.php"},
              {"key":"bad","name":"坏","type":1,"api":"ftp://no"},
              {"name":"无type","api":"https://z.com/api.php/provide/vod/at/xml/"},
            ],}
        """.trimIndent()
        val cfg = VodClient.parseImportedConfig(text, "", "https://h.com/c/cfg.json")
        assertEquals(listOf("XML 站", "k1", "相对", "无type"), cfg.sources.map { it.name })
        assertTrue(cfg.sources.all { it.kind == "api" })
        assertEquals(listOf(0, 1, 1, 0), cfg.sources.map { it.cmsType })
        assertEquals("https://h.com/c/cms/api.php", cfg.sources[2].api)
        assertTrue(cfg.sources[0].isXmlCms)
        assertFalse(cfg.sources[1].isXmlCms)
        assertTrue(cfg.sources[3].isXmlCms)
        assertEquals(1, cfg.skippedSpider)
        assertEquals(1, cfg.skippedOther)
        assertEquals(1, cfg.invalid)
    }

    @Test
    fun dictAndArrayShapes() {
        PlatformProfile.flavor = Flavor.Windows
        val dict = """{"api_10":{"name":"十","api":"https://t.com/api.php/provide/vod/"},"api_2":{"name":"二","api":"https://b.com/api.php/provide/vod/"},"api_1":{"name":"一","api":"https://a.com/inc/xml.php"}}"""
        val d = VodClient.parseImportedConfig(dict)
        assertEquals(listOf("一", "二", "十"), d.sources.map { it.name })
        assertTrue(d.sources[0].isXmlCms)
        val arr = """[{"name":"甲","api":"https://a.com/api.php/provide/vod/"},{"name":"py","api":"https://p.com/x.py"},{"name":"乙"}]"""
        val a = VodClient.parseImportedConfig(arr)
        assertEquals(listOf("甲"), a.sources.map { it.name })
        assertEquals(1, a.skippedSpider)
        assertEquals(1, a.invalid)
    }

    @Test
    fun base64WrappedConfigs() = runTest {
        PlatformProfile.flavor = Flavor.Apple
        val cfg = """{"sites":[{"name":"甲","type":1,"api":"https://a.com/api.php/provide/vod/"}],"lives":[{"name":"台","url":"https://l.com/a.m3u"}]}"""
        val b64 = Base64.encode(cfg.encodeToByteArray())
        assertEquals(cfg, ConfigText.unwrap("iVBORw0KGgo**$b64"))
        assertEquals(cfg, ConfigText.unwrap(b64))
        assertEquals(cfg, ConfigText.unwrap("<html>x</html>$cfg"))
        // 直接粘贴 Base64 文本
        val stores = newStores()
        val r = ImportStore.importSourceText(stores, b64)
        assertIs<ImportOutcome.Ok>(r)
        assertEquals(1, stores.loadVodSources().size)
        assertEquals(1, stores.loadLiveSubs().size)
        // 链接拉回来是 “图片**Base64”
        Http.clientOverride = mock { req ->
            if (req.url.toString() == "https://cfg.example.com/a.txt") respond("GIF89a**$b64", HttpStatusCode.OK) else respond("", HttpStatusCode.NotFound)
        }
        val s2 = newStores()
        val r2 = ImportStore.importSourceText(s2, "https://cfg.example.com/a.txt")
        assertIs<ImportOutcome.Ok>(r2, r2.message)
        assertEquals(1, s2.loadVodSources().size)
    }

    @Test
    fun oldLiveChannelsFormat() {
        PlatformProfile.flavor = Flavor.Windows
        val ext = Base64.encode("https://l.com/old.txt".encodeToByteArray())
        val text = """{"lives":[{"group":"老写法","channels":[{"name":"老台单","urls":["proxy://do=live&type=txt&ext=$ext"]}]},{"name":"新","url":"./live/b.m3u"}]}"""
        val subs = VodClient.parseLiveSubs(text, "https://h.com/c/cfg.json")
        assertEquals(listOf("老台单" to "https://l.com/old.txt", "新" to "https://h.com/c/live/b.m3u"), subs.map { it.name to it.url })
    }

    @Test
    fun badJsonGivesSpecificError() {
        PlatformProfile.flavor = Flavor.Apple
        val r = ImportStore.importJson(newStores(), """{"sites":[{"name":"a" "api":"x"}]}""", "x")
        assertIs<ImportOutcome.Fail>(r)
        assertTrue(r.message.startsWith("内容不是有效的 JSON"), r.message)
    }

    // ---------------- 单条链接 ----------------

    @Test
    fun singleCmsUrlVariants() = runTest {
        PlatformProfile.flavor = Flavor.Apple
        val seen = mutableListOf<String>()
        Http.clientOverride = mock { req ->
            val u = req.url.toString()
            seen += u
            when {
                u.startsWith("https://ok.com/api.php/provide/vod/?ac=videolist") -> respond(cmsJson, HttpStatusCode.OK)
                u.startsWith("https://dead.com/") -> respond("err", HttpStatusCode.InternalServerError)
                u == "https://noapi.com/vod/json" -> respond(cmsJson, HttpStatusCode.OK)
                u == "https://xmlsite.com/provide" -> respond(cmsXml, HttpStatusCode.OK, headersOf("Content-Type", "text/xml"))
                u == "https://html.com/" -> respond("<!DOCTYPE html><html><head><title>x</title></head></html>", HttpStatusCode.OK)
                u == "https://py.com/a.py" -> respond("class Spider:\n def homeContent(self):pass\n def playerContent(self):pass", HttpStatusCode.OK)
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val stores = newStores()
        // 带 ?ac=list 一起贴：去掉请求参数，试拉一页
        val r1 = ImportStore.importSourceText(stores, "https://ok.com/api.php/provide/vod/?ac=list")
        assertIs<ImportOutcome.Ok>(r1, r1.message)
        assertTrue(r1.message.contains("试拉一页 1 条"), r1.message) // 伦理片被过滤
        assertEquals("https://ok.com/api.php/provide/vod/", stores.loadVodSources()[0].api)
        assertTrue("https://ok.com/api.php/provide/vod/?ac=videolist&pg=1" in seen, seen.toString())
        // 拉不通：旧 iOS/WPF 照样加进去，提示带原因
        val r2 = ImportStore.importSourceText(stores, "https://dead.com/api.php/provide/vod/")
        assertIs<ImportOutcome.Ok>(r2)
        assertTrue(r2.message.contains("试拉失败：服务器回了 HTTP 500"), r2.message)
        // 重复
        val r3 = ImportStore.importSourceText(stores, "https://ok.com/api.php/provide/vod/")
        assertIs<ImportOutcome.Fail>(r3)
        assertTrue(r3.message.startsWith("这个点播源已经有了"))
        // 地址没有 api.php，但返回的是采集数据 → 采集源
        val r4 = ImportStore.importSourceText(stores, "https://noapi.com/vod/json")
        assertIs<ImportOutcome.Ok>(r4, r4.message)
        assertEquals(1, stores.loadVodSources().first { it.api == "https://noapi.com/vod/json" }.cmsType)
        // XML 采集站
        val r5 = ImportStore.importSourceText(stores, "https://xmlsite.com/provide")
        assertIs<ImportOutcome.Ok>(r5, r5.message)
        assertTrue(stores.loadVodSources().first { it.api == "https://xmlsite.com/provide" }.isXmlCms)
        // 网页：不再悄悄存成网站源
        val r6 = ImportStore.importSourceText(stores, "https://html.com/")
        assertIs<ImportOutcome.Fail>(r6)
        assertTrue(r6.message.contains("返回的是网页"), r6.message)
        // py：本测试宿主是非 iOS（桌面测试里 Flavor.Apple 实际模拟 Mac），Windows/Mac 都能跑 py 源，
        // 故 .py 单链接按 spider 存入；真 iPhone（platformIsIos()=true）仍隐藏 py 源、报认不出。
        val r7 = ImportStore.importSourceText(stores, "https://py.com/a.py")
        if (platformIsIos()) {
            assertIs<ImportOutcome.Fail>(r7)
            assertFalse(r7.message.contains("安卓"), r7.message)
            assertTrue(r7.message.contains("没认出可导入的源"), r7.message)
        } else {
            assertIs<ImportOutcome.Ok>(r7, r7.message)
            assertEquals("已加进点播源「a」", r7.message)
            val pySource = stores.loadVodSources().first { it.api == "https://py.com/a.py" }
            assertEquals("spider", pySource.kind)
            assertEquals("a", pySource.name)
        }
        // 打不开
        val r8 = ImportStore.importSourceText(stores, "https://gone.com/cfg.json")
        assertIs<ImportOutcome.Fail>(r8)
        assertEquals("链接打不开：服务器回了 HTTP 404", r8.message)
        // r1/r2/r4/r5 四条采集源，外加非 iOS 宿主上 r7 存入的 spider 源
        assertEquals(if (platformIsIos()) 4 else 5, stores.loadVodSources().size)
    }

    @Test
    fun multiRepoDisguisedAsCmsUrl() = runTest {
        // tv.1788.space 实查结构：地址像采集接口，返回 {"code","count","urls":[{name,url}]}，个别 url 为空
        val multi = """{"code":200,"message":"success","count":4,"urls":[{"name":"白茶杯狐|推荐","url":"https://www.ls660.com/TV/chabeihu.json"},{"name":"小虎斑","url":"https://x.top/xhb.json"},{"name":"DIY上传↓","url":""},{"name":"","url":"https://y.top/a.json"}]}"""
        for (flavor in listOf(Flavor.Apple, Flavor.Android, Flavor.Windows)) {
            PlatformProfile.flavor = flavor
            Http.clientOverride = mock { req ->
                if (req.url.toString().startsWith("https://tv.1788.space/")) respond(multi, HttpStatusCode.OK)
                else respond("", HttpStatusCode.NotFound)
            }
            val stores = newStores()
            // 之前误加的假采集源，认出多仓时清掉
            stores.addVodSources(listOf(VodSource(id = "", name = "tv.1788", api = "https://tv.1788.space/api.php/provide/vod/", kind = "api")))
            val r = ImportStore.importSourceText(stores, "https://tv.1788.space/api.php/provide/vod/")
            assertIs<ImportOutcome.MultiRepo>(r, "$flavor: ${r.message}")
            assertEquals(listOf("白茶杯狐|推荐", "小虎斑", "y.top"), r.entries.map { it.name })
            assertEquals(0, stores.loadVodSources().size, "$flavor 假源应清掉")
            assertEquals("https://tv.1788.space/api.php/provide/vod/", stores.loadImportHistory().first())
        }
        // 直接粘贴多仓 JSON 也认；真配置（带 sites）不误伤
        PlatformProfile.flavor = Flavor.Apple
        val r2 = ImportStore.importSourceText(newStores(), multi)
        assertIs<ImportOutcome.MultiRepo>(r2, r2.message)
        assertEquals(null, ImportStore.parseMultiRepo("""{"sites":[],"urls":[{"name":"a","url":"https://a.com/1.json"},{"name":"b","url":"https://b.com/2.json"}]}"""))
        assertEquals(null, ImportStore.parseMultiRepo(cmsJson))
    }

    @Test
    fun batchLinesWithNames() = runTest {
        PlatformProfile.flavor = Flavor.Windows
        Http.clientOverride = mock { respond(cmsJson, HttpStatusCode.OK) }
        val stores = newStores()
        val r = ImportStore.importSourceText(stores, "非凡,https://a.com/api.php/provide/vod/\n量子 https://b.com/api.php/provide/vod/at/xml/")
        assertTrue(r.ok, r.message)
        // 批量是 4 路并发导入（fix14），落库先后不固定——按名字比
        assertEquals(listOf("量子", "非凡").sorted(), stores.loadVodSources().map { it.name }.sorted())
        assertTrue(stores.loadVodSources().first { it.name == "量子" }.isXmlCms)
    }

    // ---------------- 采集接口请求 / 解析 ----------------

    @Test
    fun directUrlBuilding() {
        PlatformProfile.flavor = Flavor.Apple
        assertEquals("https://a.com/api.php/provide/vod/?ac=list", VodClient.buildApiUrl("https://a.com/api.php/provide/vod/", mapOf("ac" to "list")))
        assertEquals("https://a.com/api.php/provide/vod/?ac=list", VodClient.buildApiUrl("https://a.com/api.php/provide/vod", mapOf("ac" to "list")))
        assertEquals("https://a.com/inc/api.php?ac=list", VodClient.buildApiUrl("https://a.com/inc/api.php", mapOf("ac" to "list")))
        assertEquals("https://a.com/x?k=1&ac=list", VodClient.buildApiUrl("https://a.com/x?k=1", mapOf("ac" to "list")))
        assertEquals("https://a.com/x?ac=list", VodClient.buildApiUrl("https://a.com/x?", mapOf("ac" to "list")))
        assertEquals("https://a.com/api.php/provide/vod/?ac=list", VodClient.buildApiUrl("https://a.com", mapOf("ac" to "list")))
        assertEquals("https://a.com/vod/json/?ac=list", VodClient.buildApiUrl("https://a.com/vod/json", mapOf("ac" to "list")))
        PlatformProfile.flavor = Flavor.Android
        // 安卓 fix16 不变
        assertEquals("https://a.com/vod/json/api.php/provide/vod/?ac=list", VodClient.buildApiUrl("https://a.com/vod/json", mapOf("ac" to "list")))
    }

    @Test
    fun linesArrangedPerFlavor() {
        val json = """{"vod_id":1,"vod_name":"x","vod_play_from":"qq$$${'$'}m3u8","vod_play_url":"第1集${'$'}https://v.qq.com/x.html$$${'$'}第1集${'$'}https://c.com/1.m3u8${'$'}m3u8#第2集${'$'}https://c.com/2.m3u8"}"""
        // 2026-12-27 起四端线路原样不打乱（VodClient.arrangeLines：苹果不再滤平台线、Windows 不再重排）；0.4.32 测试跟上现行行为
        PlatformProfile.flavor = Flavor.Apple
        val a = VodClient.parseDetailJson(json).getOrThrow()
        assertEquals(listOf("qq", "m3u8"), a.lines.map { it.name })
        assertEquals("https://c.com/1.m3u8", a.lines[1].episodes[0].url) // 名$地址$flag 只要地址
        PlatformProfile.flavor = Flavor.Windows
        assertEquals(listOf("qq", "m3u8"), VodClient.parseDetailJson(json).getOrThrow().lines.map { it.name })
        PlatformProfile.flavor = Flavor.Android
        assertEquals(listOf("qq", "m3u8"), VodClient.parseDetailJson(json).getOrThrow().lines.map { it.name })
        // 单条直链带尾随 #：叫“正片”
        assertEquals("正片", VodClient.parseEpisodes("https://c.com/a.m3u8#").single().name)
    }

    @Test
    fun jsonpAndGarbagePrefix() {
        val r = VodClient.parseList("callback($cmsJson);", "S")
        assertEquals(listOf("片一"), r.getOrThrow().map { it.name })
        val html = VodClient.parseList("<html><body>blocked</body></html>", "S")
        val e = html.exceptionOrNull() as FetchException
        assertTrue(e.detail.contains("返回的是网页"), e.detail)
    }

    @Test
    fun xmlCategoriesAndBrowseWithType() = runTest {
        PlatformProfile.flavor = Flavor.Windows
        assertEquals(listOf("1" to "电影"), VodClient.parseXmlTypes(cmsXml))
        val seen = mutableListOf<String>()
        Http.clientOverride = mock { req -> seen += req.url.toString(); respond(cmsXml, HttpStatusCode.OK) }
        val items = VodClient.browse("https://x.com/api.php/provide/vod/at/xml/", "S", "1", 1).getOrThrow()
        assertEquals(listOf("片七"), items.map { it.name })
        assertEquals("https://x.com/api.php/provide/vod/at/xml/?ac=videolist&t=1&pg=1", seen.single())
        val d = VodClient.detail("https://x.com/api.php/provide/vod/at/xml/", "7").getOrThrow()
        assertEquals("http://v/7.m3u8", d.lines.single().episodes.single().url)
    }

    @Test
    fun gbkBodyDecoded() = runTest {
        PlatformProfile.flavor = Flavor.Windows
        val gbk = decodeWithCharset(byteArrayOf(), "GBK") // 平台支持 GBK 才测
        if (gbk == null) return@runTest
        val bytes = byteArrayOf(0xD6.toByte(), 0xD0.toByte(), 0xCE.toByte(), 0xC4.toByte(), ','.code.toByte()) + "http://a/1.m3u8".encodeToByteArray()
        Http.clientOverride = mock { respond(bytes, HttpStatusCode.OK) }
        assertEquals("中文,http://a/1.m3u8", Http.getTextResult("https://l.com/gbk.txt").getOrThrow())
    }

    @Test
    fun userAgentPerFlavor() = runTest {
        val uas = mutableListOf<String>()
        Http.clientOverride = mock { req -> uas += req.headers["User-Agent"].orEmpty(); respond("ok", HttpStatusCode.OK) }
        PlatformProfile.flavor = Flavor.Windows; Http.getTextResult("https://a/")
        PlatformProfile.flavor = Flavor.Apple; PlatformProfile.appleUa = { PlatformProfile.IOS_UA }; Http.getTextResult("https://a/")
        PlatformProfile.appleUa = { if (platformIsIos()) PlatformProfile.IOS_UA else PlatformProfile.MAC_UA }
        assertTrue(uas[0].contains("Chrome/126"))
        assertTrue(uas[1].contains("iPhone"))
    }

    // ---------------- 直播台单 ----------------

    @Test
    fun m3uVariants() {
        val m3u = """
            #EXTM3U x-tvg-url="http://e/epg.xml"
            #EXTINF:-1 tvg-name="CCTV1" tvg-logo="http://l/1.png" group-title="央视,高清",CCTV-1 综合
            #EXTVLCOPT:http-user-agent=AptvPlayer
            #EXTVLCOPT:http-referrer=https://r.com/

            http://a/cctv1.m3u8
            #EXTINF:-1 tvg-name="凤凰中文",
            rtsp://b/phoenix
            #EXTGRP:地方
            #EXTINF:-1,北京卫视
            http://a/bjws.flv
            #EXTINF:-1,没地址的台
            #EXTINF:-1 http-user-agent="UA2" http-referer="https://r2/",上海
            https://a/sh.m3u8
        """.trimIndent()
        val ch = PlaylistParser.parse(m3u, "S")
        assertEquals(listOf("CCTV-1 综合", "凤凰中文", "北京卫视", "上海"), ch.map { it.name })
        assertEquals("央视,高清", ch[0].group)
        assertEquals("AptvPlayer", ch[0].ua)
        assertEquals("https://r.com/", ch[0].referer)
        assertEquals("http://l/1.png", ch[0].logo)
        assertEquals("rtsp://b/phoenix", ch[1].url)
        assertEquals("地方", ch[2].group)
        assertEquals("UA2", ch[3].ua)
        assertEquals("https://r2/", ch[3].referer)
        // 没有 #EXTM3U 头也认
        assertEquals(1, PlaylistParser.parse("\n#EXTINF:-1,台\nhttp://x/1.m3u8", "S").size)
    }

    @Test
    fun txtVariants() {
        val txt = """
            央视,#genre#
            CCTV1,http://a/1.m3u8#http://b/1.m3u8${'$'}线路二
            CCTV2，http://a/2.m3u8
            // 注释,http://no
            #genre#卫视
            湖南卫视, rtmp://c/hn
            坏行
            ,http://noname
        """.trimIndent()
        val ch = PlaylistParser.parse(txt, "S")
        assertEquals(listOf("CCTV1", "CCTV1", "CCTV2", "湖南卫视"), ch.map { it.name })
        assertEquals(listOf("http://a/1.m3u8", "http://b/1.m3u8", "http://a/2.m3u8", "rtmp://c/hn"), ch.map { it.url })
        assertEquals(listOf("央视", "央视", "央视", "卫视"), ch.map { it.group })
    }

    @Test
    fun liveSubscriptionLinkImport() = runTest {
        PlatformProfile.flavor = Flavor.Apple
        Http.clientOverride = mock { respond("央视,#genre#\nCCTV1,http://a/1.m3u8\n", HttpStatusCode.OK) }
        val stores = newStores()
        val r = ImportStore.importSourceText(stores, "http://193.0.0.1:14888/TV/iptv.php")
        assertIs<ImportOutcome.LiveOk>(r, r.message)
        assertEquals(1, stores.loadLiveSubs().size)
    }

    @Test
    fun enginesHiddenOffAndroid() {
        val list = listOf(
            VodSource("1", "a", "https://a.com/api.php/provide/vod/"),
            VodSource("2", "b", "csp_X", kind = "jar"),
            VodSource("3", "c", "https://p/x.py", kind = "spider")
        )
        // jar 源非安卓一律隐藏；py（spider）源：Windows 与 Mac（桌面宿主上模拟的 Apple）可见，
        // 真 iPhone（platformIsIos()=true）隐藏。桌面测试宿主 platformIsIos()=false，Flavor.Apple 走 Mac 那条。
        PlatformProfile.flavor = Flavor.Apple
        assertEquals(if (platformIsIos()) listOf("1") else listOf("1", "3"), list.forThisPlatform().map { it.id })
        PlatformProfile.flavor = Flavor.Windows
        assertEquals(listOf("1", "3"), list.forThisPlatform().map { it.id })
        PlatformProfile.flavor = Flavor.Android
        assertEquals(3, list.forThisPlatform().size)
    }

    @Test
    fun sourceTypeRoundTrip() {
        val s = VodSource("1", "a", "https://x/vod/", kind = "api", cmsType = 0)
        val back = VodSource.fromJson(s.toJson())
        assertEquals(0, back.cmsType)
        assertTrue(back.isXmlCms)
        assertEquals(-1, VodSource.fromJson(VodSource("2", "b", "https://y/api.php").toJson()).cmsType)
    }

    @Test
    fun imageHiddenConfigAndEncryptedConfig() = runTest {
        // 图片藏配置（饭太硬式）：JPEG 头 + 二进制 + 8字符** + Base64 配置；导入请求不用浏览器 UA
        PlatformProfile.flavor = Flavor.Apple
        val cfg = """{"sites":[{"name":"甲","type":1,"api":"https://a.com/api.php/provide/vod/"}]}"""
        val b64 = Base64.encode(cfg.encodeToByteArray())
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10) +
            "JFIF\u0000\u0001\u0002binaryjunk".encodeToByteArray() + "nalFoySJ**".encodeToByteArray() + b64.encodeToByteArray()
        assertEquals(cfg, ConfigText.unwrapBytes(jpeg))
        var seenUa = ""
        Http.clientOverride = mock { req ->
            seenUa = req.headers[io.ktor.http.HttpHeaders.UserAgent] ?: ""
            if (seenUa.contains("Mozilla")) respond("<!DOCTYPE html><html>导航</html>", HttpStatusCode.OK)
            else respond(jpeg, HttpStatusCode.OK, headersOf("Content-Type", "image/x-ms-bmp"))
        }
        val stores = newStores()
        val r = ImportStore.importSourceText(stores, "http://fty.example.com/tv")
        assertIs<ImportOutcome.Ok>(r, r.message)
        assertEquals(1, stores.loadVodSources().size)
        assertTrue(seenUa.startsWith("okhttp"), seenUa)
        // 2423 AES-CBC 加密配置（openssl 生成的向量：key=testkey123 补零，iv=iv12345678900 补零）
        val enc = "2423746573746b65793132332324c5e38800fbbf094ccd205887235641106be73aceac26b44f96f0caf45e7a6ef9791286104fb1be87250cef1c5234441652031b126c988172f1caa4c3b027107a7aa99227a5048fe7c8306db349cc1750338b63b0ed79434d7c1375abb232179b69763132333435363738393030"
        val plain = ConfigText.unwrap(enc)
        assertTrue(plain.contains("\"sites\""), plain)
        val s2 = newStores()
        val r2 = ImportStore.importSourceText(s2, enc)
        assertIs<ImportOutcome.Ok>(r2, r2.message)
        assertEquals(1, s2.loadVodSources().size)
    }
}
