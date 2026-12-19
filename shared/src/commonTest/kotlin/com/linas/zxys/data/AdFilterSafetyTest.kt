package com.linas.zxys.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 0.4.10：去广告「删掉正片」回归（用户：安卓《牧神记》去广告后只剩 22 秒，关掉去广告正常）。
 * 沙箱是美国 IP，各采集站的《牧神记》m3u8 都 403/404/断开（lzi / ffzy / bfzy / hhzy 都试过），
 * 所以按这类源的真实形态造列表：切片名是 16 位随机十六进制、每 2 片一个 #EXT-X-DISCONTINUITY、每片 8–12 秒、一集 ~19 分钟。
 * fix16 / 0.4.9 的规则在这张表上只剩 22.0 秒（[legacyKeptSeconds] 复刻旧规则证明）；新规则一片不删。
 */
class AdFilterSafetyTest {
    private val base = "https://vip.ffzy-plays.com/20261213/48761_a3c01782/2000k/hls/index.m3u8"

    private class Lcg(seed: Long) {
        private var x = seed.toULong()
        fun next(): ULong { x = x * 6364136223846793005UL + 1442695040888963407UL; return x }
    }

    /** 与 work/r0410/old_filter_check.py 生成的 mushenji_like.m3u8 完全一致。 */
    private fun mushenjiLike(): String {
        val g = Lcg(2026)
        val sb = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:12\n#EXT-X-MEDIA-SEQUENCE:0\n")
        for (i in 0 until 120) {
            if (i > 0 && i % 2 == 0) sb.append("#EXT-X-DISCONTINUITY\n")
            val d = when (i) { 57 -> 12.0; 56 -> 10.0; else -> 8.0 + (g.next() % 300UL).toLong() / 100.0 }
            val h = g.next().toString(16).padStart(16, '0').take(16)
            sb.append("#EXTINF:").append(d).append(",\n").append(h).append(".ts\n")
        }
        sb.append("#EXT-X-ENDLIST\n")
        return sb.toString()
    }

    private fun durations(text: String): List<Double> =
        Regex("#EXTINF:([0-9.]+)").findAll(text).map { it.groupValues[1].toDouble() }.toList()

    private fun segUris(text: String) = text.lines().filter { it.isNotBlank() && !it.startsWith("#") }

    /** fix16 / 0.4.9 的旧规则（只算保留时长），用来证明这张表确实复现「只剩 22 秒」。 */
    private fun legacyKeptSeconds(text: String, base: String): Double {
        fun featureOld(u: String): String {
            val path = UrlUtil.pathOf(u)
            return "${UrlUtil.hostOrNull(u)}${path.substringBeforeLast('/')}/" + path.substringAfterLast('/').replace(Regex("[0-9]+"), "#")
        }
        val blocks = mutableListOf(mutableListOf<Pair<String, Double>>())
        var dur = 0.0
        for (raw in text.lines()) {
            val l = raw.trim()
            if (l.isEmpty() || l == "#EXT-X-ENDLIST") continue
            if (l == "#EXT-X-DISCONTINUITY") { if (blocks.last().isNotEmpty()) blocks.add(mutableListOf()); continue }
            if (l.startsWith("#EXTINF")) { dur = l.substringAfter(':').substringBefore(',').toDouble(); continue }
            if (l.startsWith("#")) continue
            blocks.last().add(UrlUtil.resolve(base, l) to dur)
        }
        val fd = HashMap<String, Double>()
        blocks.flatten().forEach { (u, d) -> fd[featureOld(u)] = (fd[featureOld(u)] ?: 0.0) + d }
        val main = fd.maxByOrNull { it.value }!!.key
        return blocks.filter { b -> !(blocks.size > 1 && b.sumOf { it.second } <= 180 && b.none { featureOld(it.first) == main }) }
            .sumOf { b -> b.sumOf { it.second } }
    }

