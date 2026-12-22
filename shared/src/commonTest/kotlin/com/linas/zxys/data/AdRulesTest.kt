package com.linas.zxys.data

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 去广告对齐 OK 验收三型（Lin 2026-12-22）：哈希文件名 / CDN 轮换 / 真插播广告，
 * 删多少秒可核对（Filtered.removedSeconds）。另验 ads 名单 + rules 嗅探判定。
 */
class AdRulesTest {
    private val base = "https://cdn.example.com/20261222/abc/hls/index.m3u8"

    @AfterTest fun reset() = AdRules.install(emptyList(), emptyList())

    @Test
    fun hashNamedContentOnlyAdBlockRemoved() {
        // 哈希文件名型：正片 100 片 × 10 秒哈希名，头插 3 片 × 5 秒外来广告段 → 只删 15 秒
        val text = buildString {
            append("#EXTM3U\n")
            repeat(3) { append("#EXTINF:5,\nhttps://other.example.net/ad/a$it.ts\n") }
            append("#EXT-X-DISCONTINUITY\n")
            repeat(100) { append("#EXTINF:10,\n").append((it * 2654435761L).toString(16).padStart(16, '0')).append(".ts\n") }
            append("#EXT-X-ENDLIST\n")
        }
        val r = assertNotNull(AdFilter.filterPlaylist(text, base))
        assertEquals(3, r.removed)
        assertEquals(15.0, r.removedSeconds, 0.01)
    }

    @Test
    fun cdnRotationKeepsEverything() {
        // CDN 轮换型：前后半集换 CDN，各占一半不到 60% → 一片不删
        val text = buildString {
            append("#EXTM3U\n")
            repeat(90) {
                if (it > 0 && it % 3 == 0) append("#EXT-X-DISCONTINUITY\n")
                val host = if (it < 45) "https://s1.cdn-a.com/a/hls/" else "https://s9.cdn-b.net/b/"
                append("#EXTINF:10,\n").append(host).append("seg").append(it).append(".ts\n")
            }
            append("#EXT-X-ENDLIST\n")
        }
        val r = assertNotNull(AdFilter.filterPlaylist(text, base))
        assertEquals(0, r.removed)
        assertEquals(0.0, r.removedSeconds, 0.01)
    }

    @Test
    fun realInsertedAdsRemovedWithinCap() {
        // 真插播型：正片 600 秒，中间两段 30 秒外来广告 → 删 60 秒（≤ 总量 20%）
        val text = buildString {
            append("#EXTM3U\n")
            repeat(30) { append("#EXTINF:10,\nmain/s$it.ts\n") }
            append("#EXT-X-DISCONTINUITY\n")
            repeat(3) { append("#EXTINF:10,\nhttps://adhost.example.com/x/a$it.ts\n") }
            append("#EXT-X-DISCONTINUITY\n")
            repeat(30) { append("#EXTINF:10,\nmain/s${it + 30}.ts\n") }
            append("#EXT-X-DISCONTINUITY\n")
            repeat(3) { append("#EXTINF:10,\nhttps://adhost.example.com/x/b$it.ts\n") }
            append("#EXT-X-ENDLIST\n")
        }
        val r = assertNotNull(AdFilter.filterPlaylist(text, base))
        assertEquals(6, r.removed)
        assertEquals(60.0, r.removedSeconds, 0.01)
    }

    @Test
    fun longForeignBlockOver60SecondsKept() {
        // 外来段 90 秒（>60 秒门槛）：可能是正片一部分，不删（旧 180 秒门槛会删）
        val text = buildString {
            append("#EXTM3U\n")
            repeat(60) { append("#EXTINF:10,\nmain/s$it.ts\n") }
            append("#EXT-X-DISCONTINUITY\n")
            repeat(9) { append("#EXTINF:10,\nhttps://other.example.com/y/a$it.ts\n") }
            append("#EXT-X-ENDLIST\n")
        }
        val r = assertNotNull(AdFilter.filterPlaylist(text, base))
        assertEquals(0, r.removed)
    }

    @Test
    fun adsDomainListDropsSegmentsAndBlocksSniff() {
        AdRules.install(listOf("ads.example.com"), emptyList())
        assertTrue(AdRules.isAdUrl("https://cdn.ads.example.com/x/a.m3u8"))
        assertFalse(SniffMatch.isSniffMediaUrl("https://ads.example.com/x/a.m3u8"))
        val text = buildString {
            append("#EXTM3U\n")
            repeat(100) { append("#EXTINF:10,\nmain/s$it.ts\n") }
            append("#EXTINF:10,\nhttps://ads.example.com/promo.ts\n")
            append("#EXT-X-ENDLIST\n")
        }
        val r = assertNotNull(AdFilter.filterPlaylist(text, base))
        assertEquals(1, r.removed)
        assertEquals(10.0, r.removedSeconds, 0.01)
    }

    @Test
    fun rulesSniffVerdict() {
        AdRules.install(
            emptyList(),
            listOf(SniffRule("jx", listOf("jx.example.com"), listOf("\\.m3u8"), listOf("ad\\.m3u8")))
        )
        assertTrue(SniffMatch.isSniffMediaUrl("https://jx.example.com/play/index.m3u8"))
        assertFalse(SniffMatch.isSniffMediaUrl("https://jx.example.com/play/ad.m3u8"))
        assertFalse(SniffMatch.isSniffMediaUrl("https://jx.example.com/play/page.html"))
        // 没规则管的 host 走默认判定
        assertTrue(SniffMatch.isSniffMediaUrl("https://cdn.other.com/v/index.m3u8"))
    }

    @Test
    fun parseConfigAdsAndRules() {
        val (ads, rules) = AdRules.parseConfig(
            """{"sites":[],"ads":["ads.example.com","https://tracker.example.net/x"],"rules":[{"name":"jx","hosts":["jx.example.com"],"regex":["\\.m3u8"],"exclude":[]}]}"""
        )
        assertEquals(listOf("ads.example.com", "tracker.example.net"), ads)
        assertEquals(1, rules.size)
        assertEquals("jx", rules[0].name)
    }
}
