package com.linas.zxys.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

/**
 * 剧场TV设备端直连（2026-12-27 Lin 定排下批）：www.juchangtv.cc 采集站机房出口被
 * Cloudflare 人机验证拦（搜索页/播放页回 403 挑战页，2026-12-30 实探），Lin 家里
 * 直连能打开，所以学 B站直连同款——请求在用户设备上走家里网络，搜索/详情/取流
 * 都不经采集站。失败静默（回空/回 null），不拖慢聚合搜索、不挡其他源。
 *
 * 站点结构（2026-12-30 实探首页/详情页，SSR 页机房可达）：
 * 搜索 /search?wd=词（表单与 JSON-LD SearchAction 同款）；详情 /v/编号-别名.html
 * （别名随便写也 301 到正页，统一用 -v）；详情页内嵌 data-detail-play-catalog
 * JSON 带全部线路与集名，线路顺序与页签 panel 序号一致，集链接拼
 * /p/编号-线序-集序.html。
 *
 * 取流真路（2026-12-30 Lin 实机全线播不了后扒 site.js 实证）：播放页是 JS 应用，
 * HTML 里没有 player 配置也没有直链，抠页取流必然全灭。网页播放器走两步接口：
 * POST /api/v2/vods/{vod}/play/ticket {vod_id,line_id,url_id,source_vod_id}
 * （必须带 Origin 头，不带回 origin_denied）→ token →
 * POST /api/v2/play/resolve {token} → data.play_url（m3u8 直链，CDN 不认头）。
 * line_id/url_id 在详情 catalog 里，集链接 query 里带上；旧记录没带 id 的，
 * 按线序/集序回详情 catalog 补。接口失败再落回抠播放页的旧容错路。
 */
object JuchangDirect {

    /** 合成源：不进源列表浏览，只在聚合搜索里出现，结果点开走 [detail]。 */
    val SOURCE = VodSource(id = "juchangtv-direct", name = "剧场TV", api = "https://www.juchangtv.cc/", kind = "juchang")

    private const val BASE = "https://www.juchangtv.cc"
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    fun headers(): Map<String, String> = mapOf("User-Agent" to UA, "Referer" to "$BASE/")

    // 成人兜底：站内分类无成人（电影/电视剧/综艺/动漫/纪录片/短剧/体育），标题再筛一遍。
    private val ADULT_TITLE = Regex(
        "成人|伦理|三级|情色|色情|淫|女优|无码|有码|里番|工口|福利姬|擦边",
        RegexOption.IGNORE_CASE
    )

    internal fun isAdultTitle(title: String): Boolean = ADULT_TITLE.containsMatchIn(title)

    /** Cloudflare 人机验证挑战页（机房出口实测回这个）：当没拿到数据，静默失败。 */
    internal fun isChallengePage(html: String): Boolean =
        html.contains("Just a moment") || html.contains("cf-challenge") ||
            html.contains("challenges.cloudflare.com")

    private suspend fun fetchHtml(url: String, referer: String = "$BASE/"): String? {
        val headers = headers().toMutableMap()
        headers["Referer"] = referer
        headers["Accept-Language"] = "zh-CN,zh;q=0.9"
        val r = Http.rawGet(url, PlayerConfig.sniffQueueTimeoutMs, 4 * 1024 * 1024, headers)
        if (r.code !in 200..299) return null
        val html = decodeText(r.bytes)
        return html.takeIf { it.isNotBlank() && !isChallengePage(it) }
    }

    // ---------- 搜索 ----------

