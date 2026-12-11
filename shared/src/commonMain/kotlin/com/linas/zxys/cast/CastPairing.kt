package com.linas.zxys.cast

import com.linas.zxys.data.nowMs
import com.linas.zxys.net.Bytes
import kotlinx.serialization.Serializable

/**
 * 4期：配对数据（只存本机 app 私有目录的 cast.json，不进仓库、不上传）。
 * - 电视端：自己的 id/名字 + 已允许的发送端（clientId → 令牌）。
 * - 发送端：自己的 clientId + 配过的电视（tvId → 地址、令牌）。
 * 读写函数注入（App 里接 Stores，单测接内存）。
 */
@Serializable
data class PairedClient(val clientId: String, val name: String, val token: String, val at: Long = 0)

@Serializable
data class KnownTv(
    val id: String,
    val name: String,
    val host: String,
    val port: Int = CAST_PORT,
    val token: String = "",
    val engine: Boolean = false,
    val at: Long = 0,
)

@Serializable
data class CastPrefs(
    val selfId: String = "",
    val selfName: String = "",
    /** 电视端：允许被投屏（安卓 TV 默认开，其余默认关）。null = 按设备默认。 */
    val receiverOn: Boolean? = null,
    val clients: List<PairedClient> = emptyList(),
    val tvs: List<KnownTv> = emptyList(),
    /** 发送端：桌面/iOS 借电视跑 jar/py（默认开）。 */
    val useTvEngine: Boolean = true,
)

class CastStore(private val read: () -> String?, private val write: (String) -> Unit) {
    private var cache: CastPrefs? = null

    fun load(): CastPrefs {
        cache?.let { return it }
        val p = read()?.let { runCatching { CastJson.decodeFromString(CastPrefs.serializer(), it) }.getOrNull() } ?: CastPrefs()
        val fixed = if (p.selfId.isBlank()) p.copy(selfId = Bytes.token(8)) else p
        if (fixed !== p) save(fixed) else cache = fixed
        return fixed
    }

    fun save(p: CastPrefs) {
        cache = p
        runCatching { write(CastJson.encodeToString(CastPrefs.serializer(), p)) }
    }

    fun update(f: (CastPrefs) -> CastPrefs): CastPrefs = f(load()).also { save(it) }

    val selfId: String get() = load().selfId

    // ---------------- 电视端 ----------------

    /** 令牌对得上 → 这个发送端已配对。 */
    fun isPaired(clientId: String, token: String): Boolean =
        token.isNotBlank() && (temp[clientId] == token || load().clients.any { it.clientId == clientId && it.token == token })

    fun tokenValid(token: String): Boolean = token.isNotBlank() && (token in temp.values || load().clients.any { it.token == token })

    /** 「本次允许」：令牌只在内存里（电视端 app 重启就失效，下次再问）。 */
    private val temp = mutableMapOf<String, String>()
    fun issueTemp(clientId: String): String = Bytes.token(16).also { temp[clientId] = it }

    /** 电视上点了「允许」：发新令牌（同一 clientId 覆盖旧的）。 */
    fun issue(clientId: String, name: String): String {
        val t = Bytes.token(16)
        update { p -> p.copy(clients = p.clients.filter { it.clientId != clientId } + PairedClient(clientId, name.take(40), t, nowMs())) }
        return t
    }

    fun revoke(clientId: String) = update { p -> p.copy(clients = p.clients.filter { it.clientId != clientId }) }
    fun revokeAll() { temp.clear(); update { p -> p.copy(clients = emptyList()) } }

    // ---------------- 发送端 ----------------

    fun knownTvs(): List<KnownTv> = load().tvs.sortedByDescending { it.at }

    fun tokenFor(tvId: String): String = load().tvs.firstOrNull { it.id == tvId }?.token ?: ""

    fun remember(tv: TvInfo, host: String, port: Int, token: String) {
        update { p ->
            val keep = p.tvs.filter { it.id != tv.id }
            p.copy(tvs = (keep + KnownTv(tv.id, tv.name, host, port, token, tv.engine, nowMs())).sortedByDescending { it.at }.take(12))
        }
    }

    fun forgetTv(tvId: String) = update { p -> p.copy(tvs = p.tvs.filter { it.id != tvId }) }
}
