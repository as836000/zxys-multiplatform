package com.linas.zxys.data

/**
 * 0.4.5：导入更宽容——按「内容」认类型（不看链接后缀），单条链接做宽松归一化，拉不通 / 认不出时换几种写法再试。
 *
 * 用户实例：http://8.137.121.66:20241/（不带后缀，Content-Type text/plain，内容是 #EXTM3U 台单，
 * 头部带 catchup-source="?playbackbegin=${(b)yyyyMMddHHmmss}…"）。以前拉回后先走 ConfigText.unwrap，
 * 它把「第一个 { 之后」当成 JSON 截出来 →「内容不是有效的 JSON」。现在台单先认（四端同一份）。
 */
object ImportSniff {
    enum class Kind { Playlist, Json, CmsJson, CmsXml, PyScript, Html, Unknown }

    /** 按内容认类型。 */
    fun sniff(body0: String): Kind {
        val body = body0.removePrefix("\uFEFF").trimStart()
        if (body.isEmpty()) return Kind.Unknown
        if (isM3u(body)) return Kind.Playlist
        val head = body.take(400).lowercase()
        if (body.startsWith("{") || body.startsWith("[")) {
            val o = VodClient.cmsJsonObject(body)
            if (o != null && isCmsData(o)) return Kind.CmsJson
            return Kind.Json
        }
        if ((head.startsWith("<?xml") || head.startsWith("<rss")) && head.contains("<rss") && (head.contains("<list") || head.contains("<class"))) return Kind.CmsXml
        if (head.startsWith("<!doctype") || head.startsWith("<html") || head.contains("<head")) return Kind.Html
        if (body.contains("def homeContent(") && body.contains("def playerContent(")) return Kind.PyScript
        if (isTxtPlaylist(body)) return Kind.Playlist
        // JSONP / 前面混了字符的采集数据
        VodClient.cmsJsonObject(body)?.let { if (isCmsData(it)) return Kind.CmsJson }
        return Kind.Unknown
    }

    /** 采集接口返回的数据（不是配置）。 */
    fun isCmsData(o: kotlinx.serialization.json.JsonObject): Boolean =
        !o.has("sites") && !o.has("lives") && (o.has("list") || o.has("class")) && (o.has("code") || o.has("pagecount") || o.has("class"))

    /** m3u：#EXTM3U 开头，或前 64 行里有 #EXTINF。 */
    fun isM3u(body: String): Boolean {
        val t = body.removePrefix("\uFEFF").trimStart()
        if (t.startsWith("#EXTM3U", true)) return true
        return t.lineSequence().take(64).any { it.trimStart().startsWith("#EXTINF", true) }
    }

    /** txt 台单：有 #genre#，或能解析出台、且「名字,地址」行占非注释行的大半（网页 / 随便的文本不算）。 */
    fun isTxtPlaylist(body: String): Boolean {
        val t = body.removePrefix("\uFEFF").trimStart()
        if (t.startsWith("<") || t.startsWith("{") || t.startsWith("[")) return false
        if (t.contains("#genre#", true)) return PlaylistParser.parse(t, "x").isNotEmpty() || t.lineSequence().any { it.contains(",#genre#", true) }
        val lines = t.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") }.take(200).toList()
        if (lines.isEmpty()) return false
        val ok = lines.count { l ->
            val c = l.indexOf(',').let { if (it <= 0) l.indexOf('，') else it }
            c > 0 && PlaylistParser.isStreamUrl(l.substring(c + 1).trim().substringBefore('#').substringBefore('$').trim())
        }
        return ok > 0 && ok * 2 >= lines.size
    }

    /** m3u 头里的 EPG 地址（x-tvg-url / url-tvg，多个取第一个）；没有返回 ""。旧 WPF Live.cs ParseM3U 同款。 */
    fun tvgUrlOf(body: String): String {
        val first = body.removePrefix("\uFEFF").trimStart().lineSequence().firstOrNull()?.trim() ?: return ""
        if (!first.startsWith("#EXTM3U", true)) return ""
        for (m in Regex("([\\w-]+)=\"([^\"]*)\"").findAll(first)) {
            val k = m.groupValues[1].lowercase()
            if (k == "x-tvg-url" || k == "url-tvg") return m.groupValues[2].split(',').first().trim()
        }
        return ""
    }

