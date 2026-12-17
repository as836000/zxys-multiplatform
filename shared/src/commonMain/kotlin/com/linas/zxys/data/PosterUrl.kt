package com.linas.zxys.data

/**
 * 0.4.20：海报地址整理（四端共用）。首页推荐 / 列表海报常常不出图，原因有几类，这里统一处理：
 *  - 片源给的不是完整 http 地址：`//img.x.com/a.jpg`（协议相对）、`/upload/vod/a.jpg`（站内相对）、
 *    `mac://…` / `mac:https://…`（MacCMS 前缀）——照旧 WPF Img.Normalize：// 补 https:、去 mac: 前缀；
 *    站内相对地址按该源接口地址的站点补全（[absolutize]，VodClient 解析时调）。
 *  - TVBox 爬虫常见写法 `https://x/a.jpg@Referer=https://y/@User-Agent=…`：以前整串当地址去请求，必然 404；
 *    现在拆成地址 + 请求头（[candidates]）。
 *  - 地址里有空格 / 中文：按 UTF-8 百分号编码（Ktor/OkHttp 拼不出这种地址会直接报错）。
 *  - 0.4.19 起 vod_pic / thumb / original / slide 用 | 连起来逐个试（用户写的兜底链），这里按 | 拆开。
 * 默认 UA 由图片专用 Http 客户端补（[Http.imageClient]），这里只给片源自己带的头。
 */
object PosterUrl {
    data class Candidate(val url: String, val headers: Map<String, String> = emptyMap())

    private val headerMark = Regex("@(Referer|User-Agent|Cookie|Origin|Headers)=", RegexOption.IGNORE_CASE)

    /** 单条地址 → 能请求的 http(s) 地址；整理不出来回 ""。base = 该源接口地址（补站内相对地址用，可空）。 */
    fun normalize(raw: String, base: String = ""): String {
        var u = raw.trim().trim('"', '\'')
        if (u.isEmpty()) return ""
        // MacCMS「mac://xxx」/「mac:https://…」前缀（旧 WPF Img.Normalize）
        if (u.startsWith("mac:", ignoreCase = true)) {
            u = u.substring(4)
            if (!u.startsWith("http", ignoreCase = true)) u = "//" + u.trimStart('/')
        }
        u = when {
            u.startsWith("//") -> "https:$u"
            u.startsWith("http://", true) || u.startsWith("https://", true) -> u
            u.contains("://") -> return "" // data: / file: / 其它协议的不要
            u.startsWith("data:", true) -> return ""
            else -> resolveRelative(u, base) ?: return ""
        }
        return encodeUnsafe(u)
    }

    /** 站内相对地址按 base（接口地址）的站点补全；base 不是 http 地址就回 null。 */
    private fun resolveRelative(path: String, base: String): String? {
        val b = base.trim()
        if (!(b.startsWith("http://", true) || b.startsWith("https://", true))) return null
        val schemeEnd = b.indexOf("://") + 3
        val hostEnd = b.indexOf('/', schemeEnd).let { if (it < 0) b.length else it }
        val origin = b.substring(0, hostEnd).substringBefore('?').substringBefore('#')
        return if (path.startsWith("/")) origin + path
        else {
            // 「upload/a.jpg」这种：按接口所在目录补（同浏览器相对地址规则）
            val dirPath = b.substring(hostEnd).substringBefore('?').substringBefore('#').substringBeforeLast('/', "")
            "$origin$dirPath/$path"
        }
    }

    /** 空格、中文等非 ASCII、控制字符 → %XX（UTF-8）；已有的 %XX 和 URL 保留字符不动。 */
    internal fun encodeUnsafe(u: String): String {
        if (u.all { it.code in 0x21..0x7E && it != '"' && it != '<' && it != '>' && it != '\\' && it != '^' && it != '`' && it != '{' && it != '}' && it != '|' }) return u
        val sb = StringBuilder()
        for (ch in u) {
            val code = ch.code
            if (code in 0x21..0x7E && ch !in "\"<>\\^`{}|") sb.append(ch)
            else if (ch == '\r' || ch == '\n' || ch == '\t') continue
            else for (b in ch.toString().encodeToByteArray()) {
                val v = b.toInt() and 0xFF
                sb.append('%').append("0123456789ABCDEF"[v shr 4]).append("0123456789ABCDEF"[v and 15])
            }
        }
        return sb.toString()
    }

