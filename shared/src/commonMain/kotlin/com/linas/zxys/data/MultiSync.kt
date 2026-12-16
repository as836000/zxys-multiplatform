package com.linas.zxys.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/*
 * 0.4.20 多端同步源地址（Lin 定局域网直连，不依附任何外部服务）：
 * 电视端「接收同步」在本机开 HTTP 服务（platform.LanSync，端口 9960 起），
 * 二维码内容 zxys://sync?h=电视IP&p=端口&t=一次性令牌，手机系统相机扫了打开本 App，
 * App 把本机点播源地址列表 + 直播订阅地址直接 POST 给电视，电视合并去重导入。
 * 也可手机端「同步到电视」手动填电视地址。只传地址，不传凭据：源的 ext
 *（可能带 token）、直播 UA、粘贴的脚本原文都不进同步包。令牌一次性、10 分钟过期。
 */
object MultiSync {
    private const val MARK = "zxysSync"

    /** 组同步包：点播源地址 + 直播订阅地址（只地址，不含凭据）。senderId = 本机设备标识，电视靠它免确认。 */
    fun buildPayload(stores: Stores, device: String, senderId: String = ""): String {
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
            if (senderId.isNotBlank()) put("senderId", senderId)
            put("vod", JsonArray(vod))
            put("live", JsonArray(live))
        }.toString()
    }

    /** 只看同步包是谁发的（电视决定要不要弹窗确认用）：senderId to 设备名；包不对返 null。 */
    fun peekSender(payload: String): Pair<String, String>? {
        val p = parseJsonObjectOrNull(payload) ?: return null
        if (p.optInt(MARK, 0) != 1) return null
        return p.optString("senderId") to p.optString("device")
    }

    data class ApplyResult(val addedVod: Int, val addedLive: Int, val totalVod: Int, val totalLive: Int, val device: String)

    /** 电视端收到同步包后合并导入（去重、不覆盖本机已有，与手动导入同规则）。包不对抛 FetchException。 */
    fun applyPayload(stores: Stores, payload: String): ApplyResult {
        val p = parseJsonObjectOrNull(payload)
        if (p == null || p.optInt(MARK, 0) != 1) {
            throw FetchException(FetchError.Parse, "收到的不是同步包")
        }
        val vodIn = (p.optJSONArray("vod") ?: JsonArray(emptyList())).mapJson { o ->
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
        val (addedVod, _, _) = stores.addVodSources(vodIn)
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
        return ApplyResult(addedVod, addedLive, vodIn.size, liveIn.size, p.optString("device"))
    }

    /** 电视接收地址：局域网 IP + 端口 + 一次性令牌。 */
    data class Target(val host: String, val port: Int, val token: String) {
        val httpUrl: String get() = "http://$host:$port/sync/$token"
    }

    /**
     * 解析手机端填/扫到的电视地址，认四种写法：
     * zxys://sync?h=IP&p=端口&t=令牌（扫电视二维码）、http://IP:端口/sync/令牌、
     * IP:端口/令牌、IP:端口 令牌。认不出返 null。
     */
    fun parseTarget(raw: String): Target? {
        val s = raw.trim()
        if (s.isBlank()) return null
        if (s.startsWith("zxys://sync")) {
            val q = s.substringAfter('?', "").split('&')
                .associate { it.substringBefore('=') to it.substringAfter('=', "") }
            val h = q["h"].orEmpty()
            val p = q["p"]?.toIntOrNull() ?: return null
            val t = q["t"].orEmpty()
            return if (isIpv4(h) && p in 1..65535 && t.isNotBlank()) Target(h, p, t) else null
        }
        val body = s.removePrefix("http://").removePrefix("https://")
        // IP:端口/sync/令牌 或 IP:端口/令牌 或 IP:端口 令牌
        val m = Regex("""^(\d{1,3}(?:\.\d{1,3}){3}):(\d{1,5})(?:/sync)?[/\s]+([A-Za-z0-9_-]+)/?$""").find(body)
            ?: return null
        val (h, p, t) = m.destructured
        val port = p.toIntOrNull() ?: return null
        return if (isIpv4(h) && port in 1..65535) Target(h, port, t) else null
    }

    private fun isIpv4(h: String): Boolean {
        val parts = h.split('.')
        return parts.size == 4 && parts.all { (it.toIntOrNull() ?: -1) in 0..255 }
    }

    data class SendResult(val sentVod: Int, val sentLive: Int, val addedVod: Int, val addedLive: Int)

    /** 手机端把本机源地址直连 POST 给电视（扫码令牌路）。电视回 JSON {ok, addedVod, addedLive}。 */
    suspend fun sendTo(stores: Stores, target: Target, device: String): SendResult =
        postPayload(stores, target.httpUrl, device, timeoutMs = 15_000)

    /**
     * 自动发现路：点列表里一台电视直接推（无令牌）。电视第一次收到会弹窗确认，
     * 手机这边等确认最长 65 秒；确认过这台手机后电视免确认，一键就到。
     */
    suspend fun sendToDiscovered(stores: Stores, host: String, port: Int, device: String): SendResult =
        postPayload(stores, "http://$host:$port/sync-push", device, timeoutMs = 65_000)

    private suspend fun postPayload(stores: Stores, url: String, device: String, timeoutMs: Long): SendResult {
        val payload = buildPayload(stores, device, stores.syncDeviceId())
        val r = Http.rawPost(url, payload, timeoutMs = timeoutMs)
        val o = parseJsonObjectOrNull(r.bytes.decodeToString())
        if (r.code !in 200..299 || o?.optBoolean("ok", false) != true) {
            throw FetchException(
                FetchError.Http,
                o?.optString("msg")?.ifBlank { null }
                    ?: if (r.code == 403) "令牌不对或已过期，电视上重新点「接收同步」再扫"
                    else "电视没收下（HTTP ${r.code}），确认同一个 WiFi、电视上 ZXYS 开着"
            )
        }
        val p = parseJsonObjectOrNull(payload)
        return SendResult(
            p?.optJSONArray("vod")?.size ?: 0,
            p?.optJSONArray("live")?.size ?: 0,
            o.optInt("addedVod", 0),
            o.optInt("addedLive", 0)
        )
    }
}
