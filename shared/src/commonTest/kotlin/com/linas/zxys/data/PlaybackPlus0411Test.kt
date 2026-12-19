package com.linas.zxys.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** 0.4.11：缓存键（含请求头）、去广告 × 缓存键、进度条算法、下集预载时机、HDR 选档。 */
class PlaybackPlus0411Test {

    // ---------------- 缓存键 ----------------
    @Test
    fun cacheKeyIgnoresUaRefererButSeparatesAuth() {
        val u = "https://cdn.example.com/v/1/seg001.ts?t=abc"
        val a = CacheKeys.of(u, mapOf("User-Agent" to "A", "Referer" to "https://x/"))
        val b = CacheKeys.of(u, mapOf("User-Agent" to "B"))
        assertEquals(a, b, "UA / Referer 不进键")
        assertEquals(u, a)
        val c1 = CacheKeys.of(u, mapOf("Cookie" to "sid=1"))
        val c2 = CacheKeys.of(u, mapOf("cookie" to "sid=2"))
        val c1b = CacheKeys.of(u, mapOf("COOKIE" to " sid=1 "))
        assertNotEquals(c1, c2, "不同 Cookie 不串")
        assertEquals(c1, c1b, "头名大小写 / 空白不影响")
        assertNotEquals(CacheKeys.of(u), CacheKeys.of(u, mapOf("Authorization" to "Bearer x")))
        assertEquals(CacheKeys.of(u), CacheKeys.of("$u#frag"), "片段标识去掉")
        assertNotEquals(CacheKeys.of(u), CacheKeys.of(u.replace("t=abc", "t=def")), "query 不同（签名）不合并")
    }

    @Test
    fun cacheableOnlyVodSegments() {
        assertTrue(CacheKeys.cacheable("https://a/b/seg1.ts", live = false))
        assertTrue(CacheKeys.cacheable("http://a/b/movie.mp4?x=1", live = false))
        assertFalse(CacheKeys.cacheable("https://a/b/index.m3u8?x=1", live = false), "列表不缓存")
        assertFalse(CacheKeys.cacheable("https://a/b/x.mpd", live = false))
        assertFalse(CacheKeys.cacheable("https://a/b/seg1.ts", live = true), "直播不缓存")
        assertFalse(CacheKeys.cacheable("file:///data/adfree_1.m3u8", live = false), "去广告本地列表不缓存")
        assertFalse(CacheKeys.cacheable("/sdcard/x.mp4", live = false))
    }

    @Test
    fun cacheCap() {
        val mb = 1024L * 1024L
        assertEquals(0L, CacheKeys.capBytes(400 * mb, false), "可用 <500MB 不开")
        assertEquals(1024 * mb, CacheKeys.capBytes(100_000 * mb, false))
        assertEquals(256 * mb, CacheKeys.capBytes(100_000 * mb, true), "低内存盒子 256MB")
        assertEquals(2048 * mb / 10, CacheKeys.capBytes(2048 * mb, false))
        assertEquals(64 * mb, CacheKeys.capBytes(520 * mb, false), "下限 64MB")
    }

    // ---------------- 去广告 × 缓存 ----------------
    @Test
    fun adFilteredPlaylistKeepsSameSegmentKeys() {
        val base = "https://v.example.com/vod/abc/index.m3u8"
        val sb = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:10\n")
        repeat(40) { i -> sb.append("#EXTINF:10.0,\nseg${i.toString().padStart(3, '0')}.ts\n") }
        sb.append("#EXT-X-DISCONTINUITY\n")
        repeat(2) { i -> sb.append("#EXTINF:7.5,\nhttps://ad.other.com/x/ad$i.ts\n") }
        sb.append("#EXT-X-DISCONTINUITY\n")
        repeat(40) { i -> sb.append("#EXTINF:10.0,\nseg${(40 + i).toString().padStart(3, '0')}.ts\n") }
        sb.append("#EXT-X-ENDLIST\n")
        val text = sb.toString()
        val f = assertNotNull(AdFilter.filterPlaylist(text, base))
        assertEquals(2, f.removed)
        val hdr = mapOf("User-Agent" to "UA", "Cookie" to "k=v")
        fun segs(t: String, b: String) = t.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.map { UrlUtil.resolve(b, it) }
        val origKeys = segs(text, base).map { CacheKeys.of(it, hdr) }.toSet()
        val keptKeys = segs(f.text, base).map { CacheKeys.of(it, hdr) }
        assertEquals(80, keptKeys.size)
        assertTrue(origKeys.containsAll(keptKeys), "去广告后的分片键 = 原列表同一片的键（预取 / 播放命中同一份缓存）")
        assertTrue(keptKeys.none { it.contains("ad.other.com") })
        // 进度条：去广告后时长 = 留下的 EXTINF 之和
        assertEquals(800_000L, AdFilter.playlistDurationMs(f.text))
        assertEquals(815_000L, AdFilter.playlistDurationMs(text))
        assertEquals(0L, AdFilter.playlistDurationMs("#EXTM3U\n#EXTINF:10,\na.ts\n"), "直播（无 ENDLIST）不算")
    }

