package com.linas.zxys.engine

import com.linas.zxys.data.AdFilter
import com.linas.zxys.data.CacheKeys
import com.linas.zxys.data.PrefetchRequest
import com.linas.zxys.data.UrlUtil
import com.linas.zxys.data.platformCacheDir
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 0.4.11 桌面段落磁盘缓存（Windows Media Foundation / macOS AVPlayer 的点播都经本机代理 [HeaderProxy]，在代理里缓存）。
 * - 键 = [CacheKeys.of]（完整地址 + Cookie/Authorization 短哈希）；只缓存点播分片 / 文件（列表、直播不缓存）。
 * - 边转发边写临时文件，读完整个响应（长度对得上）才改名入库；中途断开就丢掉临时文件。
 * - LRU：按文件修改时间淘汰（命中时刷新时间）；上限 = 可用空间 10%，64MB–1GB；可用空间 < 500MB 不开。
 */
object SegmentDiskCache {
    private val dir: File by lazy { File(platformCacheDir().toString(), "seg-cache").apply { mkdirs() } }
    private val used = AtomicLong(-1)
    @Volatile var capBytes: Long = -1L
        private set

    @Synchronized
    private fun init() {
        if (used.get() >= 0) return
        val have = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".seg") }?.sumOf { it.length() } ?: 0L
        dir.listFiles()?.filter { it.name.endsWith(".tmp") }?.forEach { it.delete() }
        used.set(have)
        capBytes = CacheKeys.capBytes(dir.usableSpace + have, false)
    }

    val enabled: Boolean get() { init(); return capBytes > 0 }

    private fun name(key: String): String {
        val md = MessageDigest.getInstance("SHA-1").digest(key.toByteArray())
        return md.joinToString("") { "%02x".format(it) }
    }

    fun file(key: String): File? {
        if (!enabled) return null
        val f = File(dir, name(key) + ".seg")
        if (!f.isFile) return null
        f.setLastModified(System.currentTimeMillis())
        return f
    }

    fun has(key: String): Boolean = enabled && File(dir, name(key) + ".seg").isFile

    fun newTemp(key: String): File = File(dir, name(key) + "." + System.nanoTime() + ".tmp")

    fun commit(key: String, tmp: File) {
        val f = File(dir, name(key) + ".seg")
        if (f.isFile) { tmp.delete(); return }
        if (!tmp.renameTo(f)) { tmp.delete(); return }
        used.addAndGet(f.length())
        evict()
    }

    @Synchronized
    private fun evict() {
        if (used.get() <= capBytes) return
        val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".seg") }?.sortedBy { it.lastModified() } ?: return
        var cur = files.sumOf { it.length() }
        for (f in files) {
            if (cur <= capBytes * 9 / 10) break
            val len = f.length()
            if (f.delete()) cur -= len
        }
        used.set(cur)
    }

    fun usedBytes(): Long { init(); return used.get() }

    fun clear(): Long {
        init()
        var n = 0L
        dir.listFiles()?.forEach { val l = it.length(); if (it.delete()) n += l }
        used.set(0)
        return n
    }

    /** 边读边写：读到结尾且长度对得上（或长度未知）才入库。 */
    class Tee(src: InputStream, private val key: String, private val expected: Long, private val onClose: () -> Unit) : FilterInputStream(src) {
        private val tmp = newTemp(key)
        private val out = try { tmp.outputStream().buffered(256 * 1024) } catch (_: Throwable) { null }
        private var n = 0L
        private var done = false
        private var closed = false

        override fun read(): Int {
            val b = super.read()
            if (b < 0) finish() else { out?.write(b); n++ }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val r = super.read(b, off, len)
            if (r < 0) finish() else if (r > 0) { try { out?.write(b, off, r) } catch (_: Throwable) { }; n += r }
            return r
        }

        private fun finish() {
            if (done) return
            done = true
            try { out?.close() } catch (_: Throwable) { }
            if (out != null && n > 0 && (expected < 0 || n == expected)) commit(key, tmp) else tmp.delete()
        }

        override fun close() {
            if (closed) return
            closed = true
            if (!done) { done = true; try { out?.close() } catch (_: Throwable) { }; tmp.delete() }
            try { super.close() } finally { onClose() }
        }
    }
}

