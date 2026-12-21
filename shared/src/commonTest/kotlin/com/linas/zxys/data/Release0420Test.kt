package com.linas.zxys.data

import com.linas.zxys.adb.AdbText
import com.linas.zxys.platform.AppInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 0.4.20：海报地址整理、首页源自动挑选、电视工具箱发链接的转义 / 分段。 */
class Release0420Test {

    // ---------------- 海报地址 ----------------

    @Test
    fun normalizeProtocolRelativeAndMacPrefix() {
        assertEquals("https://img.x.com/a.jpg", PosterUrl.normalize("//img.x.com/a.jpg"))
        assertEquals("https://img.x.com/a.jpg", PosterUrl.normalize("mac://img.x.com/a.jpg"))
        assertEquals("https://img.x.com/a.jpg", PosterUrl.normalize("mac:https://img.x.com/a.jpg"))
        assertEquals("http://img.x.com/a.jpg", PosterUrl.normalize("  http://img.x.com/a.jpg \n"))
        assertEquals("", PosterUrl.normalize("data:image/png;base64,xxx"))
        assertEquals("", PosterUrl.normalize("upload/a.jpg")) // 没有 base 补不全
        assertEquals("", PosterUrl.normalize(""))
    }

    @Test
    fun relativeResolvedAgainstApiSite() {
        val api = "https://cms.example.com/api.php/provide/vod/?ac=list"
        assertEquals("https://cms.example.com/upload/vod/a.jpg", PosterUrl.normalize("/upload/vod/a.jpg", api))
        assertEquals("https://cms.example.com/api.php/provide/vod/up/a.jpg", PosterUrl.normalize("up/a.jpg", api))
        assertEquals("https://cms.example.com/upload/a.jpg|https://cdn.x/b.jpg", PosterUrl.absolutize("/upload/a.jpg|https://cdn.x/b.jpg", api))
        assertEquals("https://cms.example.com/a.jpg@Referer=https://cms.example.com/", PosterUrl.absolutize("/a.jpg@Referer=https://cms.example.com/", api))
        assertEquals("//img.x/a.jpg", PosterUrl.absolutize("//img.x/a.jpg", api))
    }

    @Test
    fun spacesAndChineseEncoded() {
        assertEquals("https://img.x.com/%E6%B5%B7%E6%8A%A5%201.jpg", PosterUrl.normalize("https://img.x.com/海报 1.jpg"))
        // 已编码的不重复编码
        assertEquals("https://img.x.com/a%20b.jpg?x=1&y=2", PosterUrl.normalize("https://img.x.com/a%20b.jpg?x=1&y=2"))
    }

    @Test
    fun tvboxHeaderSuffixSplit() {
        val (u, h) = PosterUrl.splitHeaders("https://img.x.com/a.jpg@Referer=https://www.x.com/@User-Agent=Mozilla/5.0 (X)")
        assertEquals("https://img.x.com/a.jpg", u)
        assertEquals("https://www.x.com/", h["Referer"])
        assertEquals("Mozilla/5.0 (X)", h["User-Agent"])
        val (u2, h2) = PosterUrl.splitHeaders("https://img.x.com/b.jpg@Headers={\"Referer\":\"https://r.x/\",\"Cookie\":\"a=1\"}")
        assertEquals("https://img.x.com/b.jpg", u2)
        assertEquals("https://r.x/", h2["Referer"])
        assertEquals("a=1", h2["Cookie"])
        // 邮箱式的 @ 不当请求头
        assertEquals("https://u@img.x.com/c.jpg" to emptyMap<String, String>(), PosterUrl.splitHeaders("https://u@img.x.com/c.jpg"))
    }

