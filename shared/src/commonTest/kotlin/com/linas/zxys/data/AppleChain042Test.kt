package com.linas.zxys.data

import com.linas.zxys.platform.SpiderEngine
import com.linas.zxys.ui.settings.configDisplay
import com.linas.zxys.ui.settings.currentConfigOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 0.4.2：iOS（苹果风格）点播「首页 → 分类 → 海报点进聚合搜索 → 详情 → 选集」整条链（MockEngine 模拟采集站），
 * 零点播源时的提示（只导了 fty.json 这类全爬虫配置），以及 fix16 式导入行的「当前配置」。
 */
class AppleChain042Test {
    private val fty: String by lazy {
        platformFileSystem().read("$TEST_RES_DIR/fty.json".toPath()) { readUtf8() }
    }

    private fun newStores() = Stores(("/t/" + randomId()).toPath(), FakeFileSystem())

    @AfterTest
    fun tearDown() {
        Http.clientOverride = null
        PlatformProfile.flavor = Flavor.Android
    }

    /** 非安卓端：没有爬虫引擎。 */
    private object NoSpider : SpiderEngine {
        override val supportsJar = false
        override val supportsPy = false
        override fun canRun(source: VodSource) = false
        override val unavailableReason = "仅安卓可用"
        private fun <T> no(): Result<T> = Result.failure(IllegalStateException("no"))
        override suspend fun home(source: VodSource) = no<List<Pair<String, String>>>()
        override suspend fun browse(source: VodSource, tid: String, pg: Int) = no<Pair<List<VodItem>, Int>>()
        override suspend fun search(source: VodSource, wd: String) = no<List<VodItem>>()
        override suspend fun detail(source: VodSource, vodId: String) = no<VodDetail>()
        override suspend fun resolvePlay(source: VodSource, flag: String, playId: String) = no<Pair<String, Map<String, String>>>()
    }

    private val API = "https://cj.lziapi.com/api.php/provide/vod/"
    private val seen = mutableListOf<String>()

    private fun cmsMock() = HttpClient(MockEngine { req ->
        val u = req.url
        seen += u.toString()
        val ac = u.parameters["ac"] ?: ""
        val body = when {
            ac == "list" -> """{"code":1,"page":1,"pagecount":1,"list":[],"class":[{"type_id":1,"type_name":"电影"},{"type_id":2,"type_name":"连续剧"}]}"""
            ac == "videolist" && u.parameters["wd"] != null -> {
                val wd = u.parameters["wd"]!!
                if (wd == "斗罗大陆") """{"code":1,"page":1,"pagecount":1,"list":[{"vod_id":101,"vod_name":"斗罗大陆","vod_pic":"http://p/101.jpg","type_name":"国产动漫"},{"vod_id":102,"vod_name":"斗罗大陆2绝世唐门","type_name":"国产动漫"}]}"""
                else """{"code":1,"page":1,"pagecount":0,"list":[]}"""
            }
            ac == "videolist" && u.parameters["t"] == "2" -> """{"code":1,"page":1,"pagecount":5,"list":[{"vod_id":201,"vod_name":"繁花","vod_pic":"http://p/201.jpg","type_name":"国产剧"}]}"""
            ac == "videolist" -> """{"code":1,"page":1,"pagecount":5,"list":[{"vod_id":101,"vod_name":"斗罗大陆","vod_pic":"http://p/101.jpg","type_name":"国产动漫"},{"vod_id":201,"vod_name":"繁花","type_name":"国产剧"}],"class":[{"type_id":1,"type_name":"电影"}]}"""
            ac == "detail" -> """{"code":1,"list":[{"vod_id":101,"vod_name":"斗罗大陆","vod_pic":"http://p/101.jpg","vod_play_from":"lzm3u8$$${'$'}liangzi","vod_play_url":"第01集${'$'}https://v.lzcdn.com/20240101/1/index.m3u8#第02集${'$'}https://v.lzcdn.com/20240101/2/index.m3u8$$${'$'}第01集${'$'}https://v.lz.com/share/abc$$${'$'}第02集${'$'}https://v.lz.com/share/def"}]}"""
            else -> """{"code":0}"""
        }
        respond(body, HttpStatusCode.OK, headersOf("Content-Type", "application/json; charset=utf-8"))
    }) { install(HttpTimeout) }