    @Test
    fun mushenjiLikePlaylistNoLongerCutTo22Seconds() {
        val text = mushenjiLike()
        val total = durations(text).sum()
        assertTrue(total > 1100, "total=$total")
        // 旧规则：只剩 22 秒（= 用户看到的）
        assertEquals(22.0, legacyKeptSeconds(text, base), 0.01)
        // 新规则：一片不删
        val r = assertNotNull(AdFilter.filterPlaylist(text, base))
        assertEquals(0, r.removed)
        assertEquals(120, segUris(r.text).size)
        assertEquals(total, durations(r.text).sum(), 0.01)
    }

    @Test
    fun realAdBlockStillRemovedFromHashNamedContent() {
        val text = buildString {
            append("#EXTM3U\n#EXT-X-TARGETDURATION:10\n")
            append("#EXTINF:5,\nhttps://cdn.adsrv.cn/v/20261201/aa01.ts\n#EXTINF:5,\nhttps://cdn.adsrv.cn/v/20261201/aa02.ts\n#EXTINF:5,\nhttps://cdn.adsrv.cn/v/20261201/aa03.ts\n")
            append("#EXT-X-DISCONTINUITY\n")
            val g = Lcg(7)
            for (i in 0 until 100) {
                if (i == 50) append("#EXT-X-DISCONTINUITY\n#EXTINF:4,\nhttps://cdn.adsrv.cn/v/20261201/bb01.ts\n#EXTINF:4,\nhttps://cdn.adsrv.cn/v/20261201/bb02.ts\n#EXT-X-DISCONTINUITY\n")
                append("#EXTINF:10,\n").append(g.next().toString(16).padStart(16, '0')).append(".ts\n")
            }
            append("#EXT-X-ENDLIST\n")
        }
        val r = assertNotNull(AdFilter.filterPlaylist(text, base))
        assertEquals(5, r.removed)
        assertFalse(r.text.contains("adsrv"))
        assertEquals(1000.0, durations(r.text).sum(), 0.01)
    }

    @Test
    fun hostSwitchMidStreamKeepsEverything() {
        // 前半集 cdn1、后半集 cdn2（各自目录不同），每 3 片一个 DISCONTINUITY：一半对一半，谁都不到 60% → 不按段删
        //（旧规则 / 只要求过半的规则会把后半集 42 片当广告删掉）
        val text = buildString {
            append("#EXTM3U\n")
            for (i in 0 until 90) {
                if (i > 0 && i % 3 == 0) append("#EXT-X-DISCONTINUITY\n")
                val host = if (i < 45) "https://s1.cdn-a.com/20261213/abc/hls/" else "https://s9.cdn-b.net/play/xyz/"
                append("#EXTINF:10,\n").append(host).append("seg").append(i).append(".ts\n")
            }
            append("#EXT-X-ENDLIST\n")
        }
        val r = assertNotNull(AdFilter.filterPlaylist(text, base))
        assertEquals(0, r.removed)
        assertEquals(900.0, durations(r.text).sum(), 0.01)
    }

    @Test
    fun shortForeignBlocksRemovedWhenMainIsMajority() {
        // 正片 6 段各 100 s（main/），中间 5 段 30 s 的外来短段（other<n>/）：正片 600/750 = 80% → 删外来段
        val text = buildString {
            append("#EXTM3U\n")
            for (b in 0 until 11) {
                if (b > 0) append("#EXT-X-DISCONTINUITY\n")
                val main = b % 2 == 0
                (0 until 10).forEach { append("#EXTINF:").append(if (main) "10" else "3").append(",\n").append(if (main) "main/" else "other$b/").append("s").append(b * 10 + it).append(".ts\n") }
            }
            append("#EXT-X-ENDLIST\n")
        }
        val r = assertNotNull(AdFilter.filterPlaylist(text, base))
        assertEquals(50, r.removed)
        assertEquals(600.0, durations(r.text).sum(), 0.01)
        assertTrue(AdFilter.lastVerdict.startsWith("去广告："))
    }

