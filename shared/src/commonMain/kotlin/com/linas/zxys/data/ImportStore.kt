package com.linas.zxys.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * 导入识别结果。来源 android data/ImportStore.kt。
 * LiveOk = 直播订阅导入成功（调用方跳直播页）。
 */
sealed class ImportOutcome(val message: String, val ok: Boolean) {
    /** 配置 music 段的音源条目（采集订阅带）：主导入先返回，调用方异步下载比对、弹窗确认后再装，不拖慢导入。 */
    var musicEntries: List<com.linas.zxys.music.MusicSubEntry> = emptyList()
    /** 带 music 段的订阅地址（自动跟新拉它）；粘贴 JSON 导入时为空。 */
    var musicConfigUrl: String = ""
    /** 配置里有 music 段（哪怕是空数组 = 音源全删了，也要处理移除）。 */
    var hasMusicSegment: Boolean = false

    class Ok(message: String) : ImportOutcome(message, true)
    class Fail(message: String) : ImportOutcome(message, false)
    class LiveOk(message: String) : ImportOutcome(message, true)

    /** 多仓列表（{"urls":[{"name","url"}]}）：还没导入，调用方列出条目让用户点选一条再走普通导入。 */
    class MultiRepo(val entries: List<MultiRepoEntry>, message: String) : ImportOutcome(message, false)
}

/** 多仓里的一条配置。 */
data class MultiRepoEntry(val name: String, val url: String)

/**
 * 导入识别核心（导入页 / 扫码推送 / 以后的投屏共用）。来源 android data/ImportStore.kt（fix16，418 行），
 * 识别顺序与全部文案逐字保留：批量（fix14）→ 归一化（12.14）→ JSON 直贴 → py 脚本直贴 →
 * http(s) 拉回后：CMS 接口地址（12.43）/ JSON 配置 / 台单 / .py / 脚本原文 / api.php / 网站源。
 */
object ImportStore {

    /** 粘贴脚本落盘（测试可替换）。默认 [PastedScripts.save]。 */
    var pastedScriptSaver: (String) -> String = { PastedScripts.save(it) }

    fun hostOf(url: String): String = UrlUtil.hostOrNull(url)?.ifBlank { url } ?: url

    /** 12.43：CMS 采集接口地址的形状（只看 ? 之前）。 */
    fun isCmsApiUrl(url: String): Boolean {
        val u = url.substringBefore("?").lowercase()
        return u.contains("api.php") || u.contains("xml.php") || u.contains("/provide/")
    }

    /**
     * 多仓识别：{"code":200,"count":129,"urls":[{"name":"白茶杯狐","url":"https://…/x.json"},…]}
     * 地址常伪装成采集接口（…/api.php/provide/vod/），当采集源拉是 0 条。认出后列条目让用户点选。
     * 要求：没有 sites/lives/list（真配置/采集数据不误伤），urls 至少 2 条且过半是带 http 地址的对象；空 url 不列。
     */
    fun parseMultiRepo(text: String): List<MultiRepoEntry>? {
        val root = parseJsonObjectOrNull(text.trim()) ?: return null
        if (root.has("sites") || root.has("lives") || root.has("list")) return null
        val arr = root.optJSONArray("urls") ?: return null
        if (arr.size < 2) return null
        val out = mutableListOf<MultiRepoEntry>()
        val seen = HashSet<String>()
        for (i in 0 until arr.size) {
            val o = arr.optJSONObject(i) ?: continue
            val url = o.optString("url").trim()
            if (!url.startsWith("http://") && !url.startsWith("https://")) continue
            // 播放直链列表（.m3u8/.mp4）不是多仓配置，别误杀
            val low = url.lowercase().substringBefore("?")
            if (low.endsWith(".m3u8") || low.endsWith(".mp4") || low.endsWith(".flv") || low.endsWith(".mkv")) continue
            val name = o.optString("name").trim().ifBlank { hostOf(url) }
            if (seen.add("$name|$url")) out.add(MultiRepoEntry(name, url))
        }
        return if (out.size >= 2 && out.size * 2 >= arr.size) out else null
    }

    /** 多仓地址之前被误加成采集源的，清掉那个假源（导入历史留着，点它能重新打开多仓列表）。 */
    private fun dropBogusCmsSource(stores: Stores, url: String) {
        try {
            val clean = cleanCmsUrl(url)
            val doomed = stores.loadVodSources().filter { cleanCmsUrl(it.api) == clean }
            if (doomed.isNotEmpty()) stores.deleteVodSources(doomed.map { it.id }.toSet())
        } catch (_: Throwable) { }
    }

