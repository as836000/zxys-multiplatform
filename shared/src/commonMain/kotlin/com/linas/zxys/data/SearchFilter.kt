package com.linas.zxys.data

/**
 * 搜索相关的纯逻辑，从界面文件里抽出来（2b 的界面只调这些）：
 * - 聚合（rebuildResults）、精准命中 exactMatches（12.52/12.53）——来源 VodScreens.kt
 * - 拼音首字母 / 建议池匹配 / TV 字母转中文（12.23/12.48/12.51）——来源 SearchScreen.kt
 * - 换源找同一集 findSameEpisode（12.45/12.50）、片名归一 normalizeTitle——来源 VodScreens.kt
 * 规则与正则逐字照搬。
 */
object SearchFilter {

    // ---------------- 聚合（VodViewModel.search 的 rebuildResults） ----------------

    /**
     * 归一化片名：去非字母数字、小写（聚合搜索与自动换源共用）。来源 VodScreens.kt normalizeTitle。
     * 0.4.3：原来用正则 `[^\p{L}\p{N}]`，iOS（Kotlin/Native）不认 `\p{..}` → PatternSyntaxException，
     * 搜索一聚合就失败。改成逐字判断（同 [normTitle]），另把 \p{N} 里的 Nl/No（Ⅱ、² 等）也留下，
     * 与 JVM 上原正则结果一致。
     */
    fun normalizeTitle(s: String): String = s.filter(::isTitleChar).lowercase()

    /** 等价于 `\p{L}|\p{N}`：字母、十进制数字、字母型数字（Ⅱ）、其他数字（²、①）。 */
    internal fun isTitleChar(c: Char): Boolean =
        c.isLetterOrDigit() || c.category == CharCategory.LETTER_NUMBER || c.category == CharCategory.OTHER_NUMBER

    /** 聚合去重身份：有源 id 用源 id，没有退回 sourceName（审查第 14 条 / fix10）。 */
    fun itemIdentity(item: VodItem): String = item.sourceId.ifBlank { item.sourceName } + "\u0000" + item.id

    /** 按片名聚合同名 + 源id+片id 去重，再按片名排序（增量合并，流式化用）。 */
    fun aggregate(all: List<VodItem>): List<AggResult> {
        val grouped = all.distinctBy { itemIdentity(it) }.groupBy { normalizeTitle(it.name) }
        return grouped.values.map { items -> AggResult(items.first().name, items.first().pic, items) }.sortedBy { it.name }
    }

    /**
     * 12.24：只搜 searchable 的源；fix9：聚合关时只搜当前源（不管 searchable），当前源找不到退回聚合。
     * 来源 VodViewModel.search 的 targets。
     */
    fun searchTargets(sources: List<VodSource>, aggOn: Boolean, currentSourceId: String): List<VodSource> {
        val single = if (aggOn) null else sources.firstOrNull { it.id == currentSourceId }
        return if (single != null) listOf(single) else sources.filter { it.searchable }
    }

    // ---------------- 精准命中（12.52 / 12.53） ----------------

    /** 片名归一：去掉【】[]()（）《》<>{} 里的备注、空格和标点，转小写。 */
    fun normTitle(t: String): String {
        val noBracket = t.replace(Regex("[\\[【(（《<{].*?[\\]】)）》>}]"), "")
        return noBracket.filter { it.isLetterOrDigit() }.lowercase()
    }

    /** 搜索结果天生不精准的源（网盘聚合搜、直播、音乐、有声、课堂、预告片等）。 */
    val LOOSE_SOURCE = Regex("盘|直播|虎牙|斗鱼|搜搜|哔哔|MV|音乐|有声|课堂|教育|启蒙|预告|片单|推送|看球|回放|短视|广告", RegexOption.IGNORE_CASE)

    /** 搜索词之后允许出现的尾巴：季/部/集号、年份、常见版本标注。 */
    val STRICT_SUFFIX = Regex(
        "^(第?[0-9一二三四五六七八九十百]+[季部集]?|season[0-9]+|s[0-9]+)?((19|20)[0-9]{2})?" +
            "(国语|粤语|国语版|粤语版|普通话|原声|中字|剧场版|电影版|tv版|完整版|未删减版?|加长版|导演剪辑版)?$"
    )