    @Test
    fun candidatesKeepUserFallbackChain() {
        val c = PosterUrl.candidates("https://img.x.com/a.webp|//img.y.com/b.jpg@Referer=https://y.com/")
        assertEquals(
            listOf(
                "https://img.x.com/a.webp", "http://img.x.com/a.webp", "https://img.x.com/a.jpg", "http://img.x.com/a.jpg",
                "https://img.y.com/b.jpg", "http://img.y.com/b.jpg",
            ),
            c.map { it.url }
        )
        assertTrue(c.take(4).all { it.headers.isEmpty() })
        assertEquals("https://y.com/", c[4].headers["Referer"])
        assertEquals("https://img.x.com/a.webp", PosterUrl.first("https://img.x.com/a.webp|x"))
        assertTrue(PosterUrl.candidates("").isEmpty())
        assertTrue(PosterUrl.candidates(" | ").isEmpty())
    }

    @Test
    fun imageMagic() {
        fun bytes(vararg b: Int) = ByteArray(16) { i -> (b.getOrElse(i) { 0 }).toByte() }
        assertTrue(PosterUrl.looksLikeImage(bytes(0xFF, 0xD8, 0xFF), null))
        assertTrue(PosterUrl.looksLikeImage(bytes(0x89, 0x50, 0x4E, 0x47), null))
        assertTrue(PosterUrl.looksLikeImage(bytes(0x52, 0x49, 0x46, 0x46, 0, 0, 0, 0, 0x57, 0x45, 0x42, 0x50), null))
        assertFalse(PosterUrl.looksLikeImage("<html><body>403</body></html>".encodeToByteArray(), "image/jpeg"))
        assertFalse(PosterUrl.looksLikeImage("{\"code\":404,\"msg\":\"x\"}".encodeToByteArray(), "application/json"))
        assertFalse(PosterUrl.looksLikeImage(ByteArray(3), "image/png"))
    }

    // ---------------- 首页源自动挑选 ----------------

    private fun src(id: String) = VodSource(id, id, "https://$id.example.com/api.php/provide/vod/")

    @Test
    fun pickFirstInOrderWithPosters() = runTest {
        val list = (1..7).map { src("s$it") }
        val good = setOf("s3", "s5")
        val probed = mutableListOf<String>()
        val p = HomeSourcePicker.pick(list) { s -> probed += s.id; delay(if (s.id == "s3") 50 else 1); s.id in good }
        assertEquals("s3", p?.id) // s3 比 s1/s2 慢回来也按顺序取它
        assertFalse("s5" in probed && "s4" !in probed) // 按批次探，不跳着来
        assertTrue(probed.none { it == "s7" }) // 第一批（s1~s3）有了就不再往后探
    }

    @Test
    fun pickNoneAndCapAndThrowingProbe() = runTest {
        val list = (1..20).map { src("s$it") }
        var count = 0
        assertNull(HomeSourcePicker.pick(list) { count++; if (it.id == "s2") error("boom"); false })
        assertEquals(HomeSourcePicker.maxSources, count)
        assertNull(HomeSourcePicker.pick(emptyList()) { true })
    }

    @Test
    fun posterPicsAndImageWorks() = runTest {
        val items = listOf(
            VodItem("1", "a", pic = ""), VodItem("2", "b", pic = "  "), VodItem("3", "c", pic = "data:x"),
            VodItem("4", "d", pic = "https://i.x/d.jpg"), VodItem("5", "e", pic = "//i.x/e.jpg"),
            VodItem("6", "f", pic = "https://i.x/f.jpg"), VodItem("7", "g", pic = "https://i.x/g.jpg"),
        )
        assertEquals(listOf("https://i.x/d.jpg", "//i.x/e.jpg", "https://i.x/f.jpg"), HomeSourcePicker.posterPics(items))
        assertFalse(HomeSourcePicker.sourceHasPosters(items.take(3)) { true })
        assertTrue(HomeSourcePicker.sourceHasPosters(items) { it == "https://i.x/f.jpg" })
        val jpeg = ByteArray(32).also { it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte() }
        // https 403、http 换路成功 → 算能用；带的 Referer 原样给到请求
        val seen = mutableListOf<Pair<String, String?>>()
        assertTrue(HomeSourcePicker.imageWorks("https://i.x/a.jpg@Referer=https://r/") { c ->
            seen += c.url to c.headers["Referer"]
            if (c.url.startsWith("https")) Http.RawResponse(403, ByteArray(0), null, c.url) else Http.RawResponse(200, jpeg, "image/jpeg", c.url)
        })
        assertEquals<List<Pair<String, String?>>>(listOf("https://i.x/a.jpg" to "https://r/", "http://i.x/a.jpg" to "https://r/"), seen)
        assertFalse(HomeSourcePicker.imageWorks("https://i.x/a.jpg") { c -> Http.RawResponse(200, "<html>".encodeToByteArray() + ByteArray(20), "text/html", c.url) })
        assertFalse(HomeSourcePicker.imageWorks("https://i.x/a.jpg") { c -> if (c.url.isNotEmpty()) error("net") else null })
    }

