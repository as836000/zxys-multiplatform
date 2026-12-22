package com.linas.zxys.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 12.53 点播去广告（m3u8 插播广告）。来源 android data/AdFilter.kt（fix13/14/15 全保留）。
 * 起播前拉 m3u8（0.4.25：主列表逐档子列表都过滤后重组本地主列表，多档全保留交给播放器自适应升降；
 * 旧版只留选中一档本地文件，慢源硬拉最高档冻住转圈、永不降档），按 #EXT-X-DISCONTINUITY 切段，
 * 正片特征 = 总时长最大的“域名+目录+文件名数字换#”；特征对不上且 ≤60 秒的段删掉（累计删除 ≤20%、正片特征 ≥60% 才按段删、最长段永不删）；ads 域名表命中直接删；内置正则只删不在正片目录的广告命名切片
 *（段内删切片补 DISCONTINUITY）；fix13：每个切片记住自己生效的 KEY/MAP，删段不带走密钥。
 * 任何一步失败、直播（无 ENDLIST）、没东西可删，都原样返回原地址。
 *
 * 纯文本处理在 [filterPlaylist]（可单测，只解析文本本身、起播前不拉任何分片）；[prepare] 负责网络与写缓存文件。
 * 0.4.27 起播优化：主列表逐档拉取由串行改并行（[fetchFilterVariants]，并发上限 3，顺序与计数语义不变）；
 * 会话缓存键加入 UA+Referer（同一地址换头不再误命中上一份结果），TTL 15 分钟。
 */
object AdFilter {
    private val BUILTIN = listOf(
        Regex("/(ad|ads|adv|advert|guanggao)[/_\\-.]", RegexOption.IGNORE_CASE)
    )

    /** 取 m3u8 的函数（测试可替换）：返回 (正文, 最终地址)。 */
    var fetcher: suspend (url: String, ua: String, referer: String) -> Pair<String, String>? = { u, ua, ref ->
        val h = buildMap {
            if (ua.isNotBlank()) put("User-Agent", ua)
            if (ref.isNotBlank()) put("Referer", ref)
        }
        val r = Http.rawGet(u, 4000, Http.MAX_TEXT_BYTES, h)
        if (r.code !in 200..299) null else r.bytes.decodeToString() to r.finalUrl
    }

    /**
     * @param lockTopVariant 0.4.10 旧语义（没广告也写本地最高清列表）已于 0.4.25 废止：那是单码率锁死、慢源必卡的根源之一。
     * 现在主列表多档全保留（见 [filterToFile]），参数仅保留兼容调用方，不再改变行为。
     */
    suspend fun prepare(url: String, ua: String, referer: String, lockTopVariant: Boolean = false): String {
        if (!url.startsWith("http", true)) return url
        val low = url.substringBefore("?").lowercase()
        if (!low.endsWith(".m3u8") && !low.contains(".m3u8")) return url
        // 0.4.11 下集预载：预载时已经处理过这一集（15 分钟内、同一 UA/Referer 与 HDR 偏好）→ 直接用，起播省掉最多 6 秒的拉列表
        memoLock.withLock { prepared[memoKey(url, lockTopVariant, ua, referer)] }?.let { m ->
            if (nowMs() - m.at < PREPARED_TTL_MS && (m.result == url || fileStillThere(m.result))) {
                lastRemoved = m.removed
                lastDurationMs = m.durationMs
                return m.result
            }
        }
        var completed = false
        val r = withContext(ioDispatcher) {
            withTimeoutOrNull(6000) {
                try { filterToFile(url, ua, referer, lockTopVariant).also { completed = true } } catch (_: Throwable) { null }
            } ?: url
        }
        // 超时 / 出错不记（下次再试，免得广告回来）；正常处理完（含「没东西可删」）记 15 分钟（会话内短期缓存）
        if (completed) memoLock.withLock { remember(url, lockTopVariant, ua, referer, r) }
        return r
    }

