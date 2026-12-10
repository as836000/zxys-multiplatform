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
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 导入解析。fty.json 是 https://qist.wyfc.qzz.io/fty.json 的副本（旧项目 out/fty.json）。期望值按旧版 ImportStore/VodClient 的真实行为。 */
class ImportStoreTest {
    private val fty: String by lazy {
        platformFileSystem().read("src/commonTest/resources/fty.json".toPath()) { readUtf8() }
    }

    private fun newStores() = Stores(("/t/" + randomId()).toPath(), FakeFileSystem())

    @AfterTest
    fun tearDown() {
        Http.clientOverride = null
        ImportStore.pastedScriptSaver = { PastedScripts.save(it) }
    }

    /** 测试用 Ktor 客户端（Http.rawGet 用了 timeout{}，要装 HttpTimeout）。 */
    private fun mock(handler: suspend io.ktor.client.engine.mock.MockRequestHandleScope.(io.ktor.client.request.HttpRequestData) -> io.ktor.client.request.HttpResponseData) =
        HttpClient(MockEngine(handler)) { install(HttpTimeout) }

    @Test
    fun normalizeTvKeyboardTypos() {
        assertEquals("https://qist.wyfc.qzz.io/fty.json", ImportStore.normalizeImportText("https//qist.wyfc,qzz.io/fty.json"))
        assertEquals("https://a.com/x,y", ImportStore.normalizeImportText("\u200B链接：https:/a.com/x,y "))
        assertEquals("http://a.com/b", ImportStore.normalizeImportText("ｈttp://a.com/b".replace('ｈ', 'h')))
        assertEquals("https://a.com/b", ImportStore.normalizeImportText("ｈｔｔｐｓ：／／a.com／b"))
        // JSON 原样（只去零宽），不做全角转半角
        assertEquals("{\"a\":\"，\"}", ImportStore.normalizeImportText("\uFEFF{\"a\":\"，\"}"))
    }

    @Test
    fun splitBatchLines() {
        val b = ImportStore.splitBatch("非凡,https://a.com/api.php/provide/vod/\n量子 https://b.com/api.php/provide/vod/\n# 注释\nhttps://c.com/x.json https://d.com/y.json")
        assertEquals(
            listOf("非凡" to "https://a.com/api.php/provide/vod/", "量子" to "https://b.com/api.php/provide/vod/", "" to "https://c.com/x.json", "" to "https://d.com/y.json"),
            b
        )
        assertNull(ImportStore.splitBatch("https://a.com/x.json"))
        assertNull(ImportStore.splitBatch("#EXTM3U\n#EXTINF:-1,a\nhttp://x\n#EXTINF:-1,b\nhttp://y"))
    }

    @Test
    fun parseFtyConfig() {
        val base = "https://qist.wyfc.qzz.io/fty.json"
        val spider = ImportStore.resolveSpider("./jar/fan.txt;md5;95f26899d1e3329c032aff66d595eed2", base)
        assertEquals("https://qist.wyfc.qzz.io/jar/fan.txt;md5;95f26899d1e3329c032aff66d595eed2", spider)
        val src = VodClient.parseImportedSources(fty, spider, base)
        assertEquals(50, src.size)
        assertTrue(src.all { it.kind == "jar" && it.jarUrl == spider })
        assertEquals(18, src.count { !it.searchable })
        assertTrue(src.all { it.searchableSet })
        // ext 对象按 org.json 规则存（/ 转义），与旧版存盘串一致
        assertEquals("{\"Cloud-drive\":\"tvfan\\/Cloud-drive.txt\"}", src[1].ext)
        assertEquals("{\"type\":\"video\",\"name\":\"短剧\",\"danMu\":false}", src.first { it.name.startsWith("❤️AI剧") }.ext)
        assertEquals("{}", src.first { it.name == "♻️爱刷┃短视" }.ext)
        assertEquals("", src[0].ext)
        assertEquals("./FTY/虎牙.js", src.first { it.name == "🐯虎牙┃直播" }.ext)
        val lives = VodClient.parseLiveSubs(fty)
        assertEquals(5, lives.size)
        assertEquals("bingcha/1.1 (mianfeifenxiang)", lives[0].ua)
    }

    @Test
    fun parseOtherImportShapes() {
        val dict = """{"api_2":{"name":"B","api":"https://b.com/api.php/provide/vod/"},"api_1":{"name":"A","api":"https://a.com/xml.php","searchable":"0"},"x":1}"""
        val d = VodClient.parseImportedSources(dict)
        assertEquals(listOf("A", "B"), d.map { it.name })
        assertEquals(listOf("api", "api"), d.map { it.kind })
        assertEquals(false, d[0].searchable)
        val arr = """[{"name":"W","api":"https://w.com/"},{"name":"P","api":"https://p.com/x.py?y=1"},1]"""
        val a = VodClient.parseImportedSources(arr)
        assertEquals(listOf("website", "spider"), a.map { it.kind })
        val py = """{"sites":[{"name":"py","type":3,"api":"./py/t.py","ext":{"u":"x/y"}}]}"""
        val p = VodClient.parseImportedSources(py, "", "https://h.com/c/fty.json")
        assertEquals("https://h.com/c/py/t.py", p[0].api)
        assertEquals("spider", p[0].kind)
        assertEquals("{\"u\":\"x\\/y\"}", p[0].ext)
        // 注释 / 尾逗号（org.json 认）
        assertEquals(1, VodClient.parseImportedSources("{\"sites\":[ // c\n {\"name\":\"a\",\"api\":\"https://a.com/api.php\"},]}").size)
    }