    // ---------------- 电视工具箱：发链接 ----------------

    @Test
    fun linkKeepsSpecialCharsInsideQuotes() {
        val url = "https://a.example.com/play?id=1&ep=2#t=30;x|y"
        val cmd = AdbText.sendTextCommand(url, chunk = 1000)
        assertEquals("input text '$url'", cmd)
    }

    @Test
    fun linkChineseSpacesNewlinesEncoded() {
        assertEquals(
            "https://x.com/%E7%94%B5%E5%BD%B1%20a.m3u8?k=%E4%B8%AD",
            AdbText.normalizeForTv("  https://x.com/电影 a.m3u8?k=中\r\n")
        )
        assertEquals("https://x.com/ab", AdbText.normalizeForTv("https://x.com/a\nb"))
        // 普通文字：换行变空格，中文原样（交给电视输入法）
        assertEquals("你好 世界", AdbText.normalizeForTv("你好\n世界"))
        assertTrue(AdbText.looksLikeLink("magnet://x") && AdbText.looksLikeLink("www.x.com") && !AdbText.looksLikeLink("hello world"))
        assertEquals("", AdbText.sendTextCommand("  \n "))
    }

    @Test
    fun longLinkChunkedWithoutLosingChars() {
        val url = "https://cdn.example.com/very/long/path/" + "%E4%BD%A0".repeat(12) + "/index.m3u8?token=abc&sign=" + "z".repeat(60)
        val chunks = AdbText.chunked(url, 24)
        assertEquals(url, chunks.joinToString(""))
        assertTrue(chunks.all { it.length <= 24 })
        // 每段里的 %XX 都是完整的三个字符
        for (c in chunks) {
            val i = c.lastIndexOf('%')
            if (i >= 0) assertTrue(i + 2 < c.length, "段尾拆开了 %XX：$c")
        }
        val cmd = AdbText.sendTextCommand(url)
        val parts = cmd.split(";input text ")
        assertEquals(chunks.size, parts.size)
        // 拼回去 = 原链接
        val back = parts.mapIndexed { i, p -> (if (i == 0) p.removePrefix("input text ") else p).removePrefix("'").removeSuffix("'") }.joinToString("")
        assertEquals(url, back)
    }

    @Test
    fun textWithSpacesAndQuotes() {
        assertEquals("input text 'it'\\''s%sok'", AdbText.sendTextCommand("it's ok"))
        assertEquals("input text 'hello%sworld'", AdbText.inputTextCommand("hello world"))
    }

    @Test
    fun inputErrors() {
        assertNull(AdbText.inputError(""))
        assertNull(AdbText.inputError("  \n"))
        assertTrue(AdbText.inputError("Exception occurred while executing:\njava.lang.NullPointerException") != null)
        assertTrue(AdbText.inputError("/system/bin/sh: input: not found") != null)
    }

    // ---------------- 版本 ----------------

    @Test
    fun versionIs0431() {
        assertEquals("0.4.31", AppInfo.VERSION_NAME)
        assertEquals(44, AppInfo.VERSION_CODE)
    }
}