    private const val TRAIL = "。，,;；、.!！?？)）]】」』》>\"'“”‘’`"
    private const val LEAD = "(（[【「『《<\"'“”‘’`"
    private val HOST_LIKE = Regex("^(localhost|\\d{1,3}(\\.\\d{1,3}){3}|[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?(\\.[A-Za-z0-9-]+)*\\.[A-Za-z]{2,})(:\\d{1,5})?([/?#].*)?$")
    private val IPV4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}(:\\d+)?([/?#].*)?$")

    /**
     * 单条链接的宽松整理（在 [ImportStore.normalizeImportText] 之后）：去两头的引号 / 括号、结尾的标点，
     * 去中间的空白，host 里的「。」当「.」，没写 http:// 的补上（IP / localhost 补 http，域名补 https，另一种在 [candidates] 里试）。
     * 不像链接的原样返回。
     */
    fun tidyUrl(s0: String): String {
        var s = s0.trim()
        if (s.isEmpty() || s.startsWith("{") || s.startsWith("[") || s.contains('\n')) return s0
        while (s.isNotEmpty() && s.first() in LEAD) s = s.substring(1).trim()
        // 结尾标点：链接末尾的 . ) 等极少是真内容；但查询串里的 ? = & 不动
        while (s.isNotEmpty() && s.last() in TRAIL) s = s.dropLast(1).trim()
        val noSpace = s.filterNot { it == ' ' || it == '\t' }
        val schemeEnd = noSpace.indexOf("://")
        val looksUrl = (schemeEnd in 2..8) || HOST_LIKE.matches(noSpace.replace('。', '.'))
        if (!looksUrl) {
            // 没写协议又丢了冒号（8.137.121.6620241）：修得回来就补 http://
            val repaired = repairGluedPort("http://" + noSpace, 7)
            return if (repaired != "http://" + noSpace) repaired else s
        }
        s = noSpace
        if (s.indexOf("://") !in 2..8) {
            val fixed = s.replace('。', '.')
            s = (if (IPV4.matches(fixed) || fixed.startsWith("localhost")) "http://" else "https://") + fixed
        }
        val se = s.indexOf("://") + 3
        // 0.4.19：手机推送偶发丢冒号，IP 与端口粘连（8.137.121.6620241 = 8.137.121.66:20241）。
        // 最后一段超过 255 且能拆出合法端口（末 5 位 / 末 4 位）时把冒号补回。
        s = repairGluedPort(s, se)
        val rest = s.substring(se)
        val hostEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) rest.length else it }
        val scheme = s.substring(0, se).lowercase()
        return scheme + rest.substring(0, hostEnd).replace('。', '.').trimEnd('.') + rest.substring(hostEnd)
    }

    private fun repairGluedPort(s: String, se: Int): String {
        val rest = s.substring(se)
        val hostEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) rest.length else it }
        val auth = rest.substring(0, hostEnd)
        if (':' in auth || '@' in auth) return s
        val parts = auth.split('.')
        if (parts.size != 4 || parts.any { it.isEmpty() || !it.all { ch -> ch.isDigit() } }) return s
        if (parts.take(3).any { it.toInt() > 255 }) return s
        val last = parts[3]
        if (last.length < 5 || last.toIntOrNull()?.let { it <= 255 } == true) return s
        for (portLen in 5 downTo 4) {
            if (last.length <= portLen) continue
            val octet = last.dropLast(portLen)
            val port = last.takeLast(portLen)
            if (octet.toInt() <= 255 && port.toInt() in 1..65535 && !port.startsWith("0")) {
                return s.substring(0, se) + parts.take(3).joinToString(".") + "." + octet + ":" + port + rest.substring(hostEnd)
            }
        }
        return s
    }

    /** 补了协议的（用户没写 http(s)://）。 */
    fun hadNoScheme(raw: String): Boolean {
        val t = raw.trim().filterNot { it == ' ' }
        val i = t.indexOf("://")
        return i !in 2..8
    }

    /**
     * 拉不通 / 认不出时依次再试的写法（第一个就是 [url] 本身）：
     * 1. 结尾 / 有无互换；2. …/api.php → …/api.php/provide/vod/、…/provide/vod → …/provide/vod/；
     * 3. 只写了域名（或 IP:端口）→ 再试 /api.php/provide/vod/（苹果 CMS 默认地址）；
     * 协议互换（http↔https）只在网络层失败时由调用方追加（见 [schemeSwapped]）。
     */
    fun candidates(url: String): List<String> {
        val out = LinkedHashSet<String>()
        out += url
        val q = url.indexOfAny(charArrayOf('?', '#'))
        val base = if (q < 0) url else url.substring(0, q)
        val tail = if (q < 0) "" else url.substring(q)
        val path = UrlUtil.pathOf(base)
        val lowerPath = path.lowercase()
        when {
            lowerPath.endsWith("/api.php") -> out += "$base/provide/vod/$tail"
            lowerPath.endsWith("/provide/vod") || lowerPath.endsWith("/provide/vod/at/xml") -> out += "$base/$tail"
        }
        if (tail.isEmpty()) {
            if (base.endsWith("/")) out += base.trimEnd('/') else out += "$base/"
        }
        if (path.isEmpty() || path == "/") out += base.trimEnd('/') + "/api.php/provide/vod/"
        return out.toList()
    }

    /** http ↔ https。 */
    fun schemeSwapped(url: String): String? = when {
        url.startsWith("https://", true) -> "http://" + url.substring(8)
        url.startsWith("http://", true) -> "https://" + url.substring(7)
        else -> null
    }
}