    // ---------------- 进度条 ----------------
    @Test
    fun seekHoldShowsTargetUntilEngineArrives() {
        val h = SeekHold()
        h.begin(60_000, 1_000)
        assertEquals(60_000, h.display(10_000, 1_500), "内核还没跳过去：显示目标")
        assertEquals(59_200, h.display(59_200, 2_000), "到了目标附近：信内核")
        assertFalse(h.active)
        h.begin(90_000, 10_000)
        assertEquals(90_000, h.display(20_000, 15_000))
        assertEquals(20_000, h.display(20_000, 16_500), "6 秒超时放开")
    }

    @Test
    fun seekHoldChainsRepeatedPresses() {
        val h = SeekHold()
        var t = h.base(100_000) + 10_000
        h.begin(t, 0)
        t = h.base(100_000) + 10_000 // 内核读数还是旧的 100s
        h.begin(t, 100)
        t = h.base(100_000) + 10_000
        assertEquals(130_000, t, "连按 3 下 = +30 秒")
    }

    @Test
    fun progressMath() {
        assertEquals(0L, ProgressMath.clampSeek(-5_000, 100_000))
        assertEquals(99_000L, ProgressMath.clampSeek(200_000, 100_000))
        assertEquals(500_000L, ProgressMath.clampSeek(500_000, 0), "时长未知不夹上限")
        assertEquals(0.5f, ProgressMath.bufferedFraction(50_000, -1, 100_000), "内核给不出缓冲：只画进度，不画假的 +8%")
        assertEquals(0.8f, ProgressMath.bufferedFraction(50_000, 80_000, 100_000))
        assertEquals(0.5f, ProgressMath.bufferedFraction(50_000, 20_000, 100_000), "缓冲读数落后于进度（拖动后）按进度")
        assertEquals(1f, ProgressMath.bufferedFraction(50_000, 300_000, 100_000))
        assertEquals(0f, ProgressMath.bufferedFraction(50_000, 80_000, 0))
        assertEquals(1_000L, ProgressMath.duration(1_000, 5_000))
        assertEquals(5_000L, ProgressMath.duration(0, 5_000), "内核没报时长：用列表算的")
    }

    // ---------------- 下集预载 ----------------
    @Test
    fun nextEpisodeTiming() {
        val d = 45 * 60_000L
        assertFalse(NextEpisode.shouldPreload(d * 85 / 100 - 1_000, d))
        assertTrue(NextEpisode.shouldPreload(d * 85 / 100, d), "45 分钟：85% 早于片尾前 3 分钟")
        val d2 = 10 * 60_000L
        assertFalse(NextEpisode.shouldPreload(d2 - 181_000, d2))
        assertTrue(NextEpisode.shouldPreload(d2 - 180_000, d2), "10 分钟：片尾前 3 分钟")
        assertFalse(NextEpisode.shouldPreload(45_000, 50_000), "≤1 分钟的不预载")
        assertFalse(NextEpisode.shouldPreload(20_000, 90_000), "至少播 30 秒")
        assertTrue(NextEpisode.shouldPreload(80_000, 90_000))
        assertEquals(3, NextEpisode.nextIndex(5, 2))
        assertEquals(-1, NextEpisode.nextIndex(5, 4), "最后一集")
        assertEquals(-1, NextEpisode.nextIndex(0, 0))
    }