    /** 「地址@Referer=…@User-Agent=…」→ 地址 + 请求头。没有 @头 就原样。 */
    fun splitHeaders(raw: String): Pair<String, Map<String, String>> {
        val m = headerMark.find(raw) ?: return raw to emptyMap()
        val url = raw.substring(0, m.range.first)
        val rest = raw.substring(m.range.first)
        val headers = linkedMapOf<String, String>()
        val marks = headerMark.findAll(rest).toList()
        for ((i, mk) in marks.withIndex()) {
            val end = if (i + 1 < marks.size) marks[i + 1].range.first else rest.length
            val value = rest.substring(mk.range.last + 1, end).trim()
            if (value.isEmpty()) continue
            when (mk.groupValues[1].lowercase()) {
                "referer" -> headers["Referer"] = value
                "user-agent" -> headers["User-Agent"] = value
                "cookie" -> headers["Cookie"] = value
                "origin" -> headers["Origin"] = value
                "headers" -> parseJsonObjectOrNull(value)?.let { o ->
                    for ((k, v) in o) {
                        val s = (v as? kotlinx.serialization.json.JsonPrimitive)?.content ?: continue
                        if (k.isNotBlank() && s.isNotBlank()) headers[k] = s
                    }
                }
            }
        }
        return url to headers
    }

    /**
     * 一个 pic 字段（可能 | 连了几个）→ 依次要试的地址（去重保序）。每条：原地址；再协议互换（老盒子 https 握手不过时试 http）；
     * .webp 再试 .jpg（0.4.19 用户写的兜底链，原样保留）。
     */
    fun candidates(raw: String, base: String = ""): List<Candidate> {
        val out = LinkedHashMap<String, Candidate>()
        for (part in raw.split('|').map { it.trim() }.filter { it.isNotBlank() }) {
            val (u0, headers) = splitHeaders(part)
            val u = normalize(u0, base)
            if (u.isEmpty()) continue
            fun add(x: String) { if (x !in out) out[x] = Candidate(x, headers) }
            add(u)
            val swapped = when {
                u.startsWith("https://", true) -> "http://" + u.substring(8)
                u.startsWith("http://", true) -> "https://" + u.substring(7)
                else -> u
            }
            add(swapped)
            if (u.lowercase().substringBefore('?').endsWith(".webp")) {
                val webp = Regex("(?i)\\.webp(?=\\?|$)")
                add(u.replace(webp, ".jpg"))
                add(swapped.replace(webp, ".jpg"))
            }
        }
        return out.values.toList()
    }

    /**
     * 高清背景链：一条图地址 → 尺寸升级版在前、原图兜底（| 分隔，逐条试，升级版 404 自动退原图）。
     * 认常见小图写法：TMDB /w185/、?w=300、/300x450/、_thumb/_small 后缀。
     */
    fun hdChain(raw: String): String {
        val out = LinkedHashSet<String>()
        for (part in raw.split('|').map { it.trim() }.filter { it.isNotBlank() }) {
            val (u, headers) = splitHeaders(part)
            val suffix = part.substring(u.length)
            hdVariants(u).forEach { out.add(it + suffix) }
            if (headers.isEmpty()) out.add(part)
        }
        return out.joinToString("|")
    }

