package com.linas.zxys.engine

import com.linas.zxys.data.AdFilter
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

    /** 代理地址；代理起不来返回 null（调用方原样播）。 */
    fun wrap(url: String, headers: Map<String, String>, ua: String, ref: String, adFilter: Boolean): String? {
        val base = LocalProxyServer.address().ifBlank { return null }
        return proxied(base, url, packHeaders(headers, ua, ref), adFilter)
    }

    /**
     * 0.4.9：给系统原生播放器（Media Foundation / AVPlayer）用的代理地址：路径带上原地址的扩展名（/proxy/zx.m3u8?…），
     * 系统播放器按扩展名 / 类型挑解析器，没有扩展名会认不出 HLS。
     */
    fun wrapNamed(url: String, headers: Map<String, String>, ua: String, ref: String, adFilter: Boolean): String? {
        val base = LocalProxyServer.address().ifBlank { return null }
        val path = UrlUtil.pathOf(url).lowercase()
        val ext = path.substringAfterLast('/').substringAfterLast('.', "").takeIf { it.length in 2..5 && it.all { c -> c.isLetterOrDigit() } }
            ?: if (url.lowercase().contains("m3u8")) "m3u8" else "bin"
        return "$base/proxy/zx.$ext?do=zx&af=${if (adFilter) 1 else 0}&h=${enc(packHeaders(headers, ua, ref))}&u=${enc(url)}"
    }

    private fun proxied(base: String, url: String, packed: String, adFilter: Boolean): String =
        "$base/proxy?do=zx&af=${if (adFilter) 1 else 0}&h=${enc(packed)}&u=${enc(url)}"

    /** LocalProxyServer 的 handler：回 {code, mime, body, headers}。 */
    fun handle(params: MutableMap<String, String>): Array<Any?>? {
        if (params["do"] != "zx") return null
        val url = params["u"] ?: return arrayOf(400, "text/plain", "no url", null)
        val packed = params["h"] ?: ""
        val adFilter = params["af"] == "1"
        val hdr = unpackHeaders(packed)
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 10_000
            readTimeout = 30_000
            hdr.forEach { (k, v) -> setRequestProperty(k, v) }
            if (hdr.keys.none { it.equals("User-Agent", true) }) setRequestProperty("User-Agent", VlcjRuntime.BROWSER_UA)
            params["range"]?.let { setRequestProperty("Range", it) }
        }
        val code = conn.responseCode
        val type = conn.contentType ?: ""
        val finalUrl = conn.url.toString()
        val stream: InputStream? = try { if (code >= 400) conn.errorStream else conn.inputStream } catch (_: Exception) { null }
        val looksList = type.contains("mpegurl", true) || UrlUtil.pathOf(finalUrl).lowercase().endsWith(".m3u8") ||
            UrlUtil.pathOf(url).lowercase().endsWith(".m3u8")
        if (code in 200..299 && looksList && stream != null) {
            val text = stream.use { it.readBytes().decodeToString() }
            if (text.contains("#EXTM3U")) {
                val base = LocalProxyServer.address()
                val filtered = if (adFilter && !text.contains("#EXT-X-STREAM-INF")) AdFilter.filterPlaylist(text, finalUrl)?.takeIf { it.removed > 0 }?.text else null
                // 0.4.10「不清晰」：主列表只留最高清一档（≤1080p 优先，同 fix14/15 / 安卓 AdFilter.pickVariant），
                // Media Foundation / AVPlayer 不再从低码率起步、网一抖就一直糊着
                val src = filtered ?: if (text.contains("#EXT-X-STREAM-INF")) AdFilter.topVariantOnly(text) else text
                val out = rewrite(src, finalUrl) { proxied(base, it, packed, adFilter) }
                return arrayOf(200, "application/vnd.apple.mpegurl", out, null)
            }
            return arrayOf(code, type.ifBlank { "application/octet-stream" }, text, null)
        }
        val extra = LinkedHashMap<String, String>()
        listOf("Content-Length", "Content-Range", "Accept-Ranges").forEach { h -> conn.getHeaderField(h)?.let { extra[h] = it } }
        return arrayOf(code, type.ifBlank { "application/octet-stream" }, stream, extra)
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

    private fun abs(base: String, ref: String): String = try { UrlUtil.resolve(base, ref) } catch (_: Exception) { ref }
}
