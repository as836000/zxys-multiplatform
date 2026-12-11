package com.linas.zxys.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** CMS json/xml 解析。期望值按旧版 android data/VodClient.kt 的真实行为。 */
class CmsParseTest {

    /** 安卓（fix16）拼法。0.4.3：显式钉住 Flavor.Android——iOS 测试默认 flavor 是 Apple，原来隐含假设跑在 JVM/安卓上。 */
    @Test
    fun buildApiUrl() = withFlavor(Flavor.Android) {
        assertEquals("https://a.com/api.php/provide/vod/?ac=list", VodClient.buildApiUrl("https://a.com", mapOf("ac" to "list")))
        assertEquals("https://a.com/api.php/provide/vod?ac=detail&ids=1", VodClient.buildApiUrl("https://a.com/api.php/provide/vod/", mapOf("ac" to "detail", "ids" to "1")))
        assertEquals("https://a.com/xml.php?ac=videolist&pg=2", VodClient.buildApiUrl("https://a.com/xml.php", linkedMapOf("ac" to "videolist", "pg" to "2")))
        // 旧版真实行为：带 query 的 .php 地址不以 .php 结尾，会被补上 api.php 路径（照旧）
        assertEquals("https://a.com/x.php?k=1/api.php/provide/vod/&ac=list", VodClient.buildApiUrl("https://a.com/x.php?k=1", mapOf("ac" to "list")))
    }

    /** 苹果 / Windows（旧 iOS VodDirect / WPF BuildUrl）拼法。 */
    @Test
    fun buildApiUrlApple() = withFlavor(Flavor.Apple) {
        assertEquals("https://a.com/api.php/provide/vod/?ac=list", VodClient.buildApiUrl("https://a.com", mapOf("ac" to "list")))
        assertEquals("https://a.com/api.php/provide/vod/?ac=detail&ids=1", VodClient.buildApiUrl("https://a.com/api.php/provide/vod/", mapOf("ac" to "detail", "ids" to "1")))
        assertEquals("https://a.com/xml.php?ac=videolist&pg=2", VodClient.buildApiUrl("https://a.com/xml.php", linkedMapOf("ac" to "videolist", "pg" to "2")))
        assertEquals("https://a.com/x.php?k=1&ac=list", VodClient.buildApiUrl("https://a.com/x.php?k=1", mapOf("ac" to "list")))
        assertEquals("https://a.com/api/vod/?ac=list", VodClient.buildApiUrl("https://a.com/api/vod", mapOf("ac" to "list")))
    }

    private fun withFlavor(f: Flavor, block: () -> Unit) {
        val old = PlatformProfile.flavor
        PlatformProfile.flavor = f
        try { block() } finally { PlatformProfile.flavor = old }
    }

    @Test
    fun urlEncodeMatchesJavaUrlEncoder() {
        assertEquals("%E5%93%AA%E5%90%92+2", urlEncode("哪吒 2"))
        assertEquals("a-b_c.d*e%2Ff", urlEncode("a-b_c.d*e/f"))
    }

    @Test
    fun parseListFiltersBlockedTypes() {
        val json = """{"code":1,"list":[
            {"vod_id":1,"vod_name":"哪吒","vod_pic":"p","vod_remarks":"HD","vod_year":"2019","type_name":"动画片"},
            {"vod_id":2,"vod_name":"x","type_name":"伦理片"},
            {"vod_id":3,"vod_name":"理论课","type_name":"纪录片"},
            "bad"
        ]}"""
        val r = VodClient.parseList(json, "源A", "sid").getOrThrow()
        assertEquals(listOf("1", "3"), r.map { it.id })
        assertEquals(VodItem("1", "哪吒", "p", "HD", "2019", "源A", "动画片", "sid"), r[0])
        assertTrue(VodClient.parseList("{\"list\":[]}", "a").getOrThrow().isEmpty())
        assertTrue(VodClient.parseList("{}", "a").getOrThrow().isEmpty())
        assertEquals(FetchError.Parse, (VodClient.parseList("<html>", "a").exceptionOrNull() as FetchException).error)
        assertEquals(FetchError.Empty, (VodClient.parseList("  ", "a").exceptionOrNull() as FetchException).error)
    }