    /**
     * 精准命中（“全部结果”）：每个源命中的每一条单独一张海报。
     * 片名必须等于搜索词，或搜索词后只跟季/部/集号、年份、版本；排序 完全相等 > 带尾巴，同档有图在前、保持源顺序。
     *
     * 注意（照搬旧版真实行为）：LOOSE_SOURCE 判的是 AggResult.name（即聚合后的片名），不是源名——
     * 旧版注释说“按源名识别”，代码实际拿片名匹配（片名含“直播/回放/预告/MV…”的整组被排除）。
     * 这里保持一致，单测锁住；要改成按源名过滤见 [exactMatchesBySourceName]。
     */
    fun exactMatches(results: List<AggResult>, query: String): List<Pair<AggResult, VodItem>> =
        exactCore(results.filterNot { r -> LOOSE_SOURCE.containsMatchIn(r.name) }, query) { true }

    /** 备选：按条目的源名过滤“不精准的源”（旧版注释的本意；2b 可评估要不要换用）。 */
    fun exactMatchesBySourceName(results: List<AggResult>, query: String): List<Pair<AggResult, VodItem>> =
        exactCore(results, query) { !LOOSE_SOURCE.containsMatchIn(it.sourceName) }

    private fun exactCore(results: List<AggResult>, query: String, keep: (VodItem) -> Boolean): List<Pair<AggResult, VodItem>> {
        val q = normTitle(query)
        if (q.isEmpty()) return emptyList()
        val hits = results.flatMap { r ->
            r.items.filter(keep).mapNotNull { it ->
                val n = normTitle(it.name)
                val rest = if (n.startsWith(q)) n.removePrefix(q) else null
                val rank = when {
                    n == q -> 0
                    rest != null && STRICT_SUFFIX.matches(rest) -> 1
                    else -> -1
                }
                if (rank < 0) null else Triple(r, it, rank)
            }
        }
        return hits.sortedWith(compareBy({ it.third }, { if (it.second.pic.isNotBlank()) 0 else 1 }))
            .map { it.first to it.second }
    }

    /** 某个源的结果：每个 AggResult 取该源的那一条。来源 SearchResultsSplitSection。 */
    fun resultsOfSource(results: List<AggResult>, sourceName: String): List<Pair<AggResult, VodItem>> =
        results.mapNotNull { r -> r.items.firstOrNull { it.sourceName == sourceName }?.let { r to it } }

    // ---------------- 拼音首字母（12.23，GBK 一级字区位码边界表） ----------------

    private val PinyinInitialBounds = intArrayOf(
        1601, 1637, 1833, 2078, 2274, 2302, 2433, 2594, 2787, 3106,
        3212, 3472, 3635, 3722, 3730, 3858, 4027, 4086, 4390, 4558,
        4684, 4925, 5249
    )
    private const val PinyinInitialLetters = "ABCDEFGHJKLMNOPQRSTWXYZ"

    fun pinyinInitial(ch: Char): Char? {
        if (ch in 'a'..'z') return ch
        if (ch in 'A'..'Z') return ch.lowercaseChar()
        if (ch.isDigit()) return ch
        val bytes = gbkBytesOf(ch) ?: return null
        if (bytes.size != 2) return null
        val code = ((bytes[0].toInt() and 0xFF) - 160) * 100 + ((bytes[1].toInt() and 0xFF) - 160)
        val idx = PinyinInitialBounds.indexOfLast { it <= code }
        if (idx < 0) return null
        return PinyinInitialLetters[idx]
    }

    private val initialsCache = HashMap<String, String>()

    /** 片名 → 首字母串（缓存，审查第 12 条）。 */
    fun pinyinInitials(term: String): String {
        initialsCache[term]?.let { return it }
        val v = term.mapNotNull { pinyinInitial(it) }.joinToString("")
        if (initialsCache.size > 5000) initialsCache.clear()
        initialsCache[term] = v
        return v
    }

