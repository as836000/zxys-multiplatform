package com.linas.zxys.data

import com.linas.zxys.net.Md5
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

/**
 * B站设备端直连（2026-12-24 Lin 定、12-27 下批落地）：学 OK 导入爬虫的路子——
 * 请求在用户设备上走家里网络（机房出口搜 B站会被风控回空），cookie 预热（buvid3/4）
 * + WBI 签名，搜索与取流都不经采集站、不走 789 解析。
 *
 * 取流先单文件 mp4 路（fnval=1，durl 直链，H.264，四端引擎都能播、盒子不撞 AV1/HEVC）；
 * 未登录清晰度上限低一点，够看。搜索只收长视频（≥10 分钟）/多P专辑，过滤解说片段与擦边。
 */
object BiliDirect {

    /** 合成源：不进源列表浏览，只在聚合搜索里出现，结果点开走 [detail]。 */
    val SOURCE = VodSource(id = "bilibili-direct", name = "B站", api = "bilibili://direct", kind = "bili")

    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    private const val REFERER = "https://www.bilibili.com/"

    fun headers(): Map<String, String> = mapOf("User-Agent" to UA, "Referer" to REFERER)

    // cookie 与 WBI 密钥缓存（6 小时），预热失败也照常试（家里 IP 多数不拦）。
    private var cookie: String = ""
    private var mixinKey: String = ""
    private var warmedAt: Long = 0L

    private val MIXIN_TABLE = intArrayOf(
        46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35, 27, 43, 5, 49, 33, 9, 42, 19,
        29, 28, 14, 39, 12, 38, 41, 13, 37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0, 1, 60, 51, 30, 4,
        22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 34, 44, 52
    )

    internal fun mixinKeyOf(imgKey: String, subKey: String): String {
        val raw = imgKey + subKey
        if (raw.length < 64) return ""
        return MIXIN_TABLE.joinToString("") { raw[it].toString() }.take(32)
    }

    /** WBI 签名：参数加 wts、按键排序拼串，md5(拼串 + mixinKey) 作 w_rid。 */
    internal fun signParams(params: Map<String, String>, mixin: String, wts: Long): String {
        val all = (params + ("wts" to wts.toString())).entries.sortedBy { it.key }
        val query = all.joinToString("&") { (k, v) -> k + "=" + urlEncode(v) }
        return query + "&w_rid=" + Md5.hex(query + mixin)
    }

    private suspend fun getJson(url: String): JsonObject? {
        val headers = headers().toMutableMap()
        if (cookie.isNotBlank()) headers["Cookie"] = cookie
        val r = Http.rawGet(url, PlayerConfig.directReqTimeoutMs, 4 * 1024 * 1024, headers)
        if (r.code !in 200..299) return null
        return parseJsonOrNull(r.bytes.decodeToString().trim()) as? JsonObject
    }

