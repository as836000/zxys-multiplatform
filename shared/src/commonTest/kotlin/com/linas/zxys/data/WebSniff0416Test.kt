package com.linas.zxys.data

import com.linas.zxys.platform.AppInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 0.4.16：spider parse=1 网页嗅探的地址判定（照 fix16 WebSniffScreen.isSniffMediaUrl / 审查第 13 条）。 */
class WebSniff0416Test {
    @Test
    fun m3u8AnywhereInPathCaseInsensitive() {
        assertTrue(SniffMatch.isSniffMediaUrl("https://cdn.example.com/v/index.m3u8"))
        assertTrue(SniffMatch.isSniffMediaUrl("https://cdn.example.com/v/INDEX.M3U8"))
        // 有的站是 /x.m3u8/... 的写法
        assertTrue(SniffMatch.isSniffMediaUrl("https://cdn.example.com/play/abc.m3u8/seg?token=1"))
        assertTrue(SniffMatch.isSniffMediaUrl("https://cdn.example.com/a.m3u8?sign=xyz#t=1"))
    }

    @Test
    fun mp4MustEndThePath() {
        assertTrue(SniffMatch.isSniffMediaUrl("https://v.example.com/movie/1.mp4"))
        assertTrue(SniffMatch.isSniffMediaUrl("https://v.example.com/movie/1.MP4?auth_key=1-2-3"))
        assertTrue(SniffMatch.isSniffMediaUrl("https://v.example.com/movie/1.mp4#start"))
        assertFalse(SniffMatch.isSniffMediaUrl("https://v.example.com/js/player.mp4.js"))
        assertFalse(SniffMatch.isSniffMediaUrl("https://v.example.com/movie/1.mp4/next"))
    }

    @Test
    fun queryAndFragmentAreIgnored() {
        // 查询参数 / 片段里出现 .m3u8 / .mp4 不算（广告 / 统计脚本常这样带）
        assertFalse(SniffMatch.isSniffMediaUrl("https://ad.example.com/track?u=https://x/a.m3u8"))
        assertFalse(SniffMatch.isSniffMediaUrl("https://ad.example.com/pixel.gif?file=b.mp4"))
        assertFalse(SniffMatch.isSniffMediaUrl("https://page.example.com/play#a.m3u8"))
    }

    @Test
    fun pagesScriptsAndOtherMediaAreNotHits() {
        assertFalse(SniffMatch.isSniffMediaUrl("https://jx.example.com/?url=https://v.qq.com/x/cover/1.html"))
        assertFalse(SniffMatch.isSniffMediaUrl("https://page.example.com/vodplay/1-1-1.html"))
        assertFalse(SniffMatch.isSniffMediaUrl("https://cdn.example.com/app.js"))
        assertFalse(SniffMatch.isSniffMediaUrl("https://cdn.example.com/seg-001.ts"))
        assertFalse(SniffMatch.isSniffMediaUrl("https://cdn.example.com/live.flv"))
        assertFalse(SniffMatch.isSniffMediaUrl(""))
    }

    @Test
    fun desensitizeDropsQueryFragmentAndUserInfo() {
        assertEquals("https://cdn.example.com/a/b.m3u8", SniffMatch.desensitizeUrl("https://user:pass@cdn.example.com/a/b.m3u8?token=secret#x"))
        assertEquals("http://h.example.com", SniffMatch.desensitizeUrl("http://h.example.com?k=v"))
        assertEquals("（无）", SniffMatch.desensitizeUrl(""))
    }

    @Test
    fun sniffTimeoutIsFix16Value() {
        assertEquals(15_000L, PlayerConfig.sniffTimeoutMs)
    }

    @Test
    fun versionIs0416() {
        assertEquals("0.4.16", AppInfo.VERSION_NAME)
        assertEquals(29, AppInfo.VERSION_CODE)
    }
}
