package com.linas.zxys.engine

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.linas.zxys.data.AdFilter
import com.linas.zxys.data.PrefetchRequest
import com.linas.zxys.data.UrlUtil
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * 0.4.11：安卓 OkHttp 数据源（ExoPlayer 播放 / 预取共用同一套头）+ 下集预载。
 */
@OptIn(UnstableApi::class)
object AndroidPrefetch {
    private val client: OkHttpClient by lazy {
        val b = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
        val sf = TlsTrust.socketFactory()
        val tm = TlsTrust.trustManager()
        if (sf != null && tm != null) b.sslSocketFactory(sf, tm)
        b.build()
    }

    /** 请求头整理：UA 单独设，其余默认头；返回 (头, UA)。 */
    fun normalize(headers: Map<String, String>, ua: String, referer: String): Pair<Map<String, String>, String?> {
        val h = LinkedHashMap<String, String>()
        headers.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) h[k] = v }
        fun has(n: String) = h.keys.any { it.equals(n, true) }
        if (ua.isNotBlank() && !has("User-Agent")) h["User-Agent"] = ua
        if (referer.isNotBlank() && !has("Referer")) h["Referer"] = referer
        val u = h.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value
        h.keys.filter { it.equals("User-Agent", true) }.forEach { h.remove(it) }
        return h to u
    }

    fun httpFactory(headers: Map<String, String>, ua: String?): DataSource.Factory {
        val f = OkHttpDataSource.Factory(client).setDefaultRequestProperties(headers)
        if (!ua.isNullOrBlank()) f.setUserAgent(ua)
        return f
    }

    @Volatile private var nextJob: Future<*>? = null
    @Volatile private var nextUrl: String = ""

    /** MediaPrefetch.impl：下集预载。拉列表 + 去广告预处理（AdFilter 记住结果）+ 开头 [PrefetchRequest.headSeconds] 秒分片进磁盘缓存。 */
    fun prefetch(r: PrefetchRequest) {
        if (r.url == nextUrl && nextJob?.isDone == false) return
        nextJob?.cancel(true)
        nextUrl = r.url
        val (hdr, ua) = normalize(r.headers, r.ua, r.referer)
        nextJob = MediaCache.prefetchExecutor.submit {
            try { run(r, hdr, ua) } catch (_: Throwable) { }
        }
    }

    private fun run(r: PrefetchRequest, hdr: Map<String, String>, ua: String?) {
        val low = r.url.substringBefore('?').lowercase()
        val isHls = low.endsWith(".m3u8") || low.contains(".m3u8")
        val http = httpFactory(hdr, ua)
        val stop = { Thread.currentThread().isInterrupted }
        if (!isHls) {
            // 普通文件（mp4 等）：开头 8MB
            MediaCache.cacheBlocking(http, hdr, r.url, 0, 8L * 1024 * 1024, stop)
            return
        }
        // 1) 去广告预处理（下集起播直接用记住的本地列表，省掉拉列表 + 过滤最多 6 秒）
        val playUrl = if (r.adFilter) kotlinx.coroutines.runBlocking {
            AdFilter.preparePrefetch(r.url, ua ?: "", hdr.entries.firstOrNull { it.key.equals("Referer", true) }?.value ?: "")
        } else r.url
        if (stop()) return
        // 2) 媒体列表（本地去广告列表 / 主列表跟到选中的那一档）
        var (text, base) = readList(playUrl, hdr, ua) ?: return
        if (text.contains("#EXT-X-STREAM-INF")) {
            val sub = AdFilter.pickVariant(text) ?: return
            val abs = UrlUtil.resolve(base, sub.trim())
            val r2 = readList(abs, hdr, ua) ?: return
            text = r2.first; base = r2.second
        }
        if (r.headSeconds <= 0) return
        // 3) 开头几片进缓存（不带 BYTERANGE 的整片；带的跳过，免得键对不上）
        if (text.contains("#EXT-X-BYTERANGE")) return
        // 直播（无ENDLIST）起播在列表尾部live edge，预载尾部最后几片；点播预载开头
        val segs = mutableListOf<Pair<String, Double>>()
        var dur = 0.0
        for (raw in text.lines()) {
            val l = raw.trim()
            if (l.startsWith("#EXTINF:")) { dur = l.substringAfter(':').substringBefore(',').toDoubleOrNull() ?: 0.0; continue }
            if (l.isEmpty() || l.startsWith("#")) continue
            val seg = try { UrlUtil.resolve(base, l) } catch (_: Exception) { l }
            if (seg.startsWith("http")) segs.add(seg to dur)
        }
        val liveList = !text.contains("#EXT-X-ENDLIST")
        var acc = 0.0
        val pick = if (liveList) segs.asReversed() else segs
        for ((seg, d) in pick) {
            if (stop()) return
            MediaCache.cacheBlocking(http, hdr, seg, 0, androidx.media3.common.C.LENGTH_UNSET.toLong(), stop)
            acc += d
            if (acc >= r.headSeconds) break
        }
    }

    private fun readList(url: String, hdr: Map<String, String>, ua: String?): Pair<String, String>? {
        if (url.startsWith("file:")) {
            val path = url.removePrefix("file://")
            return try { java.io.File(path).readText() to url } catch (_: Throwable) { null }
        }
        val rb = Request.Builder().url(url)
        hdr.forEach { (k, v) -> rb.header(k, v) }
        if (!ua.isNullOrBlank()) rb.header("User-Agent", ua)
        return try {
            client.newCall(rb.build()).execute().use { resp ->
                if (!resp.isSuccessful) null else {
                    val body = resp.body?.string() ?: return null
                    if (!body.contains("#EXTM3U")) null else body to resp.request.url.toString()
                }
            }
        } catch (_: Throwable) { null }
    }
}