    @Test
    fun importJsonIntoStoresAndReimport() = runTest {
        val stores = newStores()
        val r1 = ImportStore.importJson(stores, fty, "https://qist.wyfc.qzz.io/fty.json", baseUrl = "https://qist.wyfc.qzz.io/fty.json")
        assertIs<ImportOutcome.Ok>(r1)
        assertEquals("点播源：导入 50 个，跳过 0 个重复，0 条格式不对；直播订阅：导入 5 个", r1.message)
        assertEquals(50, stores.loadVodSources().size)
        assertEquals(5, stores.loadLiveSubs().size)
        assertEquals(listOf("https://qist.wyfc.qzz.io/fty.json"), stores.loadImportHistory())
        val (ids, urls) = stores.importMappingFor("https://qist.wyfc.qzz.io/fty.json")
        assertEquals(50, ids.size)
        assertEquals(5, urls.size)
        // 重导：全跳过，仍算 ok（s>0）
        val r2 = ImportStore.importJson(stores, fty, "https://qist.wyfc.qzz.io/fty.json", baseUrl = "https://qist.wyfc.qzz.io/fty.json")
        assertEquals("点播源：导入 0 个，跳过 50 个重复，0 条格式不对", r2.message)
        assertTrue(r2.ok)
        // 删配置：点播一侧
        val del = ImportStore.deleteConfig(stores, "https://qist.wyfc.qzz.io/fty.json", vodMode = true)
        assertEquals("已删除该配置带进来的 50 个点播源，直播订阅没动", del.message)
        assertEquals(0, stores.loadVodSources().size)
        assertEquals(5, stores.loadLiveSubs().size)
        assertEquals(false, del.historyChanged)
        val del2 = ImportStore.deleteConfig(stores, "https://qist.wyfc.qzz.io/fty.json", vodMode = false)
        assertEquals("已删除该配置带进来的 5 个直播订阅，点播源没动", del2.message)
        assertTrue(stores.loadImportHistory().isEmpty())
    }

    @Test
    fun cmsDataListIsRejected() {
        val r = ImportStore.importJson(newStores(), """{"code":1,"list":[{"vod_id":1}]}""", "x")
        assertIs<ImportOutcome.Fail>(r)
        assertTrue(r.message.startsWith("这是采集接口返回的数据列表"))
    }

    @Test
    fun importByUrlWithMockHttp() = runTest {
        Http.clientOverride = mock { req ->
            when (req.url.toString()) {
                "https://qist.wyfc.qzz.io/fty.json" -> respond(fty, HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
                "https://hhzyapi.com/api.php/provide/vod/" -> respond("{\"code\":1,\"list\":[]}", HttpStatusCode.OK)
                "https://live.example.com/a.m3u" -> respond("#EXTM3U\n#EXTINF:-1,台1\nhttp://s/1.m3u8\n", HttpStatusCode.OK)
                "https://dead.example.com/x.json" -> respond("nope", HttpStatusCode.NotFound)
                else -> respond("<html>site</html>", HttpStatusCode.OK)
            }
        }
        val stores = newStores()
        val r = ImportStore.importSourceTextOnIo(stores, "https//qist.wyfc,qzz.io/fty.json")
        assertTrue(r.ok, r.message)
        assertEquals("https://qist.wyfc.qzz.io/jar/fan.txt;md5;95f26899d1e3329c032aff66d595eed2", stores.loadVodSources().first().jarUrl)
        val cms = ImportStore.importSourceTextOnIo(stores, "https://hhzyapi.com/api.php/provide/vod/")
        assertEquals("已加进点播源「hhzyapi」", cms.message)
        assertEquals("这个点播源已经有了", ImportStore.importSourceTextOnIo(stores, "https://hhzyapi.com/api.php/provide/vod/").message)
        val live = ImportStore.importSourceTextOnIo(stores, "https://live.example.com/a.m3u")
        assertIs<ImportOutcome.LiveOk>(live)
        assertEquals("已加直播订阅「live.example.com」，去直播页刷新就能看", live.message)
        assertEquals("链接打不开：服务器回了 HTTP 404", ImportStore.importSourceTextOnIo(stores, "https://dead.example.com/x.json").message)
        val site = ImportStore.importSourceTextOnIo(stores, "https://www.site.com/")
        assertEquals("已加进点播源「www.site.com」", site.message)
        assertEquals("website", stores.loadVodSources().last().kind)
        assertEquals("先粘贴点东西", ImportStore.importSourceTextOnIo(stores, "  ").message)
        assertTrue(ImportStore.importSourceTextOnIo(stores, "随便写写").message.contains("收到的是：“随便写写”"))
    }

    @Test
    fun pastedScriptAndBatch() = runTest {
        ImportStore.pastedScriptSaver = { "pasted:abcdef123456" }
        val stores = newStores()
        val r = ImportStore.importSourceTextOnIo(stores, "class S:\n def homeContent(self):\n  pass\n def playerContent(self):\n  pass\n")
        assertEquals("已加进点播源「爬虫源-abcdef」", r.message)
        assertEquals("spider", stores.loadVodSources()[0].kind)
        Http.clientOverride = mock { respond("{\"code\":1,\"list\":[]}", HttpStatusCode.OK) }
        val b = ImportStore.importSourceTextOnIo(stores, "非凡,https://a.com/api.php/provide/vod/\n量子 https://b.com/api.php/provide/vod/\n非凡2,https://a.com/api.php/provide/vod/")
        assertEquals("批量导入 3 条：成功 2，已有 1", b.message)
        assertEquals(listOf("爬虫源-abcdef", "非凡", "量子"), stores.loadVodSources().map { it.name })
    }
}