    @Test
    fun builtinRegexMatchingWholeContentIsRefused() {
        // 正片目录本身叫 /ads/（真有这种源）：旧规则把每一片都删光；新规则删完不到一半 → 放弃，原样播
        val text = "#EXTM3U\n" + (0 until 60).joinToString("") { "#EXTINF:10,\nhttps://v.host.com/ads/20261213/s$it.ts\n" } + "#EXT-X-ENDLIST\n"
        val r = assertNotNull(AdFilter.filterPlaylist(text, base))
        assertEquals(0, r.removed)
        assertEquals(600.0, durations(r.text).sum(), 0.01)
        assertTrue(AdFilter.lastVerdict.startsWith("去广告放弃"))
    }

    @Test
    fun longestBlockNeverRemoved() {
        // 唯一的长段（正片）用了不同的命名，短段反而命名一致：旧规则里「正片特征」可能挑错；最长段永远保留
        val text = buildString {
            append("#EXTM3U\n")
            (0 until 3).forEach { append("#EXTINF:30,\nhttps://a.com/x/p$it.ts\n") }
            append("#EXT-X-DISCONTINUITY\n")
            (0 until 6).forEach { append("#EXTINF:20,\nhttps://b.com/y/q$it.ts\n") }
            append("#EXT-X-DISCONTINUITY\n")
            (0 until 3).forEach { append("#EXTINF:30,\nhttps://a.com/x/p${it + 3}.ts\n") }
            append("#EXT-X-ENDLIST\n")
        }
        // a.com 180 s > b.com 120 s，b 段（120 s）是最长段 → 不删
        val r = assertNotNull(AdFilter.filterPlaylist(text, base))
        assertEquals(0, r.removed)
    }

    @Test
    fun masterRebuildKeepsEveryVariantForAbr() {
        // 0.4.25：去广告后的本地主列表必须保留全部档位（旧 topVariantOnly 只留最高清 = 单码率锁死，慢源必卡）
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
            360p/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2800000,RESOLUTION=1920x1080
            1080p/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=12000000,RESOLUTION=3840x2160
            2160p/index.m3u8
        """.trimIndent()
        assertEquals(listOf("360p/index.m3u8", "1080p/index.m3u8", "2160p/index.m3u8"), AdFilter.variantUris(master))
        val out = AdFilter.rebuildMaster(master, mapOf(
            "360p/index.m3u8" to "file:///tmp/adfree_a.m3u8",
            "1080p/index.m3u8" to "file:///tmp/adfree_b.m3u8",
            "2160p/index.m3u8" to "file:///tmp/adfree_c.m3u8",
        ))
        assertEquals(3, Regex("#EXT-X-STREAM-INF").findAll(out).count())
        assertTrue(out.contains("file:///tmp/adfree_a.m3u8"))
        assertTrue(out.contains("file:///tmp/adfree_b.m3u8"))
        assertTrue(out.contains("file:///tmp/adfree_c.m3u8"))
        assertFalse(out.contains("360p/index.m3u8"))
        // 没替换上就原样返回（调用方据此原样播）；非主列表原样
        assertEquals(master, AdFilter.rebuildMaster(master, emptyMap()))
        assertEquals(master, AdFilter.rebuildMaster(master, mapOf("nope.m3u8" to "file:///tmp/x.m3u8")))
        val single = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=8000,RESOLUTION=1x1\nx.m3u8"
        assertTrue(AdFilter.rebuildMaster(single, mapOf("x.m3u8" to "file:///tmp/adfree_x.m3u8")).contains("file:///tmp/adfree_x.m3u8"))
        assertEquals("#EXTM3U\n#EXTINF:5,\na.ts", AdFilter.rebuildMaster("#EXTM3U\n#EXTINF:5,\na.ts", mapOf("a.ts" to "file:///tmp/y.ts")))
    }
}