    /** 0.4.11：只预处理不起播（下集预载用），结果留给下一次 [prepare]。不动 lastRemoved（当前集的胶囊还在用）。 */
    suspend fun preparePrefetch(url: String, ua: String, referer: String, lockTopVariant: Boolean = false): String {
        val keepRemoved = lastRemoved
        val keepDur = lastDurationMs
        return try { prepare(url, ua, referer, lockTopVariant) } finally { lastRemoved = keepRemoved; lastDurationMs = keepDur }
    }

    private class Memo(val result: String, val removed: Int, val durationMs: Long, val at: Long)
    private val prepared = LinkedHashMap<String, Memo>()
    private val memoLock = kotlinx.coroutines.sync.Mutex()
    // 0.4.27：30 分钟收窄到 15 分钟——CDN 地址签名过期更快，宁可偶尔重拉一遍也不播过期列表。
    private const val PREPARED_TTL_MS = 15 * 60_000L
    // 0.4.27：键加入 UA+Referer（同一 m3u8 地址不同头可能拿到不同正文，旧键会误命中）；只在内存里，不落盘。
    private fun memoKey(url: String, lock: Boolean, ua: String, referer: String) =
        url + "|" + lock + "|" + DisplayCaps.preferHdr + "|" + ua + "|" + referer

    private fun remember(url: String, lock: Boolean, ua: String, referer: String, result: String) {
        if (prepared.size > 16) prepared.remove(prepared.keys.first())
        prepared[memoKey(url, lock, ua, referer)] = Memo(result, lastRemoved, lastDurationMs, nowMs())
    }

    private fun fileStillThere(u: String): Boolean = try {
        var p = u.removePrefix("file://")
        if (p.length > 3 && p[0] == '/' && p[2] == ':') p = p.substring(1) // file:///C:/…
        with(okio.Path.Companion) { platformFileSystem().exists(p.toPath()) }
    } catch (_: Throwable) { false }

    /**
     * 0.4.11 进度条：最近一次处理的媒体列表（去广告后）的总时长（EXTINF 相加），内核还没报时长时播放页用它。
     * 0 = 不知道（没处理 / 直播）。
     */
    var lastDurationMs: Long = 0L
        private set

    /** 媒体列表 EXTINF 相加（毫秒）；不是点播媒体列表返回 0。 */
    fun playlistDurationMs(text: String): Long {
        if (!text.contains("#EXT-X-ENDLIST")) return 0L
        var sum = 0.0
        for (l in text.lineSequence()) {
            val t = l.trim()
            if (t.startsWith("#EXTINF:")) sum += t.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
        }
        return (sum * 1000).toLong()
    }

    private fun abs(base: String, ref: String): String = try { UrlUtil.resolve(base, ref) } catch (_: Exception) { ref }

    internal fun feature(u: String): String {
        val path = UrlUtil.pathOf(u)
        val dir = path.substringBeforeLast('/')
        // 0.4.10：随机哈希文件名（≥8 位十六进制 / ≥12 位字母数字）收成一个记号，别一片一个特征
        val file = path.substringAfterLast('/')
            .replace(Regex("[0-9a-fA-F]{8,}|[0-9A-Za-z]{12,}")) { m -> if (m.value.any { it.isDigit() }) "%" else m.value }
            .replace(Regex("[0-9]+"), "#")
        return "${UrlUtil.hostOrNull(u)}$dir/$file"
    }

    /**
     * fix14/15：多码率主列表选最高清（>1080p 降权）。返回子列表的相对/绝对地址。
     * 0.4.11：HDR 感知（[HdrInfo.score]）——屏幕支持 HDR 时 HDR 档优先、可到屏幕分辨率；不支持时优先 SDR 档。
     */
    internal fun pickVariant(text: String, preferHdr: Boolean = DisplayCaps.preferHdr, hdrCap: Long = DisplayCaps.hdrPixelCap): String? {
        val lines = text.lines()
        var bestSub: String? = null
        var bestScore = -1L
        lines.forEachIndexed { idx, ln ->
            if (ln.startsWith("#EXT-X-STREAM-INF")) {
                val bw = Regex("(?<![A-Z-])BANDWIDTH=(\\d+)").find(ln)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val wh = Regex("RESOLUTION=(\\d+)x(\\d+)").find(ln)?.let {
                    (it.groupValues[1].toLongOrNull() ?: 0L) to (it.groupValues[2].toLongOrNull() ?: 0L)
                } ?: (0L to 0L)
                val score = HdrInfo.score(wh.first, wh.second, bw, HdrInfo.isHdrStreamInf(ln), preferHdr, hdrCap)
                val u = lines.drop(idx + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }
                if (u != null && score > bestScore) { bestScore = score; bestSub = u }
            }
        }
        return bestSub
    }

