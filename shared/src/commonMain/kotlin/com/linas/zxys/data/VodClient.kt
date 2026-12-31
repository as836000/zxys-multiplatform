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

    /**
     * 统一拼 API 地址；params 的值调用方先编码好。
     * - 安卓（fix16）：`.php` 结尾 / 含 `/provide/vod` 的直接用，其他补 `api.php/provide/vod/`；
     * - 苹果 / Windows（0.4.1，照旧 iOS VodDirect.url(for:) 与 WPF VodClient.BuildUrl）：地址原样，
     *   带 ? 的接 &（以 ?/& 结尾直接接），`.php/.asp/.aspx/.jsp` 结尾接 ?，以 / 结尾接 ?，其余接 /?。
     *   只有裸域名（没路径）才补 `api.php/provide/vod/`。
     */
    fun buildApiUrl(api: String, params: Map<String, String>): String {
        val q = params.entries.joinToString("&") { "${it.key}=${it.value}" }
        if (!PlatformProfile.isAndroid) return buildDirectUrl(api, q)
        val base = baseUrl(api)
        if (params.isEmpty()) return base
        val sep = if (base.contains("?")) "&" else "?"
        return base + sep + q
    }

    /** 旧 iOS / WPF 的拼法（见 [buildApiUrl]）。 */
    internal fun buildDirectUrl(api: String, query: String): String {
        var b = api.trim()
        val schemeEnd = b.indexOf("://")
        val path = if (schemeEnd > 0) b.substring(schemeEnd + 3).substringBefore('?').substringAfter('/', "") else ""
        if (schemeEnd > 0 && path.isEmpty() && !b.contains('?')) b = b.trimEnd('/') + "/api.php/provide/vod/"
        if (query.isEmpty()) return b
        val sep = when {
            b.contains('?') -> if (b.endsWith('?') || b.endsWith('&')) "" else "&"
            Regex("\\.(php|asp|aspx|jsp)$", RegexOption.IGNORE_CASE).containsMatchIn(b) -> "?"
            b.endsWith('/') -> "?"
            else -> "/?"
        }
        return b + sep + query
    }

    /**
     * 采集接口 JSON：少数站返回 JSONP / 前面带 BOM 或垃圾字符——截到第一个 { 再解（旧 WPF FetchJsonAsync 同款）。
     */
    internal fun cmsJsonObject(text: String): JsonObject? {
        parseJsonObjectOrNull(text)?.let { return it }
        val i = text.indexOf('{')
        if (i <= 0) return null
        var t = text.substring(i).trim()
        // JSONP：callback({...}); → 去掉结尾的 ); 
        val j = t.lastIndexOf('}')
        if (j > 0 && j < t.length - 1) t = t.substring(0, j + 1)
        return parseJsonObjectOrNull(t)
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
        val root = cmsJsonObject(json) ?: return Result.failure(FetchException(FetchError.Parse, parseFailDetail(json)))
        val list = root.optJSONArray("list") ?: return Result.success(emptyList())
        return Result.success(list.mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            VodItem(
                id = o.optString("vod_id"),
                name = o.optString("vod_name"),
                pic = picOf(o),
                remarks = o.optString("vod_remarks"),
                year = o.optString("vod_year"),
                sourceName = sourceName,
                typeName = o.optString("type_name"),
                sourceId = sourceId,
                backdrop = backdropOf(o)
            )
        }.filterNot { isBlockedType(it.typeName) })
    }

    /**
     * 展示列表去重键：片名（去空白/标点）+ 年份 + 类型 + 季别。
     * 同名不同季不误杀：季别从片名/备注里抠（第X季 / Season X / Sxx），抠到就进键；
     * 片名本身带季别字样时归一化后也不同。年份/类型有一边为空时不强行判同——
     * 键里空段只和空段相等，避免把「同名无年份」和「同名2026」误并。
     */
    fun displayDedupKey(item: VodItem): String {
        val name = item.name.lowercase().filter { it.isLetterOrDigit() }
        val season = seasonToken(item.name) ?: seasonToken(item.remarks) ?: ""
        return name + "|" + item.year.trim() + "|" + item.typeName.trim() + "|" + season
    }

    private fun seasonToken(text: String): String? {
        val cn = Regex("第\\s*([0-9一二三四五六七八九十]+)\\s*季").find(text)
        if (cn != null) return "s" + cn.groupValues[1]
        val en = Regex("(?i)season\\s*([0-9]+)").find(text)
        if (en != null) return "s" + en.groupValues[1]
        val sx = Regex("(?i)(?<![a-z0-9])s([0-9]{1,2})(?![0-9])").find(text)
        if (sx != null) return "s" + sx.groupValues[1].trimStart('0').ifEmpty { "0" }
        return null
    }

    /** 首页热门/影视墙展示去重（保序留第一条）；搜索/换源不用这个，聚合结果要留全。 */
    fun dedupForDisplay(items: List<VodItem>): List<VodItem> {
        val seen = HashSet<String>()
        return items.filter { it.name.isBlank() || seen.add(displayDedupKey(it)) }
    }

    /** 海报多字段依次备选（| 分隔，ZxImage 逐条试）：vod_pic / thumb / original / slide。 */
    private fun picOf(o: JsonObject): String =
        listOf("vod_pic", "vod_pic_thumb", "vod_pic_original", "vod_pic_slide")
            .map { o.optString(it).trim() }.filter { it.isNotBlank() }.distinct().joinToString("|")

    /**
     * 高清横版背景：只认 slide / bg / backdrop_path / original 这类大图字段，每条再尺寸升级、原图兜底。
     * 不再把 vod_pic / thumb 塞进来——采集站常只有 270px 竖海报，混进来首页分不清真假大图，
     * 拿小海报放大铺半屏必然糊（Lin 2026-12-17 实机）。没有大图字段就回空，首页再决定怎么兜底。
     */
    private fun backdropOf(o: JsonObject): String =
        listOf("vod_pic_slide", "vod_pic_bg", "vod_bg", "backdrop_path", "vod_pic_original")
            .map { o.optString(it).trim() }.filter { it.isNotBlank() }.distinct()
            .joinToString("|") { PosterUrl.hdChain(it) }

    /** 是不是 XML 采集站（xml.php；0.4.1 加 MacCMS 的 …/at/xml 写法——旧 WPF ConfigImporter 同款）。 */
    fun isXML(api: String): Boolean {
        val a = api.lowercase().substringBefore("?")
        return a.contains("xml.php") || a.contains("/at/xml")
    }

    /** 解析失败时给用户看的一句（看返回的开头像什么）。 */
    internal fun parseFailDetail(body: String): String {
        val t = body.trimStart().take(200).lowercase()
        return when {
            t.startsWith("<!doctype") || t.startsWith("<html") || t.contains("<head") -> "返回的是网页，不是采集接口数据（地址不对，或被防火墙/验证页拦了）"
            t.startsWith("<?xml") || t.startsWith("<rss") -> "返回的是 XML，但不是采集站格式"
            t.isEmpty() -> "返回的内容是空的"
            else -> "返回的内容不是采集接口的 JSON（开头：${body.trim().take(40).replace(Regex("\\s+"), " ")}）"
        }
    }

    /**
     * 选集解析（和 iOS parseEpisodes 一致）：按 # 分段；有 $ 的是“名字$地址”（名字空补默认名）；
     * 没 $ 但像地址的整串是直链，一条叫“正片”，多条按“第N集”；其余扔掉。
     */
    fun parseEpisodes(s: String): List<Episode> {
        val parts = s.split("#")
        // 0.4.1（旧 iOS）：默认名的总数只数非空段——单条直链带尾随 # 时仍叫“正片”。
        val total = parts.count { it.isNotBlank() }
        val eps = mutableListOf<Episode>()
        for (raw in parts) {
            val chunk = raw.trim()
            if (chunk.isEmpty()) continue
            val dollar = chunk.indexOf('$')
            if (dollar >= 0) {
                val name = chunk.substring(0, dollar).trim()
                var epURL = chunk.substring(dollar + 1).trim()
                // 0.4.1（旧 WPF）：个别站是“名$地址$flag”三段，只要中间那段。
                val d2 = epURL.indexOf('$')
                if (d2 > 0 && epURL.substring(0, d2).contains("://")) epURL = epURL.substring(0, d2).trim()
                if (epURL.isEmpty()) continue
                eps += Episode(if (name.isEmpty()) defaultEpName(eps.size, total) else name, epURL)
            } else if (chunk.contains("://")) {
                eps += Episode(defaultEpName(eps.size, total), chunk)
            }
        }
        return eps
    }

    /** 能直接交给播放器的地址（旧 WPF IsDirectPlayable）。 */
    fun isDirectPlayable(url: String): Boolean {
        val l = url.lowercase()
        return l.contains(".m3u8") || l.contains(".mp4") || l.contains(".flv") || l.contains(".mkv") ||
            l.contains(".ts?") || l.endsWith(".ts") || l.startsWith("rtmp") || l.startsWith("rtsp")
    }

    /**
     * 线路排序/筛选，按端照旧版：
     * - 苹果（旧 iOS parsePlayUrl）：只留含 .m3u8/.mp4 直链的线路，全是网页线路时原样兜底；
     * - Windows（旧 WPF SortLines）：直链线路排前、网页线路排后；
     * - 安卓：不动（fix16）。
     */
    fun arrangeLines(all: List<PlayLine>): List<PlayLine> = all // 2026-12-27：采集站排序最快优先，四端原样不打乱（平台线直拿已通，苹果不再滤、Windows 不再重排）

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

    /** 分类+年份叠加参数（Lin 2026-12-24：采集站认 t=分类 & year=年份，只出该分类该年的）。 */
    internal fun browseParams(typeId: String, page: Int, year: String = ""): LinkedHashMap<String, String> {
        val p = linkedMapOf("ac" to "videolist")
        if (typeId.isNotEmpty()) p["t"] = urlEncode(typeId)
        if (year.isNotBlank()) p["year"] = urlEncode(year)
        p["pg"] = page.toString()
        return p
    }

    suspend fun browse(api: String, sourceName: String, typeId: String = "", page: Int = 1, sourceId: String = "", xml: Boolean = isXML(api), year: String = ""): Result<List<VodItem>> {
        if (xml) {
            // XML 站没有分类列表，不按关键词过滤，直接取一页。
            val p = browseParams(if (PlatformProfile.isAndroid) "" else typeId, page, year)
            return Http.getTextResult(buildApiUrl(api, p), PlatformProfile.cmsTimeoutMs)
                .fold(onSuccess = { parseXmlBrowse(it, sourceName, page, sourceId).withAbsPics(api) }, onFailure = { Result.failure(it) })
        }
        val params = browseParams(typeId, page, year)
        return Http.getTextResult(buildApiUrl(api, params), PlatformProfile.cmsTimeoutMs).fold(
            onSuccess = { parseList(it, sourceName, sourceId).withAbsPics(api) },
            onFailure = { Result.failure(it) }
        )
    }

    /** 0.4.20：站内相对海报地址（/upload/…）按接口站点补全（PosterUrl.absolutize）。 */
    private fun Result<List<VodItem>>.withAbsPics(api: String): Result<List<VodItem>> =
        map { list -> list.map { if (it.pic.isBlank()) it else it.copy(pic = PosterUrl.absolutize(it.pic, api)) } }

    suspend fun search(api: String, sourceName: String, wd: String, sourceId: String = "", xml: Boolean = isXML(api)): Result<List<VodItem>> {
        val url = buildApiUrl(api, mapOf("ac" to "videolist", "wd" to urlEncode(wd)))
        if (xml) {
            return Http.getTextResult(url, PlatformProfile.cmsTimeoutMs).fold(
                onSuccess = { xml -> parseXML(xml).map { (videos, _) -> videos.map { it.toItem(sourceName, sourceId) } }.withAbsPics(api) },
                onFailure = { Result.failure(it) }
            )
        }
        return Http.getTextResult(url, PlatformProfile.cmsTimeoutMs).fold(
            onSuccess = { parseList(it, sourceName, sourceId).withAbsPics(api) },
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
            Result.success(VodDetail(id = v.id, name = v.name, pic = v.pic, year = v.year, content = cleanDesc(v.desc), lines = arrangeLines(lines)))
        },
        onFailure = { Result.failure(it) }
    )

    /** JSON 详情列表（{"list":[{…}]}）→ 第一条的 VodDetail。 */
    internal fun parseDetailListJson(json: String): Result<VodDetail> {
        val root = cmsJsonObject(json) ?: return Result.failure(FetchException(FetchError.Parse, parseFailDetail(json)))
        val o = root.optJSONArray("list")?.optJSONObject(0) ?: return Result.failure(FetchException(FetchError.Empty, "接口没返回这部片（可能已下架）"))
        return parseDetailObject(o)
    }

    suspend fun detail(api: String, id: String, xml: Boolean = isXML(api)): Result<VodDetail> {
        val url = buildApiUrl(api, mapOf("ac" to "detail", "ids" to urlEncode(id)))
        return Http.getTextResult(url, PlatformProfile.cmsTimeoutMs).fold(
            onSuccess = { (if (xml) parseXmlDetail(it) else parseDetailListJson(it)).map { d -> if (d.pic.isBlank()) d else d.copy(pic = PosterUrl.absolutize(d.pic, api)) } },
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
        }.filter { it.episodes.isNotEmpty() }.let { arrangeLines(it) }
        return Result.success(
            VodDetail(
                id = o.optString("vod_id"),
                name = o.optString("vod_name"),
                pic = picOf(o),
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
    suspend fun fetchTypes(api: String, xml: Boolean = isXML(api)): List<Pair<String, String>> {
        if (xml) {
            // 0.4.1（旧 WPF CategoriesAsync）：XML 站的分类在 <class><ty id="…">名</ty>；安卓 fix16 不取。
            if (PlatformProfile.isAndroid) return emptyList()
            val text = Http.getTextResult(buildApiUrl(api, mapOf("ac" to "list")), PlatformProfile.cmsTimeoutMs).getOrNull() ?: return emptyList()
            return parseXmlTypes(text)
        }
        val json = Http.getTextResult(buildApiUrl(api, mapOf("ac" to "list")), PlatformProfile.cmsTimeoutMs).getOrNull() ?: return emptyList()
        return parseTypes(json)
    }

    internal fun parseXmlTypes(xml: String): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        try {
            var id: String? = null
            val text = StringBuilder()
            XmlLite.parse(xml, object : XmlHandler {
                override fun start(name: String, attrs: Map<String, String>) {
                    if (name == "ty") { id = attrs["id"]?.trim(); text.clear() }
                }
                override fun text(text0: String) { if (id != null) text.append(text0) }
                override fun end(name: String) {
                    if (name == "ty") {
                        val i = id; val n = text.toString().trim()
                        if (!i.isNullOrBlank() && n.isNotBlank() && !isBlockedType(n)) out += i to n
                        id = null
                    }
                }
            })
        } catch (_: Exception) {
        }
        return out.distinctBy { it.first }
    }

    internal fun parseTypes(json: String): List<Pair<String, String>> {
        val arr = cmsJsonObject(json)?.optJSONArray("class") ?: return emptyList()
        val objs = arr.mapNotNull { it as? JsonObject }
        // 0.4.2（非安卓）：苹果CMS 的大类（电影片 / 连续剧 / 综艺片 / 动漫片，type_pid=0 且有子类）用 t=大类 id 浏览
        // 基本拉不到片（片都挂在子类上：动作片、国产剧…）——iPhone「点分类不出片」的原因之一。
        // 有子类的大类不显示，只列子类和没有子类的顶层类（旧 iOS 是固定 4 类 + 关键词过滤，同样不会点到空大类）。
        val parents: Set<String> = if (PlatformProfile.isAndroid) emptySet()
        else objs.map { it.optString("type_pid").trim() }.filter { it.isNotBlank() && it != "0" }.toSet()
        return objs.map { o -> o.optString("type_id") to o.optString("type_name") }
            .filter { it.first.isNotBlank() && it.second.isNotBlank() && !isBlockedType(it.second) && it.first !in parents }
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
    fun parseImportedSources(text: String, jarUrl: String = "", baseUrl: String = ""): List<VodSource> =
        parseImportedConfig(text, jarUrl, baseUrl).sources

    /** 0.4.1：配置解析结果 + 跳过计数（导入提示要说清楚跳了什么、为什么）。 */
    data class ConfigParse(
        val sources: List<VodSource>,
        /** type 3 爬虫源（csp_ jar / drpy js / py）本端不支持而跳过的条数（非安卓）。 */
        val skippedSpider: Int = 0,
        /** type 4 等其他不支持的类型（非安卓）。 */
        val skippedOther: Int = 0,
        /** 缺名字 / 缺 api / api 不是 http(s) 的条数。 */
        val invalid: Int = 0,
        /** 不是 JSON（或解不出）时为 true。 */
        val notJson: Boolean = false
    )

    private fun siteType(o: JsonObject): Int {
        val v = o["type"] as? JsonPrimitive ?: return -1
        return v.content.trim().toIntOrNull() ?: v.content.trim().toDoubleOrNull()?.toInt() ?: -1
    }

    private fun isSpiderApi(api: String): Boolean {
        val a = api.trim().lowercase().substringBefore("?").substringBefore(";")
        return api.trim().startsWith("csp_") || a.endsWith(".js") || a.endsWith(".py") || a.endsWith(".jar")
    }

    /**
     * 批量导入 JSON：sites / 字典 / 数组三种写法 → 源列表。
     * 审查第 12 条：baseUrl 非空时相对路径的 .py api 拼成绝对地址；py 站的 ext 也存。
     * 12.2：type 3 的 .py → spider；其余 type 3（csp_*）→ jar，jarUrl = 配置的 spider 字段。
     * 0.4.1：type 0/1 一律当采集接口（不看地址长什么样，旧 WPF ConfigImporter 同款），记下 type；
     *        非安卓（旧 iOS / 旧 WPF）：type 3 爬虫源和 type 4 远程接口跳过并计数，api 不是 http(s) 的算格式不对；
     *        配置先解包（Base64 / “图片**Base64” / 前面混了别的字符）。
     */
    fun parseImportedConfig(text: String, jarUrl: String = "", baseUrl: String = ""): ConfigParse {
        val out = mutableListOf<VodSource>()
        var skippedSpider = 0
        var skippedOther = 0
        var invalid = 0
        val android = PlatformProfile.isAndroid
        val parsed = parseJsonOrNull(text) ?: parseJsonOrNull(ConfigText.unwrap(text))
            ?: return ConfigParse(out, notJson = true)

        fun addSite(o: JsonObject, hasType: Boolean) {
            val type = siteType(o)
            val name = o.optString("name").trim().ifBlank { o.optString("key").trim() }
            val rawApi = o.optString("api").trim()
            if (hasType && type == 3) {
                if (!android) { skippedSpider++; return }
                val a = rawApi.substringBefore("?").lowercase()
                out += if (a.endsWith(".py")) VodSource(
                    id = "", name = o.optString("name"),
                    api = resolveRelativeApi(rawApi, baseUrl), kind = "spider",
                    ext = extText(o), searchable = searchableOf(o), searchableSet = o.has("searchable")
                ) else VodSource(
                    id = "", name = o.optString("name"),
                    api = o.optString("api"), kind = "jar", jarUrl = jarUrl, ext = extText(o),
                    searchable = searchableOf(o), searchableSet = o.has("searchable")
                )
                return
            }
            if (!android && isSpiderApi(rawApi)) { skippedSpider++; return }
            if (!android && type != -1 && type != 0 && type != 1) { skippedOther++; return }
            val api = if (android) o.optString("api") else resolveRelativeApi(rawApi, baseUrl)
            val lower = api.trim().lowercase()
            val http = lower.startsWith("http://") || lower.startsWith("https://")
            if (!android && (name.isEmpty() || !http)) { invalid++; return }
            val kind = if ((type == 0 || type == 1) && http) "api" else VodSource.classify(api)
            out += VodSource(
                id = "", name = if (android) o.optString("name") else name, api = api, kind = kind,
                searchable = searchableOf(o), searchableSet = o.has("searchable"),
                cmsType = if (kind == "api") (if (type == 0 || type == 1) type else if (isXML(api)) 0 else 1) else -1
            )
        }

        if (parsed is JsonObject) {
            val root = parsed
            if (root.has("sites")) {
                val arr = root.optJSONArray("sites") ?: return ConfigParse(out)
                for (e in arr) {
                    val o = e as? JsonObject
                    if (o == null) { invalid++; continue }
                    addSite(o, hasType = true)
                }
            } else if (!root.has("lives")) {
                // api_1 字典：值是对象，按键自然排序（api_7 在 api_10 前面）
                val tmp = root.entries.mapNotNull { (k, v) -> (v as? JsonObject)?.let { k to it } }
                tmp.sortedWith(compareBy<Pair<String, JsonObject>> { it.first.filter(Char::isDigit).toIntOrNull() ?: Int.MAX_VALUE }.thenBy { it.first })
                    .forEach { (_, o) -> addSite(o, hasType = o.has("type")) }
            }
        } else if (parsed is JsonArray) {
            for (e in parsed) {
                val o = e as? JsonObject
                if (o == null) { invalid++; continue }
                addSite(o, hasType = o.has("type"))
            }
        }
        return ConfigParse(out, skippedSpider, skippedOther, invalid)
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

    /**
     * 12.2：lives 数组 → 直播订阅（url 非空才收；name 空用 host；ua 原样）。
     * 0.4.1（旧 WPF ParseLives）：相对地址按配置地址拼；老写法 {group, channels:[{name, urls:["proxy://…&ext=Base64(地址)"]}]} 也认。
     */
    fun parseLiveSubs(text: String, baseUrl: String = ""): List<LiveSubscription> {
        val root = parseJsonObjectOrNull(text) ?: parseJsonObjectOrNull(ConfigText.unwrap(text)) ?: return emptyList()
        val arr = root.optJSONArray("lives") ?: return emptyList()
        val out = mutableListOf<LiveSubscription>()
        for (e in arr) {
            val o = e as? JsonObject ?: continue
            var url = o.optString("url").trim()
            if (url.isNotEmpty() && !url.contains("://") && baseUrl.isNotBlank()) url = resolveRelativeApi(url, baseUrl)
            if (url.isNotEmpty()) {
                out += LiveSubscription(id = "", name = o.optString("name").trim().ifBlank { ImportStore.hostOf(url) }, url = url, ua = o.optString("ua", ""))
                continue
            }
            val chs = o.optJSONArray("channels") ?: continue
            for (ch in chs) {
                val c = ch as? JsonObject ?: continue
                val urls = c.optJSONArray("urls") ?: continue
                for (u in urls) {
                    val str = (u as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
                    val m = Regex("ext=([^&]+)").find(str) ?: continue
                    val raw = urlDecode(m.groupValues[1])
                    val dec = (ConfigText.tryBase64(raw) ?: raw).trim()
                    if (dec.startsWith("http", ignoreCase = true)) {
                        val nm = c.optString("name").trim().ifBlank { o.optString("group").trim() }.ifBlank { ImportStore.hostOf(dec) }
                        out += LiveSubscription(id = "", name = nm, url = dec)
                    }
                }
            }
        }
        return out
    }

    suspend fun fetchTextResult(url: String): Result<String> = Http.getTextResult(url, 30_000)

    /**
     * 导入专用拉取：不用浏览器 UA（饭太硬这类源认 UA，浏览器 UA 只给导航网页，okhttp UA 才给图片藏的配置，
     * 和 OK 一样）。先按字节拉、认图片藏配置/加密配置，认不出再按 charset 解文本；
     * 回的是网页（HTML）时才退浏览器 UA 再拉一次（有些采集站只认浏览器 UA），哪边不是网页用哪边。
     */
    suspend fun fetchImportTextResult(url: String): Result<String> {
        suspend fun once(ua: String): Result<String> = try {
            val r = Http.rawGet(url, 30_000, Http.MAX_TEXT_BYTES, mapOf(io.ktor.http.HttpHeaders.UserAgent to ua))
            if (r.code !in 200..299) Result.failure(FetchException(FetchError.Http, "服务器回了 HTTP ${r.code}"))
            else {
                val bytes = maybeGunzip(r.bytes)
                val text = ConfigText.unwrapBytes(bytes)
                    ?: Http.charsetOf(r.contentType)?.let { decodeWithCharset(bytes, it) }
                    ?: decodeText(bytes)
                if (text.isBlank()) Result.failure(FetchException(FetchError.Empty, "服务器回了空内容（HTTP ${r.code}）")) else Result.success(text)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            if (e::class.simpleName in setOf("HttpRequestTimeoutException", "ConnectTimeoutException", "SocketTimeoutException", "TimeoutCancellationException"))
                Result.failure(FetchException(FetchError.Network, "连接超时")) else throw e
        } catch (e: FetchException) {
            Result.failure(e)
        } catch (e: Throwable) {
            Result.failure(Http.mapNetworkError(e))
        }
        fun isHtml(t: String): Boolean {
            val s = t.trimStart().lowercase()
            return s.startsWith("<!doctype") || s.startsWith("<html")
        }
        val first = once("okhttp/4.12.0")
        val body = first.getOrNull()
        if (body != null && !isHtml(body)) return first
        val second = once(Http.UA)
        val body2 = second.getOrNull()
        return when {
            body2 != null && !isHtml(body2) -> second
            body != null -> first
            else -> second
        }
    }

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
