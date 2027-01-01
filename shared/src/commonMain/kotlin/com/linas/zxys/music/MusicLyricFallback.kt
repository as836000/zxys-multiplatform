package com.linas.zxys.music

import com.linas.zxys.data.decodeText
import com.linas.zxys.data.library.LibUrl
import com.linas.zxys.data.optJSONArray
import com.linas.zxys.data.optJSONObject
import com.linas.zxys.data.optString
import com.linas.zxys.data.parseJsonOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.time.TimeSource

/**
 * 设备端直连歌词兜底：LX / MF 脚本没回歌词时，按歌名 + 歌手在设备上现搜现取，
 * 顺序酷我 → 酷狗 → LRCLIB，全挂才暂无歌词。绝不走音乐台（快过期，不再加依赖）。
 * 候选按歌名 / 歌手相似度 + 时长挑，不盲取搜索第一条；酷我同一次搜索顺带带回专辑图补封面。
 * 匹配与各源回包解析都是纯函数，单测锁住；网络部分每步封顶、总预算封顶，不让加载中拖太久。
 */
object MusicLyricFallback {

    /** 一条候选：[id] 酷我是数字 id、酷狗是 hash；[cover] 酷我搜索顺带给的专辑图。 */
    data class Candidate(
        val title: String,
        val artist: String,
        val durationSec: Int = 0,
        val id: String = "",
        val cover: String = "",
    )

    /** 兜底结果：歌词可能为空（全挂），但酷我搜到的封面照样带回给播放页补图。 */
    data class Result(val lyric: MusicLyricText = MusicLyricText(), val cover: String = "")

    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    private const val STEP_TIMEOUT_MS = 6_000L
    private const val TOTAL_BUDGET_MS = 15_000L

    // ---------- 纯函数：名字归一化与候选匹配 ----------

    /** 归一化歌名 / 歌手：去括号里的版本说明、去标点空格、转小写，只留文字数字。 */
    fun normalizeName(raw: String): String {
        var s = raw.lowercase()
        // 去掉 （Live） (feat. x) 【…】 这类括号段
        s = s.replace(Regex("[（(\\[【][^）)\\]】]*[）)\\]】]"), " ")
        return s.filter { it.isLetterOrDigit() }
    }

    private fun titleScore(candidateTitle: String, title: String): Int {
        val a = normalizeName(candidateTitle)
        val b = normalizeName(title)
        if (a.isEmpty() || b.isEmpty()) return 0
        if (a == b) return 100
        if (minOf(a.length, b.length) >= 2 && (a.contains(b) || b.contains(a))) return 70
        // 二字组重合率（Dice），容忍个别字差异
        fun bigrams(s: String): Set<String> =
            if (s.length < 2) setOf(s) else (0 until s.length - 1).map { s.substring(it, it + 2) }.toSet()
        val ba = bigrams(a)
        val bb = bigrams(b)
        if (ba.isEmpty() || bb.isEmpty()) return 0
        val dice = 2.0 * ba.intersect(bb).size / (ba.size + bb.size)
        return (dice * 60).toInt()
    }

    private fun artistScore(candidateArtist: String, artist: String): Int {
        val a = normalizeName(candidateArtist)
        val b = normalizeName(artist)
        if (a.isEmpty() || b.isEmpty()) return 0
        if (a == b || a.contains(b) || b.contains(a)) return 40
        // 多歌手顺序 / 分隔符不同：任一歌手名对上就算对上
        val tokens = artist.split('&', '/', '、', ',', '，', ';', '；')
            .map { normalizeName(it) }.filter { it.length >= 2 }
        if (tokens.any { a.contains(it) }) return 30
        val candTokens = candidateArtist.split('&', '/', '、', ',', '，', ';', '；')
            .map { normalizeName(it) }.filter { it.length >= 2 }
        if (candTokens.any { b.contains(it) }) return 30
        return -40
    }