    suspend fun search(wd: String): List<VodItem> = try {
        withTimeoutOrNull(PlayerConfig.searchTimeoutMs) {
            val html = fetchHtml("$BASE/search?wd=" + urlEncode(wd)) ?: return@withTimeoutOrNull emptyList()
            parseSearch(html)
        } ?: emptyList()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    /**
     * 搜索结果页抠卡片：详情链接 /v/编号-别名.html 为锚，标题取 title 属性
     * （没有就取卡片内 vod-mini-name 文本），海报取卡片内 data-original/img，
     * 备注取 vod-mini-class。搜索页机房被拦没验到真页，结构按首页同款卡片
     * （vod-mini-item，2026-12-30 实探）容错写；卡片抠不到再试内嵌 JSON。
     */
    internal fun parseSearch(html: String): List<VodItem> {
        if (isChallengePage(html)) return emptyList()
        val out = mutableListOf<VodItem>()
        val seen = mutableSetOf<String>()
        val anchorRe = Regex("""<a\b[^>]*href\s*=\s*["']/v/(\d+)-[^"']*\.html["'][^>]*>""", RegexOption.IGNORE_CASE)
        val anchors = anchorRe.findAll(html).toList()
        for ((idx, m) in anchors.withIndex()) {
            val id = m.groupValues[1]
            if (id in seen) continue
            val end = anchors.getOrNull(idx + 1)?.range?.first ?: minOf(html.length, m.range.first + 3000)
            val card = html.substring(m.range.first, minOf(end, m.range.first + 3000))
            val name = attrOf(m.value, "title").ifBlank {
                Regex("""vod-mini-name[^>]*>([^<]+)<""").find(card)?.groupValues?.get(1).orEmpty()
            }.let { cleanText(it) }
            // 先验名字再占去重位：封面链接可能没标题，别把后面带标题的卡片挡掉
            if (name.isBlank() || isAdultTitle(name)) continue
            seen += id
            val pic = Regex("""(?:data-original|data-hero-poster)\s*=\s*["']([^"']+)["']""").find(card)?.groupValues?.get(1)
                ?: Regex("""<img[^>]+(?:data-src|src)\s*=\s*["']([^"']+)["']""").find(card)?.groupValues?.get(1)
                ?: ""
            val remarks = cleanText(
                Regex("""vod-mini-class[^>]*>([^<]*)<""").find(card)?.groupValues?.get(1).orEmpty()
            )
            if (isAdultTitle(remarks)) continue
            out += VodItem(
                id = id, name = name, pic = absolutize(pic), remarks = remarks,
                sourceName = SOURCE.name, sourceId = SOURCE.id
            )
            if (out.size >= 20) break
        }
        return out.ifEmpty { parseSearchJson(html) }
    }

    /** 兜底：结果若以内嵌 JSON 给（vod_id/vod_name/vod_pic），按就近配对抠。 */
    private fun parseSearchJson(html: String): List<VodItem> {
        val out = mutableListOf<VodItem>()
        val seen = mutableSetOf<String>()
        for (m in Regex(""""vod_name"\s*:\s*"([^"]+)"""").findAll(html)) {
            val windowStart = maxOf(0, m.range.first - 600)
            val before = html.substring(windowStart, m.range.first)
            val id = Regex(""""vod_id"\s*:\s*"?(\d+)""").findAll(before).lastOrNull()?.groupValues?.get(1) ?: continue
            if (id in seen) continue
            val name = cleanText(m.groupValues[1])
            if (name.isBlank() || isAdultTitle(name)) continue
            seen += id
            val around = html.substring(windowStart, minOf(html.length, m.range.last + 600))
            val pic = Regex(""""vod_pic"\s*:\s*"([^"]*)"""").find(around)?.groupValues?.get(1).orEmpty()
            out += VodItem(
                id = id, name = name, pic = absolutize(unescape(pic)),
                sourceName = SOURCE.name, sourceId = SOURCE.id
            )
            if (out.size >= 20) break
        }
        return out
    }

    // ---------- 详情：内嵌 catalog JSON 给全部线路，集链接按线序/集序拼 ----------

    suspend fun detail(vodId: String): Result<VodDetail> = try {
        val id = vodId.trim().filter { it.isDigit() }
        if (id.isBlank()) {
            Result.failure(FetchException(FetchError.Parse, "剧场TV编号不对"))
        } else {
            val html = fetchHtml("$BASE/v/$id-v.html")
            val parsed = html?.let { parseDetail(id, it) }
            if (parsed == null || parsed.lines.isEmpty()) {
                Result.failure(FetchException(FetchError.Parse, "剧场TV详情没拿到（可能被验证拦了，稍后再试）"))
            } else {
                Result.success(parsed)
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    internal fun parseDetail(id: String, html: String): VodDetail? {
        if (isChallengePage(html)) return null
        val h1 = cleanText(Regex("""<h1[^>]*>(.*?)</h1>""", RegexOption.DOT_MATCHES_ALL)
            .find(html)?.groupValues?.get(1).orEmpty())
        val year = Regex("""[（(]((?:19|20)\d{2})[）)]""").find(h1)?.groupValues?.get(1)
            ?: Regex("""上映时间[^0-9]{0,20}((?:19|20)\d{2})""").find(stripTags(html))?.groupValues?.get(1)
            ?: ""
        val name = h1.replace(Regex("""\s*[（(](?:19|20)\d{2}[）)]\s*$"""), "").trim()
            .ifBlank {
                Regex("""《([^》]+)》""").find(metaContent(html, "og:title"))?.groupValues?.get(1).orEmpty()
            }
        if (name.isBlank() || isAdultTitle(name)) return null
        val content = cleanText(
            Regex("""vod-desc-text[^>]*>(.*?)</div>""", RegexOption.DOT_MATCHES_ALL)
                .find(html)?.groupValues?.get(1).orEmpty()
        ).ifBlank { cleanText(metaContent(html, "og:description")) }
        val text = stripTags(html)
        val director = Regex("""导演[:：]?\s*([^\s状态地区上映简介]{1,40})""").find(text)
            ?.groupValues?.get(1)?.trim()?.trim(',', '，').orEmpty()
        return VodDetail(
            id = id,
            name = name,
            pic = absolutize(metaContent(html, "og:image")),
            year = year,
            director = director,
            content = content.take(600),
            lines = parseLines(id, html)
        )
    }

    /**
     * 线路三路容错：① 内嵌 catalog JSON（实探有，线路/集名齐全，顺序即线序）；
     * ② 页签 data-label 命名 + 页面上现成的集链接按线序分组（只有首线 SSR 时
     * 其余线没集就丢，不塞空线）；③ 纯集链接分组，线名叫线路N。
     */
    internal fun parseLines(id: String, html: String): List<PlayLine> {
        val catalog = Regex("""data-detail-play-catalog[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
            .find(html)?.groupValues?.get(1)?.trim()
        if (!catalog.isNullOrBlank()) {
            val root = parseJsonOrNull(catalog) as? JsonObject
            val lines = root?.optJSONArray("lines")
            if (lines != null && lines.size > 0) {
                val out = mutableListOf<PlayLine>()
                for (i in 0 until minOf(lines.size, 20)) {
                    val line = lines.optJSONObject(i) ?: continue
                    val label = line.optString("source_label").trim()
                        .ifBlank { line.optString("play_from").trim() }
                        .ifBlank { "线路${i + 1}" }
                    val epsArr = line.optJSONArray("episodes") ?: continue
                    val lineId = line.optLong("line_id", 0L)
                    val sourceVodId = line.optLong("source_vod_id", 0L)
                    val eps = mutableListOf<Episode>()
                    for (j in 0 until minOf(epsArr.size, 2000)) {
                        val ep = epsArr.optJSONObject(j) ?: continue
                        val epName = ep.optString("episode_name").trim().ifBlank { "第${j + 1}集" }
                        val epNo = ep.optInt("episode_no", j + 1).takeIf { it > 0 } ?: (j + 1)
                        // 取流接口要 line_id/url_id，拼进集链接 query，resolve 时抠回来
                        val urlId = ep.optLong("url_id", 0L)
                        val tail = if (lineId > 0 && urlId > 0) {
                            "?line_id=$lineId&url_id=$urlId" +
                                if (sourceVodId > 0) "&source_vod_id=$sourceVodId" else ""
                        } else ""
                        eps += Episode(epName, "$BASE/p/$id-${i + 1}-$epNo.html$tail")
                    }
                    if (eps.isNotEmpty()) out += PlayLine(label, eps)
                }
                if (out.isNotEmpty()) return out
            }
        }
        // 页签线名（panel 序号 → 名字）+ 现成集链接分组
        val tabNames = mutableMapOf<Int, String>()
        for (m in Regex("""data-target\s*=\s*["']#ewave-playlist-panel-(\d+)["'][^>]*data-label\s*=\s*["']([^"']*)["']""")
            .findAll(html)) {
            m.groupValues[1].toIntOrNull()?.let { tabNames[it] = cleanText(m.groupValues[2]) }
        }
        val bySid = linkedMapOf<Int, MutableList<Episode>>()
        val seenUrl = mutableSetOf<String>()
        val epRe = Regex("""<a\b[^>]*href\s*=\s*["'](/p/$id-(\d+)-(\d+)\.html)["'][^>]*>(.*?)</a>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        for (m in epRe.findAll(html)) {
            val path = m.groupValues[1]
            val sid = m.groupValues[2].toIntOrNull() ?: continue
            if (path in seenUrl) continue
            val epName = cleanText(m.groupValues[4])
            // 「立即播放」和第1集同地址：先验集名再占去重位，别把第1集吞掉
            if (epName.isBlank() || epName.contains("立即播放")) continue
            seenUrl += path
            bySid.getOrPut(sid) { mutableListOf() } += Episode(epName, BASE + path)
        }
        return bySid.entries.sortedBy { it.key }.map { (sid, eps) ->
            PlayLine(tabNames[sid]?.takeIf { it.isNotBlank() } ?: "线路$sid", eps)
        }
    }

    // ---------- 取流：ticket → resolve 接口（网页播放器同款），抠页只作兜底 ----------

    /** 集链接 → (vodId, 线序, 集序, lineId, urlId, sourceVodId)；id 没带时为 0。 */
    internal fun parsePlayIds(pageUrl: String): LongArray? {
        val m = Regex("""/p/(\d+)-(\d+)-(\d+)\.html""").find(pageUrl) ?: return null
        fun q(name: String): Long =
            Regex("""[?&]$name=(\d+)""").find(pageUrl)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        return longArrayOf(
            m.groupValues[1].toLong(), m.groupValues[2].toLong(), m.groupValues[3].toLong(),
            q("line_id"), q("url_id"), q("source_vod_id")
        )
    }

    /** 详情 catalog 按线序/集序补 line_id/url_id/source_vod_id（旧记录集链接没带 id 时用）。 */
    internal fun catalogIds(html: String, sid: Int, nid: Int): LongArray? {
        val catalog = Regex("""data-detail-play-catalog[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
            .find(html)?.groupValues?.get(1)?.trim() ?: return null
        val lines = (parseJsonOrNull(catalog) as? JsonObject)?.optJSONArray("lines") ?: return null
        val line = lines.optJSONObject(sid - 1) ?: return null
        val eps = line.optJSONArray("episodes") ?: return null
        var ep = eps.optJSONObject(nid - 1)
        if (ep == null || ep.optInt("episode_no", nid) != nid) {
            ep = null
            for (j in 0 until eps.size) {
                val e = eps.optJSONObject(j) ?: continue
                if (e.optInt("episode_no", -1) == nid) { ep = e; break }
            }
        }
        val lineId = line.optLong("line_id", 0L)
        val urlId = ep?.optLong("url_id", 0L) ?: 0L
        if (lineId <= 0 || urlId <= 0) return null
        return longArrayOf(lineId, urlId, line.optLong("source_vod_id", 0L))
    }

    private suspend fun postJson(url: String, body: String, referer: String): JsonObject? {
        // Origin 头是硬要求：不带 ticket 接口回 origin_denied（2026-12-30 实测）
        val r = Http.rawPost(
            url, body,
            headers = mapOf("Origin" to BASE, "Referer" to referer),
            timeoutMs = PlayerConfig.directReqTimeoutMs
        )
        if (r.code !in 200..299) return null
        val root = parseJsonOrNull(decodeText(r.bytes).trim()) as? JsonObject ?: return null
        return root.takeIf { it.optInt("code", -1) == 0 }?.optJSONObject("data")
    }

    /** ticket 换 token 再 resolve 换直链；任一步失败回 null。 */
    private suspend fun ticketResolve(vodId: Long, lineId: Long, urlId: Long, sourceVodId: Long): String? {
        val referer = "$BASE/v/$vodId-v.html"
        val ticket = postJson(
            "$BASE/api/v2/vods/$vodId/play/ticket",
            """{"vod_id":$vodId,"line_id":$lineId,"url_id":$urlId,"source_vod_id":${if (sourceVodId > 0) sourceVodId else vodId}}""",
            referer
        ) ?: return null
        val token = ticket.optString("token").trim()
        if (token.isBlank()) return null
        val resolved = postJson(
            "$BASE/api/v2/play/resolve",
            """{"token":"$token"}""",
            referer
        ) ?: return null
        val playUrl = unescape(resolved.optString("play_url").trim())
        return playUrl.takeIf {
            it.startsWith("http") && (MediaUrls.isPlayableMediaUrl(it) || SniffMatch.isSniffMediaUrl(it))
        }
    }

    suspend fun resolve(pageUrl: String): String? {
        if (!pageUrl.contains("juchangtv.cc")) return null
        return try {
            val ids = parsePlayIds(pageUrl)
            if (ids != null) {
                var lineId = ids[3]; var urlId = ids[4]; var sourceVodId = ids[5]
                if (lineId <= 0 || urlId <= 0) {
                    // 旧记录/兜底线路集链接没带 id：回详情 catalog 按线序集序补
                    val detailHtml = fetchHtml("$BASE/v/${ids[0]}-v.html")
                    val got = detailHtml?.let { catalogIds(it, ids[1].toInt(), ids[2].toInt()) }
                    if (got != null) { lineId = got[0]; urlId = got[1]; sourceVodId = got[2] }
                }
                if (lineId > 0 && urlId > 0) {
                    ticketResolve(ids[0], lineId, urlId, sourceVodId)?.let { return it }
                }
            }
            val html = fetchHtml(pageUrl.substringBefore('?'), referer = "$BASE/") ?: return null
            extractMedia(html)?.let { return it }
            // iframe 播放器跟一层（解析站模板同款路，静态嗅探兜底也认）
            for (src in ParseResolver.iframeSrcs(html).take(3)) {
                val next = ParseResolver.resolveRelative(pageUrl, src) ?: continue
                if (next.contains("juchangtv.cc") && next == pageUrl) continue
                val inner = try {
                    fetchHtml(next, referer = pageUrl)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                } ?: continue
                extractMedia(inner)?.let { return it }
            }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 播放页 HTML → 直链：先认 player 配置的 url 字段（MacCMS encrypt 三态：
     * 明文 / 百分号编码 / base64），再认页面里明写的 m3u8/mp4（ParseResolver 同款
     * 把关，广告域名由 SniffMatch 滤）。抠不到回 null，调用方落静态嗅探兜底。
     */
    internal fun extractMedia(html: String): String? {
        if (isChallengePage(html)) return null
        // player_aaaa / player_data 配置段优先，防页面其他 url 字段（广告/推荐）抢先
        val playerAt = html.indexOf("player_")
        val scopes = if (playerAt >= 0) {
            listOf(html.substring(playerAt, minOf(html.length, playerAt + 3000)), html)
        } else {
            listOf(html)
        }
        for (scope in scopes) {
            for (m in Regex(""""url"\s*:\s*"([^"]+)"""").findAll(scope)) {
                decodePlayerUrl(m.groupValues[1])?.let { return it }
            }
        }
        return ParseResolver.mediaFromHtml(html)
    }

    /** player 配置 url 三态解码：明文直链 / 百分号编码 / base64，解出媒体直链才收。 */
    internal fun decodePlayerUrl(raw0: String): String? {
        val raw = unescape(raw0).trim()
        if (raw.isBlank()) return null
        val candidates = mutableListOf(raw)
        percentDecode(raw)?.let { if (it != raw) candidates += it }
        base64DecodeText(raw)?.let { candidates += it.trim() }
        for (c in candidates) {
            val abs = absolutize(c)
            if (abs.startsWith("http") && (MediaUrls.isPlayableMediaUrl(abs) || SniffMatch.isSniffMediaUrl(abs))) {
                return abs
            }
        }
        return null
    }

    // ---------- 小工具 ----------

    private fun attrOf(tag: String, name: String): String =
        Regex("""$name\s*=\s*["']([^"']*)["']""", RegexOption.IGNORE_CASE)
            .find(tag)?.groupValues?.get(1).orEmpty()

    private fun metaContent(html: String, property: String): String {
        val re1 = Regex(
            """<meta[^>]+(?:property|name)\s*=\s*["']${Regex.escape(property)}["'][^>]+content\s*=\s*["']([^"']*)["']""",
            RegexOption.IGNORE_CASE
        )
        val re2 = Regex(
            """<meta[^>]+content\s*=\s*["']([^"']*)["'][^>]+(?:property|name)\s*=\s*["']${Regex.escape(property)}["']""",
            RegexOption.IGNORE_CASE
        )
        return unescape(re1.find(html)?.groupValues?.get(1) ?: re2.find(html)?.groupValues?.get(1) ?: "")
    }

    private fun absolutize(url0: String): String {
        val url = unescape(url0).trim()
        if (url.isBlank() || url.startsWith("http://") || url.startsWith("https://")) return url
        if (url.startsWith("//")) return "https:$url"
        if (url.startsWith("/")) return BASE + url
        return url
    }

    private fun unescape(s: String): String = s
        .replace("\\/", "/")
        .replace("\\u002F", "/").replace("\\u002f", "/")
        .replace("&amp;", "&").replace("&quot;", "\"")
        .replace("&#39;", "'").replace("&apos;", "'")
        .replace("&lt;", "<").replace("&gt;", ">")
        .replace("&nbsp;", " ")

    private fun stripTags(html: String): String =
        unescape(html.replace(Regex("""<script.*?</script>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), " ")
            .replace(Regex("""<style.*?</style>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), " ")
            .replace(Regex("<[^>]+>"), " "))
            .replace(Regex("""\s+"""), " ").trim()

    private fun cleanText(s: String): String = stripTags(s)

    private fun percentDecode(s: String): String? {
        if (!s.contains('%')) return null
        return try {
            val bytes = mutableListOf<Byte>()
            var i = 0
            while (i < s.length) {
                if (s[i] == '%' && i + 2 < s.length) {
                    val hex = s.substring(i + 1, i + 3).toIntOrNull(16) ?: return null
                    bytes += hex.toByte()
                    i += 3
                } else {
                    s[i].toString().encodeToByteArray().forEach { bytes += it }
                    i++
                }
            }
            bytes.toByteArray().decodeToString()
        } catch (_: Exception) {
            null
        }
    }

    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    private fun base64DecodeText(s: String): String? {
        val t = s.trim()
        if (t.length < 16 || !t.all { it.isLetterOrDigit() || it == '+' || it == '/' || it == '=' }) return null
        return try {
            kotlin.io.encoding.Base64.decode(t).decodeToString()
        } catch (_: Exception) {
            null
        }
    }
}
