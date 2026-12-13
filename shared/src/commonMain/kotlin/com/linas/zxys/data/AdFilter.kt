package com.linas.zxys.data

import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 12.53 点播去广告（m3u8 插播广告）。来源 android data/AdFilter.kt（fix13/14/15 全保留）。
 * 起播前拉 m3u8（主列表跟到最高清子列表，fix14；>1080p 降权，fix15），按 #EXT-X-DISCONTINUITY 切段，
 * 正片特征 = 总时长最大的“域名+目录+文件名数字换#”；特征对不上且 ≤3 分钟的段删掉；内置正则删常见广告切片
 *（段内删切片补 DISCONTINUITY）；fix13：每个切片记住自己生效的 KEY/MAP，删段不带走密钥。
 * 任何一步失败、直播（无 ENDLIST）、没东西可删，都原样返回原地址。
 *
 * 纯文本处理在 [filterPlaylist]（可单测）；[prepare] 负责网络与写缓存文件。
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
     * @param lockTopVariant 0.4.10：多码率主列表时，即使没广告可删也把选好的最高清子列表（≤1080p 优先，fix14/15）写成本地列表交给播放器，
     * 不让系统播放器（AVPlayer）自己从低码率起步、网一抖就一直糊着。只对点播（有 ENDLIST）生效。
     */
    suspend fun prepare(url: String, ua: String, referer: String, lockTopVariant: Boolean = false): String {
        if (!url.startsWith("http", true)) return url
        val low = url.substringBefore("?").lowercase()
        if (!low.endsWith(".m3u8") && !low.contains(".m3u8")) return url
        return withContext(ioDispatcher) {
            withTimeoutOrNull(6000) {
                try { filterToFile(url, ua, referer, lockTopVariant) } catch (_: Throwable) { null }
            } ?: url
        }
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

    /** fix14/15：多码率主列表选最高清（>1080p 降权）。返回子列表的相对/绝对地址。 */
    internal fun pickVariant(text: String): String? {
        val lines = text.lines()
        var bestSub: String? = null
        var bestScore = -1L
        lines.forEachIndexed { idx, ln ->
            if (ln.startsWith("#EXT-X-STREAM-INF")) {
                val bw = Regex("(?<![A-Z-])BANDWIDTH=(\\d+)").find(ln)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val res = Regex("RESOLUTION=(\\d+)x(\\d+)").find(ln)?.let {
                    (it.groupValues[1].toLongOrNull() ?: 0L) * (it.groupValues[2].toLongOrNull() ?: 0L)
                } ?: 0L
                val cap = if (res > 1920L * 1088L) -1_000_000_000_000L else 0L
                val score = cap + res * 1000L + bw / 1000L
                val u = lines.drop(idx + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }
                if (u != null && score > bestScore) { bestScore = score; bestSub = u }
            }
        }
        return bestSub
    }

    interface SegView { val tags: List<String>; val uri: String; val dur: Double; val key: String?; val map: String? }

    /** 0.4.10：「域名 + 目录」特征（文件名对不上时的退路）。 */
    internal fun dirFeature(u: String): String = "${UrlUtil.hostOrNull(u)}" + UrlUtil.pathOf(u).substringBeforeLast('/')

    /**
     * 0.4.10：主列表只留 [pickVariant] 选中的那一档（其他 #EXT-X-STREAM-INF + 地址行去掉，#EXT-X-MEDIA 等其余行原样）。
     * 桌面本地代理给系统原生内核（Media Foundation / AVPlayer）用：它们从第一档 / 低档起步、网一抖就一直糊。
     * 只有一档或认不出时原样返回。
     */
    fun topVariantOnly(text: String): String {
        if (!text.contains("#EXT-X-STREAM-INF")) return text
        val best = pickVariant(text)?.trim() ?: return text
        val lines = text.lines()
        val out = StringBuilder()
        var i = 0
        var kept = 0
        while (i < lines.size) {
            val ln = lines[i]
            if (ln.startsWith("#EXT-X-STREAM-INF")) {
                var j = i + 1
                while (j < lines.size && (lines[j].isBlank() || lines[j].startsWith("#"))) j++
                val uri = lines.getOrNull(j)?.trim()
                if (uri == best && kept == 0) {
                    out.append(ln).append('\n').append(uri).append('\n'); kept++
                }
                i = j + 1
                continue
            }
            if (ln.isNotBlank()) out.append(ln).append('\n')
            i++
        }
        return if (kept == 1) out.toString() else text
    }

    /** 结果：去广告后的 m3u8 文本 + 删掉的切片数（0 = 没东西可删，调用方原样播）。 */
    data class Filtered(val text: String, val removed: Int)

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
        val half = total * 0.5
        // 正片特征要明显占多数（≥60%），一半对一半（前后半集换了 CDN）认不出谁是正片 → 不按段删
        val majority = total * 0.6
        val isMain: ((Seg) -> Boolean)? = when {
            total <= 0.0 -> null
            mainFeat != null && mainFeat.value >= majority -> { s -> feature(s.uri) == mainFeat.key }
            mainDir != null && mainDir.value >= majority -> { s -> dirFeature(s.uri) == mainDir.key }
            else -> null
        }
        val longest = nonEmpty.maxByOrNull { b -> b.sumOf { it.dur } }

        // 先定哪些切片删（按段 + 内置正则），再整体核对安全线
        val drop = HashSet<SegView>()
        if (isMain != null && nonEmpty.size > 1) {
            for (b in nonEmpty) {
                if (b === longest) continue
                val bDur = b.sumOf { it.dur }
                if (bDur <= MAX_AD_BLOCK_SEC && b.none(isMain)) drop.addAll(b)
            }
        }
        for (sg in all) if (BUILTIN.any { it.containsMatchIn(sg.uri) }) drop.add(sg)
        if (drop.isEmpty()) return Filtered(rebuild(header, nonEmpty, drop), 0)
        val kept = total - drop.sumOf { it.dur }
        val safe = kept >= half && drop.size < all.size
        if (!safe) {
            lastVerdict = "去广告放弃：删完只剩 ${kept.toInt()} 秒 / 共 ${total.toInt()} 秒，原样播"
            return Filtered(rebuild(header, nonEmpty, emptySet()), 0)
        }
        lastVerdict = "去广告：删 ${drop.size} 片（${(total - kept).toInt()} 秒），剩 ${kept.toInt()} / ${total.toInt()} 秒"
        return Filtered(rebuild(header, nonEmpty, drop), drop.size)
    }

    /** 最近一次 [filterPlaylist] 的判断（诊断 / 日志用）。 */
    var lastVerdict: String = ""
        private set

    private const val MAX_AD_BLOCK_SEC = 180.0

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

    private suspend fun filterToFile(url: String, ua: String, referer: String, lockTopVariant: Boolean = false): String? {
        lastRemoved = 0
        var (text, base) = fetcher(url, ua, referer) ?: return null
        if (!text.contains("#EXTM3U")) return null
        val wasMaster = text.contains("#EXT-X-STREAM-INF")
        if (wasMaster) {
            val sub = pickVariant(text) ?: return null
            val r = fetcher(abs(base, sub.trim()), ua, referer) ?: return null
            text = r.first; base = r.second
        }
        val f = filterPlaylist(text, base) ?: return null
        lastRemoved = f.removed
        if (f.removed == 0 && !(lockTopVariant && wasMaster)) return null
        // fix13：按地址取文件名（换源/重开时上一份还在被读，别互相覆盖）；6 小时前的旧文件顺手清掉。
        val fs = platformFileSystem()
        val dir = platformCacheDir()
        fs.createDirectories(dir)
        val name = "adfree_" + javaStringHashHex(url) + ".m3u8"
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
        fs.write(path) { writeUtf8(f.text) }
        val p = path.toString()
        return if (p.startsWith("/")) "file://$p" else "file:///$p"
    }
}
