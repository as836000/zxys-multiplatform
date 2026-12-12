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
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * 0.4.5：导入更宽容——链接归一化、按内容认类型（用户的 http://8.137.121.66:20241/ 台单）、换写法再试。
 */
class ImportSniffTest {
    @AfterTest
    fun tearDown() {
        Http.clientOverride = null
        PlatformProfile.flavor = Flavor.Android
        EpgStore.playlistTvgUrl = ""
    }

    private fun newStores() = Stores(("/t/" + randomId()).toPath(), FakeFileSystem())

    private fun mock(handler: suspend io.ktor.client.engine.mock.MockRequestHandleScope.(io.ktor.client.request.HttpRequestData) -> io.ktor.client.request.HttpResponseData) =
        HttpClient(MockEngine(handler)) { install(HttpTimeout) }

    /** 用户给的台单（原样的头 + 前三个台）。 */
    private val userM3u = "#EXTM3U x-tvg-url=\"http://8.137.121.66:20241/playback.xml\" catchup=\"append\" catchup-source=\"?playbackbegin=\${(b)yyyyMMddHHmmss}&playbackend=\${(e)yyyyMMddHHmmss}\"\n" +
        "#EXTINF:-1 tvg-id=\"CCTV1综合\" tvg-name=\"CCTV1综合\" tvg-logo=\"http://wapx.cmvideo.cn:8080/publish/poms/image/2201/057/821/202204010054_1626677671392_H32_1080.webp\" group-title=\"央视\",CCTV1综合\n" +
        "http://8.137.121.66:20241/608807420\n" +
        "#EXTINF:-1 tvg-id=\"CCTV2财经\" tvg-name=\"CCTV2财经\" tvg-logo=\"http://wapx.cmvideo.cn:8080/x.webp\" group-title=\"央视\",CCTV2财经\n" +
        "http://8.137.121.66:20241/631780532\n" +
        "#EXTINF:-1 tvg-id=\"湖南卫视\" tvg-name=\"湖南卫视\" group-title=\"卫视\",湖南卫视\n" +
        "http://8.137.121.66:20241/628008321\n"

    private val cmsJson = """{"code":1,"msg":"数据列表","page":1,"pagecount":3,"list":[{"vod_id":11,"vod_name":"片一"}],"class":[{"type_id":1,"type_name":"电影"}]}"""

    // ---------------- 链接归一化 ----------------

    @Test
    fun tidyUrlVariants() {
        val n = ImportStore::normalizeImportText
        assertEquals("http://8.137.121.66:20241/", n("http://8.137.121.66:20241/"))
        assertEquals("http://8.137.121.66:20241", n("http://8.137.121.66:20241"))
        assertEquals("http://8.137.121.66:20241", n("8.137.121.66:20241"))
        assertEquals("http://8.137.121.66:20241/", n("8.137.121.66:20241/"))
        assertEquals("http://8.137.121.66:20241/", n(" http://8.137.121.66:20241/ 。"))
        assertEquals("http://8.137.121.66:20241/", n("“http://8.137.121.66:20241/”"))
        assertEquals("http://8.137.121.66:20241/", n("<http://8.137.121.66:20241/>"))
        assertEquals("http://8.137.121.66:20241/", n("（http://8.137.121.66:20241/），"))
        assertEquals("http://8.137.121.66:20241/", n("http: // 8.137.121.66 :20241/"))
        assertEquals("http://8.137.121.66:20241/", n("ｈｔｔｐ：／／８．１３７．１２１．６６：２０２４１／"))
        assertEquals("http://a.com/b", n("http://a。com/b"))
        assertEquals("https://hhzyapi.com/api.php/provide/vod/", n("hhzyapi.com/api.php/provide/vod/"))
        assertEquals("https://a.com/x.json", n("链接：https://a.com/x.json；"))
        assertEquals("https://a.com/api.php/provide/vod/?ac=list", n("https://a.com/api.php/provide/vod/?ac=list"))
        // 不像链接的不动
        assertEquals("随便写点字", n("随便写点字"))
        assertEquals("{\"sites\":[]}", n("{\"sites\":[]}"))
        // 原有写法仍然成立（ImportStoreTest 同款）
        assertEquals("https://qist.wyfc.qzz.io/fty.json", n("https//qist.wyfc,qzz.io/fty.json"))
        assertEquals("https://a.com/x,y", n("\u200B链接：https:/a.com/x,y "))
    }

