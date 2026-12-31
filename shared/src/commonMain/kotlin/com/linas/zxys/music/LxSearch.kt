package com.linas.zxys.music

import com.linas.zxys.data.decodeText
import com.linas.zxys.data.library.LibUrl
import com.linas.zxys.data.optJSONArray
import com.linas.zxys.data.optJSONObject
import com.linas.zxys.data.optString
import com.linas.zxys.data.parseJsonOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * 洛雪搜歌（播放器内置）：LX 自定义源脚本只声明 musicUrl 取流、普遍不实现 search，
 * 搜歌由播放器在设备端直连五平台公开搜索接口（家里网络，不经服务器），
 * 结果按洛雪 musicInfo 字段格式组装（songmid、name、singer、albumName、interval、img、
 * types 与 _types 等），点歌后整份交还脚本走现有取流链，脚本不用改。
 * 单平台失败抛 MusicException，由调用方跳过该平台、不中断其余平台；
 * 接口正常返回但没结果回空列表。回包解析都是纯函数，可单测。
 */
object LxSearch {

    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    private const val TIMEOUT_MS = 8_000L

    /** 一档音质信息：[type] 是洛雪音质名，[size] 是给脚本看的大小文本，[hash] 酷狗每档一个 hash。 */
    data class Quality(val type: String, val size: String = "", val hash: String = "")

    private val QUALITY_ORDER = listOf("128k", "320k", "flac", "flac24bit")