    interface SegView { val tags: List<String>; val uri: String; val dur: Double; val key: String?; val map: String? }

    /** 0.4.10：「域名 + 目录」特征（文件名对不上时的退路）。 */
    internal fun dirFeature(u: String): String = "${UrlUtil.hostOrNull(u)}" + UrlUtil.pathOf(u).substringBeforeLast('/')

    /** 主列表里各档子列表地址行（去重保序）。 */
    internal fun variantUris(text: String): List<String> {
        val lines = text.lines()
        val out = mutableListOf<String>()
        lines.forEachIndexed { idx, ln ->
            if (ln.startsWith("#EXT-X-STREAM-INF")) {
                val u = lines.drop(idx + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }?.trim()
                if (!u.isNullOrEmpty() && u !in out) out.add(u)
            }
        }
        return out
    }

    /**
     * 0.4.25：按 [localByUri]（原子列表地址行 → 本地过滤后文件地址）把主列表各档地址替换成本地文件，
     * #EXT-X-STREAM-INF 与其余行（#EXT-X-MEDIA 等）原样保留——多档全留，播放器自己升降档。
     * 一档都没替换时原样返回。
     */
    internal fun rebuildMaster(text: String, localByUri: Map<String, String>): String {
        if (!text.contains("#EXT-X-STREAM-INF")) return text
        val lines = text.lines()
        val out = StringBuilder()
        var replaced = 0
        var i = 0
        while (i < lines.size) {
            val ln = lines[i]
            if (ln.startsWith("#EXT-X-STREAM-INF")) {
                var j = i + 1
                while (j < lines.size && (lines[j].isBlank() || lines[j].startsWith("#"))) j++
                val uri = lines.getOrNull(j)?.trim()
                out.append(ln.trimEnd()).append('\n')
                for (k in i + 1 until j) if (lines[k].isNotBlank()) out.append(lines[k].trimEnd()).append('\n')
                val local = uri?.let { localByUri[it] }
                if (local != null) { out.append(local).append('\n'); replaced++ }
                else if (uri != null) out.append(uri).append('\n')
                i = j + 1
                continue
            }
            if (ln.isNotBlank()) out.append(ln.trimEnd()).append('\n')
            i++
        }
        return if (replaced > 0) out.toString() else text
    }

    /** 结果：去广告后的 m3u8 文本 + 删掉的切片数（0 = 没东西可删，调用方原样播）+ 删掉的秒数（验收可核对）。 */
    data class Filtered(val text: String, val removed: Int, val removedSeconds: Double = 0.0)