    @Test
    fun appleHomeBrowseSearchDetailEpisodeChain() = runTest {
        PlatformProfile.flavor = Flavor.Apple
        Http.clientOverride = cmsMock()
        val stores = newStores()
        val r = ImportStore.importSourceText(stores, API)
        assertTrue(r.ok, r.message)
        val repo = VodRepository(stores, NoSpider)

        // 首页 / 影视页：本端能浏览的源
        val srcs = repo.browsableSources()
        assertEquals(1, srcs.size)
        val src = srcs.single()
        assertTrue(repo.isRunnable(src))
        assertEquals("api", src.kind)

        // 分类（ac=list 的 class）
        val types = repo.types(src)
        assertEquals(listOf("1" to "电影", "2" to "连续剧"), types)
        // 首页热门（全部第 1 页）
        val home = repo.browse(src, "", 1).getOrThrow()
        assertEquals(listOf("斗罗大陆", "繁花"), home.map { it.name })
        assertTrue(home.all { it.sourceId == src.id })
        // 点分类
        val cat = repo.browse(src, "2", 1).getOrThrow()
        assertEquals("繁花", cat.single().name)
        assertTrue(seen.any { it.contains("t=2") }, seen.joinToString())

        // 点海报 → 聚合搜索片名（中文 wd 要按 UTF-8 编码，服务器解出来要等于原片名）
        val poster = home.first()
        val targets = SearchFilter.searchTargets(stores.loadVodSources().forThisPlatform().filter { it.enabled }, stores.loadAggSearch(), stores.loadLastVod().first)
            .filter { repo.isRunnable(it) }
        assertEquals(1, targets.size)
        var agg: List<AggResult> = emptyList()
        var errs: List<String> = emptyList()
        // searchAll 里每源 withTimeoutOrNull(15 秒)：runTest 的虚拟时钟会直接跳到超时，切到真调度器跑
        withContext(Dispatchers.Default) { repo.searchAll(poster.name, targets) { a, e -> agg = a; errs = e } }
        assertTrue(errs.isEmpty(), errs.joinToString())
        assertTrue(seen.any { it.contains("wd=%E6%96%97%E7%BD%97%E5%A4%A7%E9%99%86") }, seen.joinToString())
        val exact = SearchFilter.exactMatches(agg, poster.name)
        assertTrue(exact.isNotEmpty(), "精准结果为空：$agg")
        val (_, hit) = exact.first()
        val hitSrc = SearchFilter.findSourceFor(hit, stores.loadVodSources().forThisPlatform())
        assertNotNull(hitSrc)

        // 详情：2026-12-27 起四端线路原样不打乱、苹果不再滤网页线（VodClient.arrangeLines，平台线直拿已通）；
        // 0.4.32 测试跟上现行行为：两条线按接口顺序，第一条是直链线
        val d = repo.detail(hitSrc, hit.id).getOrThrow()
        assertEquals(listOf("lzm3u8", "liangzi"), d.lines.map { it.name })
        val ep = d.lines.first().episodes
        assertEquals(listOf("第01集", "第02集"), ep.map { it.name })
        assertTrue(ep.first().url.endsWith(".m3u8"))
        // CMS 源选集直接就是地址
        assertEquals(ep.first().url, repo.resolvePlay(hitSrc, d.lines.first().name, ep.first().url).getOrThrow().first)
    }

