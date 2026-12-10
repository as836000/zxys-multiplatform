package com.linas.zxys.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.concurrent.Volatile

/**
 * 猫影视式 CMS 接口：ac=videolist / ac=detail / ac=list，json 与 xml 两种。
 * 来源 android data/VodClient.kt（fix16，926 行）——网络换 Ktor（见 [Http]），XML 换 [XmlLite]，
 * org.json 换 kotlinx.serialization（见 JsonCompat）。函数名、文案、规则逐条保留。
 * 2a 新增：[fetchTypes]（原在 VodScreens.kt VodViewModel.fetchTypes 的 CMS 分支）。
 */
object VodClient {

    /** 成人分类：精确匹配分类名（理论/伦理/理论片/伦理片），不子串匹配。 */
    fun isBlockedType(name: String): Boolean =
        name.trim() in setOf("理论", "伦理", "理论片", "伦理片")

    private fun baseUrl(api: String): String {
        val a = api.trim().trimEnd('/')
        return when {
            a.endsWith(".php") -> a
            a.contains("/provide/vod") -> a
            else -> "$a/api.php/provide/vod/"
        }
    }

    /** 统一拼 API 地址：`.php` 结尾 / 含 `/provide/vod` 的直接用，其他补 `api.php/provide/vod/`；params 的值调用方先编码好。 */
    fun buildApiUrl(api: String, params: Map<String, String>): String {
        val base = baseUrl(api)
        if (params.isEmpty()) return base
        val sep = if (base.contains("?")) "&" else "?"
        return base + sep + params.entries.joinToString("&") { "${it.key}=${it.value}" }
    }

    /** 按错误类型给 UI 文案。 */
    fun fetchErrorText(error: FetchError): String = when (error) {
        FetchError.Network -> "网络请求失败，请检查网络后重试"
        FetchError.Http -> "源站请求失败，请稍后再试"
        FetchError.Empty -> "这个源没有内容"
        FetchError.Parse -> "这个源返回的内容解析失败"
        FetchError.Engine -> "爬虫引擎启动失败，请重启 App 再试"
        FetchError.Unsupported -> "这个源暂不支持"
    }

    /** 导入失败文案用的真实原因（12.11/12.12 的 DexNative 特判保留）。 */
    fun describeFailure(t: Throwable?): String = when {
        t is FetchException -> when {
            t.detail.contains("DexNative") -> "这个配置的 jar 启动失败：Guard 加密源，x86 跑不了，要 ARM 设备"
            t.detail.isNotBlank() && t.error == FetchError.Engine -> "爬虫引擎启动失败：" + t.detail
            t.detail.isNotBlank() -> t.detail
            else -> fetchErrorText(t.error)
        }
        t != null && t::class.simpleName == "NoClassDefFoundError" ->
            if ((t.message ?: "").contains("DexNative")) "这个配置的 jar 启动失败：Guard 加密源，x86 跑不了，要 ARM 设备"
            else Http.mapNetworkError(t).detail
        t == null -> "未知原因"
        else -> Http.mapNetworkError(t).detail
    }