    @Test
    fun candidatesTryVariants() {
        assertEquals(
            listOf("http://8.137.121.66:20241/", "http://8.137.121.66:20241", "http://8.137.121.66:20241/api.php/provide/vod/"),
            ImportSniff.candidates("http://8.137.121.66:20241/")
        )
        assertEquals(
            listOf("http://8.137.121.66:20241", "http://8.137.121.66:20241/", "http://8.137.121.66:20241/api.php/provide/vod/"),
            ImportSniff.candidates("http://8.137.121.66:20241")
        )
        assertEquals(listOf("https://a.com/live.txt", "https://a.com/live.txt/"), ImportSniff.candidates("https://a.com/live.txt"))
        assertEquals(
            listOf("https://a.com/api.php", "https://a.com/api.php/provide/vod/", "https://a.com/api.php/"),
            ImportSniff.candidates("https://a.com/api.php")
        )
        assertEquals(
            listOf("https://a.com/api.php/provide/vod", "https://a.com/api.php/provide/vod/"),
            ImportSniff.candidates("https://a.com/api.php/provide/vod")
        )
        assertEquals(listOf("https://a.com/x?y=1"), ImportSniff.candidates("https://a.com/x?y=1"))
        assertEquals("http://a.com/x", ImportSniff.schemeSwapped("https://a.com/x"))
        assertEquals("https://a.com/x", ImportSniff.schemeSwapped("http://a.com/x"))
    }

    // ---------------- 按内容认 ----------------

    @Test
    fun sniffByContent() {
        assertEquals(ImportSniff.Kind.Playlist, ImportSniff.sniff(userM3u))
        assertEquals(ImportSniff.Kind.Playlist, ImportSniff.sniff("\uFEFF#EXTM3U\n#EXTINF:-1,A\nhttp://a/1"))
        assertEquals(ImportSniff.Kind.Playlist, ImportSniff.sniff("#EXTINF:-1,A\nhttp://a/1"))
        assertEquals(ImportSniff.Kind.Playlist, ImportSniff.sniff("央视,#genre#\nCCTV1,http://a/1\nCCTV2,http://a/2"))
        assertEquals(ImportSniff.Kind.Playlist, ImportSniff.sniff("CCTV1,http://a/1\nCCTV2,http://a/2#http://b/2\n"))
        assertEquals(ImportSniff.Kind.Json, ImportSniff.sniff("{\"sites\":[]}"))
        assertEquals(ImportSniff.Kind.CmsJson, ImportSniff.sniff(cmsJson))
        assertEquals(ImportSniff.Kind.CmsJson, ImportSniff.sniff("cb($cmsJson);"))
        assertEquals(ImportSniff.Kind.CmsXml, ImportSniff.sniff("<?xml version=\"1.0\"?><rss version=\"5.1\"><list page=\"1\"></list></rss>"))
        assertEquals(ImportSniff.Kind.Html, ImportSniff.sniff("<!DOCTYPE html><html><head></head></html>"))
        assertEquals(ImportSniff.Kind.PyScript, ImportSniff.sniff("class S:\n def homeContent(self):\n  pass\n def playerContent(self):\n  pass"))
        assertEquals(ImportSniff.Kind.Unknown, ImportSniff.sniff("hello, world\nsome text"))
        // 一行台加一堆说明文字：不算台单
        assertFalse(ImportSniff.isTxtPlaylist("说明,http://a/1\n第一段\n第二段\n第三段"))
    }

    @Test
    fun userPlaylistParsesAndUnwrapDoesNotCutAtBrace() {
        val ch = PlaylistParser.parse(userM3u, "S")
        assertEquals(listOf("CCTV1综合", "CCTV2财经", "湖南卫视"), ch.map { it.name })
        assertEquals("央视", ch[0].group)
        assertEquals("http://8.137.121.66:20241/608807420", ch[0].url)
        assertTrue(ch[0].logo.startsWith("http://wapx.cmvideo.cn:8080/"))
        // 以前 unwrap 截到头里的 {(b)yyyy…} 当 JSON
        assertEquals(userM3u.trim(), ConfigText.unwrap(userM3u))
        assertEquals("http://8.137.121.66:20241/playback.xml", ImportSniff.tvgUrlOf(userM3u))
        assertEquals("", ImportSniff.tvgUrlOf("#EXTINF:-1,A\nhttp://a/1"))
        assertEquals("http://e/1.xml", ImportSniff.tvgUrlOf("#EXTM3U url-tvg=\"http://e/1.xml,http://e/2.xml\"\n"))
        // 前面混了字符的配置照样截
        assertEquals("{\"sites\":[]}", ConfigText.unwrap("<pre>{\"sites\":[]}"))
    }

    // ---------------- 整条导入链 ----------------

    private fun serveUserPlaylist() {
        Http.clientOverride = mock { req ->
            val u = req.url.toString()
            if (u == "http://8.137.121.66:20241/" || u == "http://8.137.121.66:20241") {
                respond(userM3u, HttpStatusCode.OK, headersOf("Content-Type", "text/plain;charset=UTF-8"))
            } else respond("", HttpStatusCode.NotFound)
        }
    }