    /**
     * 纯文本去广告：输入媒体列表正文与它的地址（用于把相对地址改成绝对）。
     * 直播（无 ENDLIST）/ 不是 m3u8 / 没切片 → null。
     */
    fun filterPlaylist(text: String, base: String): Filtered? {
        if (!text.contains("#EXTM3U")) return null
        if (!text.contains("#EXT-X-ENDLIST")) return null // 直播不动

        class Seg(override val tags: List<String>, override val uri: String, override val dur: Double, override val key: String?, override val map: String?) : SegView
        var curKey: String? = null
        var curMap: String? = null
        val header = mutableListOf<String>()
        val blocks = mutableListOf<MutableList<Seg>>(mutableListOf())
        var pending = mutableListOf<String>()
        var seenSeg = false
        for (raw in text.lines()) {
            val l = raw.trim()
            if (l.isEmpty() || l == "#EXT-X-ENDLIST") continue
            if (l.startsWith("#EXT-X-DISCONTINUITY") && !l.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE")) {
                if (blocks.last().isNotEmpty()) blocks.add(mutableListOf()); continue
            }
            if (l.startsWith("#")) {
                val fixed = if (l.startsWith("#EXT-X-KEY") || l.startsWith("#EXT-X-MAP"))
                    l.replace(Regex("URI=\"([^\"]+)\"")) { "URI=\"${abs(base, it.groupValues[1])}\"" } else l
                if (l.startsWith("#EXT-X-KEY")) { curKey = fixed; continue }
                if (l.startsWith("#EXT-X-MAP")) { curMap = fixed; continue }
                if (!seenSeg && !l.startsWith("#EXTINF")) header.add(fixed) else pending.add(fixed)
                continue
            }
            seenSeg = true
            val dur = pending.firstOrNull { it.startsWith("#EXTINF") }
                ?.substringAfter(':')?.substringBefore(',')?.toDoubleOrNull() ?: 0.0
            blocks.last().add(Seg(pending, abs(base, l), dur, curKey, curMap))
            pending = mutableListOf()
        }
        val all = blocks.flatten()
        if (all.isEmpty()) return null
        val nonEmpty = blocks.filter { it.isNotEmpty() }
        val total = all.sumOf { it.dur }

        // 0.4.10：「正片」认定改保守。fix16 的做法 = 时长最大的「域名+目录+文件名数字换#」；但切片名是随机哈希
        //（如 7a2bc9e1f0.ts）时数字换 # 后几乎每片一个特征，「正片特征」只覆盖一两片，再遇上每隔几片一个 DISCONTINUITY
        // 的列表（每段都 ≤3 分钟），整集只剩一小段（用户《牧神记》只剩 22 秒）。现在：
        //  1. 文件名先把长哈希收成一个记号，特征覆盖不到总时长 60% 就退到「域名+目录」，再不够 60% 就不按段删；
        //  2. 最长的一段永远不按段删；
        //  3. 删完剩下的必须 ≥ 总时长的一半，否则一片不删、原样播。
        val featDur = HashMap<String, Double>()
        all.forEach { val f = feature(it.uri); featDur[f] = (featDur[f] ?: 0.0) + it.dur }
        val dirDur = HashMap<String, Double>()
        all.forEach { val f = dirFeature(it.uri); dirDur[f] = (dirDur[f] ?: 0.0) + it.dur }
        val mainFeat = featDur.maxByOrNull { it.value }
        val mainDir = dirDur.maxByOrNull { it.value }
        // 正片特征要明显占多数（≥60%），一半对一半（前后半集换了 CDN）认不出谁是正片 → 不按段删
        val majority = total * 0.6
        val isMain: ((Seg) -> Boolean)? = when {
            total <= 0.0 -> null
            mainFeat != null && mainFeat.value >= majority -> { s -> feature(s.uri) == mainFeat.key }
            mainDir != null && mainDir.value >= majority -> { s -> dirFeature(s.uri) == mainDir.key }
            else -> null
        }
        val longest = nonEmpty.maxByOrNull { b -> b.sumOf { it.dur } }
        // 正片目录（域名+目录）：内置广告命名正则只删不在正片目录的切片，正片目录本身叫 /ads/ 不误杀
        val mainDirKey = if (mainDir != null && total > 0.0 && mainDir.value >= majority) mainDir.key else null

        // 先定哪些切片删（按段 + 内置正则），再整体核对安全线
        val drop = HashSet<SegView>()
        if (isMain != null && nonEmpty.size > 1) {
            for (b in nonEmpty) {
                if (b === longest) continue
                val bDur = b.sumOf { it.dur }
                if (bDur <= MAX_AD_BLOCK_SEC && b.none(isMain)) drop.addAll(b)
            }
        }
        var builtinMatched = false
        for (sg in all) {
            // ads 域名表命中 = 证据明确，直接删（总量上限在下面兜底）
            if (AdRules.isAdUrl(sg.uri)) { drop.add(sg); continue }
            if (BUILTIN.any { it.containsMatchIn(sg.uri) }) {
                builtinMatched = true
                val notMain = isMain?.invoke(sg) != true && (mainDirKey == null || dirFeature(sg.uri) != mainDirKey)
                if (notMain && isMain != null) drop.add(sg)
            }
        }
        if (drop.isEmpty()) {
            if (builtinMatched) lastVerdict = "去广告放弃：广告命名都在正片目录里，原样播"
            return Filtered(rebuild(header, nonEmpty, drop), 0)
        }
        val kept = total - drop.sumOf { it.dur }
        // 累计删除 ≤ 总时长 20%（删完保留 ≥80%），超了整份放弃原样播
        val safe = kept >= total * 0.8 && drop.size < all.size
        if (!safe) {
            lastVerdict = "去广告放弃：删完只剩 ${kept.toInt()} 秒 / 共 ${total.toInt()} 秒，原样播"
            return Filtered(rebuild(header, nonEmpty, emptySet()), 0)
        }
        lastVerdict = "去广告：删 ${drop.size} 片（${(total - kept).toInt()} 秒），剩 ${kept.toInt()} / ${total.toInt()} 秒"
        return Filtered(rebuild(header, nonEmpty, drop), drop.size, total - kept)
    }

