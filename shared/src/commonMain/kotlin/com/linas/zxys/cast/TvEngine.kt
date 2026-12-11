package com.linas.zxys.cast

import com.linas.zxys.data.FetchError
import com.linas.zxys.data.FetchException
import com.linas.zxys.data.NeedsSniffingException
import com.linas.zxys.data.VodDetail
import com.linas.zxys.data.VodItem
import com.linas.zxys.data.VodSource
import com.linas.zxys.platform.SpiderEngine
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 4期「电视当引擎」——发送端（桌面 / iOS）：jar/py 源本机跑不了时，经 ZXYS Cast 通道让已配对的电视跑
 * home / browse / search / detail / play，结果回传；电视回的 127.0.0.1 本地代理地址已在电视端改成经 9958 转发的地址。
 * 局域网里没有配好对的电视：保持「仅安卓可用」灰显。
 */
class TvBackedSpiderEngine(private val local: SpiderEngine) : SpiderEngine {
    override val supportsJar: Boolean get() = local.supportsJar || Cast.engineAvailable.value
    override val supportsPy: Boolean get() = local.supportsPy || Cast.engineAvailable.value
    override fun canRun(source: VodSource): Boolean = local.canRun(source) || (source.isEngineKind && Cast.engineAvailable.value)
    override val unavailableReason: String
        get() = if (Cast.store.knownTvs().any { it.engine }) "电视不在线（jar/py 源借电视运行）" else "仅安卓可用（同一 WiFi 下配对一台装了 ZXYS 的安卓电视后可借电视运行）"

    private suspend fun call(op: String, source: VodSource, a1: String = "", a2: String = "", page: Int = 1, timeoutMs: Long = 60_000): Result<JsonElement> {
        val s = Cast.engineSession() ?: return Result.failure(FetchException(FetchError.Unsupported, unavailableReason))
        val r = s.engine(op, CastSource.of(source), a1, a2, page, timeoutMs)
        if (r.ok && r.payload != null) return Result.success(r.payload)
        if (r.code == "sniff") return Result.failure(NeedsSniffingException(r.error))
        return Result.failure(FetchException(if (r.code == "empty") FetchError.Empty else FetchError.Engine, "电视：" + r.error.ifBlank { "执行失败" }))
    }

    override suspend fun home(source: VodSource): Result<List<Pair<String, String>>> =
        if (local.canRun(source)) local.home(source)
        else call("home", source).mapCatching { j -> CastJson.decodeFromJsonElement(HomeDto.serializer(), j).types.map { t -> t[0] to (t.getOrNull(1) ?: t[0]) } }

    override suspend fun browse(source: VodSource, tid: String, pg: Int): Result<Pair<List<VodItem>, Int>> =
        if (local.canRun(source)) local.browse(source, tid, pg)
        else call("browse", source, tid, page = pg).mapCatching { j -> CastJson.decodeFromJsonElement(BrowseDto.serializer(), j).let { b -> b.items.map { it.toItem() } to b.pages } }

    override suspend fun search(source: VodSource, wd: String): Result<List<VodItem>> =
        if (local.canRun(source)) local.search(source, wd)
        else call("search", source, wd, timeoutMs = 30_000).mapCatching { j -> CastJson.decodeFromJsonElement(BrowseDto.serializer(), j).items.map { it.toItem() } }

    override suspend fun detail(source: VodSource, vodId: String): Result<VodDetail> =
        if (local.canRun(source)) local.detail(source, vodId)
        else call("detail", source, vodId).mapCatching { j -> CastJson.decodeFromJsonElement(DetailDto.serializer(), j).toDetail() }

    override suspend fun resolvePlay(source: VodSource, flag: String, playId: String): Result<Pair<String, Map<String, String>>> =
        if (local.canRun(source)) local.resolvePlay(source, flag, playId)
        else call("play", source, flag, playId).mapCatching { j -> CastJson.decodeFromJsonElement(PlayDto.serializer(), j).let { it.url to it.headers } }
}

/** 电视端：执行发送端的引擎请求（安卓用本机 jar/py 引擎；桌面接收端没有引擎就回「不支持」）。 */
object CastEngineExecutor {
    suspend fun run(spider: SpiderEngine, req: CastMsg.EngineReq, relayBase: String): CastMsg.EngineRes {
        val src = req.source.toVodSource()
        if (!src.isEngineKind) return fail(req, "不是 jar/py 源")
        if (!spider.canRun(src)) return fail(req, "这台电视不能运行此类源（${spider.unavailableReason}）")
        fun ok(e: JsonElement) = CastMsg.EngineRes(req.id, true, payload = e)
        return when (req.op) {
            "home" -> spider.home(src).fold(
                { list -> ok(CastJson.encodeToJsonElement(HomeDto.serializer(), HomeDto(list.map { listOf(it.first, it.second) }))) },
                { failOf(req, it) })
            "browse" -> spider.browse(src, req.a1, req.page).fold(
                { (items, pages) -> ok(CastJson.encodeToJsonElement(BrowseDto.serializer(), BrowseDto(items.map { ItemDto.of(it) }, pages))) },
                { failOf(req, it) })
            "search" -> spider.search(src, req.a1).fold(
                { items -> ok(CastJson.encodeToJsonElement(BrowseDto.serializer(), BrowseDto(items.map { ItemDto.of(it) }))) },
                { failOf(req, it) })
            "detail" -> spider.detail(src, req.a1).fold(
                { d ->
                    val dto = DetailDto.of(d).let { x ->
                        x.copy(lines = x.lines.map { l -> l.copy(episodes = l.episodes.map { e -> e.copy(url = CastRelay.rewrite(e.url, relayBase)) }) })
                    }
                    ok(CastJson.encodeToJsonElement(DetailDto.serializer(), dto))
                },
                { failOf(req, it) })
            "play" -> spider.resolvePlay(src, req.a1, req.a2).fold(
                { (url, h) -> ok(CastJson.encodeToJsonElement(PlayDto.serializer(), PlayDto(CastRelay.rewrite(url, relayBase), h))) },
                { failOf(req, it) })
            else -> fail(req, "不认识的操作 ${req.op}")
        }
    }

    private fun fail(req: CastMsg.EngineReq, msg: String, code: String = "") = CastMsg.EngineRes(req.id, false, msg, code)

    private fun failOf(req: CastMsg.EngineReq, e: Throwable): CastMsg.EngineRes = when (e) {
        is NeedsSniffingException -> CastMsg.EngineRes(req.id, false, e.pageUrl, "sniff")
        is FetchException -> CastMsg.EngineRes(req.id, false, e.detail.ifBlank { e.error.toString() }, if (e.error == FetchError.Empty) "empty" else "")
        else -> CastMsg.EngineRes(req.id, false, e.message ?: (e::class.simpleName ?: "出错"))
    }

    @Suppress("unused")
    private fun meta(k: String, v: String) = buildJsonObject { put(k, JsonPrimitive(v)) }
}