    @Test
    fun userPlaylistImportsOnEveryFlavorWithOrWithoutSlash() = runTest {
        for (f in Flavor.entries) for (input in listOf("http://8.137.121.66:20241/", "http://8.137.121.66:20241", "8.137.121.66:20241", " http://8.137.121.66:20241/ ")) {
            PlatformProfile.flavor = f
            serveUserPlaylist()
            val st = newStores()
            val r = ImportStore.importSourceText(st, input)
            assertIs<ImportOutcome.LiveOk>(r, "$f「$input」→ ${r.message}")
            assertEquals(1, st.loadLiveSubs().size, "$f $input")
            assertEquals(0, st.loadVodSources().size, "$f $input")
            assertTrue(st.loadLiveSubs()[0].url.startsWith("http://8.137.121.66:20241"))
        }
    }

    @Test
    fun trailingSlashVariantRescues404() = runTest {
        PlatformProfile.flavor = Flavor.Apple
        Http.clientOverride = mock { req ->
            if (req.url.toString() == "https://live.example.com/tv/") respond(userM3u, HttpStatusCode.OK)
            else respond("not found", HttpStatusCode.NotFound)
        }
        val st = newStores()
        val r = ImportStore.importSourceText(st, "https://live.example.com/tv")
        assertIs<ImportOutcome.LiveOk>(r, r.message)
        assertEquals("https://live.example.com/tv/", st.loadLiveSubs().single().url)
    }

    @Test
    fun bareCmsHostFindsDefaultApi() = runTest {
        for (f in Flavor.entries) {
            PlatformProfile.flavor = f
            Http.clientOverride = mock { req ->
                val u = req.url.toString()
                when {
                    u.startsWith("https://zy.example.com/api.php/provide/vod/") -> respond(cmsJson, HttpStatusCode.OK)
                    u == "https://zy.example.com/" || u == "https://zy.example.com" -> respond("<!DOCTYPE html><html><head></head><body>资源站</body></html>", HttpStatusCode.OK)
                    else -> respond("", HttpStatusCode.NotFound)
                }
            }
            val st = newStores()
            val r = ImportStore.importSourceText(st, "zy.example.com")
            assertTrue(r.ok, "$f → ${r.message}")
            assertEquals("https://zy.example.com/api.php/provide/vod/", st.loadVodSources().single().api, "$f")
        }
    }

    @Test
    fun apiPhpWithoutProvideIsCompleted() = runTest {
        PlatformProfile.flavor = Flavor.Windows
        Http.clientOverride = mock { req ->
            if (req.url.toString().startsWith("https://zy.example.com/api.php/provide/vod/")) respond(cmsJson, HttpStatusCode.OK)
            else respond("", HttpStatusCode.NotFound)
        }
        val st = newStores()
        val r = ImportStore.importSourceText(st, "https://zy.example.com/api.php")
        assertTrue(r.ok, r.message)
        assertEquals("https://zy.example.com/api.php/provide/vod/", st.loadVodSources().single().api)
    }

    @Test
    fun deadLinkStillReportsOriginalReason() = runTest {
        PlatformProfile.flavor = Flavor.Apple
        Http.clientOverride = mock { respond("", HttpStatusCode.NotFound) }
        val r = ImportStore.importSourceText(newStores(), "https://nothing.example.com/x.json")
        assertIs<ImportOutcome.Fail>(r)
        assertEquals("链接打不开：服务器回了 HTTP 404", r.message)
    }

    @Test
    fun pastedPlaylistTextExplains() = runTest {
        val r = ImportStore.importSourceText(newStores(), userM3u)
        assertIs<ImportOutcome.Fail>(r)
        assertTrue(r.message.contains("台单的链接"), r.message)
    }

    // ---------------- EPG / 转圈 ----------------

    @Test
    fun windowsUsesPlaylistTvgUrl() {
        EpgStore.playlistTvgUrl = "http://8.137.121.66:20241/playback.xml"
        PlatformProfile.flavor = Flavor.Windows
        assertEquals("http://8.137.121.66:20241/playback.xml", EpgStore.currentUrl())
        PlatformProfile.flavor = Flavor.Apple
        assertEquals("https://live.fanmingming.com/e.xml", EpgStore.currentUrl())
        PlatformProfile.flavor = Flavor.Android
        assertEquals("https://live.fanmingming.com/e.xml", EpgStore.currentUrl())
    }

    private class FakeTarget : WatchdogTarget {
        override var positionMs = 0L
        override val durationMs = 600_000L
        override val isBuffering = false
        override val isPlaying = true
        override val hasStarted = true
        override val userPaused = false
        override val lastActivityMs = 0L
        override val playCalledWallMs = 0L
        override fun displayedFrames(): Int = -1
        override fun nudge() {}
        override fun reopenAtCurrent(keepPosition: Boolean): Boolean = true
    }

    @Test
    fun stoppedWatchdogNeverLooksStalled() {
        val guard = PlaybackGuardState()
        val t = FakeTarget()
        val wd = VodWatchdog(t, guard)
        // 点播时留下的进度基线（全局单例的情形）
        guard.onStart(1_000L)
        guard.tick(1_500L, 5_000L, 600_000L, true, false, false, false, -1)
        assertTrue(guard.looksStalled(60_000L))
        // 看门狗没在跑（直播）：不判卡
        assertFalse(wd.looksStalled(60_000L))
    }
}