/**
 * 0.4.11 桌面预缓存 + 下集预载：一个低优先级后台线程，按顺序把「播放器正在读的分片之后」的分片写进 [SegmentDiskCache]。
 * 丝滑优先：播放器有分片正在从网络下（代理里 [clientDownloads] > 0）时预取暂停让路，一次只下一片。
 */
object SegmentPrefetcher {
    class Seg(val url: String, val durSec: Double)
    private class Session(val segs: List<Seg>, val headers: Map<String, String>)

    /** 媒体列表地址（代理里的上游地址）→ 分片表。 */
    private val sessions = ConcurrentHashMap<String, Session>()
    /** 分片地址 → 所在会话（播放器读到哪一片）。 */
    private val segIndex = ConcurrentHashMap<String, Pair<Session, Int>>()
    val clientDownloads = AtomicInteger(0)
    private val inflight = ConcurrentHashMap<String, CountDownLatch>()
    @Volatile private var playhead: Pair<Session, Int>? = null
    @Volatile private var nextEp: List<Seg> = emptyList()
    @Volatile private var nextHeaders: Map<String, String> = emptyMap()
    private val lock = Object()
    @Volatile private var started = false
    var aheadSeconds = 240.0

    fun onPlaylist(listUrl: String, segs: List<Seg>, headers: Map<String, String>) {
        if (segs.isEmpty()) return
        val s = Session(segs, headers)
        sessions[listUrl] = s
        if (sessions.size > 8) sessions.keys.firstOrNull()?.let { k -> sessions.remove(k)?.segs?.forEach { segIndex.remove(it.url) } }
        segs.forEachIndexed { i, sg -> segIndex[sg.url] = s to i }
    }

    /** 播放器请求了某一片：读到这里了，往后预取。 */
    fun onSegmentRequested(url: String) {
        val p = segIndex[url] ?: return
        playhead = p
        wake()
    }