    @Test
    fun parseEpisodes() {
        assertEquals(listOf(Episode("第1集", "u1"), Episode("第2集", "u2")), VodClient.parseEpisodes("第1集\$u1#第2集\$u2"))
        assertEquals(listOf(Episode("正片", "https://a/x.m3u8")), VodClient.parseEpisodes("https://a/x.m3u8"))
        assertEquals(listOf(Episode("第1集", "https://a/1.m3u8"), Episode("第2集", "https://a/2.m3u8")), VodClient.parseEpisodes("https://a/1.m3u8#https://a/2.m3u8"))
        // 名字空补默认名（按已收集数 + 总段数）；地址空的扔掉；不像地址的整串扔掉
        assertEquals(listOf(Episode("第1集", "u1"), Episode("B", "u3")), VodClient.parseEpisodes("\$u1#A\$#B\$u3#垃圾"))
    }

    @Test
    fun parseDetailJsonSplitsLines() {
        val sep = "\$\$\$"
        val o = "{\"vod_id\":\"9\",\"vod_name\":\"N\",\"vod_play_from\":\"lineA${sep}lineB${sep} \",\"vod_play_url\":\"1\$a#2\$b${sep}正片\$c${sep}x\$y\",\"vod_content\":\"<p>好&amp;看&nbsp;</p>\"}"
        val d = VodClient.parseDetailJson(o).getOrThrow()
        assertEquals("9", d.id)
        assertEquals(listOf("lineA", "lineB"), d.lines.map { it.name })
        assertEquals(2, d.lines[0].episodes.size)
        assertEquals("好&看", d.content)
        // CMS 详情外层 list
        val d2 = VodClient.parseDetailListJson("""{"list":[$o]}""").getOrThrow()
        assertEquals(d, d2)
        assertEquals(FetchError.Empty, (VodClient.parseDetailListJson("""{"list":[]}""").exceptionOrNull() as FetchException).error)
    }

    @Test
    fun parseXmlBrowseAndDetail() {
        val xml = """<?xml version="1.0" encoding="utf-8"?>
            <rss version="5.1"><list page="1" pagecount="3" pagesize="20" recordcount="60">
            <video><last>2026</last><id>101</id><tid>1</tid><name><![CDATA[哪吒]]></name><type>动画</type>
            <pic>https://p/1.jpg</pic><note><![CDATA[HD]]></note><year>2019</year>
            <dl><dd flag="ckm3u8"><![CDATA[第1集${'$'}https://a/1.m3u8#第2集${'$'}https://a/2.m3u8]]></dd><dd flag=""><![CDATA[正片${'$'}https://b/1.mp4]]></dd></dl>
            <des><![CDATA[<p>简介&amp;</p>]]></des></video>
            <video><id>102</id><name>B&amp;C</name></video>
            </list></rss>"""
        val items = VodClient.parseXmlBrowse(xml, "X", 1).getOrThrow()
        assertEquals(listOf("101", "102"), items.map { it.id })
        assertEquals("B&C", items[1].name)
        assertEquals("HD", items[0].remarks)
        // 超过 pagecount 回空列表
        assertTrue(VodClient.parseXmlBrowse(xml, "X", 4).getOrThrow().isEmpty())
        val d = VodClient.parseXmlDetail(xml).getOrThrow()
        assertEquals("哪吒", d.name)
        assertEquals(listOf("ckm3u8", "线路2"), d.lines.map { it.name })
        assertEquals("简介&", d.content)
        // 结构坏 → Parse
        assertEquals(FetchError.Parse, (VodClient.parseXmlBrowse("<rss><list>", "X", 1).exceptionOrNull() as FetchException).error)
    }

    @Test
    fun parseTypes() {
        val t = VodClient.parseTypes("""{"class":[{"type_id":1,"type_name":"电影"},{"type_id":2,"type_name":"伦理"},{"type_id":"","type_name":"空"}]}""")
        assertEquals(listOf("1" to "电影"), t)
    }

    @Test
    fun suggestParse() {
        val r = VodClient.parseSuggest("""{"data":[{"name":"斗破苍穹"},{"name":"斗破苍穹 "},{"name":""},{"x":1}]}""", "DP", nowMs())
        assertTrue(r.ok)
        assertEquals(listOf("斗破苍穹"), r.titles)
        assertEquals("接口没回建议数据", VodClient.parseSuggest("{}", "DP", nowMs()).reason)
    }