    // ---------------- HDR 选档 ----------------
    private val hdrMaster = """
        #EXTM3U
        #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,CODECS="avc1.640028,mp4a.40.2"
        sdr1080.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="hvc1.2.4.L123,mp4a.40.2",VIDEO-RANGE=PQ
        hdr1080.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=16000000,RESOLUTION=3840x2160,CODECS="hvc1.2.4.L153,mp4a.40.2",VIDEO-RANGE=PQ
        hdr2160.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=854x480,CODECS="avc1.4d401f,mp4a.40.2"
        sdr480.m3u8
    """.trimIndent()

    @Test
    fun hdrAwareVariantPick() {
        assertEquals("sdr1080.m3u8", AdFilter.pickVariant(hdrMaster, preferHdr = false, hdrCap = DisplayCaps.CAP_4K), "SDR 屏：选 SDR，不让系统硬转 HDR")
        assertEquals("hdr2160.m3u8", AdFilter.pickVariant(hdrMaster, preferHdr = true, hdrCap = DisplayCaps.CAP_4K), "4K HDR 屏：HDR 档可到 4K")
        assertEquals("hdr1080.m3u8", AdFilter.pickVariant(hdrMaster, preferHdr = true, hdrCap = DisplayCaps.CAP_1080P), "1080p HDR 屏：HDR 1080p")
        val onlyHdr = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,VIDEO-RANGE=HLG\nh.m3u8\n"
        assertEquals("h.m3u8", AdFilter.pickVariant(onlyHdr, preferHdr = false, hdrCap = DisplayCaps.CAP_1080P), "只有 HDR 档时 SDR 屏也照样选它")
        // 没有 HDR 属性的老主列表：行为与 0.4.10 相同（≤1080p 最高）
        val plain = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=3840x2160\n4k.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=1280x720\n720.m3u8\n"
        assertEquals("720.m3u8", AdFilter.pickVariant(plain, preferHdr = true, hdrCap = DisplayCaps.CAP_4K), "SDR 4K 照旧降权（≤1080p 规则不变）")
    }

    // ---------------- 0.4.25 保守 ABR ----------------
    @Test
    fun abrPolicyIsConservative() {
        assertEquals(2_500_000L, AbrPolicy.INITIAL_BITRATE_ESTIMATE_BPS)
        assertEquals(30_000, AbrPolicy.MIN_DURATION_FOR_QUALITY_INCREASE_MS)
        assertEquals(10_000, AbrPolicy.MAX_DURATION_FOR_QUALITY_DECREASE_MS)
        assertTrue(AbrPolicy.MIN_DURATION_TO_RETAIN_AFTER_DISCARD_MS >= AbrPolicy.MIN_DURATION_FOR_QUALITY_INCREASE_MS)
        assertEquals(0.6f, AbrPolicy.BANDWIDTH_FRACTION)
        assertTrue(AbrPolicy.MAX_DURATION_FOR_QUALITY_DECREASE_MS < AbrPolicy.MIN_DURATION_FOR_QUALITY_INCREASE_MS, "降档门槛必须低于升档门槛：果断降、冷却升")
    }

    @Test
    fun hdrDetection() {
        assertTrue(HdrInfo.isHdrStreamInf("#EXT-X-STREAM-INF:BANDWIDTH=1,VIDEO-RANGE=PQ"))
        assertTrue(HdrInfo.isHdrStreamInf("#EXT-X-STREAM-INF:BANDWIDTH=1,CODECS=\"dvh1.05.06,ec-3\""))
        assertFalse(HdrInfo.isHdrStreamInf("#EXT-X-STREAM-INF:BANDWIDTH=1,VIDEO-RANGE=SDR,CODECS=\"hvc1.2.4.L123\""))
        assertTrue(HdrInfo.isTenBitCodecs("hvc1.2.4.L123.B0"))
        assertTrue(HdrInfo.isTenBitCodecs("av01.0.08M.10"))
        assertFalse(HdrInfo.isTenBitCodecs("avc1.640028"))
        assertFalse(HdrInfo.isTenBitCodecs("hvc1.1.6.L93"))
        assertEquals(DisplayCaps.CAP_1080P, run { val old = DisplayCaps.maxPixels; DisplayCaps.maxPixels = 0; val c = DisplayCaps.hdrPixelCap; DisplayCaps.maxPixels = old; c })
    }
}
