package com.linas.zxys.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/*
 * 0.4.20 多端同步源地址（Lin 定）：借文件快传的同步码房间（sync.win836.ggff.net）。
 * 同步码 = 房间钥匙，手机和电视填同一个码：手机点「同步到其他设备」把点播源地址列表 +
 * 直播订阅地址作为一条文字发进房间；其他设备打开 App 自动拉房间里最新一条合并导入
 *（去重、不覆盖本机已有的）。只传地址，不传凭据：源的 ext（可能带 token）、直播 UA、
 * 粘贴的脚本原文都不进同步包。数据带时间戳和设备名，拉取只认最新一条。
 */
object MultiSync {
    const val BASE = "https://sync.win836.ggff.net"
    private const val MARK = "zxysSync"

    /** 归一化：只留字母数字、转大写；合法 = 12 位。 */
    fun normalize(raw: String): String = raw.uppercase().filter { it.isLetterOrDigit() }

    fun isValid(raw: String): Boolean = normalize(raw).length == 12

    /** 显示格式 ABCD-EFGH-JKMN（与文件快传一致）。 */
    fun format(raw: String): String {
        val n = normalize(raw)
        return if (n.length == 12) "${n.substring(0, 4)}-${n.substring(4, 8)}-${n.substring(8)}" else raw.trim()
    }

    /** 二维码内容：文件快传配对链接，手机扫了进同一房间。 */
    fun pairUrl(code: String): String = "$BASE/#code=${format(code)}"

    private fun codeHeader(code: String) = mapOf("X-Sync-Code" to format(code))

    /** 生成新同步码（服务端生成，格式与文件快传一致）。失败抛 FetchException 带原因。 */
    suspend fun createCode(): String {
        val r = Http.rawPost("$BASE/api/room/create", "{}")
        val o = parseJsonObjectOrNull(r.bytes.decodeToString())
        val code = o?.optString("code").orEmpty()
        if (r.code !in 200..299 || code.isBlank()) {
            throw FetchException(FetchError.Http, o?.optString("msg")?.ifBlank { null } ?: "生成同步码失败（HTTP ${r.code}）")
        }
        return format(code)
    }

    /** 校验同步码可用（房间不存在/码不对时服务端回 ok=false）。 */
    suspend fun checkCode(code: String): Boolean {
        val r = Http.rawPost("$BASE/api/room/check", "{}", codeHeader(code))
        if (r.code !in 200..299) return false
        val o = parseJsonObjectOrNull(r.bytes.decodeToString()) ?: return false
        return o.optBoolean("ok", true)
    }

    /** 组同步包：点播源地址 + 直播订阅地址（只地址，不含凭据）。 */
    fun buildPayload(stores: Stores, device: String): String {
        val vod = stores.loadVodSources()
            .filter { it.api.startsWith("http://") || it.api.startsWith("https://") }
            .map { s ->
                buildJsonObject {
                    put("name", s.name); put("api", s.api); put("kind", s.kind)
                    if (s.jarUrl.isNotBlank()) put("jarUrl", s.jarUrl)
                    put("searchable", s.searchable)
                    if (s.cmsType >= 0) put("type", s.cmsType)
                }
            }
        val live = stores.loadLiveSubs()
            .filter { it.url.startsWith("http://") || it.url.startsWith("https://") }
            .map { buildJsonObject { put("name", it.name); put("url", it.url) } }
        return buildJsonObject {
            put(MARK, 1)
            put("ts", nowMs())
            put("device", device)
            put("vod", JsonArray(vod))
            put("live", JsonArray(live))
        }.toString()
    }

    data class PushResult(val vod: Int, val live: Int)

    /** 把本机源地址发到房间。 */
    suspend fun push(stores: Stores, code: String, device: String): PushResult {
        val payload = buildPayload(stores, device)
        val body = buildJsonObject { put("text", payload) }.toString()
        val r = Http.rawPost("$BASE/api/text", body, codeHeader(code))
        val o = parseJsonObjectOrNull(r.bytes.decodeToString())
        if (r.code !in 200..299 || o?.optBoolean("ok", true) == false) {
            throw FetchException(FetchError.Http, o?.optString("msg")?.ifBlank { null } ?: "同步失败（HTTP ${r.code}）")
        }
        val p = parseJsonObjectOrNull(payload)
        return PushResult(p?.optJSONArray("vod")?.size ?: 0, p?.optJSONArray("live")?.size ?: 0)
    }

    data class PullResult(val addedVod: Int, val addedLive: Int, val device: String, val ts: Long, val found: Boolean)

    /**
     * 拉房间里最新一条同步包并合并导入（去重、不覆盖本机已有）。
     * 房间里没有同步包时 found=false。合并走 addVodSources / 直播按 url 去重，与手动导入同规则。
     */
    suspend fun pull(stores: Stores, code: String): PullResult {
        val r = Http.rawGet("$BASE/api/list?since=0", headers = codeHeader(code))
        if (r.code !in 200..299) throw FetchException(FetchError.Http, "拉取失败（HTTP ${r.code}）")
        val root = parseJsonObjectOrNull(r.bytes.decodeToString())
            ?: throw FetchException(FetchError.Parse, "同步服务回了看不懂的内容")
        val items = root.optJSONArray("items") ?: root.optJSONArray("list") ?: JsonArray(emptyList())
        var best: JsonObject? = null
        var bestTs = -1L
        for (i in 0 until items.size) {
            val item = items.optJSONObject(i) ?: continue
            if (item.optString("kind") != "text") continue
            val p = parseJsonObjectOrNull(item.optString("text")) ?: continue
            if (p.optInt(MARK, 0) != 1) continue
            val ts = p.optLong("ts", 0L)
            if (ts > bestTs) { bestTs = ts; best = p }
        }
        val p = best ?: return PullResult(0, 0, "", 0L, found = false)
        val vod = (p.optJSONArray("vod") ?: JsonArray(emptyList())).mapJson { o ->
            VodSource(
                id = randomId(),
                name = o.optString("name"),
                api = o.optString("api"),
                kind = o.optString("kind", "api"),
                jarUrl = o.optString("jarUrl", ""),
                searchable = o.optBoolean("searchable", true),
                cmsType = o.optInt("type", -1)
            )
        }.filter { it.name.isNotBlank() && it.api.startsWith("http") }
        val (addedVod, _, _) = stores.addVodSources(vod)
        var addedLive = 0
        val liveIn = (p.optJSONArray("live") ?: JsonArray(emptyList())).mapJson { o ->
            LiveSubscription(randomId(), o.optString("name"), o.optString("url"))
        }.filter { it.url.startsWith("http") }
        if (liveIn.isNotEmpty()) {
            stores.transaction {
                val cur = stores.loadLiveSubs().toMutableList()
                val seen = cur.map { it.url.lowercase() }.toMutableSet()
                for (s in liveIn) {
                    if (seen.add(s.url.lowercase())) {
                        cur.add(s.copy(name = s.name.ifBlank { "同步订阅" }))
                        addedLive++
                    }
                }
                if (addedLive > 0) stores.saveLiveSubs(cur)
            }
        }
        return PullResult(addedVod, addedLive, p.optString("device"), bestTs, found = true)
    }
}