    @Test
    fun playlistParser() {
        val m3u = """#EXTM3U
            #EXTINF:-1 tvg-name="CCTV1" tvg-logo="http://l/1.png" group-title="央视" http-user-agent="AptvPlayer-UA" catchup-source="?x=1" catchup-days="7",CCTV-1 综合
            http://s/1.m3u8
            #EXTINF:-1 group-title="卫视" tvg-name="湖南卫视"
            http://s/2.m3u8
            #EXTINF:-1,坏台
            notaurl
        """.trimIndent()
        val ch = PlaylistParser.parse(m3u, "订阅A")
        assertEquals(2, ch.size)
        assertEquals(LiveChannel("CCTV-1 综合", "http://s/1.m3u8", "央视", "订阅A", "http://l/1.png", "?x=1", 7, "AptvPlayer-UA", ""), ch[0])
        assertEquals("湖南卫视", ch[1].name) // 没逗号 → tvg-name 回退
        val txt = "央视,#genre#\nCCTV1,http://a/1\n#genre#卫视\n湖南,rtmp://b/2\n乱写一行"
        val t = PlaylistParser.parse(txt, "T")
        assertEquals(listOf("央视", "卫视"), t.map { it.group })
        val merged = PlaylistParser.mergeForSource(
            listOf(LiveChannel("A", "u1", source = "S1"), LiveChannel("A", "u2", source = "S2"), LiveChannel("B", "u3", source = "S2")), "S2"
        )
        assertEquals(listOf("A", "B"), merged.map { it.name })
        assertEquals(listOf("u2", "u1"), merged[0].lines.map { it.url })
    }

    @Test
    fun decodeTextFallsBackToGbk() {
        assertEquals("中文", decodeText("中文".encodeToByteArray()))
        val gbk = byteArrayOf(0xD6.toByte(), 0xD0.toByte(), 0xCE.toByte(), 0xC4.toByte())
        if (decodeWithCharset(gbk, "GBK") != null) assertEquals("中文", decodeText(gbk))
    }

    @Test
    fun epgTimeAndParse() {
        assertEquals(EpgStore.parseTime("20261210120000 +0800"), EpgStore.parseTime("20261210120000"))
        assertEquals(EpgStore.parseTime("20261210040000 +0000"), EpgStore.parseTime("20261210120000 +0800"))
        assertEquals(0L, EpgStore.parseTime("abc"))
        val xml = """<tv><channel id="c1"><display-name>CCTV-1 高清</display-name><display-name>CCTV1综合</display-name></channel>
            <programme channel="c1" start="20261210120000 +0800" stop="20261210130000 +0800"><title>新闻</title><title lang="en">News</title></programme>
            <programme channel="c1" start="20261210110000 +0800" stop="20261210120000 +0800"><title>早间</title></programme>
            <programme channel="c1" start="20261210130000 +0800"><title>没结束时间</title></programme></tv>"""
        val m = EpgStore.parse(xml)
        val p = EpgStore.progsFor(m, "cctv1")
        assertEquals(listOf("早间", "新闻"), p.map { it.title })
        assertEquals(p, EpgStore.progsFor(m, "CCTV1综合"))
        val (now, next) = EpgStore.nowAndNext(p, p[0].startMs + 1)
        assertEquals("早间", now?.title)
        assertEquals("新闻", next?.title)
    }

    @Test
    fun urlResolve() {
        assertEquals("https://h.com/a/py/x.py", UrlUtil.resolve("https://h.com/a/fty.json", "./py/x.py"))
        assertEquals("https://h.com/jar/fan.txt", UrlUtil.resolve("https://h.com/a/b/fty.json", "../../jar/fan.txt"))
        assertEquals("https://h.com/x", UrlUtil.resolve("https://h.com/a/b", "/x"))
        assertEquals("http://o.com/y", UrlUtil.resolve("https://h.com/a/b", "http://o.com/y"))
        assertEquals("https://cdn.com/z", UrlUtil.resolve("https://h.com/a/b", "//cdn.com/z"))
        assertEquals("qist.wyfc.qzz.io", UrlUtil.hostOrNull("https://qist.wyfc.qzz.io/fty.json"))
    }
}
