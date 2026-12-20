package com.linas.zxys.data

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 0.4.27 起播优化：主列表各档并行拉取（结果顺序不变、失败档为 null）；
 * 会话缓存键带 UA+Referer（同地址换 UA 要重新拉，相同头才命中）。
 * filterPlaylist 本身只做纯文本处理，起播前不拉任何分片——慢就慢在逐档网络往返，这里并行掉它。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AdFilterParallel0427Test {

    private fun mediaPlaylist(marker: String): String =
        "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n" +
            "#EXTINF:6,\nseg-$marker-1.ts\n#EXTINF:6,\nseg-$marker-2.ts\n#EXT-X-ENDLIST\n"

    @Test
    fun variantsFetchInParallelAndKeepOrder() = runTest {
        val fetch: suspend (String, String, String) -> Pair<String, String>? = { u, _, _ ->
            // 第一档故意最慢：完成顺序不该影响结果顺序
            delay(if (u.contains("a.m3u8")) 300 else 100)
            val marker = u.substringAfterLast('/').substringBefore('.')
            mediaPlaylist(marker) to u
        }
        val t0 = testScheduler.currentTime
        val out = AdFilter.fetchFilterVariants(
            listOf("a.m3u8", "b.m3u8", "c.m3u8"),
            "https://v.example.com/master.m3u8", "", "", fetch,
            StandardTestDispatcher(testScheduler)
        )
        advanceUntilIdle()
        assertEquals(3, out.size)
        // 串行要约 500ms（300+100+100）；并行一轮约 300ms
        assertTrue(
            testScheduler.currentTime - t0 < 450,
            "并行后应明显快于串行，elapsed=${testScheduler.currentTime - t0}"
        )
        val a = assertNotNull(out[0]); val b = assertNotNull(out[1]); val c = assertNotNull(out[2])
        assertTrue(a.text.contains("seg-a-1.ts"), a.text)
        assertTrue(b.text.contains("seg-b-1.ts"), b.text)
        assertTrue(c.text.contains("seg-c-1.ts"), c.text)
    }

    @Test
    fun failedVariantIsNullOthersKept() = runTest {
        val fetch: suspend (String, String, String) -> Pair<String, String>? = { u, _, _ ->
            if (u.contains("bad.m3u8")) null else mediaPlaylist("ok") to u
        }
        val out = AdFilter.fetchFilterVariants(
            listOf("ok1.m3u8", "bad.m3u8", "ok2.m3u8"),
            "https://v.example.com/master.m3u8", "", "", fetch,
            StandardTestDispatcher(testScheduler)
        )
        advanceUntilIdle()
        assertEquals(3, out.size)
        assertNotNull(out[0])
        assertEquals(null, out[1])
        assertNotNull(out[2])
    }

    @Test
    fun prepareCacheKeysOnUa() = runTest {
        var calls = 0
        val orig = AdFilter.fetcher
        AdFilter.fetcher = { u, _, _ ->
            calls++
            mediaPlaylist("cache0427") to u
        }
        try {
            // 唯一地址防串扰其他用例的缓存；无广告可删 → prepare 原样返回原地址并记住
            val url = "https://cache0427.example.com/vod/index.m3u8"
            assertEquals(url, AdFilter.prepare(url, "UA-One", ""))
            assertEquals(url, AdFilter.prepare(url, "UA-One", ""))
            assertEquals(1, calls, "同 UA 第二次应命中会话缓存，不再拉列表")
            assertEquals(url, AdFilter.prepare(url, "UA-Two", ""))
            assertEquals(2, calls, "换 UA 应重新拉（旧缓存键不带 UA 会误命中上一份）")
        } finally {
            AdFilter.fetcher = orig
        }
    }
}