    /** 预热：spi 拿 buvid3/4 作 cookie，nav 拿 WBI img/sub key。失败不抛，签名缺了就裸请求。 */
    private suspend fun warmup() {
        if (mixinKey.isNotBlank() && nowMs() - warmedAt < 6 * 3600_000L) return
        try {
            val spi = getJson("https://api.bilibili.com/x/frontend/finger/spi")?.optJSONObject("data")
            val b3 = spi?.optString("b_3").orEmpty()
            val b4 = spi?.optString("b_4").orEmpty()
            if (b3.isNotBlank()) cookie = "buvid3=$b3" + if (b4.isNotBlank()) "; buvid4=$b4" else ""
            val wbi = getJson("https://api.bilibili.com/x/web-interface/nav")
                ?.optJSONObject("data")?.optJSONObject("wbi_img")
            val img = wbi?.optString("img_url").orEmpty().substringAfterLast('/').substringBefore('.')
            val sub = wbi?.optString("sub_url").orEmpty().substringAfterLast('/').substringBefore('.')
            mixinKey = mixinKeyOf(img, sub)
            warmedAt = nowMs()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private suspend fun signedGet(base: String, params: Map<String, String>): JsonObject? {
        warmup()
        val url = if (mixinKey.isNotBlank()) {
            base + "?" + signParams(params, mixinKey, nowMs() / 1000)
        } else {
            base + "?" + params.entries.joinToString("&") { (k, v) -> k + "=" + urlEncode(v) }
        }
        return getJson(url)
    }

    // ---------- 搜索（只收长视频/专辑，过滤解说片段与擦边）----------

    private val DROP_TITLE = Regex(
        "解说|盘点|混剪|预告|花絮|片段|速看|一口气|reaction|吐槽|测评|开箱|舞蹈|宅舞|翻跳|cos|福利|擦边|丝袜|黑丝|白丝|泳装|比基尼|内衣|写真|性感|诱惑|成人|伦理|三级",
        RegexOption.IGNORE_CASE
    )

    /** 时长串（"915:1" 分:秒 或 "1:02:03"）→ 秒。 */
    internal fun durationSec(text: String): Long {
        val parts = text.trim().split(":").mapNotNull { it.trim().toLongOrNull() }
        return when (parts.size) {
            2 -> parts[0] * 60 + parts[1]
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            else -> 0L
        }
    }

    internal fun keepSearchHit(title: String, duration: String): Boolean {
        if (DROP_TITLE.containsMatchIn(title)) return false
        return durationSec(duration) >= 600
    }

    suspend fun search(wd: String): List<VodItem> = try {
        withTimeoutOrNull(PlayerConfig.searchTimeoutMs) {
            val root = signedGet(
                "https://api.bilibili.com/x/web-interface/wbi/search/type",
                mapOf("search_type" to "video", "keyword" to wd, "page" to "1")
            ) ?: return@withTimeoutOrNull emptyList()
            if (root.optInt("code", -1) != 0) return@withTimeoutOrNull emptyList()
            val result = root.optJSONObject("data")?.optJSONArray("result") ?: return@withTimeoutOrNull emptyList()
            val out = mutableListOf<VodItem>()
            for (i in 0 until result.size) {
                val v = result.optJSONObject(i) ?: continue
                val bvid = v.optString("bvid").trim()
                val title = v.optString("title").replace(Regex("<[^>]+>"), "").trim()
                if (bvid.isBlank() || title.isBlank()) continue
                if (!keepSearchHit(title, v.optString("duration"))) continue
                var pic = v.optString("pic").trim()
                if (pic.startsWith("//")) pic = "https:$pic"
                out += VodItem(
                    id = bvid, name = title, pic = pic,
                    remarks = v.optString("duration"), sourceName = "B站",
                    typeName = v.optString("typename"), sourceId = SOURCE.id
                )
                if (out.size >= 20) break
            }
            out
        } ?: emptyList()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    // ---------- 详情：分P即集数，集链接是 B站页面（取流走 PlatformDirect）----------
    // view 必须 WBI 签名：未签名 /x/web-interface/view 现在回 412 风控页（2026-12-27 实测），wbi/view 正常。

    suspend fun detail(bvid: String): Result<VodDetail> = try {
        val root = signedGet("https://api.bilibili.com/x/web-interface/wbi/view", mapOf("bvid" to bvid))
        val data = root?.optJSONObject("data")
        if (root == null || root.optInt("code", -1) != 0 || data == null) {
            Result.failure(FetchException(FetchError.Parse, "B站详情没拿到"))
        } else {
            val pages = data.optJSONArray("pages")
            val eps = mutableListOf<Episode>()
            if (pages != null) {
                for (i in 0 until pages.size) {
                    val p = pages.optJSONObject(i) ?: continue
                    val page = p.optInt("page", i + 1)
                    val part = p.optString("part").trim()
                    eps += Episode(
                        if (pages.size <= 1) "正片" else part.ifBlank { "第${page}集" },
                        "https://www.bilibili.com/video/$bvid?p=$page"
                    )
                }
            }
            if (eps.isEmpty()) eps += Episode("正片", "https://www.bilibili.com/video/$bvid")
            Result.success(
                VodDetail(
                    id = bvid,
                    name = data.optString("title"),
                    pic = data.optString("pic"),
                    content = data.optString("desc").take(300),
                    lines = listOf(PlayLine("B站", eps))
                )
            )
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    // ---------- 取流：单文件 mp4（fnval=1，H.264）----------

    internal fun bvidOf(pageUrl: String): String? =
        Regex("(BV[0-9A-Za-z]{10})").find(pageUrl)?.groupValues?.get(1)

    internal fun pageOf(pageUrl: String): Int =
        Regex("[?&]p=(\\d+)").find(pageUrl)?.groupValues?.get(1)?.toIntOrNull()?.coerceAtLeast(1) ?: 1

    /** playurl 回包挑流：durl 第一条直链（单文件 mp4）。 */
    internal fun pickStream(root: JsonObject): String? {
        if (root.optInt("code", -1) != 0) return null
        val durl = root.optJSONObject("data")?.optJSONArray("durl") ?: return null
        for (i in 0 until durl.size) {
            val url = durl.optJSONObject(i)?.optString("url").orEmpty().trim()
            if (url.startsWith("http")) return url
        }
        return null
    }

    suspend fun resolve(pageUrl: String): String? {
        val bvid = bvidOf(pageUrl) ?: return null
        // 先 view 拿对应分P的 cid（多P专辑每集 cid 不同）
        val view = signedGet("https://api.bilibili.com/x/web-interface/wbi/view", mapOf("bvid" to bvid))
            ?.optJSONObject("data") ?: return null
        val page = pageOf(pageUrl)
        var cid = view.optLong("cid", 0L)
        val pages = view.optJSONArray("pages")
        if (pages != null) {
            for (i in 0 until pages.size) {
                val p = pages.optJSONObject(i) ?: continue
                if (p.optInt("page", i + 1) == page) {
                    cid = p.optLong("cid", cid)
                    break
                }
            }
        }
        if (cid <= 0L) return null
        val play = signedGet(
            "https://api.bilibili.com/x/player/wbi/playurl",
            mapOf(
                "bvid" to bvid, "cid" to cid.toString(), "qn" to "80",
                "fnval" to "1", "fnver" to "0", "fourk" to "1"
            )
        ) ?: return null
        return pickStream(play)
    }
}
