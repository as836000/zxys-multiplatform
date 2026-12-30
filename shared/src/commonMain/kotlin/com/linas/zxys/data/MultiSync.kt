package com.linas.zxys.data

import com.linas.zxys.music.LxSource
import com.linas.zxys.music.MfPlugin
import com.linas.zxys.music.MusicStore
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/*
 * 0.4.20 多端同步源地址（Lin 定局域网直连，不依附任何外部服务；实测后定别二维码了、直接配对码）：
 * 接收端「接收同步」在本机开 HTTP 服务（platform.LanSync，端口 9960 起）大字显示 6 位配对码，
 * 手机「同步到电视」输码广播查询匹配的接收端，找到把本机点播源地址列表 + 直播订阅地址
 * 直接 POST 过去，接收端合并去重导入。手动填 IP:端口/令牌保留作兜底（令牌一次性、10 分钟过期）。
 * 点播/直播只传地址，不传凭据：源的 ext（可能带 token）、直播 UA 不进同步包。
 * 音乐音源随包带脚本原文（music 可选段，协议版本不升：旧端自动忽略、旧包没这段接收端不清已有音源）；
 * MF 的 userVariables 可能含 cookie/令牌，不带。含脚本的包接收端必弹窗确认（见 AppModel），
 * 因为 /sync-push 不验配对码、senderId 可伪造，记住的设备也不能免确认装脚本。
 */
object MultiSync {
    private const val MARK = "zxysSync"

    /** 同步包上限（带音乐脚本后 2MB 不够）：发送端超限先拦、接收端 LanSyncServer 同值拒收。 */
    const val MAX_PAYLOAD_BYTES = 16 * 1024 * 1024

