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

    suspend fun prepare(url: String, ua: String, referer: String): String {
        if (!url.startsWith("http", true)) return url
        val low = url.substringBefore("?").lowercase()
        if (!low.endsWith(".m3u8") && !low.contains(".m3u8")) return url
        return withContext(ioDispatcher) {
            withTimeoutOrNull(6000) {
                try { filterToFile(url, ua, referer) } catch (_: Throwable) { null }
            } ?: url
        }
    }

    private fun abs(base: String, ref: String): String = try { UrlUtil.resolve(base, ref) } catch (_: Exception) { ref }

    internal fun feature(u: String): String {
        val path = UrlUtil.pathOf(u)
        val dir = path.substringBeforeLast('/')
        val file = path.substringAfterLast('/').replace(Regex("[0-9]+"), "#")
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

    /** 结果：去广告后的 m3u8 文本 + 删掉的切片数（0 = 没东西可删，调用方原样播）。 */
    data class Filtered(val text: String, val removed: Int)

    /**
     * 纯文本去广告：输入媒体列表正文与它的地址（用于把相对地址改成绝对）。
     * 直播（无 ENDLIST）/ 不是 m3u8 / 没切片 → null。
     */
    fun filterPlaylist(text: String, base: String): Filtered? {
        if (!text.contains("#EXTM3U")) return null
        if (!text.contains("#EXT-X-ENDLIST")) return null // 直播不动

        data class Seg(val tags: List<String>, val uri: String, val dur: Double, val key: String?, val map: String?)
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

        // 正片特征 = 总时长最大的特征
        val featDur = HashMap<String, Double>()
        all.forEach { featDur[feature(it.uri)] = (featDur[feature(it.uri)] ?: 0.0) + it.dur }
        val main = featDur.maxByOrNull { it.value }?.key ?: return null

        var removed = 0
        val out = StringBuilder()
        header.forEach { out.append(it).append('\n') }
        var first = true
        var emittedKey: String? = null
        var emittedMap: String? = null
        for (b in blocks) {
            if (b.isEmpty()) continue
            val bDur = b.sumOf { it.dur }
            val isAdBlock = blocks.size > 1 && bDur <= 180 && b.none { feature(it.uri) == main }
            if (isAdBlock) { removed += b.size; continue }
            var needDisc = !first
            for (sg in b) {
                if (BUILTIN.any { it.containsMatchIn(sg.uri) }) {
                    removed++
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
        return Filtered(out.toString(), removed)
    }

    /** 最近一次去广告删掉的切片数（播放页顶部小胶囊“已去除 N 段插播广告”用）。 */
    var lastRemoved: Int = 0
        private set

    private suspend fun filterToFile(url: String, ua: String, referer: String): String? {
        var (text, base) = fetcher(url, ua, referer) ?: return null
        if (!text.contains("#EXTM3U")) return null
        if (text.contains("#EXT-X-STREAM-INF")) {
            val sub = pickVariant(text) ?: return null
            val r = fetcher(abs(base, sub.trim()), ua, referer) ?: return null
            text = r.first; base = r.second
        }
        val f = filterPlaylist(text, base) ?: return null
        if (f.removed == 0) return null
        lastRemoved = f.removed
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