    private fun hdVariants(u: String): List<String> {
        val out = LinkedHashSet<String>()
        var v = u
        // TMDB 式 /w185/ /w342/ /w500/ → /w1280/
        v = Regex("/w(\\d{2,4})/").replace(v) { m ->
            if (m.groupValues[1].toInt() < 1280) "/w1280/" else m.value
        }
        // ?w=300 / &width=300 → 1280；高同步放大到 720
        v = Regex("([?&](?:w|width)=)(\\d+)").replace(v) { m ->
            if (m.groupValues[2].toInt() < 1280) m.groupValues[1] + "1280" else m.value
        }
        v = Regex("([?&](?:h|height)=)(\\d+)").replace(v) { m ->
            if (m.groupValues[2].toInt() < 720) m.groupValues[1] + "720" else m.value
        }
        // /300x450/ → /1280x720/
        v = Regex("/(\\d{2,4})x(\\d{2,4})/").replace(v) { m ->
            if (m.groupValues[1].toInt() < 1280) "/1280x720/" else m.value
        }
        // 豆瓣小图 /photo/s_ratio_poster/ → 大图
        v = v.replace("/photo/s_ratio_poster/", "/photo/l_ratio_poster/")
        // OSS/七牛裁剪参数整段去掉试原图（x-oss-process / imageView2）
        v = Regex("([?&])(x-oss-process|imageView2)=[^&]*&?").replace(v) { m -> if (m.groupValues[1] == "?") "?" else "" }
            .trimEnd('?', '&')
        if (v != u) out.add(v)
        // _thumb / -small 后缀去掉试原图
        val noThumb = Regex("(?i)([_-](thumb|small|mini|mobile)|!thumbnail|@thumb)(?=\\.[a-z0-9]+(?:\\?|$)|$)").replace(u, "")
        if (noThumb != u) out.add(noThumb)
        out.add(u)
        return out.toList()
    }

    /** 第一条能请求的地址（投屏 / 大图等只要一条的地方用）。 */
    fun first(raw: String): String = candidates(raw).firstOrNull()?.url.orEmpty()

    /**
     * 解析片源列表时调：pic 字段里每一段（| 分隔）的站内相对地址按接口站点补全，@头原样保留。
     * 已经是完整地址的不动（显示时再 [normalize]）。
     */
    fun absolutize(pic: String, base: String): String {
        if (pic.isBlank() || base.isBlank()) return pic
        return pic.split('|').joinToString("|") { part ->
            val (u, _) = splitHeaders(part.trim())
            val t = u.trim()
            val relative = t.isNotEmpty() && !t.startsWith("//") && !t.contains("://") && !t.startsWith("mac:", true) && !t.startsWith("data:", true)
            if (!relative) part.trim()
            else {
                val abs = resolveRelative(t, base) ?: return@joinToString part.trim()
                abs + part.trim().substring(u.length)
            }
        }
    }

    /** 下载回来的字节像不像一张图（探测首页源用）：看魔数，或 Content-Type 是 image 类型。 */
    fun looksLikeImage(bytes: ByteArray, contentType: String?): Boolean {
        if (bytes.size < 12) return false
        fun b(i: Int) = bytes[i].toInt() and 0xFF
        val magic = when {
            b(0) == 0xFF && b(1) == 0xD8 -> true                                     // JPEG
            b(0) == 0x89 && b(1) == 0x50 && b(2) == 0x4E && b(3) == 0x47 -> true      // PNG
            b(0) == 0x47 && b(1) == 0x49 && b(2) == 0x46 -> true                     // GIF
            b(0) == 0x52 && b(1) == 0x49 && b(2) == 0x46 && b(3) == 0x46 &&
                b(8) == 0x57 && b(9) == 0x45 && b(10) == 0x42 && b(11) == 0x50 -> true // RIFF....WEBP
            b(0) == 0x42 && b(1) == 0x4D -> true                                     // BMP
            b(4) == 0x66 && b(5) == 0x74 && b(6) == 0x79 && b(7) == 0x70 -> true      // ftyp（AVIF/HEIC）
            else -> false
        }
        if (magic) return true
        val ct = contentType.orEmpty().lowercase()
        // 有的图床回 image 类型但前面带了几个字节的垃圾，Coil 照样能解大多数；HTML 错误页一律不算
        return ct.startsWith("image/") && !(b(0) == '<'.code)
    }
}
