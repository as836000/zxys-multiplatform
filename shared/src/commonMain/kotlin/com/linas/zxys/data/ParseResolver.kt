package com.linas.zxys.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 0.4.17：TVBox parses 解析接口（旧版 12.52 同款移植）。爬虫 parse=1 返回的是会员站页面链接
 * （爱奇艺/腾讯/优酷/芒果），WebView 硬嗅探解不出来，得先过解析接口：
 * type 1 是 JSON 接口（GET 后回包里带 url 直链），type 0 是网页解析
 * （把解析链接拼在页面链接前面，交给 WebView 嗅探）。OK 的 ParseJob 同款分工。
 *
 * 接口来源两路：① 导入的接口配置里带 parses 数组时存下来（ImportStore）；
 * ② 配置没带时用下面 DEFAULTS 默认线路。解析线路主维护在采集站订阅里
 * （订阅 config 输出 parses，导入的排前面），这里只留一条垫底：
 * 原 sharpnav 五条里 xmflv.com、hls.one 已关站，xmflv.cc 连不上，nnxv 未验证，
 * 2026-12-23 Lin 定死线全剪、只剩 789jiexi 一条。设置页可关默认线路。
 *
 * type 0 四端统一走静态解析队列（resolvePage）：抓解析页、跟 iframe、
 * 复刻页面 JS 的取流请求（Artplayer 模板的 api.php + AES 解密），
 * iOS / 桌面没有 WebView 嗅探也能播平台线；安卓详情页首点仍走 WebView 嗅探队列。
 */
data class ParseApi(
    val name: String,
    val type: Int,
    val url: String,
    val flags: List<String> = emptyList(),
    val builtin: Boolean = false
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("name", name)
        put("type", type)
        put("url", url)
        put("flag", JsonArray(flags.map { kotlinx.serialization.json.JsonPrimitive(it) }))
    }

    companion object {
        fun fromJson(o: JsonObject): ParseApi {
            val flagArr = o.optJSONArray("flag")
            val flags = if (flagArr != null) {
                (0 until flagArr.size).map { flagArr.optString(it).trim() }.filter { it.isNotEmpty() }
            } else {
                // flag 也可能是单个字符串，容错拆开。
                o.optString("flag").split(",", "，", " ").map { it.trim() }.filter { it.isNotEmpty() }
            }
            return ParseApi(
                name = o.optString("name").trim(),
                type = o.optInt("type", 0),
                url = o.optString("url").trim(),
                flags = flags
            )
        }
    }
}

object ParseResolver {

    // 默认线路覆盖的会员站标记（与公开配置 parses 的 ext.flag 同款写法）。
    private val DEFAULT_FLAGS = listOf(
        "qq", "腾讯", "qiyi", "iqiyi", "爱奇艺", "奇艺",
        "youku", "优酷", "mgtv", "芒果", "bilibili", "哔哩", "acfun",
        "sohu", "搜狐", "letv", "乐视", "pptv"
    )

    // 默认解析线路只剩 789 一条（type 0 网页解析，见文件头注释）；新线路从采集站订阅 parses 进来排它前面。
    val DEFAULTS = listOf(
        ParseApi("解析 789jiexi", 0, "https://jx.789jiexi.com/?url=", DEFAULT_FLAGS, builtin = true)
    )

