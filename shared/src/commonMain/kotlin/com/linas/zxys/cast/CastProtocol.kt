package com.linas.zxys.cast

import com.linas.zxys.data.Episode
import com.linas.zxys.data.PlayLine
import com.linas.zxys.data.VodDetail
import com.linas.zxys.data.VodItem
import com.linas.zxys.data.VodSource
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * 4期：ZXYS Cast 协议（WebSocket 文本帧，一帧一条 JSON，"type" 区分）。
 *
 * 电视 = 接收端：mDNS `_zxys._tcp`，端口 [CAST_PORT]。路径：
 *   GET /zxys/info   → [TvInfo]（扫局域网 / 手输 IP 时先认一下）
 *   GET /zxys/ws     → WebSocket
 *   GET /relay/<令牌>/<端口>/<路径>  → 转发到电视本机 127.0.0.1:<端口>（jar 本地代理地址借给手机/电脑播）
 *
 * 流程：发送端连上先发 [Hello]（带上次拿到的 token）→ token 对：[Welcome]；
 * 否则电视回 [Pairing]（发送端屏幕显示同一个 4 位码）、电视上弹确认框 → 允许：[Welcome]（新 token），拒绝：[Denied]。
 * 之后：[CastMsg.Cast] 推片源、[Control] 遥控、[EngineReq] 借电视跑 jar/py；电视每秒回 [Status]。
 */
const val CAST_PORT = 9958
const val CAST_SERVICE = "_zxys._tcp"
const val CAST_PROTO = 1

