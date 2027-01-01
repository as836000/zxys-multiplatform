package com.linas.zxys.engine

import com.linas.zxys.data.AdFilter
import com.linas.zxys.data.CacheKeys
import com.linas.zxys.data.UrlUtil
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 3期：桌面请求头代理（挂在 jvmShared 的 [LocalProxyServer] 上，/proxy?do=zx…）。
 *
 * libVLC 3 只认 UA / Referer（Basic 认证能嵌进 URL），别的头（Cookie、Origin、Authorization: Bearer、自定义 X-…）
 * 传不进去。需要这些头的流交给本机 127.0.0.1 代理：代理带全头去拉，m3u8 里的分片 / 子列表 / 密钥地址
 * 全改写成代理地址（同一套头）；点播的媒体列表在这里顺手去广告（AdFilter.filterPlaylist，直播原样）。
 * 桌面不跑 jar，LocalProxyServer.handler 空着，这里占用它；以后桌面若接 jar 代理，按 do= 分流即可。
 */
object HeaderProxy {
    private val SKIP = setOf("user-agent", "referer", "host", "content-length", "connection", "accept-encoding", "range")

    /** VLC 自己塞不进去、需要代理的头。 */
    fun extraHeaders(headers: Map<String, String>): Map<String, String> = headers.filter { (k, v) ->
        val lk = k.lowercase()
        v.isNotBlank() && lk !in SKIP && !(lk == "authorization" && v.startsWith("Basic "))
    }