    /**
     * 按平台搜歌。平台不在五平台内、接口连不上、回包认不出都抛 MusicException；
     * 搜不到回空列表。个别平台有备用接口，主接口失败或回空时再试备用。
     */
    suspend fun search(platform: String, query: String, limit: Int = 30): List<MusicTrack> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val n = limit.coerceIn(1, 50)
        return when (platform) {
            "kw" -> finish(platform, parseKuwo(get(kuwoUrl(q, n), mapOf("Referer" to "https://www.kuwo.cn/"))), n)
            "kg" -> finish(platform, parseKugou(get(kugouUrl(q, n), emptyMap())), n)
            "tx" -> withFallback(
                primary = { parseQq(get(qqUrl(q, n), mapOf("Referer" to "https://y.qq.com/"))) },
                fallback = { parseQq(get(qqUrlSimple(q, n), mapOf("Referer" to "https://y.qq.com/"))) },
            ).let { finish(platform, it, n) }
            "wy" -> withFallback(
                primary = { parseNetease(get(neteaseUrl(q, n), mapOf("Referer" to "https://music.163.com/"))) },
                fallback = { parseNetease(get(neteaseCloudUrl(q, n), mapOf("Referer" to "https://music.163.com/"))) },
            ).let { finish(platform, it, n) }
            "mg" -> withFallback(
                primary = { parseMigu(get(miguUrl(q, n), miguHeaders())) },
                fallback = { parseMigu(get(miguUrlOld(q, n), miguHeaders())) },
            ).let { finish(platform, it, n) }
            else -> throw MusicException("不支持的平台：$platform")
        }
    }

    /**
     * 主接口先试：出结果直接用；失败或回空再试备用接口。
     * 备用也失败时，主接口是正常回空就回空（确实没搜到），主接口是报错就把错抛出去。
     */
    private suspend fun withFallback(
        primary: suspend () -> List<JsonObject>?,
        fallback: suspend () -> List<JsonObject>?,
    ): List<JsonObject>? {
        var primaryError: Throwable? = null
        val first = try {
            primary()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            primaryError = e
            null
        }
        if (!first.isNullOrEmpty()) return first
        val second = try {
            fallback()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        if (!second.isNullOrEmpty()) return second
        if (first != null) return first
        primaryError?.let { throw it }
        return second
    }

    private suspend fun get(url: String, headers: Map<String, String>): String {
        val h = LinkedHashMap(headers)
        h["User-Agent"] = DESKTOP_UA
        val r = ScriptHttp.send("GET", url, h, null, null, TIMEOUT_MS)
        if (r.status !in 200..299) throw MusicException("搜索接口返回 HTTP ${r.status}")
        return decodeText(r.bytes)
    }

    // ---------- 接口地址 ----------

    private fun kuwoUrl(q: String, n: Int): String =
        "http://search.kuwo.cn/r.s?client=kt&all=" + LibUrl.encodeSegment(q) +
            "&pn=0&rn=$n&uid=2574109560&ver=kwplayer_ar_8.5.4.2&vipver=1&ft=music&cluster=0" +
            "&strategy=2012&encoding=utf8&rformat=json&vermerge=1&mobi=1"

    private fun kugouUrl(q: String, n: Int): String =
        "https://mobileservice.kugou.com/api/v3/search/song?keyword=" + LibUrl.encodeSegment(q) +
            "&page=1&pagesize=$n"

    private fun qqUrl(q: String, n: Int): String =
        "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?ct=24&qqmusic_ver=1298&new_json=1" +
            "&remoteplace=txt.yqq.song&t=0&aggr=1&cr=1&catZhida=1&lossless=0&flag_qc=0" +
            "&p=1&n=$n&w=" + LibUrl.encodeSegment(q) +
            "&g_tk=5381&loginUin=0&hostUin=0&format=json&inCharset=utf8&outCharset=utf-8" +
            "&notice=0&platform=yqq.json&needNewCode=0"

    private fun qqUrlSimple(q: String, n: Int): String =
        "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?format=json&p=1&n=$n&cr=1&g_tk=5381&w=" +
            LibUrl.encodeSegment(q)

    private fun neteaseUrl(q: String, n: Int): String =
        "https://music.163.com/api/search/get/web?csrf_token=&hlpretag=&hlposttag=&s=" +
            LibUrl.encodeSegment(q) + "&type=1&offset=0&total=true&limit=$n"

    private fun neteaseCloudUrl(q: String, n: Int): String =
        "https://music.163.com/api/cloudsearch/pc?s=" + LibUrl.encodeSegment(q) +
            "&type=1&offset=0&limit=$n"

    private fun miguUrl(q: String, n: Int): String =
        "https://pd.musicapp.migu.cn/MIGUM3.0/v1.0/content/search_all.do?isCopyright=1&isCorrect=1" +
            "&searchSwitch=%7B%22song%22%3A1%7D&pageSize=$n&text=" + LibUrl.encodeSegment(q) +
            "&pageNo=1&sort=0&sid=USS"

    private fun miguUrlOld(q: String, n: Int): String =
        "https://app.c.nf.migu.cn/MIGUM2.0/v1.0/content/search_all.do?ua=Android_migu&version=5.0.1" +
            "&text=" + LibUrl.encodeSegment(q) + "&pageNo=1&pageSize=$n&searchSwitch=%7B%22song%22%3A1%7D"

    private fun miguHeaders(): Map<String, String> = mapOf(
        "Referer" to "https://music.migu.cn/",
        "channel" to "0146921",
        "uiVersion" to "A_music_3.6.1",
    )

    // ---------- musicInfo 组装 ----------

    /**
     * 组一份洛雪 musicInfo。album 与 albumName 都给（脚本两种读法都有，播放器自己读 album）；
     * interval 用洛雪的「分:秒」文本；types 与 _types 按已知音质给，认不出的音质不编造，
     * 但至少留 128k 与 320k 两档（多数脚本只按 type 向服务端取流，不看 types）。
     * [extra] 是平台专有字段（hash、albumId、strMediaMid、copyrightId 等），原样带上。
     */
    fun musicInfo(
        platform: String,
        songmid: String,
        name: String,
        singer: String,
        albumName: String,
        durationSec: Int,
        img: String,
        qualities: List<Quality> = emptyList(),
        extra: Map<String, String> = emptyMap(),
    ): JsonObject {
        val known = qualities.filter { it.type in QUALITY_ORDER }.distinctBy { it.type }
            .sortedBy { QUALITY_ORDER.indexOf(it.type) }
        val types = if (known.isEmpty()) listOf(Quality("128k"), Quality("320k")) else known
        return buildJsonObject {
            put("songmid", songmid)
            put("name", name)
            put("singer", singer)
            put("album", albumName)
            put("albumName", albumName)
            put("interval", if (durationSec > 0) "${durationSec / 60}:${(durationSec % 60).toString().padStart(2, '0')}" else "")
            put("img", img)
            put("source", platform)
            putJsonArray("types") {
                for (t in types) add(buildJsonObject {
                    put("type", t.type)
                    if (t.size.isNotEmpty()) put("size", t.size)
                    if (t.hash.isNotEmpty()) put("hash", t.hash)
                })
            }
            putJsonObject("_types") {
                for (t in types) putJsonObject(t.type) {
                    if (t.size.isNotEmpty()) put("size", t.size)
                    if (t.hash.isNotEmpty()) put("hash", t.hash)
                }
            }
            for ((k, v) in extra) if (v.isNotEmpty() && k !in setOf("songmid", "name", "singer", "source")) put(k, v)
        }
    }

    /** 解析结果收尾：认不出的回包抛错，认得出但没歌回空；按 songmid 去重，截到 limit。 */
    private fun finish(platform: String, infos: List<JsonObject>?, limit: Int): List<MusicTrack> {
        if (infos == null) throw MusicException("${LxPlatforms.name(platform)}搜索接口返回格式不对")
        return infos.distinctBy { it.optString("songmid") }
            .mapNotNull { LxRuntime.trackFromScriptItem(it, platform) }
            .take(limit)
    }

    private fun clean(raw: String): String = MusicLyricFallback.unescape(raw).trim()

    private fun sizeText(bytes: Long): String =
        if (bytes <= 0) "" else ((bytes * 100 / 1024 / 1024).toDouble() / 100).toString() + "MB"

    private fun joinSingers(arr: JsonArray?): String =
        arr?.mapNotNull { (it as? JsonObject)?.optString("name")?.let(::clean)?.takeIf { s -> s.isNotEmpty() } }
            ?.distinct()?.joinToString("、").orEmpty()

    // ---------- 各平台回包解析（null = 格式认不出，空 = 没搜到） ----------

    /** 酷我 abslist：MUSICRID 是 id，N_MINFO 里是各档音质（level 与 size）。 */
    fun parseKuwo(text: String): List<JsonObject>? {
        var t = text.trim()
        val open = t.indexOf('(')
        if (open > 0 && (t.startsWith("callback(") || t.startsWith("jsonp(")) && t.endsWith(")")) {
            t = t.substring(open + 1, t.length - 1)
        }
        val root = parseJsonOrNull(t) as? JsonObject ?: return null
        val list = root.optJSONArray("abslist") ?: return null
        return list.mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val id = o.optString("MUSICRID").removePrefix("MUSIC_").trim()
            val name = clean(o.optString("NAME").ifBlank { o.optString("SONGNAME") })
            if (id.isEmpty() || name.isEmpty()) return@mapNotNull null
            musicInfo(
                platform = "kw",
                songmid = id,
                name = name,
                singer = clean(o.optString("ARTIST")),
                albumName = clean(o.optString("ALBUM")),
                durationSec = o.optString("DURATION").toIntOrNull() ?: 0,
                img = MusicLyricFallback.kuwoCover(o.optString("web_albumpic_short"))
                    .ifEmpty { MusicCover.scan(o) },
                qualities = kuwoQualities(o.optString("N_MINFO")),
                extra = mapOf(
                    "albumId" to o.optString("ALBUMID").trim(),
                    "artistId" to o.optString("ARTISTID").trim(),
                ),
            )
        }
    }

    /** 酷我 N_MINFO 形如 level:ff,bitrate:2000,format:flac,size:27.8Mb;level:h,... 逐段认档。 */
    private fun kuwoQualities(nMinfo: String): List<Quality> {
        if (nMinfo.isBlank()) return emptyList()
        val out = ArrayList<Quality>()
        for (seg in nMinfo.split(';')) {
            val kv = seg.split(',').mapNotNull {
                val p = it.split(':', limit = 2)
                if (p.size == 2) p[0].trim() to p[1].trim() else null
            }.toMap()
            val type = when (kv["level"]?.lowercase()) {
                "p" -> "128k"
                "h" -> "320k"
                "ff" -> "flac"
                "hr" -> "flac24bit"
                else -> when {
                    kv["format"]?.lowercase() == "flac" -> "flac"
                    (kv["bitrate"]?.toIntOrNull() ?: 0) >= 320 -> "320k"
                    (kv["bitrate"]?.toIntOrNull() ?: 0) > 0 -> "128k"
                    else -> null
                }
            } ?: continue
            out += Quality(type, kv["size"].orEmpty())
        }
        return out
    }

    /** 酷狗 data.info：hash 是 id，每档音质有自己的 hash（HQ、SQ、Res），imgurl 带 {size} 占位。 */
    fun parseKugou(text: String): List<JsonObject>? {
        val root = parseJsonOrNull(text.trim()) as? JsonObject ?: return null
        val list = root.optJSONObject("data")?.optJSONArray("info") ?: return null
        return list.mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val hash = o.optString("hash").trim()
            val filename = clean(o.optString("filename"))
            val parts = filename.split(" - ", limit = 2)
            val name = clean(o.optString("songname").ifBlank { o.optString("name") })
                .ifEmpty { if (parts.size == 2) parts[1].trim() else filename }
            if (hash.isEmpty() || name.isEmpty()) return@mapNotNull null
            val singer = clean(o.optString("singername").ifBlank { o.optString("artist") })
                .ifEmpty { if (parts.size == 2) parts[0].trim() else "" }
            val qualities = ArrayList<Quality>()
            qualities += Quality("128k", sizeText(o.optString("FileSize").toLongOrNull() ?: 0), hash)
            o.optString("HQFileHash").trim().takeIf { it.isNotEmpty() }?.let {
                qualities += Quality("320k", sizeText(o.optString("HQFileSize").toLongOrNull() ?: 0), it)
            }
            o.optString("SQFileHash").trim().takeIf { it.isNotEmpty() }?.let {
                qualities += Quality("flac", sizeText(o.optString("SQFileSize").toLongOrNull() ?: 0), it)
            }
            o.optString("ResFileHash").trim().takeIf { it.isNotEmpty() }?.let {
                qualities += Quality("flac24bit", sizeText(o.optString("ResFileSize").toLongOrNull() ?: 0), it)
            }
            musicInfo(
                platform = "kg",
                songmid = hash,
                name = name,
                singer = singer,
                albumName = clean(o.optString("album_name")),
                durationSec = o.optString("duration").toIntOrNull() ?: 0,
                img = MusicCover.scan(o).replace("{size}", "400"),
                qualities = qualities,
                extra = mapOf(
                    "hash" to hash,
                    "albumId" to o.optString("album_id").trim(),
                    "albumAudioId" to o.optString("album_audio_id").trim(),
                    "audioId" to o.optString("audio_id").trim(),
                ),
            )
        }
    }

    /**
     * QQ data.song.list：新版字段（mid、name、album 对象、file 对象）与旧版
     * （songmid、songname、albumname、size128 等）都认。封面按专辑 mid 拼图床地址。
     */
    fun parseQq(text: String): List<JsonObject>? {
        var t = text.trim()
        val open = t.indexOf('(')
        if (open > 0 && !t.startsWith("{") && t.endsWith(")")) t = t.substring(open + 1, t.length - 1)
        val root = parseJsonOrNull(t) as? JsonObject ?: return null
        val list = root.optJSONObject("data")?.optJSONObject("song")?.optJSONArray("list") ?: return null
        return list.mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val mid = o.optString("mid").ifBlank { o.optString("songmid") }.trim()
            val name = clean(o.optString("name").ifBlank { o.optString("songname") })
            if (mid.isEmpty() || name.isEmpty()) return@mapNotNull null
            val album = o.optJSONObject("album")
            val albumMid = (album?.optString("mid") ?: o.optString("albummid")).trim()
            val albumName = clean(album?.optString("name") ?: o.optString("albumname"))
            val file = o.optJSONObject("file")
            fun sizeOf(vararg keys: String): Long =
                keys.firstNotNullOfOrNull { k ->
                    (file?.optString(k) ?: o.optString(k)).toLongOrNull()?.takeIf { it > 0 }
                } ?: 0
            val qualities = ArrayList<Quality>()
            sizeOf("size_128mp3", "size128").takeIf { it > 0 }?.let { qualities += Quality("128k", sizeText(it)) }
            sizeOf("size_320mp3", "size320").takeIf { it > 0 }?.let { qualities += Quality("320k", sizeText(it)) }
            sizeOf("size_flac", "sizeflac").takeIf { it > 0 }?.let { qualities += Quality("flac", sizeText(it)) }
            sizeOf("size_hires", "sizeHires").takeIf { it > 0 }?.let { qualities += Quality("flac24bit", sizeText(it)) }
            musicInfo(
                platform = "tx",
                songmid = mid,
                name = name,
                singer = joinSingers(o.optJSONArray("singer")),
                albumName = albumName,
                durationSec = o.optString("interval").toIntOrNull() ?: 0,
                img = if (albumMid.isNotEmpty()) {
                    "https://y.gtimg.cn/music/photo_new/T002R300x300M000$albumMid.jpg"
                } else {
                    MusicCover.scan(o)
                },
                qualities = qualities,
                extra = mapOf(
                    "songId" to o.optString("id").ifBlank { o.optString("songid") }.trim(),
                    "albumMid" to albumMid,
                    "albumId" to (album?.optString("id") ?: o.optString("albumid")).trim(),
                    "strMediaMid" to (file?.optString("media_mid") ?: o.optString("strMediaMid")).trim(),
                ),
            )
        }
    }

    /**
     * 网易 result.songs：旧接口字段（artists、album、duration 毫秒、lMusic 等）与
     * cloudsearch 字段（ar、al、dt、l 与 h 与 sq 等）都认。id 是 songmid。
     */
    fun parseNetease(text: String): List<JsonObject>? {
        val root = parseJsonOrNull(text.trim()) as? JsonObject ?: return null
        val list = root.optJSONObject("result")?.optJSONArray("songs") ?: return null
        return list.mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val id = o.optString("id").trim()
            val name = clean(o.optString("name"))
            if (id.isEmpty() || name.isEmpty()) return@mapNotNull null
            val album = o.optJSONObject("album") ?: o.optJSONObject("al")
            val pic = (album?.optString("picUrl") ?: "").trim()
            val img = when {
                pic.isEmpty() -> MusicCover.scan(o)
                pic.contains('?') -> pic
                else -> "$pic?param=300y300"
            }
            fun tier(vararg keys: String): Long =
                keys.firstNotNullOfOrNull { k ->
                    o.optJSONObject(k)?.optString("size")?.toLongOrNull()?.takeIf { it > 0 }
                } ?: 0
            val qualities = ArrayList<Quality>()
            val low = tier("lMusic", "l", "mMusic", "m")
            if (low > 0) qualities += Quality("128k", sizeText(low))
            tier("hMusic", "h").takeIf { it > 0 }?.let { qualities += Quality("320k", sizeText(it)) }
            tier("sqMusic", "sq").takeIf { it > 0 }?.let { qualities += Quality("flac", sizeText(it)) }
            tier("hrMusic", "hr").takeIf { it > 0 }?.let { qualities += Quality("flac24bit", sizeText(it)) }
            val durMs = o.optString("duration").toLongOrNull() ?: o.optString("dt").toLongOrNull() ?: 0
            musicInfo(
                platform = "wy",
                songmid = id,
                name = name,
                singer = joinSingers(o.optJSONArray("artists") ?: o.optJSONArray("ar")),
                albumName = clean(album?.optString("name").orEmpty()),
                durationSec = (durMs / 1000).toInt(),
                img = img,
                qualities = qualities,
                extra = mapOf("albumId" to (album?.optString("id") ?: "").trim()),
            )
        }
    }

    /**
     * 咪咕 songResultData.result：copyrightId 是洛雪的 songmid（id 与 copyrightId 都带上，
     * 脚本读哪个都行）；rateFormats 的 PQ、HQ、SQ、ZQ 对应四档音质；
     * img1、img2、img3 是相对路径，补图床域名。
     */
    fun parseMigu(text: String): List<JsonObject>? {
        val root = parseJsonOrNull(text.trim()) as? JsonObject ?: return null
        val list = root.optJSONObject("songResultData")?.optJSONArray("result")
            ?: root.optJSONArray("result")
            ?: return null
        return list.mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val copyrightId = o.optString("copyrightId").trim()
            val id = o.optString("id").trim()
            val songmid = copyrightId.ifEmpty { id }
            val name = clean(o.optString("name"))
            if (songmid.isEmpty() || name.isEmpty()) return@mapNotNull null
            val albumRaw = o["album"]
            val albumName = clean(
                when (albumRaw) {
                    is JsonObject -> albumRaw.optString("name")
                    else -> o.optString("album")
                }
            )
            val singer = joinSingers(o.optJSONArray("singers"))
                .ifEmpty { clean(o.optString("singer")) }
            val durRaw = o.optString("duration").trim()
            val durationSec = durRaw.toDoubleOrNull()?.toInt()
                ?: durRaw.split(':').fold(0) { acc, p -> acc * 60 + (p.trim().toIntOrNull() ?: 0) }
            val imgPath = listOf("img3", "img2", "img1")
                .firstNotNullOfOrNull { o.optString(it).trim().takeIf { s -> s.isNotEmpty() } }
                .orEmpty()
            val img = when {
                imgPath.isEmpty() -> MusicCover.scan(o)
                imgPath.startsWith("http://") || imgPath.startsWith("https://") -> imgPath
                imgPath.startsWith("//") -> "https:$imgPath"
                else -> "https://d.musicapp.migu.cn" + if (imgPath.startsWith("/")) imgPath else "/$imgPath"
            }
            val qualities = ArrayList<Quality>()
            o.optJSONArray("rateFormats")?.forEach { f ->
                val fo = f as? JsonObject ?: return@forEach
                val type = when (fo.optString("formatType").uppercase()) {
                    "PQ" -> "128k"
                    "HQ" -> "320k"
                    "SQ" -> "flac"
                    "ZQ" -> "flac24bit"
                    else -> null
                } ?: return@forEach
                val bytes = fo.optString("size").toLongOrNull()
                    ?: fo.optString("androidSize").toLongOrNull() ?: 0
                qualities += Quality(type, sizeText(bytes))
            }
            musicInfo(
                platform = "mg",
                songmid = songmid,
                name = name,
                singer = singer,
                albumName = albumName,
                durationSec = durationSec,
                img = img,
                qualities = qualities,
                extra = mapOf(
                    "id" to id,
                    "copyrightId" to copyrightId,
                    "albumId" to o.optString("albumId").trim(),
                ),
            )
        }
    }
}