val CastJson = Json {
    classDiscriminator = "type"
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

@Serializable
data class TvInfo(
    val app: String = "zxys",
    val id: String,
    val name: String,
    val ver: String = "",
    val proto: Int = CAST_PROTO,
    val port: Int = CAST_PORT,
    /** 电视能跑 jar/py（安卓）。 */
    val engine: Boolean = false,
)

@Serializable
data class CastSource(
    val id: String,
    val name: String,
    val api: String,
    val kind: String = "api",
    val jarUrl: String = "",
    val ext: String = "",
) {
    fun toVodSource() = VodSource(id = id, name = name, api = api, kind = kind, jarUrl = jarUrl, ext = ext)

    companion object {
        fun of(s: VodSource) = CastSource(s.id, s.name, s.api, s.kind, s.jarUrl, s.ext)
    }
}

@Serializable
data class CastEp(val name: String, val url: String)

@Serializable
data class CastLine(val name: String, val episodes: List<CastEp>)

fun List<Episode>.toCast() = map { CastEp(it.name, it.url) }
fun List<CastEp>.toEpisodes() = map { Episode(it.name, it.url) }
fun PlayLine.toCast() = CastLine(name, episodes.toCast())
fun CastLine.toPlayLine() = PlayLine(name, episodes.toEpisodes())

/** 推给电视的片源。电视有同一个源（按 api 认）就用自己的源定义重新解析；没有就用这里带过去的源定义 + 已解析的直链。 */
@Serializable
data class CastMedia(
    val title: String,
    val pic: String = "",
    val source: CastSource? = null,
    val vodId: String = "",
    val lines: List<CastLine> = emptyList(),
    val lineIndex: Int = 0,
    /** 当前线路的集（发送端已解析成直链的保留直链）。 */
    val episodes: List<CastEp> = emptyList(),
    val index: Int = 0,
    val positionMs: Long = 0,
    val headers: Map<String, String> = emptyMap(),
    val adFilter: Boolean = true,
    /** 直播：episodes 只有一条（台名 + 地址）。 */
    val live: Boolean = false,
)

@Serializable
sealed class CastMsg {
    @Serializable @SerialName("hello")
    data class Hello(
        val clientId: String,
        val clientName: String,
        val token: String = "",
        val code: String = "",
        val ver: String = "",
        val proto: Int = CAST_PROTO,
    ) : CastMsg()

    @Serializable @SerialName("pairing")
    data class Pairing(val code: String) : CastMsg()

    @Serializable @SerialName("welcome")
    data class Welcome(val tv: TvInfo, val token: String) : CastMsg()

    @Serializable @SerialName("denied")
    data class Denied(val reason: String) : CastMsg()

    @Serializable @SerialName("cast")
    data class Cast(val media: CastMedia) : CastMsg()

    /**
     * 遥控：play / pause / toggle / seek(value=毫秒) / seekBy(value=±毫秒) / episode(value=下标) / next / prev /
     * volume(f=0..1) / volumeBy(f=±) / stop。
     */
    @Serializable @SerialName("control")
    data class Control(val action: String, val value: Long = 0, val f: Float = 0f) : CastMsg()

    @Serializable @SerialName("status")
    data class Status(
        /** idle / loading / playing / paused / ended / error */
        val state: String = "idle",
        val title: String = "",
        val epName: String = "",
        val index: Int = 0,
        val count: Int = 0,
        val positionMs: Long = 0,
        val durationMs: Long = 0,
        val volume: Float = -1f,
        val live: Boolean = false,
        /** 集名（只在集列表变了时带，省流量）。 */
        val episodes: List<String>? = null,
        val hint: String = "",
        val pic: String = "",
    ) : CastMsg()

    /** 借电视跑爬虫：op = home / browse / search / detail / play。 */
    @Serializable @SerialName("engine")
    data class EngineReq(
        val id: String,
        val op: String,
        val source: CastSource,
        val a1: String = "",
        val a2: String = "",
        val page: Int = 1,
    ) : CastMsg()

    @Serializable @SerialName("engineResult")
    data class EngineRes(val id: String, val ok: Boolean, val error: String = "", val code: String = "", val payload: JsonElement? = null) : CastMsg()

    @Serializable @SerialName("ping")
    data class Ping(val t: Long = 0) : CastMsg()

    @Serializable @SerialName("pong")
    data class Pong(val t: Long = 0) : CastMsg()

    @Serializable @SerialName("bye")
    data class Bye(val reason: String = "") : CastMsg()

    fun encode(): String = CastJson.encodeToString(serializer(), this)

    companion object {
        fun decode(text: String): CastMsg? = try { CastJson.decodeFromString(serializer(), text) } catch (_: Throwable) { null }
    }
}

/* ---------- 引擎结果的载荷 ---------- */

@Serializable
data class ItemDto(
    val id: String, val name: String, val pic: String = "", val remarks: String = "", val year: String = "",
    val sourceName: String = "", val typeName: String = "", val sourceId: String = "",
) {
    fun toItem() = VodItem(id, name, pic, remarks, year, sourceName, typeName, sourceId)

    companion object {
        fun of(i: VodItem) = ItemDto(i.id, i.name, i.pic, i.remarks, i.year, i.sourceName, i.typeName, i.sourceId)
    }
}

@Serializable
data class HomeDto(val types: List<List<String>>)

@Serializable
data class BrowseDto(val items: List<ItemDto>, val pages: Int = 1)

@Serializable
data class DetailDto(
    val id: String, val name: String, val pic: String = "", val year: String = "", val area: String = "",
    val actor: String = "", val director: String = "", val content: String = "", val lines: List<CastLine> = emptyList(),
) {
    fun toDetail() = VodDetail(id, name, pic, year, area, actor, director, content, lines.map { it.toPlayLine() })

    companion object {
        fun of(d: VodDetail) = DetailDto(d.id, d.name, d.pic, d.year, d.area, d.actor, d.director, d.content, d.lines.map { it.toCast() })
    }
}

@Serializable
data class PlayDto(val url: String, val headers: Map<String, String> = emptyMap())

/**
 * 电视 jar 引擎回的本地代理地址（http://127.0.0.1:99xx/...）改成经电视 9958 端口转发的地址，手机/电脑才能直接播。
 * [relayBase] 形如 http://192.168.1.20:9958/relay/<令牌>
 */
object CastRelay {
    private val LOCAL = Regex("""^https?://(127\.0\.0\.1|localhost|0\.0\.0\.0)(:(\d+))?(/.*)?$""", RegexOption.IGNORE_CASE)

    fun rewrite(url: String, relayBase: String): String {
        val m = LOCAL.find(url.trim()) ?: return url
        val port = m.groupValues[3].ifBlank { "80" }
        val path = m.groupValues[4].ifBlank { "/" }
        return relayBase.trimEnd('/') + "/" + port + path
    }

    /** 服务端解析 /relay/<令牌>/<端口>/<路径> → (令牌, 端口, 路径)；不合法返回 null。 */
    fun parse(path: String): Triple<String, Int, String>? {
        if (!path.startsWith("/relay/")) return null
        val rest = path.removePrefix("/relay/")
        val token = rest.substringBefore('/')
        val after = rest.substringAfter('/', "")
        val port = after.substringBefore('/').toIntOrNull() ?: return null
        if (port !in 1024..65535 || port == CAST_PORT || token.isBlank()) return null
        val p = "/" + after.substringAfter('/', "")
        return Triple(token, port, p)
    }
}