    /** 热门词匹配：原文含输入串，或拼音首字母串含输入串。 */
    fun matchesHotTerm(term: String, query: String): Boolean {
        if (query.isEmpty()) return true
        val q = query.lowercase()
        if (term.lowercase().contains(q)) return true
        return pinyinInitials(term).lowercase().contains(q)
    }

    /** 12.48 建议池：词池片名 + 热门词 + 搜索历史去重合并。 */
    fun candidatePool(poolTitles: List<String>, hotTerms: List<String>, history: List<String>): List<String> =
        (poolTitles + hotTerms + history).distinct()

    // 本地建议：有输入才按拼音首字母筛出前 6 个；空输入回空——
    // 空输入显示的是真热门词（界面层直接用 hot），不再拿词池前 12 个冒充热门。
    fun localMatches(query: String, pool: List<String>): List<String> =
        if (query.isBlank()) emptyList() else pool.filter { matchesHotTerm(it, query) }.take(6)

    /** 本地建议 + 联想合并（最多 12 条）。 */
    fun mergeSuggestions(local: List<String>, remote: List<String>): List<String> = (local + remote).distinct().take(12)

    /**
     * 12.48/12.51：TV 字母格子提交——纯字母输入先在池子里找首字母全等的中文片名；
     * 返回要搜的词，null = 没找到（停在输入页提示点建议词，绝不把字母串原样发给源）。
     * 手机（tv=false）或含中文、纯数字的输入原样返回。
     */
    fun resolveSubmit(query: String, tv: Boolean, pool: List<String>): String? {
        val q = query.trim()
        if (q.isBlank()) return null
        val needsChinese = tv && q.none { it in '一'..'鿿' } && q.any { it.isLetter() }
        if (!needsChinese) return q
        val letters = q.filter { it.isLetter() }
        return pool.firstOrNull { pinyinInitials(it).equals(letters, ignoreCase = true) }
    }

    // ---------------- 换源找同一集（12.45 / 12.50） ----------------

    /** 集名提数字：“第2话”“第02集”“2”都得 2；无数字返 null。 */
    fun episodeNumber(name: String): Int? = Regex("\\d+").find(name)?.value?.toIntOrNull()

    /** 集名归一化：去空白、全角数字转半角。 */
    fun normalizeEpisodeName(name: String): String {
        val sb = StringBuilder()
        for (ch in name) {
            if (ch.isWhitespace()) continue
            sb.append(if (ch in '０'..'９') ('0' + (ch - '０')) else ch)
        }
        return sb.toString()
    }

    /** 集名精确相等 → 归一后相等 → 集号相同 → 同一下标；都无返 null（绝不拿第 1 集冒充）。 */
    fun findSameEpisode(episodes: List<Episode>, epName: String, fallbackIndex: Int): Episode? {
        if (episodes.isEmpty()) return null
        episodes.firstOrNull { it.name == epName }?.let { return it }
        val wantNorm = normalizeEpisodeName(epName)
        episodes.firstOrNull { normalizeEpisodeName(it.name) == wantNorm }?.let { return it }
        val wantNum = episodeNumber(wantNorm)
        if (wantNum != null) {
            episodes.firstOrNull { episodeNumber(normalizeEpisodeName(it.name)) == wantNum }?.let { return it }
        }
        if (fallbackIndex in episodes.indices) return episodes[fallbackIndex]
        return null
    }

    /** fix10：按源 id 优先、api（唯一时）、名字兜底找条目所属的源。来源 VodScreens.kt findSourceFor。 */
    /**
     * 0.4.32：海报一次点进详情时，后台聚合搜索结果里找「同一部片在各源的条目」（= 搜索结果页点这部时传给详情的 agg.items）。
     * 先找含原条目（同源同 id）的那组，找不到按归一片名（同 [aggregate] 分组）认；原条目放第一个（没搜到它就补上）。
     * 没有同名组返回 [origin] 一条（详情页只有多于一条才显示「换源」）。
     */
    fun altsFor(results: List<AggResult>, origin: VodItem): List<VodItem> {
        val id0 = itemIdentity(origin)
        val group = results.firstOrNull { r -> r.items.any { itemIdentity(it) == id0 } }
            ?: normalizeTitle(origin.name).takeIf { it.isNotEmpty() }?.let { key -> results.firstOrNull { normalizeTitle(it.name) == key } }
            ?: return listOf(origin)
        val self = group.items.firstOrNull { itemIdentity(it) == id0 } ?: origin
        return listOf(self) + group.items.filter { itemIdentity(it) != id0 }
    }