    private fun multiRepoOutcome(stores: Stores, entries: List<MultiRepoEntry>, fromUrl: String?): ImportOutcome {
        if (fromUrl != null) {
            dropBogusCmsSource(stores, fromUrl)
            stores.recordImportHistory(fromUrl)
        }
        return ImportOutcome.MultiRepo(entries, "这是多仓列表，共 ${entries.size} 条配置，选一条导入")
    }

    /** 12.43：CMS 源名从域名取，去一级后缀（hhzyapi.com → hhzyapi）。 */
    fun cmsNameOf(url: String): String {
        val host = hostOf(url).removePrefix("www.")
        val dot = host.lastIndexOf('.')
        return if (dot > 0) host.substring(0, dot) else host
    }

    /**
     * 12.14：导入文本归一化（电视键盘的毛病）：零宽字符/全角标点、链接前缀文字、缺冒号/单斜杠、host 里的逗号。
     * JSON 与 py 脚本原文只去零宽/BOM（审查第 22 条）。
     */
    fun normalizeImportText(raw: String): String {
        var s = raw.filter { it != '\u200B' && it != '\u200C' && it != '\u200D' && it != '\uFEFF' }
        val light = s.trim()
        if (light.startsWith("{") || light.startsWith("[") || light.contains("def homeContent(")) return light
        val sb = StringBuilder(s.length)
        for (ch in s) {
            when {
                ch == '\u3000' -> sb.append(' ')
                ch == '\u00A0' -> sb.append(' ')
                ch in '\uFF01'..'\uFF5E' -> sb.append((ch.code - 0xFEE0).toChar())
                else -> sb.append(ch)
            }
        }
        s = sb.toString().trim()
        if (s.startsWith("{") || s.startsWith("[")) return s
        if (!s.contains("def homeContent(")) {
            val httpIdx = s.indexOf("http")
            if (httpIdx > 0) s = s.substring(httpIdx)
        }
        if (s.startsWith("https//")) s = "https://" + s.removePrefix("https//")
        else if (s.startsWith("http//")) s = "http://" + s.removePrefix("http//")
        if (s.startsWith("https:/") && !s.startsWith("https://")) s = "https://" + s.removePrefix("https:/")
        else if (s.startsWith("http:/") && !s.startsWith("http://")) s = "http://" + s.removePrefix("http:/")
        val schemeEnd = when {
            s.startsWith("https://") -> 8
            s.startsWith("http://") -> 7
            else -> -1
        }
        if (schemeEnd > 0) {
            val rest = s.substring(schemeEnd)
            val hostEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) rest.length else it }
            val host = rest.substring(0, hostEnd).replace(',', '.')
            s = s.substring(0, schemeEnd) + host + rest.substring(hostEnd)
        }
        // 0.4.5：单条链接再宽松整理（引号 / 括号 / 结尾标点 / 中间空格 / 没写 http://）
        return ImportSniff.tidyUrl(s)
    }

    /** v12：.py 链接的文件名去后缀当源名；取不到退回 host。 */
    fun spiderNameOf(url: String): String =
        url.substringBefore("?").substringAfterLast("/")
            .removeSuffix(".py").removeSuffix(".PY")
            .ifBlank { hostOf(url) }

    /** 12.8：相对路径的 spider 按配置地址拼成绝对（;md5; 后缀原样接回）；出错原样。 */
    internal fun resolveSpider(spider: String, baseUrl: String): String {
        if (spider.isBlank() || baseUrl.isBlank()) return spider
        return try {
            val idx = spider.lowercase().indexOf(";md5;")
            val urlPart = if (idx <= 0) spider.trim() else spider.substring(0, idx).trim()
            val suffix = if (idx <= 0) "" else spider.substring(idx).trim()
            if (urlPart.isEmpty() || urlPart.contains("://")) return spider
            UrlUtil.resolve(baseUrl, urlPart) + suffix
        } catch (_: Exception) {
            spider
        }
    }

    /** 12.2：JSON 导入（直贴与拉回共用）：点播源 + lives 直播订阅一起进。 */
    internal fun importJson(stores: Stores, jsonText0: String, historyText: String, baseUrl: String = ""): ImportOutcome {
        // 0.4.1：Base64 / “图片**Base64” 包装、前面混了字符的配置先解包（旧 WPF Unwrap）
        val jsonText = if (parseJsonOrNull(jsonText0) != null) jsonText0 else ConfigText.unwrap(jsonText0)
        val root = parseJsonObjectOrNull(jsonText)
        if (parseJsonOrNull(jsonText) == null) {
            return ImportOutcome.Fail("内容不是有效的 JSON（${jsonErrorHint(jsonText)}）")
        }
        // 多仓列表不是配置：列条目让用户点选（地址伪装成采集接口时也走这里）
        parseMultiRepo(jsonText)?.let {
            return multiRepoOutcome(stores, it, historyText.takeIf { h -> h.startsWith("http") })
        }
        // 12.43：直接粘贴/拉回的 CMS 数据列表不是配置。
        if (root != null && !root.has("sites") && root.has("code") && root.has("list")) {
            return ImportOutcome.Fail("这是采集接口返回的数据列表，不是接口配置；请粘贴采集接口地址，如 https://hhzyapi.com/api.php/provide/vod/")
        }
        val spider = root?.optString("spider", "") ?: ""
        val cfg = VodClient.parseImportedConfig(jsonText, resolveSpider(spider, baseUrl), baseUrl)
        val parsed = cfg.sources
        val (a, s, b0) = stores.addVodSources(parsed)
        val b = b0 + cfg.invalid
        val liveSubs = VodClient.parseLiveSubs(jsonText, baseUrl)
        val l = if (liveSubs.isEmpty()) 0 else stores.transaction {
            var n = 0
            val cur = stores.loadLiveSubs().toMutableList()
            val seen = cur.map { it.url }.toMutableSet()
            for (sub in liveSubs) {
                if (seen.add(sub.url)) {
                    cur.add(0, sub.copy(id = randomId()))
                    n++
                }
            }
            if (n > 0) stores.saveLiveSubs(cur)
            n
        }
        // 0.4.17：配置带 parses 解析接口时一起存（旧版 12.52 同款）；只有 parses 的配置也算导入成功。
        val parseApis = ParseResolver.parseConfig(jsonText)
        val p = if (parseApis.isEmpty()) 0 else stores.addParseApis(parseApis)
        // 去广告名单制（对齐 OK）：配置 ads 域名表 + rules 嗅探规则一起存
        val (cfgAds, cfgRules) = AdRules.parseConfig(jsonText)
        val ad = stores.addAdRules(cfgAds, cfgRules)
        // 采集订阅 music 段：只认条目不下载脚本（下载比对弹窗在调用方异步做，导入主流程不被拖慢）
        val musicEntries = com.linas.zxys.music.MusicSubscription.parseEntries(root)
        val hasMusic = musicEntries != null
        val musicConfigUrl = baseUrl.ifBlank { historyText }.takeIf { it.startsWith("http://") || it.startsWith("https://") }.orEmpty()
        if (hasMusic && musicConfigUrl.isNotBlank())
            com.linas.zxys.music.MusicSubscription.rememberConfigUrl(stores, musicConfigUrl)
        val ok = a > 0 || s > 0 || l > 0 || p > 0 || ad > 0 || hasMusic
        if (ok) stores.recordImportHistory(historyText)
        if (ok) recordMapping(stores, historyText, parsed, liveSubs.map { it.url })
        // 0.4.2：记下本端跳过了多少个爬虫源（首页 / 搜索在零点播源时据此说清原因）
        if (cfg.skippedSpider > 0) markEngineSkipped(stores, cfg.skippedSpider)
        val android = PlatformProfile.isAndroid
        var m = if (android) "点播源：导入 $a 个，跳过 $s 个重复，$b 条格式不对"
        // 0.4.4：非安卓端（iOS / Windows / Mac）本端跑不了的爬虫源、远程接口静默跳过，不再提示；只报可用的
        else when {
            s > 0 -> "点播源：导入 $a 个，跳过 $s 个重复"
            a > 0 || (l == 0 && !hasMusic) -> "点播源：导入 $a 个"
            else -> ""
        }
        if (!ok && a == 0 && l == 0 && parsed.isEmpty() && liveSubs.isEmpty() && !hasMusic) {
            m = when {
                root != null && !root.has("sites") && !root.has("lives") && parsed.isEmpty() ->
                    "没认出源：JSON 里没有 sites / lives，也不是 {\"name\",\"api\"} 列表"
                !android -> if (cfg.invalid > 0 && cfg.skippedSpider == 0 && cfg.skippedOther == 0) "没有可导入的源（$b 条格式不对）" else "没有可导入的点播源或直播订阅"
                else -> m + "；没有可导入的采集源或直播订阅"
            }
        }
        // 12.51：jarUrl 为空的 jar 源导入时就明说。
        val noSpider = parsed.count { it.kind == "jar" && it.jarUrl.isBlank() }
        if (noSpider > 0) m += "；其中 $noSpider 个 jar 源没有 spider 地址，不可用"
        if (l > 0) m += (if (m.isBlank()) "" else "；") + "直播订阅：导入 $l 个"
        if (p > 0) m += (if (m.isBlank()) "" else "；") + "解析接口：导入 $p 个"
        if (ad > 0) m += (if (m.isBlank()) "" else "；") + "去广告规则：导入 $ad 条"
        if (hasMusic) m += (if (m.isBlank()) "" else "；") +
            if (musicEntries.isNullOrEmpty()) "音乐音源：0 个" else "音乐音源：${musicEntries.size} 个（后台下载比对，有新的会弹窗确认）"
        val outcome = if (ok) ImportOutcome.Ok(m) else ImportOutcome.Fail(m)
        outcome.musicEntries = musicEntries.orEmpty()
        outcome.musicConfigUrl = musicConfigUrl
        outcome.hasMusicSegment = hasMusic
        return outcome
    }

    /** 0.4.2：最近一次导入跳过的爬虫源个数（非安卓端；engine_skipped.json）。 */
    fun markEngineSkipped(stores: Stores, n: Int) {
        try {
            stores.writeObject("engine_skipped.json", kotlinx.serialization.json.JsonObject(mapOf("count" to kotlinx.serialization.json.JsonPrimitive(n))))
        } catch (_: Throwable) { }
    }

    fun engineSkippedCount(stores: Stores): Int = try { stores.readObject("engine_skipped.json").optInt("count", 0) } catch (_: Throwable) { 0 }

    /** 12.36：记一条配置映射（只记已存进库的）。 */
    private fun recordMapping(stores: Stores, key: String, parsedVod: List<VodSource>, liveUrls: List<String>) {
        val vodIds = stores.vodIdsForSources(parsedVod)
        val subs = stores.loadLiveSubs()
        val urls = liveUrls.filter { u -> subs.any { it.url == u } }
        if (vodIds.isNotEmpty() || urls.isNotEmpty()) stores.recordImportSourceMapping(key, vodIds, urls)
    }

    /** 识别并导入一段文本（整个导入切到 IO，审查第 23 条）。 */
    suspend fun importSourceText(stores: Stores, raw: String): ImportOutcome =
        withContext(ioDispatcher) { importSourceTextOnIo(stores, raw) }

    /**
     * fix14：批量导入——每行一个链接，可带名字（“非凡,https://…”“非凡 https://…”“非凡$https://…”）。
     * JSON / 脚本原文 / m3u 原文不算批量；少于两条链接返回 null。
     */
    fun splitBatch(raw: String): List<Pair<String, String>>? {
        val t = raw.trim()
        if (t.startsWith("{") || t.startsWith("[") || t.contains("def homeContent(") ||
            t.contains("#EXTM3U") || t.contains("#EXTINF") || t.contains("#genre#")) return null
        val out = mutableListOf<Pair<String, String>>()
        for (line0 in t.lines()) {
            val line = line0.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) continue
            val idxs = BATCH_URL_RE.findAll(line).map { it.range.first }.toList()
            if (idxs.isEmpty()) continue
            for ((k, start) in idxs.withIndex()) {
                val end = if (k + 1 < idxs.size) idxs[k + 1] else line.length
                val url = line.substring(start, end).trim().trimEnd(',', '，', '|', ';', '；')
                val namePart = if (k == 0) line.substring(0, start) else ""
                val name = namePart.trim().trim(',', '，', '|', '$', ':', '：', '-', '=', ' ', '\t').trim()
                if (url.isNotBlank()) out.add(name to url)
            }
        }
        return if (out.size >= 2) out else null
    }

    private val BATCH_URL_RE = Regex("(?<![A-Za-z0-9=/%&?.:_\\-])https?(?::|//)")

    private suspend fun importBatch(stores: Stores, entries: List<Pair<String, String>>): ImportOutcome = coroutineScope {
        val gate = Semaphore(4)
        val results = entries.map { (name, rawUrl) ->
            async {
                gate.withPermit {
                    val url = normalizeImportText(rawUrl)
                    try {
                        if (name.isNotBlank() && isCmsApiUrl(url)) {
                            // 带名字的采集接口：按给的名字建源，不先拉一遍。
                            val added = VodSource(id = "", name = name, api = url, kind = VodSource.classify(url))
                            val (a, _, _) = stores.addVodSources(listOf(added))
                            if (a > 0) {
                                stores.recordImportHistory(url)
                                recordMapping(stores, url, listOf(added), emptyList())
                                ImportOutcome.Ok("已加进点播源「$name」")
                            } else ImportOutcome.Fail("这个点播源已经有了")
                        } else {
                            importSourceTextOnIo(stores, url)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        ImportOutcome.Fail("出错：${e.message ?: (e::class.simpleName ?: "Exception")}")
                    }
                }
            }
        }.awaitAll()
        val ok = results.count { it.ok }
        val dup = results.count { !it.ok && it.message.contains("已经有了") }
        val fail = results.size - ok - dup
        val live = results.any { it is ImportOutcome.LiveOk }
        val failNames = entries.zip(results).filter { (_, r) -> !r.ok && !r.message.contains("已经有了") }
            .take(3).joinToString("；") { (e, r) -> (e.first.ifBlank { hostOf(normalizeImportText(e.second)) }) + "：" + r.message.take(30) }
        val msg = buildString {
            append("批量导入 ${results.size} 条：成功 $ok")
            if (dup > 0) append("，已有 $dup")
            if (fail > 0) append("，失败 $fail")
            if (failNames.isNotEmpty()) append("（$failNames）")
        }
        when {
            ok == 0 -> ImportOutcome.Fail(msg)
            live -> ImportOutcome.LiveOk(msg)
            else -> ImportOutcome.Ok(msg)
        }
    }

    private fun addSingle(stores: Stores, text: String, added: VodSource, okName: String): ImportOutcome {
        val (a, _, _) = stores.addVodSources(listOf(added))
        val ok = a > 0
        if (ok) {
            stores.recordImportHistory(text)
            recordMapping(stores, text, listOf(added), emptyList())
        }
        return if (ok) ImportOutcome.Ok("已加进点播源「$okName」") else ImportOutcome.Fail("这个点播源已经有了")
    }

    internal suspend fun importSourceTextOnIo(stores: Stores, raw: String): ImportOutcome {
        // 0.4.5：直接粘贴的台单原文（m3u / 带 #genre# 的 txt，不是链接）——说清楚要贴台单的链接
        val rawT = raw.trim().removePrefix("\uFEFF")
        if (rawT.contains('\n') && !rawT.startsWith("{") && !rawT.startsWith("[") && !rawT.contains("def homeContent(") && (ImportSniff.isM3u(rawT) || rawT.contains("#genre#", true))) {
            return ImportOutcome.Fail("这是直播台单的内容，请粘贴台单的链接（http 开头）")
        }
        splitBatch(raw)?.let { return importBatch(stores, it) }
        val text = normalizeImportText(raw)
        if (text.isEmpty()) return ImportOutcome.Fail("先粘贴点东西")
        if (text.startsWith("{") || text.startsWith("[")) {
            return importJson(stores, text, text)
        }
        // 0.4.1：直接粘贴的 Base64 包装配置（旧 WPF Unwrap）
        if (!text.startsWith("http") && !text.contains("def homeContent(")) {
            val u = ConfigText.unwrap(text)
            if (u.startsWith("{") || u.startsWith("[")) return importJson(stores, u, text)
            if (u.startsWith("http") && u != text) return importSourceTextOnIo(stores, u)
        }
        if (!PlatformProfile.showsPySources && text.contains("def homeContent(") && text.contains("def playerContent(")) {
            return ImportOutcome.Fail("没认出可导入的源（支持点播配置 JSON、采集接口、直播订阅）")
        }
        if (text.contains("def homeContent(") && text.contains("def playerContent(")) {
            // D：直接粘贴的 .py 脚本文本；超 5MB 不写盘。
            val api = try {
                pastedScriptSaver(text)
            } catch (_: Exception) {
                return ImportOutcome.Fail("脚本太大了，超过 5MB")
            }
            val name = "爬虫源-" + api.removePrefix("pasted:").take(6)
            val added = VodSource(id = "", name = name, api = api, kind = "spider")
            val (a, _, _) = stores.addVodSources(listOf(added))
            val ok = a > 0
            // 大脚本不进导入历史；只有进了历史（<64KB）才记映射。
            if (ok && text.length < 64 * 1024) {
                stores.recordImportHistory(text)
                recordMapping(stores, text, listOf(added), emptyList())
            }
            return if (ok) ImportOutcome.Ok("已加进点播源「$name」") else ImportOutcome.Fail("这个点播源已经有了")
        }
        if (text.startsWith("http://") || text.startsWith("https://")) {
            // 0.4.5：只写到 …/api.php（没参数）的苹果 CMS 地址补成 …/api.php/provide/vod/
            val t = if (!text.contains('?') && text.trimEnd('/').lowercase().endsWith("/api.php")) text.trimEnd('/') + "/provide/vod/" else text
            if (!PlatformProfile.isAndroid && isCmsApiUrl(t)) {
                // 多仓地址常伪装成采集接口：先拉一遍认内容，是多仓就列条目选，不是再走采集导入
                val body = VodClient.fetchImportTextResult(cleanCmsUrl(t)).getOrNull()?.trim().orEmpty()
                if (body.startsWith("{")) parseMultiRepo(body)?.let { return multiRepoOutcome(stores, it, cleanCmsUrl(t)) }
                return importCmsUrl(stores, t)
            }
            return importHttp(stores, t)
        }
        // 12.14：兜底文案回显收到的串（空白折叠、截 60 字）。
        val shown = text.replace(Regex("\\s+"), " ").take(60)
        return ImportOutcome.Fail("粘贴源链接或 JSON：链接要 http(s) 开头，JSON 要 { 或 [ 开头（收到的是：“$shown”）")
    }

    /**
     * 0.4.5：http(s) 链接——先拉原地址、按内容认；拉不通或认不出就按 [ImportSniff.candidates] 换写法再试
     *（结尾 / 有无、…/api.php/provide/vod/、只写域名时补苹果 CMS 默认地址；网络不通时再换 http↔https）。
     * 都不行才报错，报的是原地址的原因。认出来时导入历史记的是真正能用的那个地址。
     */
    private suspend fun importHttp(stores: Stores, text: String): ImportOutcome {
        val tried = LinkedHashSet<String>()
        val queue = ArrayDeque(ImportSniff.candidates(text))
        var firstFail: String? = null
        var firstBody: String? = null
        while (queue.isNotEmpty() && tried.size < 6) {
            val u = queue.removeFirst()
            if (!tried.add(u)) continue
            val result = VodClient.fetchImportTextResult(u)
            val fetched = result.getOrNull()
            if (fetched == null) {
                val err = result.exceptionOrNull()
                if (firstFail == null) firstFail = VodClient.describeFailure(err)
                // 网络层不通（连不上 / 证书 / 超时）才试另一种协议；HTTP 404 之类换协议没用
                if (u == text && (err as? FetchException)?.error == FetchError.Network) ImportSniff.schemeSwapped(u)?.let { queue.addFirst(it) }
                continue
            }
            val body0 = fetched.trim()
            if (u == text && firstBody == null) firstBody = body0
            importFetched(stores, u, body0, isOriginal = u == text)?.let { return it }
        }
        // 都没认出：原地址拉到了内容 → 按原来的兜底（安卓存网站源 / 其他端说清拉回的是什么）；原地址都拉不到 → 报原因
        val body = firstBody ?: return ImportOutcome.Fail("链接打不开：" + (firstFail ?: "未知原因"))
        if (PlatformProfile.isAndroid && isCmsApiUrl(text)) {
            val name = cmsNameOf(text)
            return addSingle(stores, text, VodSource(id = "", name = name, api = text, kind = VodSource.classify(text)), name)
        }
        return if (!PlatformProfile.isAndroid) {
            // 0.4.1：非安卓端没有网站源，不再悄悄存一个用不了的源，直接说清楚拉回来的是什么
            ImportOutcome.Fail("认不出这个链接（不是配置 JSON、采集接口，也不是直播台单）：" + VodClient.parseFailDetail(body))
        } else if (body.startsWith("{") || body.startsWith("[")) {
            importJson(stores, body, text, baseUrl = text)
        } else {
            // Task 21：普通 http(s) 地址当网站源入库。
            addSingle(stores, text, VodSource(id = "", name = hostOf(text), api = text, kind = VodSource.classify(text)), hostOf(text))
        }
    }

    /** 拉回来的内容按内容认；认不出返回 null（调用方换写法再试）。isOriginal=用户给的原地址（不是换出来的写法）。 */
    private fun importFetched(stores: Stores, text: String, body0: String, isOriginal: Boolean): ImportOutcome? {
        val kind = ImportSniff.sniff(body0)
        // 台单最先认（不看后缀、不看是不是点播入口）：#EXTM3U / #EXTINF / txt「名字,地址」「分组,#genre#」
        if (kind == ImportSniff.Kind.Playlist) {
            val name = hostOf(text)
            val added = stores.transaction {
                val cur = stores.loadLiveSubs().toMutableList()
                if (cur.any { it.url == text }) false
                else {
                    cur.add(0, LiveSubscription(randomId(), name, text))
                    stores.saveLiveSubs(cur)
                    true
                }
            }
            if (!added) return ImportOutcome.Fail("这个直播订阅已经有了")
            stores.recordImportHistory(text)
            recordMapping(stores, text, emptyList(), listOf(text))
            return ImportOutcome.LiveOk("已加直播订阅「$name」，去直播页刷新就能看")
        }
        // 多仓：地址长得像采集接口、返回的却是配置列表——先认它，别当采集源加（安卓捷径在下面）
        if (body0.startsWith("{")) parseMultiRepo(body0)?.let { return multiRepoOutcome(stores, it, text) }
        // 12.43：单个 CMS 采集接口地址——URL 本身就是源（安卓：拉通就加）
        if (PlatformProfile.isAndroid && isCmsApiUrl(text) && (isOriginal || kind == ImportSniff.Kind.CmsJson || kind == ImportSniff.Kind.CmsXml)) {
            val name = cmsNameOf(text)
            return addSingle(stores, text, VodSource(id = "", name = name, api = text, kind = VodSource.classify(text)), name)
        }
        // 0.4.1：Base64 包装的配置先解包；返回的是采集接口数据（JSON 列表 / XML rss）的，地址本身就是采集源
        val body = if (body0.startsWith("{") || body0.startsWith("[")) body0 else ConfigText.unwrap(body0).let { u -> if (u.startsWith("{") || u.startsWith("[")) u else body0 }
        if (!PlatformProfile.isAndroid) {
            val o = VodClient.cmsJsonObject(body)
            if (o != null && ImportSniff.isCmsData(o)) return importCmsUrlSync(stores, text, xml = false)
            if (kind == ImportSniff.Kind.CmsXml) return importCmsUrlSync(stores, text, xml = true)
        }
        return when {
            body.startsWith("{") || body.startsWith("[") -> {
                // 换出来的写法只认真配置，不拿它的报错顶替原地址
                if (!isOriginal && parseJsonOrNull(body) == null) null else importJson(stores, body, text, baseUrl = text)
            }
            !PlatformProfile.showsPySources && (text.substringBefore("?").lowercase().endsWith(".py") || kind == ImportSniff.Kind.PyScript) ->
                ImportOutcome.Fail("没认出可导入的源（支持点播配置 JSON、采集接口、直播订阅）")
            text.substringBefore("?").lowercase().endsWith(".py") || kind == ImportSniff.Kind.PyScript -> {
                val name = spiderNameOf(text)
                addSingle(stores, text, VodSource(id = "", name = name, api = text, kind = "spider"), name)
            }
            PlatformProfile.isAndroid && isOriginal && (text.contains("api.php") || text.contains("xml.php") || text.contains("/provide/")) ->
                addSingle(stores, text, VodSource(id = "", name = hostOf(text), api = text, kind = VodSource.classify(text)), hostOf(text))
            // 安卓：换出来的写法返回了采集数据 → 按采集接口加
            PlatformProfile.isAndroid && !isOriginal && (kind == ImportSniff.Kind.CmsJson || kind == ImportSniff.Kind.CmsXml) ->
                addSingle(stores, text, VodSource(id = "", name = cmsNameOf(text), api = text, kind = VodSource.classify(text)), cmsNameOf(text))
            else -> null
        }
    }

    /** 已确认是采集数据的地址：直接加（不再试拉）。 */
    private fun importCmsUrlSync(stores: Stores, raw: String, xml: Boolean): ImportOutcome {
        val url = cleanCmsUrl(raw)
        val name = cmsNameOf(url)
        val src = VodSource(id = "", name = name, api = url, kind = "api", cmsType = if (xml) 0 else 1)
        val (a, _, _) = stores.addVodSources(listOf(src))
        if (a > 0) {
            stores.recordImportHistory(url)
            recordMapping(stores, url, listOf(src), emptyList())
        }
        return if (a > 0) ImportOutcome.Ok("已加进点播源「$name」（${if (xml) "XML" else "JSON"} 采集接口）")
        else ImportOutcome.Fail("这个点播源已经有了")
    }

    /** 0.4.1：JSON 解析失败时指出大概哪里不对。 */
    internal fun jsonErrorHint(t: String): String {
        val s = t.trim()
        return when {
            s.isEmpty() -> "内容是空的"
            !s.startsWith("{") && !s.startsWith("[") -> "开头不是 { 或 [：${s.take(30)}"
            else -> try {
                CompatJson.parseToJsonElement(s); "未知原因"
            } catch (e: Exception) {
                (e.message ?: "格式错误").lines().first().take(80)
            }
        }
    }

    /** 采集接口地址去掉 ac/pg/wd/ids/t/h 这些请求参数（用户常把 ?ac=list 一起贴进来）。 */
    fun cleanCmsUrl(url: String): String {
        val q = url.indexOf('?')
        if (q < 0) return url.trim()
        val base = url.substring(0, q)
        val keep = url.substring(q + 1).split('&').filter { p ->
            val k = p.substringBefore('=').lowercase()
            p.isNotBlank() && k !in setOf("ac", "pg", "wd", "ids", "t", "h", "page", "limit")
        }
        return (if (keep.isEmpty()) base else base + "?" + keep.joinToString("&")).trim()
    }

    /**
     * 0.4.1（非安卓）：单条采集接口地址——旧 iOS / WPF 是直接加进源（不先拉一遍），这里加进去后再试拉一页，
     * 拉不通也保留，提示里带上真实原因。probed=true 表示已确认地址能返回采集数据。
     */
    internal suspend fun importCmsUrl(stores: Stores, raw: String, probed: Boolean = false, xml: Boolean? = null): ImportOutcome {
        val url = cleanCmsUrl(raw)
        val name = cmsNameOf(url)
        val isXml = xml ?: VodClient.isXML(url)
        val src = VodSource(id = "", name = name, api = url, kind = "api", cmsType = if (isXml) 0 else 1)
        val (a, _, _) = stores.addVodSources(listOf(src))
        if (a > 0) {
            stores.recordImportHistory(url)
            recordMapping(stores, url, listOf(src), emptyList())
        }
        val probe = if (probed) null else VodClient.browse(url, name, "", 1, xml = isXml)
        val tail = when {
            probe == null -> ""
            probe.isSuccess -> "，试拉一页 ${probe.getOrThrow().size} 条"
            else -> "，但试拉失败：" + VodClient.describeFailure(probe.exceptionOrNull())
        }
        return if (a > 0) ImportOutcome.Ok("已加进点播源「$name」（${if (isXml) "XML" else "JSON"} 采集接口$tail）")
        else ImportOutcome.Fail("这个点播源已经有了$tail")
    }

    // ---- 删配置（导入历史行的“删”）：来源 ImportDialog.kt deleteConfigBlocking（12.36 / 12.44 / 12.46 / 12.51）----

    /** 删配置的结果：message 给用户看；doomedSources 是被删的源（调用方据此清 py 脚本 / jar 缓存，平台相关）。 */
    class DeleteConfigResult(
        val message: String,
        val historyChanged: Boolean,
        val history: List<String>,
        val doomedSources: List<VodSource>
    )

    /**
     * 按映射删一条导入配置带进来的源。vodMode=true 删点播一侧（12.44：点播/直播分开删）。
     * 12.46：VOD 侧删之前按 api 补认；删源顺带清该源的点播收藏、去掉别的 key 里的僵尸 id。
     * 逻辑与文案和旧版一字不差；清脚本/jar 缓存交给调用方（[DeleteConfigResult.doomedSources]）。
     */
    fun deleteConfig(stores: Stores, key: String, vodMode: Boolean): DeleteConfigResult = stores.transaction {
        val (mappedVodIds, liveUrls) = stores.importMappingFor(key)
        var vodIds = mappedVodIds
        if (vodMode && liveUrls.isNotEmpty()) {
            val keySources = VodClient.parseImportedSources(key).toMutableList()
            if (key.trim().lowercase().startsWith("http")) {
                keySources += VodSource(id = "", name = "", api = key.trim(), kind = VodSource.classify(key.trim()))
            }
            if (keySources.isNotEmpty()) vodIds = (vodIds + stores.vodIdsForSources(keySources)).distinct()
        }
        var historyChanged = false
        var doomedAll: List<VodSource> = emptyList()
        val message: String
        if (vodMode) {
            var vodDeleted = 0
            if (vodIds.isNotEmpty()) {
                val doomed = stores.loadVodSources().filter { it.id in vodIds }
                if (stores.deleteVodSources(vodIds.toSet())) {
                    vodDeleted = doomed.size
                    doomedAll = doomed
                    stores.saveFavVods(stores.loadFavVods().filter { fav -> doomed.none { it.api == fav.sourceApi } })
                    stores.pruneVodIdsFromMappings(doomed.map { it.id }.toSet())
                }
            }
            stores.clearImportMappingSide(key, vodSide = true)
            if (liveUrls.isEmpty()) {
                stores.removeImportSourceMapping(key)
                stores.saveImportHistory(stores.loadImportHistory().filter { it != key })
                historyChanged = true
            }
            message = if (vodIds.isEmpty() && liveUrls.isEmpty()) {
                "已删除这条导入记录（这条是 12.36 之前导的、没有映射，源和订阅没动；重导一次再删就能分开删）"
            } else if (vodIds.isEmpty()) {
                "这条配置没有可删的点播源，直播订阅没动"
            } else {
                "已删除该配置带进来的 $vodDeleted 个点播源，直播订阅没动"
            }
        } else {
            var liveDeleted = 0
            if (liveUrls.isNotEmpty()) {
                val before = stores.loadLiveSubs().size
                if (stores.deleteLiveSubsByUrls(liveUrls)) liveDeleted = before - stores.loadLiveSubs().size
            }
            stores.clearImportMappingSide(key, vodSide = false)
            if (vodIds.isEmpty()) {
                stores.removeImportSourceMapping(key)
                stores.saveImportHistory(stores.loadImportHistory().filter { it != key })
                historyChanged = true
            }
            message = if (vodIds.isEmpty() && liveUrls.isEmpty()) {
                "已删除这条导入记录（这条是 12.36 之前导的、没有映射，源和订阅没动；重导一次再删就能分开删）"
            } else if (liveUrls.isEmpty()) {
                "这条配置没有可删的直播订阅，点播源没动"
            } else {
                "已删除该配置带进来的 $liveDeleted 个直播订阅，点播源没动"
            }
        }
        DeleteConfigResult(message, historyChanged, if (historyChanged) stores.loadImportHistory() else emptyList(), doomedAll)
    }
}
