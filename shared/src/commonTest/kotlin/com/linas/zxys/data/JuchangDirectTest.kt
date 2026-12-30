package com.linas.zxys.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 剧场TV直连纯函数：搜索卡片/详情 catalog/播放页取流解析（样本按 2026-12-30 实探结构）。 */
class JuchangDirectTest {

    @Test
    fun searchCards() {
        val html = """
            <li><a class="vod-mini-item" href="/v/2914533-v.html" title="紫色大丽花">
              <div class="ewave-img-wrapper lazyload" data-original="https://m.ykimg.com/abc"></div>
              <h3><span class="vod-mini-name text-row-2">紫色大丽花</span></h3>
              <p class="vod-mini-class">高清</p></a></li>
            <li><a class="vod-mini-item" href="/v/123-2026.html" title="某成人伦理片">
              <div data-original="https://img.example.com/x.jpg"></div></a></li>
            <li><a class="vod-mini-item" href="/v/2914533-v.html" title="紫色大丽花">重复</a></li>
        """.trimIndent()
        val r = JuchangDirect.parseSearch(html)
        assertEquals(1, r.size)
        assertEquals("2914533", r[0].id)
        assertEquals("紫色大丽花", r[0].name)
        assertEquals("https://m.ykimg.com/abc", r[0].pic)
        assertEquals(JuchangDirect.SOURCE.id, r[0].sourceId)
    }

    @Test
    fun searchChallengePageEmpty() {
        assertTrue(JuchangDirect.parseSearch("<title>Just a moment...</title>cf-challenge").isEmpty())
    }

    @Test
    fun detailCatalogLines() {
        val html = """
            <html><head>
            <meta property="og:title" content="观看《紫色大丽花》2026年中国电视剧免费资源 - 剧场tv"/>
            <meta property="og:image" content="https://m.ykimg.com/abc"/>
            <meta property="og:description" content="简介兜底"/>
            </head><body>
            <h1>紫色大丽花（2026）</h1>
            <div>导演 陈小明, 章攀 状态 高清 地区 中国 上映时间 2026</div>
            <div class="vod-desc-text"><p>女总裁的故事。</p></div>
            <script type="application/json" data-detail-play-catalog>{"vod_id":2914533,"lines":[
              {"line_id":111,"source_vod_id":2914533,"source_label":"1080P-官方S","play_from":"1080P-官方S","episodes":[
                {"url_id":1001,"episode_no":1,"episode_name":"第1集"},{"url_id":1002,"episode_no":2,"episode_name":"第2集"}]},
              {"line_id":222,"source_label":"高清线路1","play_from":"非凡资源","episodes":[
                {"url_id":2001,"episode_no":1,"episode_name":"第01集"}]}
            ]}</script>
            </body></html>
        """.trimIndent()
        val d = JuchangDirect.parseDetail("2914533", html)
        assertEquals("紫色大丽花", d?.name)
        assertEquals("2026", d?.year)
        assertEquals(2, d?.lines?.size)
        assertEquals("1080P-官方S", d?.lines?.get(0)?.name)
        // 集链接带取流接口要的 line_id/url_id
        assertEquals(
            "https://www.juchangtv.cc/p/2914533-1-2.html?line_id=111&url_id=1002&source_vod_id=2914533",
            d?.lines?.get(0)?.episodes?.get(1)?.url
        )
        assertEquals(
            "https://www.juchangtv.cc/p/2914533-2-1.html?line_id=222&url_id=2001",
            d?.lines?.get(1)?.episodes?.get(0)?.url
        )
    }

    @Test
    fun playIdsAndCatalogFallback() {
        val ids = JuchangDirect.parsePlayIds(
            "https://www.juchangtv.cc/p/2914533-1-2.html?line_id=111&url_id=1002&source_vod_id=2914533"
        )
        assertEquals(listOf(2914533L, 1L, 2L, 111L, 1002L, 2914533L), ids?.toList())
        // 旧记录没带 id：线序集序还在，catalog 补
        val old = JuchangDirect.parsePlayIds("https://www.juchangtv.cc/p/2914533-2-1.html")
        assertEquals(listOf(2914533L, 2L, 1L, 0L, 0L, 0L), old?.toList())
        val html = """<script data-detail-play-catalog>{"lines":[
          {"line_id":111,"episodes":[{"url_id":1001,"episode_no":1}]},
          {"line_id":222,"source_vod_id":9,"episodes":[{"url_id":2001,"episode_no":1}]}
        ]}</script>"""
        assertEquals(listOf(222L, 2001L, 9L), JuchangDirect.catalogIds(html, 2, 1)?.toList())
        assertNull(JuchangDirect.catalogIds(html, 3, 1))
        assertNull(JuchangDirect.parsePlayIds("https://www.juchangtv.cc/v/2914533-v.html"))
    }

    @Test
    fun detailFallbackEpisodeLinks() {
        val html = """
            <h1>某电影（2025）</h1>
            <li data-target="#ewave-playlist-panel-1" data-label="高清线路1" data-play-from="x"></li>
            <a class="play-btn" href="/p/999-1-1.html">立即播放</a>
            <a href="/p/999-1-1.html" title="某电影 正片">正片</a>
        """.trimIndent()
        val lines = JuchangDirect.parseLines("999", html)
        assertEquals(1, lines.size)
        assertEquals("高清线路1", lines[0].name)
        assertEquals(1, lines[0].episodes.size)
        assertEquals("正片", lines[0].episodes[0].name)
    }

    @Test
    fun extractMediaPlayerConfig() {
        // 明文
        assertEquals(
            "https://cdn.example.com/a/index.m3u8",
            JuchangDirect.extractMedia(
                """<script>var player_aaaa={"url":"https:\/\/cdn.example.com\/a\/index.m3u8","encrypt":0}</script>"""
            )
        )
        // 百分号编码（encrypt=1）
        assertEquals(
            "https://cdn.example.com/a/index.m3u8",
            JuchangDirect.decodePlayerUrl("https%3A%2F%2Fcdn.example.com%2Fa%2Findex.m3u8")
        )
        // base64（encrypt=2）：https://cdn.example.com/a/index.m3u8
        assertEquals(
            "https://cdn.example.com/a/index.m3u8",
            JuchangDirect.decodePlayerUrl("aHR0cHM6Ly9jZG4uZXhhbXBsZS5jb20vYS9pbmRleC5tM3U4")
        )
        // 页面明写直链
        assertEquals(
            "https://cdn.example.com/b.mp4",
            JuchangDirect.extractMedia("""<video src="https://cdn.example.com/b.mp4"></video>""")
        )
        assertNull(JuchangDirect.extractMedia("<title>Just a moment...</title>"))
        assertNull(JuchangDirect.decodePlayerUrl("not-a-url"))
    }
}