    /** 候选总分：歌名为主，歌手对不上扣分，时长越接近越加分、差太多扣分，伴奏版重扣。 */
    fun score(c: Candidate, title: String, artist: String, durationSec: Int): Int {
        var s = titleScore(c.title, title) + artistScore(c.artist, artist)
        if (durationSec > 0 && c.durationSec > 0) {
            val diff = kotlin.math.abs(durationSec - c.durationSec)
            s += when {
                diff <= 2 -> 30
                diff <= 5 -> 20
                diff <= 10 -> 8
                diff <= 20 -> -10
                else -> -35
            }
        }
        if ((c.title.contains("伴奏") || c.title.contains("纯音乐")) &&
            !title.contains("伴奏") && !title.contains("纯音乐")
        ) s -= 60
        return s
    }

    /**
     * 挑最对得上的一条：歌名分不够（不是同一首）或总分不够都不收，宁可暂无歌词也不给错词。
     * 同分时靠前（搜索排序本身有参考价值）。
     */
    fun pickBest(candidates: List<Candidate>, title: String, artist: String, durationSec: Int): Candidate? {
        var best: Candidate? = null
        var bestScore = Int.MIN_VALUE
        for (c in candidates) {
            if (titleScore(c.title, title) < 60) continue
            val s = score(c, title, artist, durationSec)
            if (s > bestScore) {
                bestScore = s
                best = c
            }
        }
        return if (bestScore >= 75) best else null
    }

    /** HTML 实体转义还原（酷我字段与歌词行常见）。 */
    fun unescape(raw: String): String = raw
        .replace("&quot;", "\"").replace("&#34;", "\"")
        .replace("&#x27;", "'").replace("&#39;", "'")
        .replace("&lt;", "<").replace("&gt;", ">")
        .replace("&nbsp;", " ").replace("&amp;", "&")

    // ---------- 纯函数：各源回包解析 ----------

    /** 酷我 web_albumpic_short（如 120/ab/cd.jpg）→ 专辑图地址。 */
    fun kuwoCover(short: String): String {
        val s = short.trim()
        if (s.isEmpty()) return ""
        if (s.startsWith("http://") || s.startsWith("https://")) return s
        if (!s.contains('/')) return ""
        return "https://img4.kuwo.cn/star/albumcover/" + s.replaceFirst("120/", "500/")
    }