    @Test
    fun parentCategoriesWithChildrenHiddenOffAndroid() {
        val json = """{"code":1,"list":[],"class":[{"type_id":1,"type_pid":0,"type_name":"电影片"},{"type_id":2,"type_pid":0,"type_name":"连续剧"},{"type_id":6,"type_pid":1,"type_name":"动作片"},{"type_id":13,"type_pid":2,"type_name":"国产剧"},{"type_id":36,"type_pid":0,"type_name":"体育"},{"type_id":46,"type_pid":0,"type_name":"短剧"},{"type_id":37,"type_pid":36,"type_name":"足球"}]}"""
        PlatformProfile.flavor = Flavor.Apple
        assertEquals(listOf("动作片", "国产剧", "短剧", "足球"), VodClient.parseTypes(json).map { it.second })
        PlatformProfile.flavor = Flavor.Windows
        assertEquals(listOf("6", "13", "46", "37"), VodClient.parseTypes(json).map { it.first })
        // 安卓照 fix16：全列
        PlatformProfile.flavor = Flavor.Android
        assertEquals(7, VodClient.parseTypes(json).size)
        // 没有 type_pid 的站：全列
        PlatformProfile.flavor = Flavor.Apple
        assertEquals(2, VodClient.parseTypes("""{"class":[{"type_id":1,"type_name":"电影"},{"type_id":2,"type_name":"剧集"}]}""").size)
    }

    @Test
    fun ftyOnlyOnAppleGivesClearHintInsteadOfNoResults() {
        PlatformProfile.flavor = Flavor.Apple
        val stores = newStores()
        val r = ImportStore.importJson(stores, fty, "https://qist.wyfc.qzz.io/fty.json", baseUrl = "https://qist.wyfc.qzz.io/fty.json")
        assertTrue(r.ok, r.message)
        assertEquals(50, ImportStore.engineSkippedCount(stores))
        val repo = VodRepository(stores, NoSpider)
        assertTrue(repo.browsableSources().isEmpty())
        val hint = noVodSourceHint(stores.loadVodSources(), stores.loadImportHistory().isNotEmpty(), ImportStore.engineSkippedCount(stores))
        // 0.4.4：不再提爬虫源 / 采集接口，按普通「还没有点播源」说
        assertFalse(hint.contains("爬虫"), hint)
        assertFalse(hint.contains("采集接口"), hint)
        assertTrue(hint.contains("还没有点播源"), hint)
    }

    @Test
    fun hintWordingPerSide() {
        PlatformProfile.flavor = Flavor.Windows
        assertFalse(noVodSourceHint(emptyList(), true, 3).contains("电脑端"))
        assertFalse(noVodSourceHint(listOf(VodSource(id = "j", name = "J", api = "csp_X", kind = "jar")), true, 3).contains("爬虫"))
        assertTrue(noVodSourceHint(emptyList(), true, 0).contains("还没有点播源"))
        assertTrue(noVodSourceHint(emptyList(), false, 0).contains("还没有点播源"))
        val off = VodSource(id = "a", name = "A", api = API, kind = "api", enabled = false)
        assertTrue(noVodSourceHint(listOf(off), true, 0).contains("停用"))
        // 安卓照旧
        PlatformProfile.flavor = Flavor.Android
        assertFalse(noVodSourceHint(emptyList(), true, 50).contains("爬虫"))
        assertTrue(noVodSourceHint(emptyList(), true, 0).contains("只有直播订阅"))
    }

    @Test
    fun okImportRowCurrentConfigPerSide() {
        PlatformProfile.flavor = Flavor.Apple
        val stores = newStores()
        // 先导直播（fty：只有直播订阅进来），再导一个点播采集接口（粘贴 JSON）
        ImportStore.importJson(stores, fty, "https://qist.wyfc.qzz.io/fty.json", baseUrl = "https://qist.wyfc.qzz.io/fty.json")
        val cfg = """{"sites":[{"key":"lz","name":"量子","type":1,"api":"$API"}]}"""
        assertTrue(ImportStore.importJson(stores, cfg, cfg).ok)
        assertEquals(cfg, currentConfigOf(stores, live = false))
        assertEquals("https://qist.wyfc.qzz.io/fty.json", currentConfigOf(stores, live = true))
        assertEquals("https://qist.wyfc.qzz.io/fty.json", configDisplay("https://qist.wyfc.qzz.io/fty.json"))
        assertTrue(configDisplay(cfg).startsWith("粘贴的配置（"))
        assertEquals("", currentConfigOf(newStores(), live = false))
    }
}
