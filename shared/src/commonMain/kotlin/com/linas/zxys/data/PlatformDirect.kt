package com.linas.zxys.data

import com.linas.zxys.net.Bytes
import com.linas.zxys.net.Md5
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

/**
 * 平台线直取（2026-12-24 Lin 定「直接不解析、直接拿」）：爱奇艺 / 优酷的免费与 UGC 内容
 * 本来就不用解析——浏览器页面 JS 自己调平台取流接口，这里在播放器里复刻同一条路，
 * 789 解析退为后备（直取失败、VIP 无流、风控时才走 ParseResolver 的解析队列）。
 *
 * 爱奇艺：iface2 v_play 把页面链接换成 tvid → pcw-api baseinfo 拿 vid 与全长 →
 * cache.video.iqiyi.com/dash（authKey 与 vf 都是 MD5 签名，vf 盐为现行网页播放器同款）
 * 回包 program.video 里带内嵌 m3u8 文本，写成本地缓存文件喂播放器（与去广告 adfree 同路）。
 * VIP 片 dash 回 st 502 无流、试看列表时长远小于全长时判失败，落回解析后备，不播试看冒充正片。
 *
 * 优酷（yt-dlp 同款）：log.mmstat.com/eg.js 的 etag 作 utid，ccode=0563 调
 * ups.youku.com/ups/get.json，data.stream 里挑最高档 m3u8_url。
 * 2026-12-27 实测旧 ccode=0564 回 -6004「客户端无权播放」、0563 正常出流；失败一律落回解析。
 */
object PlatformDirect {

    private const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    /** 直取流起播要带的头（分片 CDN 认 UA/Referer，空头会被 403）。 */
    fun headersFor(pageUrl: String): Map<String, String> {
        val host = ImportStore.hostOf(pageUrl).lowercase()
        val ref = when {
            host.contains("iqiyi") || host.contains("pps.tv") -> "https://www.iqiyi.com/"
            host.contains("youku") || host.contains("tudou") -> "https://v.youku.com/"
            // B站页面 bilibili.com、直链 CDN bilivideo.com 都认（2026-12-27 实测：不带 Referer 回 403、带了 206）
            host.contains("bilibili") || host.contains("bilivideo") -> return BiliDirect.headers()
            // 剧场TV播放页/直链带浏览器 UA + 站内 Referer（防盗链 CDN 常见要求）
            host.contains("juchangtv.cc") -> return JuchangDirect.headers()
            else -> return emptyMap()
        }
        return mapOf("User-Agent" to BROWSER_UA, "Referer" to ref)
    }