    /** JSON 列表解析：空正文 → Empty，JSON 异常 → Parse，合法空列表照常成功。 */
    internal fun parseList(json: String, sourceName: String, sourceId: String = ""): Result<List<VodItem>> {
        if (json.isBlank()) return Result.failure(FetchException(FetchError.Empty))
        val root = parseJsonObjectOrNull(json) ?: return Result.failure(FetchException(FetchError.Parse))
        val list = root.optJSONArray("list") ?: return Result.success(emptyList())
        return Result.success(list.mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            VodItem(
                id = o.optString("vod_id"),
                name = o.optString("vod_name"),
                pic = o.optString("vod_pic"),
                remarks = o.optString("vod_remarks"),
                year = o.optString("vod_year"),
                sourceName = sourceName,
                typeName = o.optString("type_name"),
                sourceId = sourceId
            )
        }.filterNot { isBlockedType(it.typeName) })
    }

    /** 是不是 XML 采集站（xml.php）。 */
    fun isXML(api: String): Boolean = api.lowercase().contains("xml.php")

    /**
     * 选集解析（和 iOS parseEpisodes 一致）：按 # 分段；有 $ 的是“名字$地址”（名字空补默认名）；
     * 没 $ 但像地址的整串是直链，一条叫“正片”，多条按“第N集”；其余扔掉。
     */
    fun parseEpisodes(s: String): List<Episode> {
        val parts = s.split("#")
        val eps = mutableListOf<Episode>()
        for (raw in parts) {
            val chunk = raw.trim()
            if (chunk.isEmpty()) continue
            val dollar = chunk.indexOf('$')
            if (dollar >= 0) {
                val name = chunk.substring(0, dollar).trim()
                val epURL = chunk.substring(dollar + 1).trim()
                if (epURL.isEmpty()) continue
                eps += Episode(if (name.isEmpty()) defaultEpName(eps.size, parts.size) else name, epURL)
            } else if (chunk.contains("://")) {
                eps += Episode(defaultEpName(eps.size, parts.size), chunk)
            }
        }
        return eps
    }

    private fun defaultEpName(count: Int, total: Int): String =
        if (total <= 1) "正片" else "第${count + 1}集"

    /** 简介去 HTML 标签和转义，最长 300 字。 */
    internal fun cleanDesc(s: String): String {
        val t = s.replace(Regex("<[^>]+>"), "")
            .replace("&nbsp;", " ").replace("&amp;", "&")
            .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
            .trim()
        return if (t.length > 300) t.take(300) else t
    }

    /** XML 站的视频条目：<video> 里的字段 + <dl><dd flag="线路名"> 播放地址。 */
    internal data class XmlVideo(
        var id: String = "",
        var name: String = "",
        var pic: String = "",
        var year: String = "",
        var remarks: String = "",
        var playFrom: String = "",
        var desc: String = "",
        val lines: MutableList<Pair<String, String>> = mutableListOf()
    )

    /** <rss><list><video>… → 条目 + pagecount（CDATA/文本都接，按本地名匹配；解析异常 → Parse）。 */
    internal fun parseXML(xml: String): Result<Pair<List<XmlVideo>, Int>> {
        val videos = mutableListOf<XmlVideo>()
        var pagecount = 1
        try {
            var cur: XmlVideo? = null
            var ddFlag = ""
            val text = StringBuilder()
            XmlLite.parse(xml, object : XmlHandler {
                override fun start(name: String, attrs: Map<String, String>) {
                    text.clear()
                    when (name) {
                        "video" -> cur = XmlVideo()
                        "list" -> attrs["pagecount"]?.toIntOrNull()?.let { pagecount = it }
                        "dd" -> ddFlag = attrs["flag"] ?: ""
                    }
                }

                override fun text(text0: String) {
                    text.append(text0)
                }

                override fun end(name: String) {
                    val t = text.toString().trim()
                    val v = cur
                    if (v != null) {
                        when (name) {
                            "id" -> v.id = t
                            "name" -> v.name = t
                            "pic" -> v.pic = t
                            "year" -> v.year = t
                            "note" -> v.remarks = t
                            "dt" -> v.playFrom = t
                            "des" -> v.desc = t
                            "dd" -> if (t.isNotEmpty()) v.lines += ddFlag to t
                            "video" -> { videos += v; cur = null }
                        }
                    }
                    text.clear()
                }
            })
        } catch (_: Exception) {
            return Result.failure(FetchException(FetchError.Parse))
        }
        return Result.success(videos to pagecount)
    }

    private fun XmlVideo.toItem(sourceName: String, sourceId: String) =
        VodItem(id = id, name = name, pic = pic, remarks = remarks, year = year, sourceName = sourceName, sourceId = sourceId)

    /** XML 列表页 → 条目（到末页不再重复：超过 pagecount 回空列表）。 */
    internal fun parseXmlBrowse(xml: String, sourceName: String, page: Int, sourceId: String = ""): Result<List<VodItem>> =
        parseXML(xml).map { (videos, pagecount) ->
            if (page > pagecount) emptyList() else videos.map { it.toItem(sourceName, sourceId) }
        }

    suspend fun browse(api: String, sourceName: String, typeId: String = "", page: Int = 1, sourceId: String = ""): Result<List<VodItem>> {
        if (isXML(api)) {
            // XML 站没有分类列表，不按关键词过滤，直接取一页。
            return Http.getTextResult(buildApiUrl(api, mapOf("ac" to "videolist", "pg" to page.toString())))
                .fold(onSuccess = { parseXmlBrowse(it, sourceName, page, sourceId) }, onFailure = { Result.failure(it) })
        }
        val params = linkedMapOf("ac" to "videolist")
        if (typeId.isNotEmpty()) params["t"] = urlEncode(typeId)
        params["pg"] = page.toString()
        return Http.getTextResult(buildApiUrl(api, params)).fold(
            onSuccess = { parseList(it, sourceName, sourceId) },
            onFailure = { Result.failure(it) }
        )
    }

    suspend fun search(api: String, sourceName: String, wd: String, sourceId: String = ""): Result<List<VodItem>> {
        val url = buildApiUrl(api, mapOf("ac" to "videolist", "wd" to urlEncode(wd)))
        if (isXML(api)) {
            return Http.getTextResult(url).fold(
                onSuccess = { xml -> parseXML(xml).map { (videos, _) -> videos.map { it.toItem(sourceName, sourceId) } } },
                onFailure = { Result.failure(it) }
            )
        }
        return Http.getTextResult(url).fold(
            onSuccess = { parseList(it, sourceName, sourceId) },
            onFailure = { Result.failure(it) }
        )
    }

    /** XML 详情 → VodDetail（线路名空补“线路N”；没 dd 但 dt 像地址时当一条线路）。 */
    internal fun parseXmlDetail(xml: String): Result<VodDetail> = parseXML(xml).fold(
        onSuccess = { (videos, _) ->
            val v = videos.firstOrNull() ?: return@fold Result.failure(FetchException(FetchError.Empty))
            val lines = v.lines.mapIndexedNotNull { i, (flag, text) ->
                val eps = parseEpisodes(text)
                if (eps.isEmpty()) null else PlayLine(if (flag.isEmpty()) "线路${i + 1}" else flag, eps)
            }.toMutableList()
            if (lines.isEmpty() && v.playFrom.contains("://")) {
                val eps = parseEpisodes(v.playFrom)
                if (eps.isNotEmpty()) lines += PlayLine("线路1", eps)
            }
            Result.success(VodDetail(id = v.id, name = v.name, pic = v.pic, year = v.year, content = cleanDesc(v.desc), lines = lines))
        },
        onFailure = { Result.failure(it) }
    )

    /** JSON 详情列表（{"list":[{…}]}）→ 第一条的 VodDetail。 */
    internal fun parseDetailListJson(json: String): Result<VodDetail> {
        val root = parseJsonObjectOrNull(json) ?: return Result.failure(FetchException(FetchError.Parse))
        val o = root.optJSONArray("list")?.optJSONObject(0) ?: return Result.failure(FetchException(FetchError.Empty))
        return parseDetailObject(o)
    }

    suspend fun detail(api: String, id: String): Result<VodDetail> {
        val url = buildApiUrl(api, mapOf("ac" to "detail", "ids" to urlEncode(id)))
        return Http.getTextResult(url).fold(
            onSuccess = { if (isXML(api)) parseXmlDetail(it) else parseDetailListJson(it) },
            onFailure = { Result.failure(it) }
        )
    }

    /** JSON 详情对象（单个）→ VodDetail：CMS 与爬虫共用。vod_play_from/url 按 $$$ 切。 */
    fun parseDetailJson(json: String): Result<VodDetail> {
        val o = parseJsonObjectOrNull(json) ?: return Result.failure(FetchException(FetchError.Parse))
        return parseDetailObject(o)
    }

    fun parseDetailObject(o: JsonObject): Result<VodDetail> {
        val froms = o.optString("vod_play_from").split("$$$").filter { it.isNotBlank() }
        val urls = o.optString("vod_play_url").split("$$$")
        val lines = froms.mapIndexed { idx, from ->
            val group = urls.getOrNull(idx) ?: ""
            PlayLine(if (from.isBlank()) "线路${idx + 1}" else from, parseEpisodes(group))
        }.filter { it.episodes.isNotEmpty() }
        return Result.success(
            VodDetail(
                id = o.optString("vod_id"),
                name = o.optString("vod_name"),
                pic = o.optString("vod_pic"),
                year = o.optString("vod_year"),
                area = o.optString("vod_area"),
                actor = o.optString("vod_actor"),
                director = o.optString("vod_director"),
                content = cleanDesc(o.optString("vod_content")),
                lines = lines
            )
        )
    }

    /**
     * CMS 分类（ac=list 的 class 数组）→ (type_id, type_name)，过滤成人分类；XML 站直接空。
     * 来源 VodScreens.kt VodViewModel.fetchTypes 的 CMS 分支。
     */
    suspend fun fetchTypes(api: String): List<Pair<String, String>> {
        if (isXML(api)) return emptyList()
        val json = Http.getTextResult(buildApiUrl(api, mapOf("ac" to "list"))).getOrNull() ?: return emptyList()
        return parseTypes(json)
    }

    internal fun parseTypes(json: String): List<Pair<String, String>> {
        val arr = parseJsonObjectOrNull(json)?.optJSONArray("class") ?: return emptyList()
        return arr.mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            o.optString("type_id") to o.optString("type_name")
        }.filter { it.first.isNotBlank() && it.second.isNotBlank() && !isBlockedType(it.second) }
    }

    /** 12.24：site 的 searchable——int/布尔/字符串都认；缺字段默认可搜。 */
    private fun searchableOf(o: JsonObject): Boolean {
        if (!o.has("searchable")) return true
        val v = o["searchable"] as? JsonPrimitive ?: return true
        if (v.isString) return v.content != "0" && !v.content.equals("false", ignoreCase = true)
        v.content.toBooleanStrictOrNull()?.let { return it }
        v.content.toDoubleOrNull()?.let { return it.toInt() == 1 }
        return true
    }

    /**
     * 批量导入 JSON：sites / 字典 / 数组三种写法 → 源列表。
     * 审查第 12 条：baseUrl 非空时相对路径的 .py api 拼成绝对地址；py 站的 ext 也存。
     * 12.2：type 3 的 .py → spider；其余 type 3（csp_*）→ jar，jarUrl = 配置的 spider 字段。
     */
    fun parseImportedSources(text: String, jarUrl: String = "", baseUrl: String = ""): List<VodSource> {
        val out = mutableListOf<VodSource>()
        val parsed = parseJsonOrNull(text) ?: return out
        if (parsed is JsonObject) {
            val root = parsed
            if (root.has("sites")) {
                val arr = root.optJSONArray("sites") ?: return out
                for (e in arr) {
                    val o = e as? JsonObject ?: continue
                    val api = o.optString("api")
                    if (o.optInt("type", -1) == 3) {
                        val a = api.substringBefore("?").lowercase()
                        out += if (a.endsWith(".py")) VodSource(
                            id = "", name = o.optString("name"),
                            api = resolveRelativeApi(api, baseUrl), kind = "spider",
                            ext = extText(o), searchable = searchableOf(o), searchableSet = o.has("searchable")
                        ) else VodSource(
                            id = "", name = o.optString("name"),
                            api = api, kind = "jar", jarUrl = jarUrl, ext = extText(o),
                            searchable = searchableOf(o), searchableSet = o.has("searchable")
                        )
                        continue
                    }
                    out += VodSource(
                        id = "", name = o.optString("name"), api = api, kind = VodSource.classify(api),
                        searchable = searchableOf(o), searchableSet = o.has("searchable")
                    )
                }
            } else {
                // api_1 字典：值是对象，按键里的数字排序
                val tmp = root.entries.mapNotNull { (k, v) -> (v as? JsonObject)?.let { k to it } }
                tmp.sortedBy { it.first.filter(Char::isDigit).toIntOrNull() ?: Int.MAX_VALUE }
                    .forEach { (_, o) ->
                        out += VodSource(
                            id = "", name = o.optString("name"), api = o.optString("api"),
                            kind = VodSource.classify(o.optString("api")),
                            searchable = searchableOf(o), searchableSet = o.has("searchable")
                        )
                    }
            }
        } else if (parsed is JsonArray) {
            for (e in parsed) {
                val o = e as? JsonObject ?: continue
                out += VodSource(
                    id = "", name = o.optString("name"), api = o.optString("api"),
                    kind = VodSource.classify(o.optString("api")),
                    searchable = searchableOf(o), searchableSet = o.has("searchable")
                )
            }
        }
        return out
    }

    /** 相对地址按 baseUrl 拼成绝对；;md5; 后缀原样接回。 */
    internal fun resolveRelativeApi(api: String, baseUrl: String): String {
        if (api.isBlank() || baseUrl.isBlank()) return api
        return try {
            val idx = api.lowercase().indexOf(";md5;")
            val urlPart = if (idx <= 0) api.trim() else api.substring(0, idx).trim()
            val suffix = if (idx <= 0) "" else api.substring(idx).trim()
            if (urlPart.isEmpty() || urlPart.contains("://") || urlPart.startsWith("pasted:")) return api
            UrlUtil.resolve(baseUrl.trim(), urlPart) + suffix
        } catch (_: Exception) {
            api
        }
    }

    /**
     * 12.2：ext 可能是字符串 URL，也可能是 JSON 对象（转紧凑文本存）。数组等其他类型 → ""（同旧版）。
     * 对象按 org.json 规则序列化（"/" 转义成 "\/"），与旧版存盘的串逐字一致——jar 源去重键是 api|ext。
     */
    private fun extText(o: JsonObject): String {
        val v = o["ext"] ?: return ""
        return when {
            v is JsonPrimitive && v.isString -> v.content
            v is JsonObject -> v.toOrgJsonString()
            else -> ""
        }
    }

    /** 12.2：lives 数组 → 直播订阅（url 非空才收；name 空用 host；ua 原样）。 */
    fun parseLiveSubs(text: String): List<LiveSubscription> {
        val arr = parseJsonObjectOrNull(text)?.optJSONArray("lives") ?: return emptyList()
        return arr.mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val url = o.optString("url").trim()
            if (url.isEmpty()) return@mapNotNull null
            LiveSubscription(id = "", name = o.optString("name").trim().ifBlank { ImportStore.hostOf(url) }, url = url, ua = o.optString("ua", ""))
        }
    }

    suspend fun fetchTextResult(url: String): Result<String> = Http.getTextResult(url, 30_000)

    suspend fun fetchText(url: String): String? = Http.getTextResult(url, 30_000).getOrNull()

    suspend fun fetchBytesResult(url: String, ua: String = "", maxBytes: Int = Http.DEFAULT_MAX_BYTES): Result<ByteArray> =
        Http.fetchBytesResult(url, ua, maxBytes)

    suspend fun fetchBytes(url: String): ByteArray? = fetchBytesResult(url).getOrNull()

    fun decodeText(bytes: ByteArray): String = com.linas.zxys.data.decodeText(bytes)

    // ---- Task 17 / 12.24 / 12.30 热搜词：接口死了走内置 36 词 ----
    internal val builtinHotTerms = listOf(
        "抓特务", "汪汪队立大功全集", "开心锤锤", "战狼2", "小猪佩奇全集",
        "新猫和老鼠 第四季", "熊出没全集", "蜘蛛侠：崭新之日",
        "熊出没之探险日记", "新闻联播", "抓娃娃",
        "哪吒", "流浪地球", "长津湖", "你好李焕英", "唐人街探案",
        "红海行动", "八佰", "少年的你", "中国机长", "我和我的祖国",
        "庆余年", "琅琊榜", "甄嬛传", "亮剑", "狂飙", "人世间",
        "山海情", "三生三世十里桃花",
        "喜羊羊与灰太狼", "葫芦娃", "黑猫警长", "大头儿子小头爸爸",
        "猫和老鼠", "海绵宝宝", "斗罗大陆"
    )

    suspend fun hotSearchTerms(): List<String> {
        val text = Http.getTextResult("https://node.video.qq.com/x/api/hot_mobilesearch", 8_000).getOrNull()
        val fetched: List<String> = if (text == null) emptyList() else {
            val root = parseJsonOrNull(text)
            if (root == null) emptyList() else {
                val out = LinkedHashSet<String>()
                collectHotTerms(root, out, 0)
                out.filter { it.isNotBlank() && it.length <= 20 }.take(10)
            }
        }
        return fetched.ifEmpty { builtinHotTerms }
    }

    /** 12.51：联想结果带状态。 */
    data class SuggestResult(val titles: List<String>, val ok: Boolean, val ms: Long, val reason: String)

    /** 最近一次联想的状态行（开发工具页用）。 */
    @Volatile
    var lastSuggest: String = ""
        private set

    private fun noteSuggest(key: String, ok: Boolean, ms: Long, detail: String) {
        lastSuggest = "${localTimeLabel()} “$key”：" + if (ok) "成功 $detail（${ms}ms）" else "失败 $detail（${ms}ms）"
    }

    /** 12.48：爱奇艺 suggest 输入联想（服务端拼音/首字母匹配）；5 秒超时，失败只回空、不抛。 */
    suspend fun suggestTitles(key: String): SuggestResult {
        val start = nowMs()
        val res = Http.getTextResult("https://suggest.video.iqiyi.com/?if=mobile&key=" + urlEncode(key), 5_000)
        val text = res.getOrNull()
        if (text == null) {
            val ms = nowMs() - start
            val reason = describeFailure(res.exceptionOrNull())
            noteSuggest(key, false, ms, reason)
            return SuggestResult(emptyList(), false, ms, reason)
        }
        return parseSuggest(text, key, start)
    }

    internal fun parseSuggest(text: String, key: String, start: Long): SuggestResult {
        val root = parseJsonObjectOrNull(text)
        if (root == null) {
            val ms = nowMs() - start
            noteSuggest(key, false, ms, "返回内容解析失败")
            return SuggestResult(emptyList(), false, ms, "返回内容解析失败")
        }
        val arr = root.optJSONArray("data")
        if (arr == null) {
            val ms = nowMs() - start
            noteSuggest(key, false, ms, "接口没回建议数据")
            return SuggestResult(emptyList(), false, ms, "接口没回建议数据")
        }
        val out = LinkedHashSet<String>()
        for (e in arr) {
            val name = (e as? JsonObject)?.optString("name")?.trim().orEmpty()
            if (name.isNotEmpty()) out.add(name)
        }
        val titles = out.take(12)
        val ms = nowMs() - start
        noteSuggest(key, true, ms, "${titles.size} 条")
        return SuggestResult(titles, true, ms, "")
    }

    private val hotTermKeys = setOf("title", "name", "keyword", "word", "hotword", "query")

    private fun collectHotTerms(v: Any?, out: MutableSet<String>, depth: Int) {
        if (depth > 3 || out.size >= 10) return
        when (v) {
            is JsonObject -> for ((k, child) in v) {
                if (k.lowercase() in hotTermKeys) {
                    when {
                        child is JsonPrimitive && child.isString -> if (child.content.isNotBlank()) out.add(child.content.trim())
                        child is JsonArray -> collectHotTerms(child, out, depth + 1)
                    }
                } else if (child is JsonObject || child is JsonArray) {
                    collectHotTerms(child, out, depth + 1)
                }
            }
            is JsonArray -> for (item in v) {
                if (item is JsonPrimitive && item.isString) {
                    if (item.content.isNotBlank()) out.add(item.content.trim())
                } else collectHotTerms(item, out, depth + 1)
            }
        }
    }
}

/** 抓视频：本机直抓 HTML 抠 m3u8/mp4（去重、最多 50 条）。来源 VodClient.kt VideoSniffer。 */
object VideoSniffer {
    private val m3u8Re = Regex("""https?://[^\s"'<>]+\.m3u8(?:\?[^\s"'<>]*)?""")
    private val mp4Re = Regex("""https?://[^\s"'<>]+\.mp4(?:\?[^\s"'<>]*)?""")

    suspend fun sniff(input: String): List<String> {
        val t = input.trim()
        if (t.endsWith(".m3u8", true) || t.endsWith(".mp4", true)) return listOf(t)
        val html = VodClient.fetchText(t) ?: return emptyList()
        return extract(html)
    }

    fun extract(html: String): List<String> {
        val found = LinkedHashSet<String>()
        m3u8Re.findAll(html).forEach { found += it.value }
        mp4Re.findAll(html).forEach { found += it.value }
        return found.take(50)
    }
}