    /** 组同步包：点播源地址 + 直播订阅地址 + 音乐音源脚本（不含凭据/插件变量）。senderId = 本机设备标识，电视靠它免确认（带脚本除外）。 */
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
        // 音乐：meta + 脚本原文。MF meta 剔掉 userVariables（可能含 cookie/令牌）；
        // 本机没音源就不带 music 段，接收端按旧包处理、不弹窗、不清已有音源。
        val musicStore = MusicStore(stores)
        val lx = musicStore.lxExport().map { (meta, script) ->
            buildJsonObject { put("meta", meta.toJson()); put("script", script) }
        }
        val mf = musicStore.mfExport().map { (meta, script) ->
            buildJsonObject { put("meta", JsonObject(meta.toJson() - "userVariables")); put("script", script) }
        }
        return buildJsonObject {
            put(MARK, 1)
            put("ts", nowMs())
            put("device", device)
            if (senderId.isNotBlank()) put("senderId", senderId)
            put("vod", JsonArray(vod))
            put("live", JsonArray(live))
            if (lx.isNotEmpty() || mf.isNotEmpty()) {
                put("music", buildJsonObject {
                    put("lx", JsonArray(lx))
                    put("mf", JsonArray(mf))
                })
            }
        }.toString()
    }

    /** 同步包速览（电视决定要不要弹窗确认用）：谁发的 + 含几个能装的音乐脚本。包不对返 null。 */
    data class Peek(val senderId: String, val device: String, val lxCount: Int, val mfCount: Int) {
        val hasMusic: Boolean get() = lxCount + mfCount > 0
    }

    fun peek(payload: String): Peek? {
        val p = parseJsonObjectOrNull(payload) ?: return null
        if (p.optInt(MARK, 0) != 1) return null
        val (lx, mf) = parseMusic(p)
        return Peek(p.optString("senderId"), p.optString("device"), lx.size, mf.size)
    }

    /** 只看同步包是谁发的：senderId to 设备名；包不对返 null。 */
    fun peekSender(payload: String): Pair<String, String>? = peek(payload)?.let { it.senderId to it.device }

    /**
     * 解析 music 段里真正能装的条目（peek 计数与 apply 导入共用一份过滤，确认文案的个数与实际装的一致）：
     * meta 解析不出、脚本为空的跳过；MF id 要拼文件名，带路径分隔符/.. 的拒收；
     * MF userVariables 即使包里带了也在这里清掉，绝不落盘。没 music 段（旧包）返两空表。
     */
    private fun parseMusic(p: JsonObject): Pair<List<Pair<LxSource, String>>, List<Pair<MfPlugin, String>>> {
        val music = p.optJSONObject("music") ?: return emptyList<Pair<LxSource, String>>() to emptyList()
        val lx = (music.optJSONArray("lx") ?: JsonArray(emptyList())).mapJson { o ->
            val meta = o.optJSONObject("meta")?.let { LxSource.fromJson(it) } ?: return@mapJson null
            val script = o.optString("script")
            if (script.isBlank()) null else meta to script
        }.filterNotNull()
        val mf = (music.optJSONArray("mf") ?: JsonArray(emptyList())).mapJson { o ->
            val meta = o.optJSONObject("meta")?.let { MfPlugin.fromJson(it) } ?: return@mapJson null
            val script = o.optString("script")
            if (script.isBlank() || !isSafeMfId(meta.id)) null
            else meta.copy(userVariables = emptyMap()) to script
        }.filterNotNull()
        return lx to mf
    }

    /** MF id 拼进 music_mf_<id>.js：normalizedId 保留中文，只拦路径穿越与控制字符。 */
    private fun isSafeMfId(id: String): Boolean =
        id.isNotBlank() && id.length <= 120 && !id.contains("..") &&
            id.none { it == '/' || it == '\\' || it.code < 0x20 }

    data class ApplyResult(
        val addedVod: Int, val addedLive: Int, val totalVod: Int, val totalLive: Int, val device: String,
        val addedLx: Int = 0, val addedMf: Int = 0, val totalLx: Int = 0, val totalMf: Int = 0
    )

    /** 接收端收到同步包后合并导入（去重、不覆盖本机已有，与手动导入同规则）。包不对抛 FetchException。 */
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
        // 音乐：LX 按脚本内容哈希去重、MF 按 id 覆盖（MusicStore 同步口）。
        // 旧包没 music 段时两表为空、什么都不动，已有音源原样保留。
        val (lxIn, mfIn) = parseMusic(p)
        var addedLx = 0
        var addedMf = 0
        if (lxIn.isNotEmpty() || mfIn.isNotEmpty()) {
            val musicStore = MusicStore(stores)
            for ((meta, script) in lxIn) if (musicStore.lxImportSync(meta, script)) addedLx++
            for ((meta, script) in mfIn) if (musicStore.mfImportSync(meta, script)) addedMf++
        }
        return ApplyResult(
            addedVod, addedLive, vodIn.size, liveIn.size, p.optString("device"),
            addedLx, addedMf, lxIn.size, mfIn.size
        )
    }

    /** 接收端地址：局域网 IP + 端口 + 一次性令牌（手动填兜底）。 */
    data class Target(val host: String, val port: Int, val token: String) {
        val httpUrl: String get() = "http://$host:$port/sync/$token"
    }

    /**
     * 解析手机端手动填的接收端地址，认四种写法：
     * zxys://sync?h=IP&p=端口&t=令牌（旧深链兼容）、http://IP:端口/sync/令牌、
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

    data class SendResult(
        val sentVod: Int, val sentLive: Int, val addedVod: Int, val addedLive: Int,
        val sentLx: Int = 0, val sentMf: Int = 0, val addedLx: Int = 0, val addedMf: Int = 0
    )

    /**
     * 手机端把本机源直连 POST 给接收端（手动填地址令牌路）。接收端回 JSON {ok, addedVod, addedLive, addedLx, addedMf}。
     * 超时给 65 秒：包里带音乐脚本时接收端要弹窗确认，得等人在电视上点。
     */
    suspend fun sendTo(stores: Stores, target: Target, device: String): SendResult =
        postPayload(stores, target.httpUrl, device, timeoutMs = 65_000)

    /**
     * 配对码路：输码找到接收端直接推（无令牌）。接收端第一次收到会弹窗确认，
     * 手机这边等确认最长 65 秒；确认过这台手机后免确认，一键就到（包里带音乐脚本时每次都要确认）。
     */
    suspend fun sendToDiscovered(stores: Stores, host: String, port: Int, device: String): SendResult =
        postPayload(stores, "http://$host:$port/sync-push", device, timeoutMs = 65_000)

    private suspend fun postPayload(stores: Stores, url: String, device: String, timeoutMs: Long): SendResult {
        val payload = buildPayload(stores, device, stores.syncDeviceId())
        // 超限发送前拦下说清，别发过去被接收端拒、更别静默丢掉音乐段。
        val bytes = payload.encodeToByteArray().size
        if (bytes > MAX_PAYLOAD_BYTES) {
            throw FetchException(
                FetchError.Unsupported,
                "同步包太大了（约 ${bytes / 1024 / 1024}MB，上限 16MB），多半是音乐音源脚本太多/太大，先删掉不用的再同步"
            )
        }
        val r = Http.rawPost(url, payload, timeoutMs = timeoutMs)
        val o = parseJsonObjectOrNull(r.bytes.decodeToString())
        if (r.code !in 200..299 || o?.optBoolean("ok", false) != true) {
            throw FetchException(
                FetchError.Http,
                o?.optString("msg")?.ifBlank { null }
                    ?: if (r.code == 403) "令牌不对或已过期，接收端重新点「接收同步」"
                    else "接收端没收下（HTTP ${r.code}），确认同一个 WiFi、接收页开着"
            )
        }
        val p = parseJsonObjectOrNull(payload)
        val peek = peek(payload)
        return SendResult(
            p?.optJSONArray("vod")?.size ?: 0,
            p?.optJSONArray("live")?.size ?: 0,
            o.optInt("addedVod", 0),
            o.optInt("addedLive", 0),
            peek?.lxCount ?: 0,
            peek?.mfCount ?: 0,
            o.optInt("addedLx", 0),
            o.optInt("addedMf", 0)
        )
    }
}