    /** 平台页面链接 → 直链（爱奇艺回本地 m3u8 文件地址，优酷回 m3u8_url）；不是这两家或直取失败回 null。 */
    suspend fun resolve(pageUrl0: String): String? {
        val pageUrl = ParseResolver.stripZxysTail(pageUrl0)
        if (!pageUrl.startsWith("http")) return null
        val host = ImportStore.hostOf(pageUrl).lowercase()
        val kind = when {
            host.contains("iqiyi.com") || host.contains("pps.tv") -> "爱奇艺"
            host.contains("youku.com") || host.contains("tudou.com") -> "优酷"
            host.contains("bilibili.com") -> "B站"
            host.contains("juchangtv.cc") -> "剧场TV"
            else -> return null
        }
        return try {
            val hit = withTimeoutOrNull(PlayerConfig.directTotalTimeoutMs) {
                when (kind) {
                    "爱奇艺" -> iqiyi(pageUrl)
                    "优酷" -> youku(pageUrl)
                    "剧场TV" -> JuchangDirect.resolve(pageUrl)
                    else -> BiliDirect.resolve(pageUrl)
                }
            }
            SniffBlackBox.log(
                if (hit.isNullOrBlank()) "平台直取未命中 $kind，落解析后备"
                else "平台直取命中 $kind " + SniffMatch.desensitizeUrl(hit)
            )
            hit?.takeIf { it.isNotBlank() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun getJson(url: String, referer: String, extra: Map<String, String> = emptyMap()): JsonObject? {
        val headers = mutableMapOf("User-Agent" to BROWSER_UA)
        if (referer.isNotBlank()) headers["Referer"] = referer
        headers.putAll(extra)
        val r = Http.rawGet(url, PlayerConfig.directReqTimeoutMs, 4 * 1024 * 1024, headers)
        if (r.code !in 200..299) return null
        return parseJsonOrNull(r.bytes.decodeToString().trim()) as? JsonObject
    }

    // ---------- 爱奇艺 ----------

    private suspend fun iqiyi(pageUrl: String): String? {
        // 1) 页面链接 → tvid（iface2 是爱奇艺 App 的分享链接解析接口，免登录）
        val ifaceParams = listOf(
            "app_k" to "20168006319fc9e201facfbd7c2278b7",
            "app_v" to "8.9.5",
            "platform_id" to "10",
            "dev_os" to "8.0.1",
            "dev_ua" to "Android",
            "net_sts" to "1",
            "secure_p" to "GPhone",
            "secure_v" to "1",
            "dev_hw" to "{\"cpu\":0,\"gpu\":\"\",\"mem\":\"\"}",
            "app_t" to "0",
            "h5_url" to pageUrl
        ).joinToString("&") { (k, v) -> k + "=" + urlEncode(v) }
        val iface = getJson("https://iface2.iqiyi.com/video/3.0/v_play?$ifaceParams", "") ?: return null
        val tvid = iface.optString("play_tvid").trim()
        if (tvid.isBlank() || tvid == "0") return null

        // 2) tvid → vid + 全长（试看守卫用）
        val base = getJson("https://pcw-api.iqiyi.com/video/video/baseinfo/$tvid", "https://www.iqiyi.com/")
            ?.optJSONObject("data") ?: return null
        val vid = base.optString("vid").trim()
        val durationSec = base.optLong("durationSec", 0L)

        // 3) dash 取流：bid 600 请求、未登录上限 720p 时回包自动降到 500 档。
        // 实测（2026-12-24）：600/500 档内嵌 m3u8 只有 265ts（H.265），无硬解的转译机解不了会无首帧甚至原生崩；魔盒支持 265 硬解，拿 265 档。
        // bid 300 回的是 ts（H.264）。无 HEVC 硬解时先要 300 档 H.264，拿不到再试 600 且只收非 265 档。
        suspend fun dash(bid: String): JsonObject? {
            val u = "https://cache.video.iqiyi.com" +
                buildDashPath(tvid, vid, bid = bid, tm = nowMs().toString(), kUid = Bytes.token(16))
            return getJson(u, "https://www.iqiyi.com/")
        }
        val picked = if (!DisplayCaps.hevcHw) {
            dash("300")?.let { pickIqiyiStream(it, durationSec, allowHevc = false) }
                ?: dash("600")?.let { pickIqiyiStream(it, durationSec, allowHevc = false) }
        } else {
            dash("600")?.let { pickIqiyiStream(it, durationSec, allowHevc = true) }
        } ?: return null
        if (picked.startsWith("http")) return picked
        return writeLocalPlaylist(pageUrl, picked)
    }

    /** dash 路径与签名：authKey=md5(空串md5+tm+tvid)，vf=md5(整条路径+现行盐)。参数顺序与网页播放器一致，勿改。 */
    internal fun buildDashPath(tvid: String, vid: String, bid: String, tm: String, kUid: String): String {
        val authKey = Md5.hex("d41d8cd98f00b204e9800998ecf8427e" + tm + tvid)
        val params = listOf(
            "tvid" to tvid, "bid" to bid, "src" to "01010031010000000000",
            "uid" to "", "k_uid" to kUid, "authKey" to authKey,
            "dfp" to "", "pck" to "", "vid" to vid, "tm" to tm,
            "vt" to "0", "rs" to "1", "ori" to "pcw", "ps" to "1",
            "pt" to "0", "d" to "0", "s" to "", "lid" to "0", "cf" to "0", "ct" to "0",
            "k_tag" to "1", "locale" to "zh_cn", "k_err_retries" to "0", "up" to "",
            "sr" to "1", "qd_v" to "5", "qdy" to "u", "qds" to "0",
            "k_ft1" to "706436220846084", "k_ft4" to "1162321298202628",
            "k_ft2" to "262335", "k_ft5" to "134217729", "k_ft6" to "128", "k_ft7" to "688390148",
            "fr_300" to "120_120_120_120_120_120", "fr_500" to "120_120_120_120_120_120",
            "fr_600" to "120_120_120_120_120_120", "fr_800" to "120_120_120_120_120_120",
            "fr_1020" to "120_120_120_120_120_120"
        )
        val bop = "{\"version\":\"10.0\",\"dfp\":\"\",\"b_ft1\":8}"
        val path = "/dash?" + params.joinToString("&") { (k, v) -> "$k=$v" } +
            "&bop=" + urlEncode(bop) + "&ut=14"
        return path + "&vf=" + Md5.hex(path + "tle8orw4vetejc62int3uewiniecr18i")
    }

    /**
     * dash 回包挑流：program.video 里带内嵌 m3u8 文本（或 m3u8Url）的那档。
     * 试看守卫：全长已知且较长时，列表总时长不到全长六成判失败（VIP 试看），落解析后备。
     */
    internal fun pickIqiyiStream(dash: JsonObject, durationSec: Long, allowHevc: Boolean = true): String? {
        val program = dash.optJSONObject("data")?.optJSONObject("program") ?: return null
        val videos = program.optJSONArray("video") ?: return null
        var best: String? = null
        var bestBid = -1
        for (i in 0 until videos.size) {
            val v = videos.optJSONObject(i) ?: continue
            val m3u8 = v.optString("m3u8").trim()
            val m3u8Url = v.optString("m3u8Url").trim()
            val cand = when {
                m3u8.startsWith("#EXTM3U") -> m3u8
                m3u8Url.startsWith("http") -> m3u8Url
                else -> continue
            }
            // ff=265ts / 分片 .265ts 是 H.265；无硬解设备收了只会无首帧/崩，宁可判失败落解析。
            val hevc = v.optString("ff").contains("265") || cand.contains(".265ts")
            if (hevc && !allowHevc) continue
            // 分片必须是绝对地址，相对分片写进本地列表会全 404。
            if (cand.startsWith("#EXTM3U") && cand.lineSequence().any { it.isNotBlank() && !it.startsWith("#") && !it.startsWith("http") }) continue
            val bid = v.optString("bid").toIntOrNull() ?: 0
            // 支持 HEVC 硬解（魔盒等）就按 bid 拿最高档、265 不降 264；不支持时 265 档上面已滤掉。
            val score = bid + if (hevc) 1 else 0
            if (score > bestBid) {
                bestBid = score
                best = cand
            }
        }
        val hit = best ?: return null
        if (hit.startsWith("#EXTM3U") && durationSec > 120) {
            val total = playlistSeconds(hit)
            if (total > 0 && total < durationSec * 0.6) return null
        }
        return hit
    }

    internal fun playlistSeconds(text: String): Double =
        Regex("#EXTINF:([0-9.]+)").findAll(text).sumOf { it.groupValues[1].toDoubleOrNull() ?: 0.0 }

    /**
     * 本地列表清洗（2026-12-29 魔盒 libVLC 兜底崩：adaptive FakeESOut 时间戳连续性断言
     * "ts >= VLC_TICK_INVALID" SIGABRT）：剥掉会让 adaptive demux 时间戳对不齐的标签——
     * PROGRAM-DATE-TIME（墙钟时间戳）、DISCONTINUITY-SEQUENCE；EXTINF 时长非正/缺失的补 10 秒；
     * 头缺 TARGETDURATION/ENDLIST 的补齐。分片地址与顺序不动。
     */
    internal fun sanitizePlaylist(text: String): String {
        val out = StringBuilder()
        var hasTarget = false
        var maxInf = 0.0
        val body = StringBuilder()
        for (raw in text.lines()) {
            val l = raw.trim()
            if (l.isEmpty()) continue
            when {
                l.startsWith("#EXT-X-PROGRAM-DATE-TIME") -> continue
                l.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE") -> continue
                l.startsWith("#EXT-X-TARGETDURATION") -> { hasTarget = true; body.append(l).append('\n') }
                l == "#EXT-X-ENDLIST" -> continue // 尾统一补
                l.startsWith("#EXTINF:") -> {
                    val dur = l.substringAfter(':').substringBefore(',').trim().toDoubleOrNull()
                    val fixed = if (dur == null || dur <= 0.0) 10.0 else dur
                    if (fixed > maxInf) maxInf = fixed
                    body.append("#EXTINF:").append(fixed).append(",\n")
                }
                else -> body.append(l).append('\n')
            }
        }
        out.append("#EXTM3U\n")
        // body 里若已有 #EXTM3U 去掉重复头
        var bodyText = body.toString()
        if (bodyText.startsWith("#EXTM3U\n")) bodyText = bodyText.removePrefix("#EXTM3U\n")
        if (!hasTarget) out.append("#EXT-X-TARGETDURATION:").append(maxOf(10, kotlin.math.ceil(maxInf).toInt())).append('\n')
        out.append(bodyText)
        out.append("#EXT-X-ENDLIST\n")
        return out.toString()
    }

    /** 内嵌 m3u8 文本写缓存文件（分片是绝对地址）；同 AdFilter.writeLocal，6 小时前的旧文件顺手清。 */
    private fun writeLocalPlaylist(pageUrl: String, text: String): String? = try {
        val fs = platformFileSystem()
        val dir = platformCacheDir()
        fs.createDirectories(dir)
        val name = "iqiyi_" + javaStringHashHex(pageUrl) + ".m3u8"
        try {
            fs.list(dir).forEach {
                if (it.name.startsWith("iqiyi_") && it.name != name) {
                    val mod = fs.metadataOrNull(it)?.lastModifiedAtMillis ?: 0L
                    if (nowMs() - mod > 6 * 3600_000L) fs.delete(it)
                }
            }
        } catch (_: Exception) {
        }
        val path = dir / name
        fs.write(path) { writeUtf8(sanitizePlaylist(text)) }
        val p = path.toString()
        if (p.startsWith("/")) "file://$p" else "file:///$p"
    } catch (_: Exception) {
        null
    }

    // ---------- 优酷 ----------

    internal fun youkuVid(pageUrl: String): String? {
        val patterns = listOf(
            Regex("id_([A-Za-z0-9+/=]+)"),
            Regex("/embed/([A-Za-z0-9+/=]+)"),
            Regex("[?&]vid=([A-Za-z0-9+/=]+)")
        )
        for (re in patterns) {
            val m = re.find(pageUrl) ?: continue
            val vid = m.groupValues[1].trimEnd('.')
            if (vid.length >= 8) return vid
        }
        return null
    }

    private suspend fun youku(pageUrl: String): String? {
        val vid = youkuVid(pageUrl) ?: return null
        // 1) mmstat 的 etag 作 utid（yt-dlp 同款；响应头读不到时从正文 goldlog.Etag 抠）
        val eg = Http.rawGet(
            "https://log.mmstat.com/eg.js", PlayerConfig.directReqTimeoutMs, 256 * 1024,
            mapOf("User-Agent" to BROWSER_UA, "Referer" to "https://v.youku.com/")
        )
        var cna = eg.headers["etag"]?.trim()?.trim('"').orEmpty()
        if (cna.isBlank()) {
            cna = Regex("Etag\\s*=\\s*\"([^\"]+)\"").find(eg.bytes.decodeToString())
                ?.groupValues?.get(1)?.trim().orEmpty()
        }
        if (cna.isBlank()) return null
        // 2) ups 取流：2026-12-27 实测 ccode=0564（yt-dlp 旧值）回 -6004「客户端无权播放」，
        // ccode=0563 正常出流（《藏海传》01 全长 2725 秒、最高 1280 档、m3u8 分片可拉）。
        // 先 0563、失败再试 0564 兜底；cookie 按 yt-dlp 同款带 __ysuid + cna + xreferrer。
        val ysuid = (nowMs() / 1000).toString() + Bytes.token(3).filter { it.isLetter() }.padEnd(3, 'a').take(3)
        val cookie = "__ysuid=$ysuid; cna=$cna; xreferrer=http://www.youku.com"
        for (ccode in listOf("0563", "0564")) {
            val clientTs = (nowMs() / 1000.0 / 1000.0).toString()
            val params = listOf(
                "vid" to vid, "ccode" to ccode, "client_ip" to "192.168.1.1",
                "utid" to cna, "client_ts" to clientTs
            ).joinToString("&") { (k, v) -> k + "=" + urlEncode(v) }
            val ups = getJson(
                "https://ups.youku.com/ups/get.json?$params", pageUrl,
                mapOf("Cookie" to cookie)
            ) ?: continue
            pickYoukuStream(ups)?.let { return it }
        }
        return null
    }

    /** ups 回包挑流：data.error 有值判失败（-6004 出口被标记等）；stream 里挑宽度最大档的 m3u8_url。 */
    internal fun pickYoukuStream(ups: JsonObject): String? {
        val data = ups.optJSONObject("data") ?: return null
        val err = data.optJSONObject("error")
        if (err != null && err.optString("code").isNotBlank() && err.optString("code") != "0") {
            SniffBlackBox.log("优酷直取 ups error " + err.optString("code"))
            return null
        }
        val streams = data.optJSONArray("stream") ?: return null
        var best: String? = null
        var bestWidth = -1
        for (i in 0 until streams.size) {
            val s = streams.optJSONObject(i) ?: continue
            val url = s.optString("m3u8_url").trim()
            if (!url.startsWith("http")) continue
            val width = s.optInt("width", 0)
            val codec = (s.optString("codec") + s.optString("stream_type")).lowercase()
            val hevc = codec.contains("265") || codec.contains("hevc") || url.contains(".265")
            if (hevc && !DisplayCaps.hevcHw) continue
            // 无硬解设备别拉最高档软解：宽度封顶 1280 计分，超了不加分
            val score = if (DisplayCaps.hevcHw) width else minOf(width, 1280)
            if (score > bestWidth) {
                bestWidth = score
                best = url
            }
        }
        return best
    }
}
