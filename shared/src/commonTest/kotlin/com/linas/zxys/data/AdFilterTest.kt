package com.linas.zxys.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 期望值按旧版 android data/AdFilter.kt 的真实行为（fix13/14/15）推出。 */
class AdFilterTest {
    private val base = "https://v.example.com/vod/abc/index.m3u8"

    private fun seg(n: Int, dur: Double = 6.0, dir: String = "") = "#EXTINF:$dur,\n${dir}seg$n.ts\n"

    @Test
    fun liveWithoutEndlistIsUntouched() {
        val live = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n" + seg(1) + seg(2)
        assertNull(AdFilter.filterPlaylist(live, base))
    }

    @Test
    fun notM3u8ReturnsNull() {
        assertNull(AdFilter.filterPlaylist("<html></html>", base))
    }

    @Test
    fun removesShortForeignDiscontinuityBlock() {
        val text = buildString {
            append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n")
            (1..20).forEach { append(seg(it)) }
            append("#EXT-X-DISCONTINUITY\n")
            // 广告段：别的域名、短
            append("#EXTINF:5,\nhttps://ad.cdn.com/x/ad1.ts\n#EXTINF:5,\nhttps://ad.cdn.com/x/ad2.ts\n")
            append("#EXT-X-DISCONTINUITY\n")
            (21..40).forEach { append(seg(it)) }
            append("#EXT-X-ENDLIST\n")
        }
        val r = assertNotNull(AdFilter.filterPlaylist(text, base))
        assertEquals(2, r.removed)
        assertFalse(r.text.contains("ad.cdn.com"))
        // 相对地址改成绝对地址
        assertTrue(r.text.contains("https://v.example.com/vod/abc/seg1.ts"))
        // 头部保留、第二个正片段前补 DISCONTINUITY、结尾 ENDLIST
        assertTrue(r.text.startsWith("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n"))
        assertEquals(1, Regex("#EXT-X-DISCONTINUITY\n").findAll(r.text).count())
        assertTrue(r.text.endsWith("#EXT-X-ENDLIST\n"))
        // 没有 KEY 时每段前写一次 METHOD=NONE（emittedKey 从 null 开始，sg.key == null 不写）
        assertFalse(r.text.contains("#EXT-X-KEY"))
    }

    @Test
    fun builtinRegexRemovesAdSliceAndAddsDiscontinuity() {
        val text = "#EXTM3U\n" + seg(1) + seg(2) + "#EXTINF:3,\n/ads/x1.ts\n" + seg(3) + "#EXT-X-ENDLIST\n"
        val r = assertNotNull(AdFilter.filterPlaylist(text, base))
        assertEquals(1, r.removed)
        assertFalse(r.text.contains("/ads/"))
        // 段内删切片后补一个 DISCONTINUITY（fix13）
        val idx3 = r.text.indexOf("seg3.ts")
        assertTrue(r.text.lastIndexOf("#EXT-X-DISCONTINUITY", idx3) > r.text.indexOf("seg2.ts"))
    }

    @Test
    fun keepsKeyPerSegmentWhenAdBlockCarriedKey() {
        // fix13：广告段带走的 KEY 不能让后面的正片丢密钥
        val text = buildString {
            append("#EXTM3U\n")
            append("#EXT-X-KEY:METHOD=AES-128,URI=\"key1.key\"\n")
            (1..20).forEach { append(seg(it)) }
            append("#EXT-X-DISCONTINUITY\n#EXT-X-KEY:METHOD=NONE\n")
            append("#EXTINF:5,\nhttps://ad.cdn.com/x/ad1.ts\n")
            append("#EXT-X-DISCONTINUITY\n#EXT-X-KEY:METHOD=AES-128,URI=\"key1.key\"\n")
            (21..40).forEach { append(seg(it)) }
            append("#EXT-X-ENDLIST\n")
        }
        val r = assertNotNull(AdFilter.filterPlaylist(text, base))
        assertEquals(1, r.removed)
        // KEY 的 URI 改成绝对地址；正片两段的 KEY 相同，只输出一次
        assertEquals(1, Regex("#EXT-X-KEY:METHOD=AES-128,URI=\"https://v.example.com/vod/abc/key1.key\"").findAll(r.text).count())
        assertFalse(r.text.contains("METHOD=NONE"))
    }

    @Test
    fun nothingToRemoveGivesZero() {
        val text = "#EXTM3U\n" + seg(1) + seg(2) + "#EXT-X-ENDLIST\n"
        assertEquals(0, assertNotNull(AdFilter.filterPlaylist(text, base)).removed)
    }

    @Test
    fun pickVariantPrefersHighestUpTo1080p() {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
            360.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080
            1080.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=15000000,RESOLUTION=3840x2160
            2160.m3u8
        """.trimIndent()
        assertEquals("1080.m3u8", AdFilter.pickVariant(master))
        // 旧版真实行为：只有 4K 一档时得分为负、低于初值 -1，选不出 → 返回 null（整个去广告跳过，原地址起播）
        assertNull(AdFilter.pickVariant("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=3840x2160\n4k.m3u8\n"))
        // AVERAGE-BANDWIDTH 不当 BANDWIDTH
        assertEquals("b.m3u8", AdFilter.pickVariant("#EXTM3U\n#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=9000000,BANDWIDTH=100000\na.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=200000\nb.m3u8\n"))
    }

    @Test
    fun featureReplacesDigits() {
        assertEquals("v.example.com/vod/abc/seg#.ts", AdFilter.feature("https://v.example.com/vod/abc/seg123.ts?x=1"))
    }
}