    /** 最近一次 [filterPlaylist] 的判断（诊断 / 日志用）。 */
    var lastVerdict: String = ""
        private set

    // 对齐 OK/采集站：广告段只删 ≤60 秒的组（旧 180 秒门槛误杀正片，Lin 2026-12-22 定收紧）
    private const val MAX_AD_BLOCK_SEC = 60.0

    private fun rebuild(header: List<String>, bl: List<List<SegView>>, drop: Set<SegView>): String {
        val out = StringBuilder()
        header.forEach { out.append(it).append('\n') }
        var first = true
        var emittedKey: String? = null
        var emittedMap: String? = null
        for (b in bl) {
            if (b.isEmpty()) continue
            var needDisc = !first
            for (sg in b) {
                if (drop.contains(sg)) {
                    // 段内删切片：时间戳会跳，补一个 DISCONTINUITY（fix13）
                    if (!first) needDisc = true
                    continue
                }
                if (needDisc) out.append("#EXT-X-DISCONTINUITY\n")
                needDisc = false
                first = false
                if (sg.map != emittedMap && sg.map != null) { out.append(sg.map).append('\n'); emittedMap = sg.map }
                if (sg.key != emittedKey) {
                    out.append(sg.key ?: "#EXT-X-KEY:METHOD=NONE").append('\n')
                    emittedKey = sg.key
                }
                sg.tags.forEach { out.append(it).append('\n') }
                out.append(sg.uri).append('\n')
            }
        }
        out.append("#EXT-X-ENDLIST\n")
        return out.toString()
    }

    /** 最近一次去广告删掉的切片数（播放页顶部小胶囊“已去除 N 段插播广告”用）。 */
    var lastRemoved: Int = 0
        private set

    /** 0.4.27 主列表各档并行拉取上限：档数通常 3-5 档，3 并发把 «逐档等网络» 压成约一到两轮往返，又不像全开那样惊动慢源。 */
    private const val VARIANT_FETCH_CONCURRENCY = 3

