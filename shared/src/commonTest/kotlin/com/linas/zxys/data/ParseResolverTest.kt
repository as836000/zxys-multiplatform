package com.linas.zxys.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 解析线路剪死线 + 静态解析队列的纯函数部分（2026-12-23）。 */
class ParseResolverTest {

    @Test
    fun defaultsOnly789WithAcfunFlag() {
        assertEquals(1, ParseResolver.DEFAULTS.size)
        assertEquals("https://jx.789jiexi.com/?url=", ParseResolver.DEFAULTS[0].url)
        assertTrue("acfun" in ParseResolver.DEFAULTS[0].flags)
        assertTrue("qiyi" in ParseResolver.DEFAULTS[0].flags)
    }

    @Test
    fun stripZxysTailOnlyThatParam() {
        assertEquals(
            "https://www.iqiyi.com/v_abc.html",
            ParseResolver.stripZxysTail("https://www.iqiyi.com/v_abc.html?zxys=.mp4")
        )
        assertEquals(
            "https://www.iqiyi.com/v_abc.html?a=1",
            ParseResolver.stripZxysTail("https://www.iqiyi.com/v_abc.html?a=1&zxys=.mp4")
        )
        assertEquals(
            "https://www.iqiyi.com/v_abc.html?a=1",
            ParseResolver.stripZxysTail("https://www.iqiyi.com/v_abc.html?zxys=.mp4&a=1")
        )
        assertEquals(
            "https://www.acfun.cn/v/ac123?a=1&b=2",
            ParseResolver.stripZxysTail("https://www.acfun.cn/v/ac123?a=1&zxys=.mp4&b=2")
        )
        // 其他 query 不动
        assertEquals(
            "https://v.qq.com/x/cover/1.html?zxys=.m3u8",
            ParseResolver.stripZxysTail("https://v.qq.com/x/cover/1.html?zxys=.m3u8")
        )
    }

    @Test
    fun iframeAndArtConfigExtraction() {
        val jx = """<iframe id="WANG" src="https://api-api.example.net/jiexi.php?url=https://www.iqiyi.com/v_1.html" width="100%"></iframe>"""
        assertEquals(
            listOf("https://api-api.example.net/jiexi.php?url=https://www.iqiyi.com/v_1.html"),
            ParseResolver.iframeSrcs(jx)
        )
        val page = """var config = {"url":"https://www.iqiyi.com/v_1.html","time":"1798027764","key":"71eabb53cf7ca78847fe7297b4456080","vkey":"x"};"""
        assertEquals(
            Triple("https://www.iqiyi.com/v_1.html", "1798027764", "71eabb53cf7ca78847fe7297b4456080"),
            ParseResolver.artConfig(page)
        )
        // 普通页面没有三件套不误认
        assertNull(ParseResolver.artConfig("""{"url":"https://example.com/a.html"}"""))
    }

    @Test
    fun decryptArtUrlTemplateAes() {
        // openssl aes-128-cbc 加密的样本（模板密钥/IV）
        assertEquals(
            "https://cdn.example.com/v/index.m3u8",
            ParseResolver.decryptArtUrl("n9Ufp5MKH09Xxmp6AYk2909P4W94XpcqOJJF8S0+EZcE0t9LXBkFsgbiffXGAaRU")
        )
        assertNull(ParseResolver.decryptArtUrl("not-base64!!"))
    }

    @Test
    fun resolveRelativeForms() {
        val base = "https://api-api.example.net/jiexi.php?url=https://www.iqiyi.com/v_1.html"
        assertEquals("https://api-api.example.net/api.php", ParseResolver.resolveRelative(base, "api.php"))
        assertEquals("https://api-api.example.net/x/y.php", ParseResolver.resolveRelative(base, "/x/y.php"))
        assertEquals("https://cdn.example.com/a.html", ParseResolver.resolveRelative(base, "//cdn.example.com/a.html"))
        assertEquals("https://other.example.com/a.html", ParseResolver.resolveRelative(base, "https://other.example.com/a.html"))
    }

    @Test
    fun mediaFromHtmlUnescapes() {
        val html = """{"url":"https:\/\/cdn.example.com\/v\/index.m3u8?token=1"}"""
        assertEquals("https://cdn.example.com/v/index.m3u8?token=1", ParseResolver.mediaFromHtml(html))
        assertNull(ParseResolver.mediaFromHtml("<html>no media</html>"))
    }
}