    @Synchronized
    fun ensureInstalled(): Boolean {
        if (LocalProxyServer.handler == null) LocalProxyServer.handler = { handle(it) }
        return LocalProxyServer.ensureStarted() > 0
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    /** 头编码成一行（名\t值\n…），放进 query 的 h=。 */
    private fun packHeaders(headers: Map<String, String>, ua: String, ref: String): String {
        val all = LinkedHashMap<String, String>()
        headers.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) all[k] = v }
        if (ua.isNotBlank() && all.keys.none { it.equals("User-Agent", true) }) all["User-Agent"] = ua
        if (ref.isNotBlank() && all.keys.none { it.equals("Referer", true) }) all["Referer"] = ref
        return all.entries.joinToString("\n") { "${it.key}\t${it.value}" }
    }

    private fun unpackHeaders(s: String): Map<String, String> = s.split('\n').mapNotNull {
        val i = it.indexOf('\t'); if (i <= 0) null else it.substring(0, i) to it.substring(i + 1)
    }.toMap()

    /** 代理地址；代理起不来返回 null（调用方原样播）。
     * 0.4.28：[cache]=点播会话（c=1，分片进段落磁盘缓存 / 预取水位，暂停时预取继续补）；只有点播 HLS 传 true，直播/普通文件保持 false。 */
    fun wrap(url: String, headers: Map<String, String>, ua: String, ref: String, adFilter: Boolean, cache: Boolean = false): String? {
        val base = LocalProxyServer.address().ifBlank { return null }
        return proxied(base, url, packHeaders(headers, ua, ref), adFilter, cache)
    }

    /**
     * 0.4.9：给系统原生播放器（Media Foundation / AVPlayer）用的代理地址：路径带上原地址的扩展名（/proxy/zx.m3u8?…），
     * 系统播放器按扩展名 / 类型挑解析器，没有扩展名会认不出 HLS。
     */
    fun wrapNamed(url: String, headers: Map<String, String>, ua: String, ref: String, adFilter: Boolean, vod: Boolean = adFilter): String? {
        val base = LocalProxyServer.address().ifBlank { return null }
        val path = UrlUtil.pathOf(url).lowercase()
        val ext = path.substringAfterLast('/').substringAfterLast('.', "").takeIf { it.length in 2..5 && it.all { c -> c.isLetterOrDigit() } }
            ?: if (url.lowercase().contains("m3u8")) "m3u8" else "bin"
        return "$base/proxy/zx.$ext?do=zx&af=${if (adFilter) 1 else 0}&c=${if (vod) 1 else 0}&h=${enc(packHeaders(headers, ua, ref))}&u=${enc(url)}"
    }

    /** c=1：点播会话（分片可进段落磁盘缓存 / 预缓存）。 */
    private fun proxied(base: String, url: String, packed: String, adFilter: Boolean, cache: Boolean = false): String =
        "$base/proxy?do=zx&af=${if (adFilter) 1 else 0}&c=${if (cache) 1 else 0}&h=${enc(packed)}&u=${enc(url)}"

    /** LocalProxyServer 的 handler：回 {code, mime, body, headers}。 */
    fun handle(params: MutableMap<String, String>): Array<Any?>? {
        if (params["do"] != "zx") return null
        val url = params["u"] ?: return arrayOf(400, "text/plain", "no url", null)
        val packed = params["h"] ?: ""
        val adFilter = params["af"] == "1"
        val hdr = unpackHeaders(packed)
        val cacheOn = params["c"] == "1"
        // 0.4.11 段落磁盘缓存：点播分片 / 文件先查缓存（预缓存线程下好的、或之前看过的），命中直接从硬盘回（Range 由 writeResult 补 206）
        val cacheKey = if (cacheOn && CacheKeys.cacheable(url, false) && SegmentDiskCache.enabled) CacheKeys.of(url, hdr) else null
        if (cacheKey != null) {
            SegmentPrefetcher.onSegmentRequested(url)
            val f = SegmentDiskCache.file(cacheKey)
                ?: if (SegmentPrefetcher.awaitInflight(cacheKey, 15_000)) SegmentDiskCache.file(cacheKey) else null
            if (f != null) return arrayOf(200, guessType(url), java.io.FileInputStream(f), mapOf("Content-Length" to f.length().toString()))
        }
        // 01-01：手动跟重定向（HttpURLConnection 不跟 http->https 跨协议，Location 又被丢弃，
        // 原生内核拿到无 Location 的 3xx 空体无限转圈）。最多 5 跳，跨 host 丢 Cookie/Authorization。
        var conn: HttpURLConnection? = null
        var curUrl = encodeUrlPath(url)
        var curHdr = hdr
        var hops = 0
        while (true) {
            val c = (URL(curUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 8_000
                readTimeout = 20_000
                curHdr.forEach { (k, v) -> setRequestProperty(k, v) }
                if (curHdr.keys.none { it.equals("User-Agent", true) }) setRequestProperty("User-Agent", VlcjRuntime.BROWSER_UA)
                params["range"]?.let { setRequestProperty("Range", it) }
            }
            val rc = c.responseCode
            val loc = c.getHeaderField("Location")
            if (rc in 301..308 && rc != 304 && !loc.isNullOrBlank() && hops < 5) {
                val next = try { URL(URL(curUrl), loc).toString() } catch (_: Exception) { loc }
                val crossHost = try { URL(next).host != URL(curUrl).host } catch (_: Exception) { true }
                if (crossHost) curHdr = curHdr.filterKeys { !it.equals("Cookie", true) && !it.equals("Authorization", true) }
                runCatching { c.disconnect() }
                curUrl = encodeUrlPath(next); hops++; continue
            }
            conn = c; break
        }
        val conn2 = conn!!
        val code = conn2.responseCode
        val type = conn2.contentType ?: ""
        val finalUrl = conn2.url.toString()
        val stream: InputStream? = try { if (code >= 400) conn2.errorStream else conn2.inputStream } catch (_: Exception) { null }
        val looksList = type.contains("mpegurl", true) || UrlUtil.pathOf(finalUrl).lowercase().endsWith(".m3u8") ||
            UrlUtil.pathOf(url).lowercase().endsWith(".m3u8")
        if (code in 200..299 && looksList && stream != null) {
            val text = stream.use { it.readBytes().decodeToString() }
            if (text.contains("#EXTM3U")) {
                val base = LocalProxyServer.address()
                val filtered = if (adFilter && !text.contains("#EXT-X-STREAM-INF")) AdFilter.filterPlaylist(text, finalUrl)?.takeIf { it.removed > 0 }?.text else null
                // 0.4.25：主列表多档原样保留交给播放器自适应升降（不再只留最高清——慢源硬拉最高档必卡）；
                // 子列表随后仍逐个过本代理，照样走上面的 filterPlaylist 去广告。
                val src = filtered ?: text
                // 0.4.11 预缓存：点播媒体列表记下分片表（绝对地址），播放器读到哪片就往后预取
                if (cacheOn && SegmentDiskCache.enabled && !src.contains("#EXT-X-STREAM-INF")) SegmentPrefetcher.onPlaylist(url, SegmentPrefetcher.parse(src, finalUrl), hdr)
                val out = rewrite(src, finalUrl) { proxied(base, it, packed, adFilter, cacheOn) }
                return arrayOf(200, "application/vnd.apple.mpegurl", out, null)
            }
            return arrayOf(code, type.ifBlank { "application/octet-stream" }, text, null)
        }
        val extra = LinkedHashMap<String, String>()
        listOf("Content-Length", "Content-Range", "Accept-Ranges").forEach { h -> conn2.getHeaderField(h)?.let { extra[h] = it } }
        val range = params["range"]?.trim()
        val whole = range == null || range == "bytes=0-"
        // 整段 200 → 边转发边写缓存；播放器正在走网络时预取线程让路（clientDownloads）
        val body: InputStream? = if (cacheKey != null && code == 200 && whole && stream != null && !looksList) {
            SegmentPrefetcher.clientDownloads.incrementAndGet()
            SegmentDiskCache.Tee(stream, cacheKey, conn2.contentLengthLong) { SegmentPrefetcher.clientDownloads.decrementAndGet() }
        } else stream
        return arrayOf(code, type.ifBlank { "application/octet-stream" }, body, extra)
    }

    /** m3u8 逐行改写：分片/子列表行、#EXT-X-KEY / #EXT-X-MAP / #EXT-X-MEDIA 的 URI= 都换成代理地址（先转绝对）。 */
    fun rewrite(text: String, base: String, map: (String) -> String): String {
        val sb = StringBuilder()
        for (raw in text.lines()) {
            val l = raw.trim()
            when {
                l.isEmpty() -> {}
                l.startsWith("#") -> sb.append(
                    if (l.contains("URI=\"")) l.replace(Regex("URI=\"([^\"]+)\"")) { m ->
                        val u = m.groupValues[1]
                        if (u.startsWith("data:", true) || u.startsWith("skd:", true)) m.value else "URI=\"${map(abs(base, u))}\""
                    } else l
                ).append('\n')
                else -> sb.append(map(abs(base, l))).append('\n')
            }
        }
        return sb.toString()
    }

    /** URL 路径里未编码的中文/空格补百分号编码（保留已有 %XX 与 query 原样）。 */
    fun encodeUrlPath(url: String): String {
        val q = url.indexOf('?'); val head = if (q >= 0) url.substring(0, q) else url
        val tail = if (q >= 0) url.substring(q) else ""
        val sb = StringBuilder()
        for (ch in head) {
            if (ch.code > 127 || ch == ' ') {
                for (b in ch.toString().toByteArray(Charsets.UTF_8)) sb.append('%').append("%02X".format(b.toInt() and 0xFF))
            } else sb.append(ch)
        }
        return sb.toString() + tail
    }

    private fun guessType(url: String): String = when (UrlUtil.pathOf(url).substringAfterLast('.', "").lowercase()) {
        "ts" -> "video/mp2t"
        "mp4", "m4s", "m4v" -> "video/mp4"
        "aac" -> "audio/aac"
        "key" -> "application/octet-stream"
        else -> "application/octet-stream"
    }

    private fun abs(base: String, ref: String): String = try { UrlUtil.resolve(base, ref) } catch (_: Exception) { ref }
}