    /** 酷我搜索回包（abslist）→ 候选列表；回包可能包一层 callback(…)。 */
    fun parseKuwoSearch(text: String): List<Candidate> {
        var t = text.trim()
        val open = t.indexOf('(')
        if (open > 0 && (t.startsWith("callback(") || t.startsWith("jsonp(")) && t.endsWith(")")) {
            t = t.substring(open + 1, t.length - 1)
        }
        val root = parseJsonOrNull(t) as? JsonObject ?: return emptyList()
        val list = root.optJSONArray("abslist") ?: return emptyList()
        return list.mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val id = o.optString("MUSICRID").removePrefix("MUSIC_").trim()
            val title = unescape(o.optString("NAME").ifBlank { o.optString("SONGNAME") }).trim()
            if (id.isEmpty() || title.isEmpty()) return@mapNotNull null
            Candidate(
                title = title,
                artist = unescape(o.optString("ARTIST")).trim(),
                durationSec = o.optString("DURATION").toIntOrNull() ?: 0,
                id = id,
                cover = kuwoCover(o.optString("web_albumpic_short")).ifEmpty { MusicCover.scan(o) },
            )
        }
    }

    /** 酷我歌词回包 data.lrclist（time 秒 + lineLyric）→ LRC 文本；没有回空串。 */
    fun kuwoLrcFromJson(el: JsonElement?): String {
        val root = el as? JsonObject ?: return ""
        val data = root.optJSONObject("data") ?: root
        val list = data.optJSONArray("lrclist") ?: return ""
        val lines = ArrayList<Pair<Double, String>>()
        for (e in list) {
            val o = e as? JsonObject ?: continue
            val t = o.optString("time").toDoubleOrNull() ?: continue
            val x = unescape(o.optString("lineLyric")).trim()
            if (t >= 0 && x.isNotEmpty()) lines += t to x
        }
        if (lines.isEmpty()) return ""
        return lines.sortedBy { it.first }.joinToString("\n") { (t, x) ->
            val totalCs = kotlin.math.round(t * 100).toLong()
            val mm = (totalCs / 6000).toString().padStart(2, '0')
            val ss = ((totalCs / 100) % 60).toString().padStart(2, '0')
            val cs = (totalCs % 100).toString().padStart(2, '0')
            "[$mm:$ss.$cs]$x"
        }
    }

    /** 酷狗搜索回包 data.info → 候选列表（id 是 hash，时长秒）。 */
    fun parseKugouSearch(text: String): List<Candidate> {
        val root = parseJsonOrNull(text.trim()) as? JsonObject ?: return emptyList()
        val list = root.optJSONObject("data")?.optJSONArray("info") ?: return emptyList()
        return list.mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val hash = o.optString("hash").trim()
            if (hash.isEmpty()) return@mapNotNull null
            // filename 常见是「歌手 - 歌名」，也有单独的 songname / singername 字段
            val filename = unescape(o.optString("filename")).trim()
            val parts = filename.split(" - ", limit = 2)
            val title = unescape(o.optString("songname").ifBlank { o.optString("name") }).trim()
                .ifEmpty { if (parts.size == 2) parts[1].trim() else filename }
            val artist = unescape(o.optString("singername").ifBlank { o.optString("artist") }).trim()
                .ifEmpty { if (parts.size == 2) parts[0].trim() else "" }
            if (title.isEmpty()) return@mapNotNull null
            Candidate(
                title = title,
                artist = artist,
                durationSec = o.optString("duration").toIntOrNull() ?: 0,
                id = hash,
                cover = MusicCover.scan(o).replace("{size}", "400"),
            )
        }
    }

    // ---------- 网络：搜索与取词 ----------

    private suspend fun getText(url: String, headers: Map<String, String>, timeoutMs: Long): String? {
        if (timeoutMs < 800) return null
        return try {
            val r = ScriptHttp.send("GET", url, headers, null, null, timeoutMs)
            if (r.status !in 200..299) null else decodeText(r.bytes)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    private fun queryOf(track: MusicTrack): String =
        listOf(track.title, track.artist).filter { it.isNotBlank() }.joinToString(" ").trim()

    /** 酷我搜索挑一条（歌词兜底与封面补图共用这一次搜索）；搜不到 / 对不上回 null。 */
    suspend fun kuwoSearch(track: MusicTrack, timeoutMs: Long = STEP_TIMEOUT_MS): Candidate? {
        val q = queryOf(track)
        if (q.isEmpty()) return null
        // 参数照音乐台 KW_SEARCH（client=kt 那套），只把条数收小
        val url = "http://search.kuwo.cn/r.s?client=kt&all=" + LibUrl.encodeSegment(q) +
            "&pn=0&rn=20&uid=2574109560&ver=kwplayer_ar_8.5.4.2&vipver=1&ft=music&cluster=0" +
            "&strategy=2012&encoding=utf8&rformat=json&vermerge=1&mobi=1"
        val text = getText(url, mapOf("User-Agent" to DESKTOP_UA), timeoutMs) ?: return null
        return pickBest(parseKuwoSearch(text), track.title, track.artist, track.durationSec)
    }

    /**
     * 兜底入口：酷我 → 酷狗 → LRCLIB，总预算封顶。
     * [prefetchedKuwo] 是调用方已并行搜好的酷我候选（封面补图那次搜索），给了就不重复搜；
     * [kuwoSearched] 表示已经搜过但没对得上的，跳过酷我直接走酷狗。
     */
    suspend fun fetch(
        track: MusicTrack,
        prefetchedKuwo: Candidate? = null,
        kuwoSearched: Boolean = false,
    ): Result {
        if (track.title.isBlank()) return Result()
        val start = TimeSource.Monotonic.markNow()
        fun remaining(): Long = TOTAL_BUDGET_MS - start.elapsedNow().inWholeMilliseconds
        fun step(): Long = minOf(STEP_TIMEOUT_MS, remaining())
        var cover = prefetchedKuwo?.cover.orEmpty()

        // 1) 酷我：搜索拿 MUSICRID → H5 接口拿结构化歌词（带桌面 UA + Referer）
        val kw = prefetchedKuwo ?: if (kuwoSearched) null else kuwoSearch(track, step())
        if (kw != null) {
            if (cover.isEmpty()) cover = kw.cover
            val url = "https://m.kuwo.cn/newh5/singles/songinfoandlrc?musicId=" +
                LibUrl.encodeSegment(kw.id) + "&httpStatus=1"
            val text = getText(
                url,
                mapOf("User-Agent" to DESKTOP_UA, "Referer" to "https://www.kuwo.cn/"),
                step(),
            )
            val lrc = text?.let { kuwoLrcFromJson(parseJsonOrNull(it.trim())) }.orEmpty()
            if (lrc.isNotEmpty()) return Result(MusicLyricText(lrc), cover)
        }

        // 2) 酷狗：搜索拿 hash → krc.php 明文 LRC
        if (remaining() > 1_500) {
            val q = queryOf(track)
            val searchUrl = "https://mobileservice.kugou.com/api/v3/search/song?keyword=" +
                LibUrl.encodeSegment(q) + "&page=1&pagesize=10"
            val searchText = getText(searchUrl, mapOf("User-Agent" to DESKTOP_UA), step())
            val kg = searchText?.let {
                pickBest(parseKugouSearch(it), track.title, track.artist, track.durationSec)
            }
            if (kg != null) {
                if (cover.isEmpty()) cover = kg.cover
                val ms = (if (kg.durationSec > 0) kg.durationSec else track.durationSec) * 1000L
                val lrcUrl = "https://m.kugou.com/app/i/krc.php?cmd=100&hash=" +
                    LibUrl.encodeSegment(kg.id) + "&timelength=" + ms
                val lrc = getText(lrcUrl, mapOf("User-Agent" to DESKTOP_UA), step())
                    ?.trim()?.removePrefix("\uFEFF").orEmpty()
                if (lrc.isNotEmpty() && MusicLyrics.parseLrc(lrc).any { it.timeMs >= 0 }) {
                    return Result(MusicLyricText(lrc), cover)
                }
            }
        }

        // 3) LRCLIB：按歌名 + 歌手精确查，syncedLyrics 优先、plainLyrics 垫底
        if (remaining() > 1_500) {
            val url = "https://lrclib.net/api/get?artist_name=" + LibUrl.encodeSegment(track.artist) +
                "&track_name=" + LibUrl.encodeSegment(track.title)
            val text = getText(url, mapOf("User-Agent" to "ZXYS/0.4.38 (music lyric fallback)"), step())
            val root = text?.let { parseJsonOrNull(it.trim()) } as? JsonObject
            if (root != null) {
                val cand = Candidate(
                    title = root.optString("trackName"),
                    artist = root.optString("artistName"),
                    durationSec = root.optString("duration").toDoubleOrNull()?.toInt() ?: 0,
                )
                // 接口回的版本对不上（歌名差太远 / 时长差太多）就不要，免得给错词
                val ok = cand.title.isEmpty() ||
                    (titleScore(cand.title, track.title) >= 60 && score(cand, track.title, track.artist, track.durationSec) >= 60)
                if (ok) {
                    val synced = root.optString("syncedLyrics").trim()
                    if (synced.isNotEmpty() && MusicLyrics.parseLrc(synced).any { it.timeMs >= 0 }) {
                        return Result(MusicLyricText(synced), cover)
                    }
                    val plain = root.optString("plainLyrics").trim()
                    if (plain.isNotEmpty()) return Result(MusicLyricText(plain), cover)
                }
            }
        }
        return Result(cover = cover)
    }

    /**
     * 宿主下载歌词外链（MF lrc / lrcUrl / lyricUrl、LX lyric 回链接时）：下回文本再解析。
     * 回包可能是纯 LRC，也可能包一层 JSON；是网页 / 空 / 又是链接就回 null，走兜底。
     */
    suspend fun downloadLink(url: String, timeoutMs: Long = STEP_TIMEOUT_MS): MusicLyricText? {
        if (!MusicLyrics.isLyricLink(url)) return null
        val text = getText(url.trim(), mapOf("User-Agent" to DESKTOP_UA), timeoutMs)?.trim()
            ?.removePrefix("\uFEFF") ?: return null
        if (text.isEmpty() || text.startsWith("<")) return null
        val fromJson = MusicLyrics.fromJson(parseJsonOrNull(text))
        if (fromJson.lyric.isNotBlank() && !MusicLyrics.isLyricLink(fromJson.lyric)) return fromJson
        if (MusicLyrics.isLyricLink(text)) return null
        return MusicLyricText(text).takeIf { MusicLyrics.parseLrc(it.lyric).isNotEmpty() }
    }
}