    /** 接口配置 JSON 的 parses 数组 → 解析接口列表；没有/格式不对回空表。 */
    fun parseConfig(jsonText: String): List<ParseApi> {
        return try {
            val root = parseJsonOrNull(jsonText) as? JsonObject ?: return emptyList()
            val arr = root.optJSONArray("parses") ?: return emptyList()
            (0 until arr.size).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val api = ParseApi(
                    name = o.optString("name").trim(),
                    type = o.optInt("type", 0),
                    url = o.optString("url").trim(),
                    flags = readFlags(o)
                )
                if (api.url.startsWith("http")) {
                    api.copy(name = api.name.ifBlank { ImportStore.hostOf(api.url) })
                } else null
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    // ext.flag 是数组（TVBox 标准写法），个别配置写成字符串，都认。
    private fun readFlags(o: JsonObject): List<String> {
        val ext = o.optJSONObject("ext")
        val flagArr = ext?.optJSONArray("flag") ?: o.optJSONArray("flag")
        if (flagArr != null) {
            return (0 until flagArr.size).map { flagArr.optString(it).trim() }.filter { it.isNotEmpty() }
        }
        val flagStr = ext?.optString("flag")?.takeIf { it.isNotBlank() } ?: o.optString("flag")
        return flagStr.split(",", "，", " ").map { it.trim() }.filter { it.isNotEmpty() }
    }

    /** 全部可用接口：导入的在前，默认一条垫后（设置里关了就不带默认的）；按 url 去重。 */
    fun allApis(stores: Stores): List<ParseApi> {
        val imported = stores.loadParseApis()
        val all = if (stores.loadParseDefaultsEnabled()) imported + DEFAULTS else imported
        return all.distinctBy { it.url.lowercase() }
    }

    /** 全部 flag 并集（jar 爬虫 playerContent 的 vipFlags 参数用，之前传的是空表）。 */
    fun allFlags(stores: Stores): List<String> = try {
        allApis(stores).flatMap { it.flags }.distinct()
    } catch (_: Exception) {
        DEFAULT_FLAGS
    }

    // 页面链接的域名 → 会员站标记。线路名常常是中文或随便起的（如“线路1”），
    // 认不出时靠域名兜底，flag 匹配才不会全落空。
    private fun flagOfPage(pageUrl: String): String {
        val host = ImportStore.hostOf(pageUrl).lowercase()
        return when {
            host.contains("iqiyi") || host.contains("qiyi") -> "qiyi"
            host.contains("v.qq.com") || host.endsWith("qq.com") -> "qq"
            host.contains("youku") -> "youku"
            host.contains("mgtv") -> "mgtv"
            host.contains("bilibili") -> "bilibili"
            host.contains("acfun") -> "acfun"
            host.contains("sohu") -> "sohu"
            host.contains("le.com") || host.contains("letv") -> "letv"
            host.contains("pptv") -> "pptv"
            else -> ""
        }
    }

    // 接口认不认这条线路：没写 flag 的接口通吃（TVBox 规矩）；
    // 写了 flag 的要和线路名或页面域名标记对上（互含即算，兼容“腾讯视频”这类长名）。
    private fun matches(api: ParseApi, lineFlag: String, pageFlag: String): Boolean {
        if (api.flags.isEmpty()) return true
        val line = lineFlag.trim().lowercase()
        return api.flags.any { f ->
            val fl = f.lowercase()
            (pageFlag.isNotEmpty() && fl == pageFlag) ||
                (line.isNotEmpty() && (line == fl || line.contains(fl) || fl.contains(line)))
        }
    }

    private fun candidates(stores: Stores, lineFlag: String, pageUrl: String, type: Int): List<ParseApi> {
        val pageFlag = flagOfPage(pageUrl)
        return allApis(stores).filter { it.type == type && matches(it, lineFlag, pageFlag) }
    }

    /**
     * type 1 轮询：按 flag 匹配的 JSON 接口逐个 GET，回包 url 是 http 直链就收下
     * （header/headers 一并带回）。最多试 PlayerConfig.parseApiMaxTries 个，
     * 全失败回 null，调用方再走 type 0 嗅探队列。引擎 resolvePlay 里统一调这里，
     * 点播/搜索聚合/换源/后台解析下一集所有入口都覆盖。
     */
    suspend fun tryType1(stores: Stores, lineFlag: String, pageUrl0: String): Pair<String, Map<String, String>>? {
        val pageUrl = stripZxysTail(pageUrl0)
        if (!pageUrl.startsWith("http")) return null
        val list = try {
            candidates(stores, lineFlag, pageUrl, type = 1)
        } catch (_: Exception) {
            return null
        }
        for (api in list.take(PlayerConfig.parseApiMaxTries)) {
            val hit = requestType1(api.url + pageUrl)
            if (hit != null) return hit
        }
        return null
    }

    private suspend fun requestType1(fullUrl: String): Pair<String, Map<String, String>>? {
        return try {
            // 回包只读前 64KB，防个别接口回整页 HTML 把内存撑爆。
            val r = Http.rawGet(fullUrl, PlayerConfig.parseApiTimeoutMs, 64 * 1024)
            if (r.code !in 200..299) return null
            val obj = parseJsonOrNull(r.bytes.decodeToString().trim()) as? JsonObject ?: return null
            // url 可能在顶层，也可能包在 data 里（data 是对象或直接是字符串）。
            val dataObj = obj.optJSONObject("data")
            val url = listOf(
                obj.optString("url"),
                dataObj?.optString("url") ?: "",
                obj.optString("data")
            ).firstOrNull { it.trim().startsWith("http") }?.trim() ?: return null
            val headers = mutableMapOf<String, String>()
            val headerObj = obj.optJSONObject("header") ?: obj.optJSONObject("headers")
                ?: dataObj?.optJSONObject("header") ?: dataObj?.optJSONObject("headers")
            if (headerObj != null) {
                for ((k, _) in headerObj) {
                    val v = headerObj.optString(k).trim()
                    if (k.isNotBlank() && v.isNotEmpty()) headers[k] = v
                }
            }
            url to headers
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /**
     * type 0 嗅探队列：flag 匹配的网页解析逐条拼在页面链接前面（TVBox 拼法，
     * 页面链接原样接在解析链接后），原页面链接垫最后兜底。
     * 没匹配到解析接口时队列就只有原页面，与 0.4.17 之前行为一致
     * （CMS 解析页域名不是会员站、线路名也对不上 flag，不会被解析线路拖慢）。
     * 返回 (显示名, 要打开的地址) 列表，嗅探弹窗按顺序逐条试。
     */
    fun sniffQueue(stores: Stores, lineFlag: String, pageUrl0: String): List<Pair<String, String>> {
        val pageUrl = stripZxysTail(pageUrl0)
        if (pageUrl.isBlank()) return emptyList()
        val type0 = try {
            candidates(stores, lineFlag, pageUrl, type = 0)
        } catch (_: Exception) {
            emptyList()
        }
        val queue = type0.take(PlayerConfig.parseWebMaxTries)
            .map { it.name.ifBlank { "解析" } to it.url + pageUrl }
            .toMutableList()
        // 平台原页面（爱奇艺/优酷等）又重又带播放器 JS，老 WebView 加载它正是闪退点；
        // 平台线只嗅解析页，原页面不进队列（直取/静态解析已覆盖）。非平台解析页照旧垫底。
        if (flagOfPage(pageUrl).isEmpty()) queue += "原页面" to pageUrl
        return queue
    }

    /**
     * 采集站给平台线拼的 ?zxys=.mp4 尾巴是骗播放器后缀判定的标记，喂解析接口前必须剥掉，
     * 不然解析站拿到带尾巴的地址认不出视频。只剥 zxys=.mp4 这一个参数，其他 query 原样保留。
     */
    fun stripZxysTail(url: String): String {
        var u = url.trim()
        u = u.replace("?zxys=.mp4&", "?").replace("&zxys=.mp4&", "&")
        if (u.endsWith("?zxys=.mp4") || u.endsWith("&zxys=.mp4")) u = u.dropLast("zxys=.mp4".length + 1)
        return u
    }

    /**
     * 页面链接 → 直链，四端同一条路（详情页首点非安卓、播放页换集/下一集/预载、投屏接收、换源备选都走这里）：
     * 平台直取（爱奇艺/优酷）→ type 1 接口轮询 → type 0 静态解析队列逐条试 → 原页面静态抓直链兜底。
     * 全失败回剥了尾巴的原页面地址，调用方照旧进播放器兜底链。
     * 已是媒体直链 / 非 http 地址原样返回（与 sniffIfPage 同款语义）。
     */
    suspend fun resolvePage(stores: Stores, lineFlag: String, pageUrl0: String, skipDirect: Boolean = false): String {
        val pageUrl = stripZxysTail(pageUrl0)
        if (pageUrl.isBlank() || !pageUrl.startsWith("http")) return pageUrl0
        if (MediaUrls.isPlayableMediaUrl(pageUrl)) return pageUrl
        // 平台线直取优先（爱奇艺 dash / 优酷 ups，免费与 UGC 不用解析）；失败再走下面的解析队列，789 退后备。
        if (!skipDirect) PlatformDirect.resolve(pageUrl)?.let { return it }
        try {
            tryType1(stores, lineFlag, pageUrl)?.let { (u, _) ->
                if (u.startsWith("http")) return u
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        val type0 = try {
            candidates(stores, lineFlag, pageUrl, type = 0)
        } catch (_: Exception) {
            emptyList()
        }
        for (api in type0.take(PlayerConfig.parseWebMaxTries)) {
            val hit = try {
                withTimeoutOrNull(PlayerConfig.sniffQueueTimeoutMs) {
                    resolveStaticPage(api.url + pageUrl, referer = "", depth = 0, visited = mutableSetOf())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (!hit.isNullOrBlank()) {
                SniffBlackBox.log("静态解析命中 ${api.name} " + SniffMatch.desensitizeUrl(hit))
                return hit
            }
            SniffBlackBox.log("静态解析未命中 ${api.name}")
        }
        val sniffed = sniffIfPage(pageUrl)
        return if (sniffed.isNotBlank() && sniffed != pageUrl) sniffed else pageUrl
    }

    /**
     * 静态打开一个解析页找直链：页面里直接写了 m3u8/mp4 就收；
     * 是 Artplayer 模板（config 里带 url/time/key）就复刻它 JS 的取流请求；
     * 都没有就跟 iframe 往下找（最多两层，防套娃死循环）。
     * 789 实测结构：jx 页 iframe 到 api 域 jiexi.php，页面 config 带 url/time/key，
     * JS POST 同目录 api.php 回 code=200 + AES 加密的直链，解密后 http 换 https 播放。
     */
    private suspend fun resolveStaticPage(url: String, referer: String, depth: Int, visited: MutableSet<String>): String? {
        if (url.isBlank() || !visited.add(url)) return null
        val html = fetchHtml(url, referer) ?: return null
        mediaFromHtml(html)?.let { return it }
        artConfig(html)?.let { cfg ->
            postArtApi(url, cfg)?.let { return it }
        }
        if (depth >= 2) return null
        for (src in iframeSrcs(html).take(3)) {
            val next = resolveRelative(url, src) ?: continue
            resolveStaticPage(next, referer = url, depth = depth + 1, visited = visited)?.let { return it }
        }
        return null
    }

    private suspend fun fetchHtml(url: String, referer: String): String? = try {
        val headers = if (referer.isNotBlank()) mapOf("Referer" to referer) else emptyMap()
        val r = Http.rawGet(url, PlayerConfig.sniffQueueTimeoutMs, 2 * 1024 * 1024, headers)
        if (r.code in 200..299) r.bytes.decodeToString() else null
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /** 页面 HTML 里抠媒体直链（转义斜杠先还原；广告域名/规则由 SniffMatch 把关）。 */
    internal fun mediaFromHtml(html: String): String? {
        val clean = html.replace("\\/", "/").replace("&amp;", "&")
        val found = VideoSniffer.extract(clean).filter { SniffMatch.isSniffMediaUrl(it) }
        return found.firstOrNull { it.contains(".m3u8", true) } ?: found.firstOrNull()
    }

    internal fun iframeSrcs(html: String): List<String> =
        Regex("""(?i)<iframe[^>]+src\s*=\s*["']([^"']+)["']""")
            .findAll(html).map { it.groupValues[1].replace("&amp;", "&").trim() }
            .filter { it.isNotBlank() && !it.startsWith("about:") }.distinct().toList()

    /** Artplayer 模板的 config（url/time/key 三件齐、time 纯数字、key 是长十六进制才认，防误认普通页面）。 */
    internal fun artConfig(html: String): Triple<String, String, String>? {
        fun field(name: String): String =
            Regex("""["']$name["']\s*:\s*["']([^"']*)["']""").find(html)?.groupValues?.get(1)
                ?.replace("\\/", "/")?.trim().orEmpty()
        val url = field("url")
        val time = field("time")
        val key = field("key")
        if (!url.startsWith("http") || time.isEmpty() || !time.all { it.isDigit() }) return null
        if (key.length < 16 || !key.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
        return Triple(url, time, key)
    }

    /** 复刻 Artplayer 模板 JS：POST 同目录 api.php（url/time/key 表单），回包直链可能是明文也可能是 AES 密文。 */
    private suspend fun postArtApi(pageUrl: String, cfg: Triple<String, String, String>): String? {
        val apiUrl = resolveRelative(pageUrl, "api.php") ?: return null
        val body = "url=" + urlEncode(cfg.first) + "&time=" + urlEncode(cfg.second) + "&key=" + urlEncode(cfg.third)
        val origin = originOf(pageUrl)
        val headers = mutableMapOf("Referer" to pageUrl, "X-Requested-With" to "XMLHttpRequest")
        if (origin.isNotBlank()) headers["Origin"] = origin
        val r = try {
            Http.rawPostForm(apiUrl, body, headers, PlayerConfig.sniffQueueTimeoutMs)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        if (r.code !in 200..299) return null
        val obj = parseJsonOrNull(r.bytes.decodeToString().trim()) as? JsonObject ?: return null
        if (obj.optInt("code", 0) != 200 && obj.optString("code") != "200") return null
        val raw = listOf(obj.optString("url"), obj.optJSONObject("data")?.optString("url") ?: "")
            .firstOrNull { it.isNotBlank() }?.trim() ?: return null
        val plain = if (raw.startsWith("http")) raw else decryptArtUrl(raw) ?: return null
        // 模板 JS 解密后把 http 全换 https 再播，照做
        val fixed = plain.replace("http://", "https://")
        return fixed.takeIf { it.startsWith("http") && SniffMatch.isSniffMediaUrl(it) }
    }

    /**
     * Artplayer 模板写死在 setting.js 里的 AES-128-CBC 密钥/IV（各家解析站共用同一模板时通用；
     * 哪天模板换密钥，这里解不出就回 null，安卓还有 WebView 队列兜底）。
     */
    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    internal fun decryptArtUrl(b64: String): String? = try {
        val cipher = kotlin.io.encoding.Base64.decode(b64.trim())
        AesCbc.decrypt(cipher, "ARTPLAYERliUlanG".encodeToByteArray(), "ArtplayerliUlanG".encodeToByteArray())
            ?.decodeToString()?.trim()?.takeIf { it.startsWith("http") }
    } catch (_: Exception) {
        null
    }

    private fun originOf(url: String): String {
        val schemeEnd = url.indexOf("://")
        if (schemeEnd < 0) return ""
        val rest = url.substring(schemeEnd + 3)
        val host = rest.substringBefore('/').substringBefore('?')
        return if (host.isBlank()) "" else url.substring(0, schemeEnd + 3) + host
    }

    /** 相对地址拼绝对（iframe src / api.php 用）：绝对、协议相对、根相对、目录相对四种。 */
    internal fun resolveRelative(base: String, rel0: String): String? {
        val rel = rel0.trim()
        if (rel.isBlank()) return null
        if (rel.startsWith("http://") || rel.startsWith("https://")) return rel
        val origin = originOf(base)
        if (origin.isBlank()) return null
        if (rel.startsWith("//")) return base.substringBefore("://") + ":" + rel
        if (rel.startsWith("/")) return origin + rel
        val noQuery = base.substringBefore('?').substringBefore('#')
        val dir = noQuery.substringBeforeLast('/', "")
        return if (dir.length > origin.length) "$dir/$rel" else "$origin/$rel"
    }
}