    /**
     * 0.4.27 起播优化：主列表每一档子列表【拉取+纯文本过滤】并行跑（[filterPlaylist] 不拉分片，这里贵的就是网络往返）。
     * 返回与 [variants] 一一对齐的列表（失败/过滤不动的档为 null），顺序不随完成先后变；单档失败只让该档为 null，
     * 与旧串行版「continue」语义相同。取消异常照常上抛（外层 6 秒超时要能掐断），其余异常吞下记 null。
     */
    internal suspend fun fetchFilterVariants(
        variants: List<String>,
        base: String,
        ua: String,
        referer: String,
        fetch: suspend (url: String, ua: String, referer: String) -> Pair<String, String>? = fetcher,
        dispatcher: CoroutineDispatcher = ioDispatcher
    ): List<Filtered?> = coroutineScope {
        val sem = Semaphore(VARIANT_FETCH_CONCURRENCY)
        variants.map { v ->
            async(dispatcher) {
                try {
                    sem.withPermit {
                        val r = fetch(abs(base, v), ua, referer) ?: return@withPermit null
                        filterPlaylist(r.first, r.second)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
            }
        }.awaitAll()
    }

    private suspend fun filterToFile(url: String, ua: String, referer: String, lockTopVariant: Boolean = false): String? {
        lastRemoved = 0
        lastDurationMs = 0L
        var (text, base) = fetcher(url, ua, referer) ?: return null
        if (!text.contains("#EXTM3U")) return null
        val wasMaster = text.contains("#EXT-X-STREAM-INF")
        if (!wasMaster) {
            val f = filterPlaylist(text, base) ?: return null
            lastRemoved = f.removed
            lastDurationMs = playlistDurationMs(f.text)
            if (f.removed == 0) return null
            return writeLocal(url, f.text)
        }
        // 0.4.25：主列表逐档过滤重组——每一档子列表单独去广告，写成多个本地文件，再用 rebuildMaster
        // 拼回多档本地主列表交给播放器自适应升降。任一档删了广告才用本地主列表；一档没删就原样播原主列表。
        // 个别档拉不到/过滤失败 → 退回旧行为只播选中档的本地文件（仍要求它确实删了东西）。
        val variants = variantUris(text)
        if (variants.isEmpty()) return null
        val picked = pickVariant(text)?.trim()
        val fs = platformFileSystem()
        val dir = platformCacheDir()
        fs.createDirectories(dir)
        val stamp = javaStringHashHex(url)
        val localByUri = LinkedHashMap<String, String>()
        var pickedRemoved = 0
        var pickedDuration = 0L
        var anyRemoved = false
        var pickedLocal: String? = null
        // 0.4.27：各档并行拉取+过滤（并发上限见 VARIANT_FETCH_CONCURRENCY），写文件/计数仍按原顺序串行走，
        // 语义与旧串行版逐字一致：选中档计数、anyRemoved、拉不到的档跳过、全档齐了才重组本地主列表。
        val filteredList = fetchFilterVariants(variants, base, ua, referer)
        for ((v, f0) in variants.zip(filteredList)) {
            val f = f0 ?: continue
            try {
                val isPicked = picked != null && v == picked
                if (isPicked) { pickedRemoved = f.removed; pickedDuration = playlistDurationMs(f.text) }
                if (f.removed > 0) anyRemoved = true
                val path = dir / "adfree_${stamp}_${javaStringHashHex(v)}.m3u8"
                fs.write(path) { writeUtf8(f.text) }
                val fp = path.toString()
                val uri = if (fp.startsWith("/")) "file://$fp" else "file:///$fp"
                localByUri[v] = uri
                if (isPicked) pickedLocal = uri
            } catch (_: Throwable) { }
        }
        // 胶囊计数只报选中档的删除量，不按档数虚增
        lastRemoved = pickedRemoved
        lastDurationMs = pickedDuration
        if (!anyRemoved) return null
        if (localByUri.size == variants.size) return writeLocal(url, rebuildMaster(text, localByUri), "adfree_${stamp}_master.m3u8")
        return pickedLocal
    }

    private fun writeLocal(url: String, text: String, name: String = "adfree_" + javaStringHashHex(url) + ".m3u8"): String {
        // fix13：按地址取文件名（换源/重开时上一份还在被读，别互相覆盖）；6 小时前的旧文件顺手清掉。
        val fs = platformFileSystem()
        val dir = platformCacheDir()
        fs.createDirectories(dir)
        try {
            fs.list(dir).forEach {
                if (it.name.startsWith("adfree") && it.name != name) {
                    val mod = fs.metadataOrNull(it)?.lastModifiedAtMillis ?: 0L
                    if (nowMs() - mod > 6 * 3600_000L) fs.delete(it)
                }
            }
        } catch (_: Exception) {
        }
        val path = dir / name
        fs.write(path) { writeUtf8(text) }
        val p = path.toString()
        return if (p.startsWith("/")) "file://$p" else "file:///$p"
    }
}