    /** 等别人（预取线程）正在下的同一片下完（最多 [ms]），下完了返回 true。 */
    fun awaitInflight(key: String, ms: Long): Boolean {
        val l = inflight[key] ?: return false
        return try { l.await(ms, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { false }
    }

    fun queueNextEpisode(segs: List<Seg>, headers: Map<String, String>) {
        nextEp = segs; nextHeaders = headers
        wake()
    }

    private fun wake() {
        ensureThread()
        synchronized(lock) { lock.notifyAll() }
    }

    private fun ensureThread() {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
            Thread({ loop() }, "zxys-seg-prefetch").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
        }
    }

    private fun pickNext(): Pair<Seg, Map<String, String>>? {
        playhead?.let { (s, i) ->
            var acc = 0.0
            for (j in i + 1 until s.segs.size) {
                val sg = s.segs[j]
                acc += sg.durSec
                if (acc > aheadSeconds) break
                val key = CacheKeys.of(sg.url, s.headers)
                if (!SegmentDiskCache.has(key) && !inflight.containsKey(key)) return sg to s.headers
            }
        }
        for (sg in nextEp) {
            val key = CacheKeys.of(sg.url, nextHeaders)
            if (!SegmentDiskCache.has(key) && !inflight.containsKey(key)) return sg to nextHeaders
        }
        return null
    }

    private fun loop() {
        while (true) {
            try {
                if (!SegmentDiskCache.enabled) { Thread.sleep(60_000); continue }
                // 播放器有分片正在走网络：让路
                if (clientDownloads.get() > 0) { Thread.sleep(400); continue }
                val job = pickNext()
                if (job == null) { synchronized(lock) { lock.wait(5_000) }; continue }
                download(job.first.url, job.second)
            } catch (_: InterruptedException) {
                return
            } catch (_: Throwable) {
                try { Thread.sleep(1_000) } catch (_: InterruptedException) { return }
            }
        }
    }

    private val failed = ConcurrentHashMap<String, Long>()

    private fun download(url: String, headers: Map<String, String>) {
        val key = CacheKeys.of(url, headers)
        if ((failed[key] ?: 0L) > System.currentTimeMillis() - 60_000) { nextEp = nextEp.filter { it.url != url }; return }
        val latch = CountDownLatch(1)
        if (inflight.putIfAbsent(key, latch) != null) return
        try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 10_000
                readTimeout = 20_000
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
                if (headers.keys.none { it.equals("User-Agent", true) }) setRequestProperty("User-Agent", VlcjRuntime.BROWSER_UA)
            }
            if (conn.responseCode != 200) { failed[key] = System.currentTimeMillis(); conn.disconnect(); return }
            val len = conn.contentLengthLong
            SegmentDiskCache.Tee(conn.inputStream, key, len) {}.use { t ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    // 下到一半播放器开始走网络：慢下来让路（不中断，免得白下）
                    if (clientDownloads.get() > 0) Thread.sleep(50)
                    if (t.read(buf) < 0) break
                }
            }
        } catch (_: Throwable) {
            failed[key] = System.currentTimeMillis()
        } finally {
            inflight.remove(key)
            latch.countDown()
        }
    }

    /** 媒体列表正文 → 分片表（绝对地址；带 BYTERANGE 的列表不预取，键对不上）。 */
    fun parse(text: String, base: String): List<Seg> {
        if (!text.contains("#EXT-X-ENDLIST") || text.contains("#EXT-X-BYTERANGE")) return emptyList()
        val out = ArrayList<Seg>()
        var dur = 0.0
        for (raw in text.lines()) {
            val l = raw.trim()
            if (l.startsWith("#EXTINF:")) { dur = l.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0; continue }
            if (l.isEmpty() || l.startsWith("#")) continue
            val u = try { UrlUtil.resolve(base, l) } catch (_: Exception) { l }
            if (u.startsWith("http")) out += Seg(u, dur)
        }
        return out
    }

    /** MediaPrefetch.impl（桌面）：下集预载——拉列表（主列表跟到最高档）、去广告、开头 [PrefetchRequest.headSeconds] 秒排进预取。 */
    fun prefetchNext(r: PrefetchRequest) {
        val headers = LinkedHashMap<String, String>()
        r.headers.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) headers[k] = v }
        if (r.ua.isNotBlank() && headers.keys.none { it.equals("User-Agent", true) }) headers["User-Agent"] = r.ua
        if (r.referer.isNotBlank() && headers.keys.none { it.equals("Referer", true) }) headers["Referer"] = r.referer
        Thread({
            try {
                var (text, base) = fetchText(r.url, headers) ?: return@Thread
                if (text.contains("#EXT-X-STREAM-INF")) {
                    val sub = AdFilter.pickVariant(text) ?: return@Thread
                    val r2 = fetchText(UrlUtil.resolve(base, sub.trim()), headers) ?: return@Thread
                    text = r2.first; base = r2.second
                }
                val src = if (r.adFilter) AdFilter.filterPlaylist(text, base)?.takeIf { it.removed > 0 }?.text ?: text else text
                val segs = parse(src, base)
                var acc = 0.0
                val head = segs.takeWhile { acc += it.durSec; acc - it.durSec < r.headSeconds }
                queueNextEpisode(head, headers)
            } catch (_: Throwable) { }
        }, "zxys-next-ep").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
    }

    private fun fetchText(url: String, headers: Map<String, String>): Pair<String, String>? = try {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 8_000
            readTimeout = 10_000
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
            if (headers.keys.none { it.equals("User-Agent", true) }) setRequestProperty("User-Agent", VlcjRuntime.BROWSER_UA)
        }
        if (conn.responseCode !in 200..299) null else {
            val t = conn.inputStream.use { it.readBytes().decodeToString() }
            if (t.contains("#EXTM3U")) t to conn.url.toString() else null
        }
    } catch (_: Throwable) { null }

}
