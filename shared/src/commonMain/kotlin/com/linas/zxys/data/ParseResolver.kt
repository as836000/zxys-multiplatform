package com.linas.zxys.data

import kotlinx.coroutines.CancellationException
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
 * ② 配置没带时用下面 DEFAULTS 五条默认线路——出处是 Lin 以前一直在用的
 * sharpnav.top/video 页面里写死的解析线路（2026-12-15 他亲口定，他实测可用）。
 * App 是纯外壳不带内置源，这五条只是解析线路默认值：设置页可关，
 * 导入了配置 parses 时导入的排前面、默认的垫后轮询。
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
        "youku", "优酷", "mgtv", "芒果", "bilibili", "哔哩",
        "sohu", "搜狐", "letv", "乐视", "pptv"
    )

    // sharpnav.top/video 的五条解析线路（type 0 网页解析，见文件头注释）。
    val DEFAULTS = listOf(
        ParseApi("解析 xmflv", 0, "https://jx.xmflv.com/?url=", DEFAULT_FLAGS, builtin = true),
        ParseApi("解析 hls.one", 0, "https://jx.hls.one/?url=", DEFAULT_FLAGS, builtin = true),
        ParseApi("解析 789jiexi", 0, "https://jx.789jiexi.com/?url=", DEFAULT_FLAGS, builtin = true),
        ParseApi("解析 nnxv", 0, "https://jx.nnxv.cn/tv.php?url=", DEFAULT_FLAGS, builtin = true),
        ParseApi("解析 xmflv.cc", 0, "https://jx.xmflv.cc/?url=", DEFAULT_FLAGS, builtin = true)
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

    /** 全部可用接口：导入的在前，默认五条垫后（设置里关了就不带默认的）；按 url 去重。 */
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
    suspend fun tryType1(stores: Stores, lineFlag: String, pageUrl: String): Pair<String, Map<String, String>>? {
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
    fun sniffQueue(stores: Stores, lineFlag: String, pageUrl: String): List<Pair<String, String>> {
        if (pageUrl.isBlank()) return emptyList()
        val type0 = try {
            candidates(stores, lineFlag, pageUrl, type = 0)
        } catch (_: Exception) {
            emptyList()
        }
        val queue = type0.take(PlayerConfig.parseWebMaxTries)
            .map { it.name.ifBlank { "解析" } to it.url + pageUrl }
            .toMutableList()
        queue += "原页面" to pageUrl
        return queue
    }
}
