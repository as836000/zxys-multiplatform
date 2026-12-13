package com.linas.zxys.engine

import com.linas.zxys.data.CacheKeys
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayInputStream
import java.net.InetSocketAddress
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 0.4.11 桌面段落磁盘缓存：边转发边写、断开不入库；经本机代理：去广告后的列表 + 分片缓存命中 + 预缓存往后预取。 */
class SegmentCache0411Test {

    @Test
    fun teeCommitsOnlyCompleteBodies() {
        if (!SegmentDiskCache.enabled) return // 沙箱磁盘不够 500MB 时缓存本来就不开
        val data = ByteArray(300_000) { (it % 251).toByte() }
        val k1 = CacheKeys.of("https://t.example/full-${System.nanoTime()}.ts")
        SegmentDiskCache.Tee(ByteArrayInputStream(data), k1, data.size.toLong()) {}.use { it.readBytes() }
        assertTrue(SegmentDiskCache.has(k1), "读完整段 → 入库")
        assertEquals(data.size.toLong(), SegmentDiskCache.file(k1)!!.length())

        val k2 = CacheKeys.of("https://t.example/half-${System.nanoTime()}.ts")
        SegmentDiskCache.Tee(ByteArrayInputStream(data), k2, data.size.toLong()) {}.use { t -> t.read(ByteArray(1000)) }
        assertFalse(SegmentDiskCache.has(k2), "中途断开 → 不入库")

        val k3 = CacheKeys.of("https://t.example/short-${System.nanoTime()}.ts")
        SegmentDiskCache.Tee(ByteArrayInputStream(data), k3, data.size + 10L) {}.use { it.readBytes() }
        assertFalse(SegmentDiskCache.has(k3), "长度对不上 → 不入库")
    }

    @Test
    fun proxyCachesSegmentsAndReadsAhead() {
        if (!SegmentDiskCache.enabled) return
        val hits = ConcurrentHashMap<String, AtomicInteger>()
        val tag = System.nanoTime().toString()
        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val seg = ByteArray(50_000) { 7 }
        srv.createContext("/") { ex ->
            val p = ex.requestURI.path
            hits.getOrPut(p) { AtomicInteger() }.incrementAndGet()
            val body: ByteArray = if (p.endsWith(".m3u8")) {
                val sb = StringBuilder("#EXTM3U\n#EXT-X-TARGETDURATION:10\n")
                for (i in 0 until 20) sb.append("#EXTINF:10.0,\nseg$i-$tag.ts\n")
                sb.append("#EXT-X-DISCONTINUITY\n#EXTINF:8.0,\nhttp://127.0.0.1:${srv.address.port}/ads/x/ad-$tag.ts\n#EXT-X-DISCONTINUITY\n")
                for (i in 20 until 40) sb.append("#EXTINF:10.0,\nseg$i-$tag.ts\n")
                sb.append("#EXT-X-ENDLIST\n")
                sb.toString().toByteArray()
            } else seg
            ex.responseHeaders.add("Content-Type", if (p.endsWith(".m3u8")) "application/vnd.apple.mpegurl" else "video/mp2t")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        srv.start()
        try {
            HeaderProxy.ensureInstalled()
            val base = "http://127.0.0.1:${srv.address.port}/vod/$tag/index.m3u8"
            val proxied = HeaderProxy.wrapNamed(base, mapOf("Cookie" to "a=1"), "UA", "", adFilter = true, vod = true)!!
            val list = URL(proxied).readText()
            assertFalse(list.contains("ad-$tag"), "去广告照常（缓存不影响列表处理）")
            val segUrls = list.lines().filter { it.startsWith("http") }
            assertEquals(40, segUrls.size)
            assertTrue(segUrls.all { it.contains("c=1") }, "分片代理地址带点播缓存标记")
            // 播放器读第 1 片：走网络并写进缓存；预缓存线程往后预取
            assertEquals(seg.size, URL(segUrls[0]).readBytes().size)
            val deadline = System.currentTimeMillis() + 15_000
            while (System.currentTimeMillis() < deadline && (hits["/vod/$tag/seg5-$tag.ts"]?.get() ?: 0) == 0) Thread.sleep(100)
            assertTrue((hits["/vod/$tag/seg5-$tag.ts"]?.get() ?: 0) >= 1, "预缓存已经往后预取了第 6 片")
            // 再读第 1 片 / 第 6 片：命中磁盘缓存，上游不再被请求
            assertEquals(seg.size, URL(segUrls[0]).readBytes().size)
            Thread.sleep(300)
            val before5 = hits["/vod/$tag/seg5-$tag.ts"]!!.get()
            assertEquals(seg.size, URL(segUrls[5]).readBytes().size)
            assertEquals(1, hits["/vod/$tag/seg0-$tag.ts"]!!.get(), "第 1 片只从上游拉过一次")
            assertEquals(before5, hits["/vod/$tag/seg5-$tag.ts"]!!.get(), "第 6 片从缓存回")
            assertEquals(0, hits["/ads/x/ad-$tag.ts"]?.get() ?: 0, "删掉的广告片不预取")
        } finally {
            srv.stop(0)
        }
    }
}