    fun findSourceFor(item: VodItem, sources: List<VodSource>): VodSource? {
        if (item.sourceId == BiliDirect.SOURCE.id) return BiliDirect.SOURCE
        if (item.sourceId == JuchangDirect.SOURCE.id) return JuchangDirect.SOURCE
        val tag = item.sourceId.ifBlank { null }
        if (tag != null) {
            sources.firstOrNull { it.id == tag }?.let { return it }
            sources.filter { it.api == tag }.let { same ->
                if (same.size == 1) return same[0]
                same.firstOrNull { it.name == item.sourceName }?.let { return it }
            }
        }
        return sources.firstOrNull { it.name == item.sourceName }
    }
}

/** 媒体地址分类（12.44 / 12.51 / fix11）。来源 VodScreens.kt isPlayableMediaUrl / SpiderEngineApi.kt looksLikeMediaUrl。 */
object MediaUrls {
    private val PROXY_URL_RE =
        Regex("""^https?://(127\.0\.0\.1|localhost):(\d{1,5})/proxy(?:[/?#]|$)""", RegexOption.IGNORE_CASE)

    /** fix11：本机代理地址（127.0.0.1|localhost:合法端口/proxy…）。来源 LocalProxyServer.isLocalProxyUrl。 */
    fun isLocalProxyUrl(url: String): Boolean {
        val m = PROXY_URL_RE.find(url.trim()) ?: return false
        val p = m.groupValues[2].toIntOrNull() ?: return false
        return p in 1..65535
    }

    /** 直链（有媒体后缀 / 本地代理）才能交给播放器；网页地址、[名字,地址] 串、127.0.0.1:-1 都判不可播。 */
    fun isPlayableMediaUrl(url: String): Boolean {
        val lower = url.substringBefore('?').substringBefore('#').lowercase()
        if (lower.startsWith("[")) return false
        if (isLoopbackWithBadPort(lower)) return false
        if (isLocalProxyUrl(url)) return true
        if (lower.endsWith(".html") || lower.endsWith(".htm")) return false
        return lower.endsWith(".m3u8") || lower.endsWith(".mp4") || lower.endsWith(".flv") ||
            lower.endsWith(".ts") || lower.endsWith(".mkv") || lower.endsWith(".mov") ||
            lower.endsWith(".m4v") || lower.endsWith(".webm") || lower.endsWith(".avi") ||
            lower.endsWith(".mp3") || lower.endsWith(".aac")
    }

    private fun isLoopbackWithBadPort(lowerNoQuery: String): Boolean {
        val afterScheme = lowerNoQuery.substringAfter("://", "")
        if (afterScheme.isEmpty() || afterScheme == lowerNoQuery) return false
        val authority = afterScheme.substringBefore('/').substringAfter('@')
        val colon = authority.lastIndexOf(':')
        if (colon < 0) return false
        val host = authority.substring(0, colon)
        if (host != "127.0.0.1" && host != "localhost") return false
        val port = authority.substring(colon + 1).toIntOrNull() ?: return true
        return port !in 1..65535
    }

    /** 地址看起来是媒体直链（不必再过 playerContent）。来源 SpiderEngineApi.kt looksLikeMediaUrl。 */
    fun looksLikeMediaUrl(url: String): Boolean {
        val lower = url.lowercase()
        val path = lower.substringBefore("#").substringBefore("?")
        if (lower.contains(".m3u8")) return true
        val exts = listOf(".mp4", ".flv", ".mkv", ".ts", ".m4v", ".mov", ".avi", ".wmv", ".mp3", ".m4a", ".webm", ".mpd")
        return exts.any { path.endsWith(it) }
    }
}
