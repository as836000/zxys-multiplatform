package com.linas.zxys.music

import com.linas.zxys.data.decodeText
import com.linas.zxys.data.optBoolean
import com.linas.zxys.data.optJSONArray
import com.linas.zxys.data.optJSONObject
import com.linas.zxys.data.optString
import com.linas.zxys.data.parseJsonOrNull
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * MusicFree 插件运行时（照旧 Windows MF.cs MFRuntime / iOS MFPluginRuntime）：
 * 引导脚本 mf-bootstrap.js（原样照抄旧版）提供 module / exports / require(axios、cheerio、crypto-js、dayjs、he…)，
 * 原生能力 __mf_http / __mf_conv / __mf_hash / __mf_hmac / __mf_aes_enc / __mf_aes_dec / __mf_random_hex / 定时器在这里实现。
 */
class MfRuntime(private val id: String, private val js: String, private val allowNetwork: Boolean, private val vars: Map<String, String>) {
    private val box = JsBox("mf-" + id.take(16))
    private val results = HashMap<Long, CompletableDeferred<Pair<Boolean, String>>>()
    private val lock = kotlinx.atomicfu.locks.reentrantLock()
    private var nextCall = 1L

    suspend fun load() {
        box.define("__mf_log") { null }
        box.define("__mf_http_native") { a -> handleHttp(JsBox.num(a, 0).toLong(), JsBox.str(a, 1), JsBox.str(a, 2), JsBox.str(a, 3)); null }
        box.define("__mf_conv") { a -> try { MusicCrypto.conv(JsBox.str(a, 0), JsBox.str(a, 1), JsBox.str(a, 2)) } catch (_: Throwable) { "" } }
        box.define("__mf_hash") { a ->
            try {
                val v = if (JsBox.bool(a, 2)) MusicCrypto.fromHex(JsBox.str(a, 1)) else JsBox.str(a, 1).encodeToByteArray()
                MusicCrypto.hex(MusicCrypto.digest(JsBox.str(a, 0), v))
            } catch (_: Throwable) { "" }
        }
        box.define("__mf_hmac") { a ->
            try {
                val data = if (JsBox.bool(a, 3)) MusicCrypto.fromHex(JsBox.str(a, 1)) else JsBox.str(a, 1).encodeToByteArray()
                val key = if (JsBox.bool(a, 4)) MusicCrypto.fromHex(JsBox.str(a, 2)) else JsBox.str(a, 2).encodeToByteArray()
                MusicCrypto.hex(MusicCrypto.hmac(JsBox.str(a, 0), data, key))
            } catch (_: Throwable) { "" }
        }
        box.define("__mf_aes_enc") { a -> MusicCrypto.mfAesEnc(JsBox.str(a, 0), JsBox.str(a, 1), JsBox.bool(a, 2), JsBox.str(a, 3)) }
        box.define("__mf_aes_dec") { a -> MusicCrypto.mfAesDec(JsBox.str(a, 0), JsBox.str(a, 1), JsBox.bool(a, 2), JsBox.str(a, 3), JsBox.str(a, 4)) }
        box.define("__mf_random_hex") { a -> MusicCrypto.hex(MusicCrypto.randomBytes(JsBox.num(a, 0).toInt())) }
        box.define("__host_result") { a ->
            val d = lock.withLock { results.remove(JsBox.num(a, 0).toLong()) }
            d?.complete(JsBox.bool(a, 1) to JsBox.str(a, 2))
            null
        }
        try {
            box.exec(JsBox.PRELUDE, "prelude.js")
            box.exec(HOST_GLUE, "mf-glue.js")
            box.exec("globalThis.__mf_host_platform__ = " + JsBox.lit(com.linas.zxys.platform.platformName().substringBefore(' ').lowercase()) +
                "; globalThis.__mf_host_version__ = \"1.0\";")
            box.exec(MusicAssets.mfBootstrap(), "mf-bootstrap.js")
        } catch (e: Throwable) {
            throw MusicException("插件环境初始化失败：" + (e.message ?: ""))
        }
        box.exec("globalThis.userVariables = " + JsonObject(vars.mapValues { JsonPrimitive(it.value) }).toString() + ";")
        try {
            box.exec(js, "plugin.js")
        } catch (e: Throwable) {
            throw MusicException("插件加载失败：" + (e.message ?: "").take(200))
        }
        val has = box.evalString("typeof module !== 'undefined' && module.exports !== undefined") == "true"
        if (!has) throw MusicException("这不是有效的 MusicFree 插件：脚本没有导出 module.exports")
        box.exec(
            """globalThis.__mf_plugin = module.exports;
(function(){ var p = __mf_plugin; if (p && !p.platform && p['default'] && typeof p['default'] === 'object' && p['default'].platform) { __mf_plugin = p['default']; module.exports = p['default']; } })();"""
        )
    }

    suspend fun probe(): String = box.evalString("__mf_probe()") ?: "{}"

    suspend fun hasMethod(m: String): Boolean = box.evalString("__mf_has_method(" + JsBox.lit(m) + ")") == "true"

    suspend fun invoke(method: String, args: JsonArray, displayName: String, timeoutMs: Long = 30_000): String {
        if (!hasMethod(method)) throw MusicException("插件「$displayName」没有实现 $method 方法")
        val d = CompletableDeferred<Pair<Boolean, String>>()
        val cid = lock.withLock { val c = nextCall++; results[c] = d; c }
        box.exec("__mf_call($cid, " + JsBox.lit(method) + ", " + JsBox.lit(args.toString()) + ")")
        val (ok, payload) = withTimeoutOrNull(timeoutMs) { d.await() } ?: run {
            lock.withLock { results.remove(cid) }
            throw MusicException("插件「$displayName」的 $method 超时（${timeoutMs / 1000} 秒没有返回结果）")
        }
        if (!ok) throw MusicException(payload.take(200))
        return payload
    }

    fun dispose() {
        lock.withLock { results.values.forEach { it.completeExceptionally(MusicException("插件已卸载")) }; results.clear() }
        box.close()
    }

    /** axios 的原生 HTTP（旧 HandleHttp）：params 拼到地址、data 按 Content-Type 编码；回 __mf_http_done。 */
    private fun handleHttp(cid: Long, method: String, url0: String, optionsJson: String) {
        fun fail(message: String, status: Int? = null, data: String? = null, headers: Map<String, String>? = null) {
            val p = buildJsonObject {
                put("message", message)
                if (status != null) put("status", status)
                if (data != null) put("data", data)
                if (headers != null) put("headers", JsonObject(headers.mapValues { JsonPrimitive(it.value) }))
            }
            box.post("__mf_http_done($cid, false, " + JsBox.lit(p.toString()) + ")")
        }
        if (!allowNetwork) { fail("导入校验阶段不允许插件联网"); return }
        var url = url0.trim()
        if (url.startsWith("//")) url = "https:$url"
        if (!(url.startsWith("http://") || url.startsWith("https://"))) { fail("只允许 http/https 请求：$url"); return }
        val o = parseJsonOrNull(optionsJson) as? JsonObject ?: JsonObject(emptyMap())
        val headers = LinkedHashMap<String, String>()
        o.optJSONObject("headers")?.forEach { (k, v) -> headers[k] = ScriptHttp.plain(v) }
        val params = o.optJSONObject("params")
        val body = o["data"]
        val timeout = (o["timeout"] as? JsonPrimitive)?.content?.toDoubleOrNull()?.takeIf { it > 0 }?.toLong()?.coerceIn(1000, 30_000) ?: 20_000L
        if (params != null && params.isNotEmpty()) url += (if (url.contains('?')) "&" else "?") + ScriptHttp.formEncode(params)
        var contentType: String? = headers.entries.firstOrNull { it.key.equals("Content-Type", true) }?.value
        var text: String? = null
        if (body != null && body != JsonNull) {
            if (body is JsonPrimitive && body.isString) {
                text = body.content
                if (contentType == null) contentType = if (text.contains('=')) "application/x-www-form-urlencoded" else "text/plain;charset=UTF-8"
            } else if (body is JsonObject && (contentType ?: "").contains("x-www-form-urlencoded", true)) {
                text = body.entries.map { (k, v) ->
                    com.linas.zxys.data.library.LibUrl.encodeSegment(k) + "=" + com.linas.zxys.data.library.LibUrl.encodeSegment(ScriptHttp.plain(v))
                }.sorted().joinToString("&")
            } else {
                text = body.toString()
                if (contentType == null) contentType = "application/json"
            }
        }
        box.scope.launch {
            try {
                val r = ScriptHttp.send(method.ifBlank { "GET" }, url, headers, text, contentType, timeout)
                val txt = decodeText(r.bytes)
                if (r.status !in 200..299) {
                    val snip = txt.take(200)
                    fail("HTTP ${r.status}" + (if (snip.isNotEmpty()) "：$snip" else ""), r.status, snip, r.headers)
                    return@launch
                }
                val ct = r.contentType.lowercase()
                val ok = buildJsonObject {
                    put("status", r.status)
                    put("headers", JsonObject(r.headers.mapValues { JsonPrimitive(it.value) }).toString())
                    put("isJson", ct.contains("json") || ct.contains("javascript"))
                    put("text", txt)
                }
                box.post("__mf_http_done($cid, true, " + JsBox.lit(ok.toString()) + ")")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                fail("网络请求失败：" + (e.message ?: "未知错误").take(120))
            }
        }
    }

    companion object {
        /** 把旧版「宿主传 JS 回调」的接口改成登记 + 事后投递（宿主不持有 JS 函数）。 */
        const val HOST_GLUE = """
(function (g) {
  var C = {}, n = 0;
  g.__mf_http = function (m, u, o, res, rej) { var id = ++n; C[id] = [res, rej]; __mf_http_native(id, m, u, o); };
  g.__mf_http_done = function (id, ok, payload) {
    var c = C[id]; delete C[id]; if (!c) return;
    if (ok) { var p = JSON.parse(payload); c[0](p.status, p.headers, p.isJson, p.text); } else { c[1](payload); }
  };
  g.__mf_call = function (cid, method, argsJson) {
    __mf_invoke(method, argsJson,
      function (s) { __host_result(cid, true, s === undefined || s === null ? 'null' : String(s)); },
      function (e) { __host_result(cid, false, String(e)); });
  };
})(globalThis);
"""
    }
}

/** MF 插件榜单里的一张榜（getTopLists 回的歌单项）。[raw] 是原样交还 getTopListDetail 的 JSON 文本。 */
data class MusicTopList(
    val pluginId: String,
    val pluginName: String,
    /** 分组名（如「官方榜」），插件没分组时为空。 */
    val group: String,
    val title: String,
    val cover: String = "",
    val raw: String,
)

/** MusicFree 引擎（旧 MFEngine / MFPluginStore）。 */
object MfEngine {
    private val runtimes = HashMap<String, MfRuntime>()
    private val mutex = Mutex()
    val QUALITY_ORDER = listOf("high", "standard", "low", "super")

    fun unload(id: String) { runtimes.remove(id)?.dispose() }

    private suspend fun runtime(store: MusicStore, id: String): MfRuntime = mutex.withLock {
        runtimes[id]?.let { return@withLock it }
        val js = store.mfScript(id) ?: throw MusicException("找不到插件 $id，它可能已被删除")
        val meta = store.mfGet(id)
        val rt = MfRuntime(id, js, allowNetwork = true, meta?.userVariables ?: emptyMap())
        try { rt.load() } catch (e: Throwable) { rt.dispose(); throw e }
        runtimes[id] = rt
        rt
    }

    private fun displayName(store: MusicStore, id: String) = store.mfGet(id)?.name ?: id

    suspend fun search(store: MusicStore, id: String, query: String, page: Int = 1): List<MusicTrack> {
        val rt = runtime(store, id)
        val raw = rt.invoke("search", JsonArray(listOf(JsonPrimitive(query), JsonPrimitive(page), JsonPrimitive("music"))), displayName(store, id))
        val parsed = parseJsonOrNull(raw) ?: throw MusicException("搜索失败：插件返回的结果不是合法 JSON")
        val list = when (parsed) {
            is JsonObject -> parsed.optJSONArray("data") ?: JsonArray(emptyList())
            is JsonArray -> parsed
            else -> JsonArray(emptyList())
        }
        val name = displayName(store, id)
        val items = list.mapIndexedNotNull { i, e -> (e as? JsonObject)?.let { toTrack(it, id, name, i) } }
        if (items.isEmpty() && list.isNotEmpty()) throw MusicException("插件返回了 ${list.size} 条数据，但没有一条能识别成歌曲")
        return items
    }

    private fun first(d: JsonObject, vararg keys: String): String {
        for (k in keys) {
            val v = d[k] as? JsonPrimitive ?: continue
            if (v.isString) { if (v.content.isNotEmpty()) return v.content } else if (v.content != "null" && v.content.toDoubleOrNull() != null) {
                val dd = v.content.toDouble()
                return if (dd == kotlin.math.floor(dd)) dd.toLong().toString() else v.content
            }
        }
        return ""
    }

    fun toTrack(info: JsonObject, pluginId: String, pluginName: String, idx: Int): MusicTrack {
        var dur = first(info, "duration", "durationMs").toDoubleOrNull() ?: 0.0
        if (dur > 100000) dur /= 1000
        return MusicTrack(
            MusicKind.MF, pluginId, pluginName,
            title = first(info, "title", "name").ifEmpty { "未知标题" },
            artist = first(info, "artist", "artists", "author", "singer").ifEmpty { "未知歌手" },
            album = first(info, "album", "albumName"),
            durationSec = dur.toInt(),
            cover = MusicCover.from(info, MusicCover.MF_KEYS),
            raw = info.toString(),
        )
    }

    /** 取播放地址（按音质逐档回退）：返回 地址 + 请求头（UA / Referer）。 */
    suspend fun mediaSource(store: MusicStore, t: MusicTrack): Pair<String, Map<String, String>> {
        val rt = runtime(store, t.source)
        val item = parseJsonOrNull(t.raw) ?: JsonObject(emptyMap())
        var last: Throwable = MusicException("插件未返回有效的播放地址")
        for (q in QUALITY_ORDER) {
            try {
                val raw = rt.invoke("getMediaSource", JsonArray(listOf(item, JsonPrimitive(q))), displayName(store, t.source))
                val parsed = parseJsonOrNull(raw)
                var url = ""
                val headers = LinkedHashMap<String, String>()
                if (parsed is JsonObject) {
                    url = first(parsed, "url", "src", "uri")
                    first(parsed, "userAgent").takeIf { it.isNotEmpty() }?.let { headers["User-Agent"] = it }
                    parsed.optJSONObject("headers")?.forEach { (k, v) ->
                        if (k.equals("referer", true)) headers["Referer"] = ScriptHttp.plain(v)
                        if (k.equals("user-agent", true) && "User-Agent" !in headers) headers["User-Agent"] = ScriptHttp.plain(v)
                    }
                } else if (parsed is JsonPrimitive && parsed.isString) url = parsed.content
                if (url.startsWith("http://") || url.startsWith("https://")) return url to headers
                last = MusicException("插件未返回有效的播放地址")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                last = e
            }
        }
        throw last
    }

    /**
     * 取歌词：插件没实现 getLyric / 回空 / 出错都回 null（调用方走设备端兜底）。
     * 对齐老 iOS：rawLrc / lrcText 文本优先；只回 lrc / lrcUrl / lyricUrl 外链时宿主下载文本。
     * 插件调用 8 秒封顶、外链下载 6 秒封顶，不让歌词加载中拖太久。
     */
    suspend fun lyric(store: MusicStore, t: MusicTrack): MusicLyricText? {
        return try {
            val rt = runtime(store, t.source)
            if (!rt.hasMethod("getLyric")) return null
            val item = parseJsonOrNull(t.raw) ?: JsonObject(emptyMap())
            val raw = rt.invoke("getLyric", JsonArray(listOf(item)), displayName(store, t.source), timeoutMs = 8_000)
            val text = MusicLyrics.fromJson(parseJsonOrNull(raw))
            when {
                text.lyric.isNotBlank() -> text
                text.link.isNotBlank() -> MusicLyricFallback.downloadLink(text.link)
                    ?.let { it.copy(tlyric = it.tlyric.ifBlank { text.tlyric }) }
                text.tlyric.isNotBlank() -> text
                else -> null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 榜单探测：插件实现了 getTopLists 才有榜单（常见回 [{ title: 分组, data: [榜单项] }]，
     * 也有直接回榜单项数组、或包一层 data）。没实现 / 出错回空，音乐页走「推荐」兜底，不冒充榜单。
     */
    suspend fun topLists(store: MusicStore, id: String): List<MusicTopList> {
        return try {
            val rt = runtime(store, id)
            if (!rt.hasMethod("getTopLists")) return emptyList()
            val raw = rt.invoke("getTopLists", JsonArray(emptyList()), displayName(store, id))
            val parsed = parseJsonOrNull(raw)
            val groups: List<JsonObject> = when (parsed) {
                is JsonArray -> parsed.mapNotNull { it as? JsonObject }
                is JsonObject -> (parsed.optJSONArray("data") ?: JsonArray(emptyList())).mapNotNull { it as? JsonObject }
                else -> emptyList()
            }
            val name = displayName(store, id)
            val out = ArrayList<MusicTopList>()
            for (g in groups) {
                val sheets = g.optJSONArray("data")
                if (sheets != null) {
                    val groupTitle = first(g, "title", "name")
                    for (e in sheets) {
                        val sheet = e as? JsonObject ?: continue
                        topListOf(id, name, groupTitle, sheet)?.let { out += it }
                    }
                } else {
                    topListOf(id, name, "", g)?.let { out += it }
                }
                if (out.size >= 60) break
            }
            out.take(60)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun topListOf(pluginId: String, pluginName: String, group: String, sheet: JsonObject): MusicTopList? {
        val title = first(sheet, "title", "name")
        if (title.isEmpty()) return null
        return MusicTopList(pluginId, pluginName, group, title, MusicCover.from(sheet, MusicCover.MF_KEYS), sheet.toString())
    }

    /** 打开一张榜：getTopListDetail(榜单项, 页码) 常见回 { musicList: [...] }，也容错 data / list / 直接数组。 */
    suspend fun topListTracks(store: MusicStore, top: MusicTopList, page: Int = 1): List<MusicTrack> {
        val rt = runtime(store, top.pluginId)
        val item = parseJsonOrNull(top.raw) ?: JsonObject(emptyMap())
        val raw = rt.invoke("getTopListDetail", JsonArray(listOf(item, JsonPrimitive(page))), top.pluginName)
        val parsed = parseJsonOrNull(raw) ?: throw MusicException("榜单返回的不是合法 JSON")
        val list = when (parsed) {
            is JsonObject -> parsed.optJSONArray("musicList") ?: parsed.optJSONArray("data") ?: parsed.optJSONArray("list") ?: JsonArray(emptyList())
            is JsonArray -> parsed
            else -> JsonArray(emptyList())
        }
        return list.mapIndexedNotNull { i, e -> (e as? JsonObject)?.let { toTrack(it, top.pluginId, top.pluginName, i) } }
    }

    suspend fun test(store: MusicStore, id: String): String {
        unload(id)
        return try {
            val r = search(store, id, "周杰伦 晴天")
            if (r.isNotEmpty()) "✓ 搜到 ${r.size} 条" else "✕ 搜不到歌"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            "✕ " + (e.message ?: "").take(100)
        }
    }

    /** 导入插件脚本：沙箱里只加载、不联网，读出 platform / version 等再入库（同平台重导 = 升级，保留启停和变量）。 */
    suspend fun importPlugin(store: MusicStore, js0: String): MfPlugin {
        val js = js0.trimStart('\uFEFF')
        val rt = MfRuntime("__probe__", js, allowNetwork = false, emptyMap())
        val probe = try {
            rt.load()
            parseJsonOrNull(rt.probe()) as? JsonObject ?: throw MusicException("插件信息为空")
        } finally {
            rt.dispose()
        }
        val platform = probe.optString("platform").trim().takeIf { it != "null" }.orEmpty()
        if (platform.isEmpty()) throw MusicException("脚本的 module.exports 里没有 platform 字段，不是有效的 MusicFree 插件")
        val base = MfPlugin.normalizedId(platform)
        var id = base
        var attempt = 0
        while (true) {
            val ex = store.mfGet(id) ?: break
            if (ex.platform == platform) break
            attempt++
            id = if (attempt == 1) "${base}_${MfPlugin.shortHash(platform)}" else "${base}_${MfPlugin.shortHash(platform)}_$attempt"
        }
        val old = store.mfGet(id)
        val vars = LinkedHashMap(old?.userVariables ?: emptyMap())
        probe.optJSONArray("userVariables")?.forEach { v ->
            val o = v as? JsonObject ?: return@forEach
            val k = o.optString("key")
            if (k.isNotEmpty() && k !in vars) vars[k] = o.optString("default")
        }
        val meta = MfPlugin(
            id = id, name = platform, platform = platform,
            version = probe.optString("version").takeIf { it.isNotEmpty() && it != "null" } ?: "0.0.0",
            author = probe.optString("author").takeIf { it != "null" }.orEmpty(),
            supportedSearchTypes = probe.optJSONArray("supportedSearchTypes")?.mapNotNull { (it as? JsonPrimitive)?.content } ?: emptyList(),
            enabled = old?.enabled ?: true,
            hasSearch = probe.optBoolean("hasSearch", false),
            userVariables = vars,
        )
        store.mfPut(meta, js)
        unload(id)
        return meta
    }

    private suspend fun download(url: String): String {
        val u = url.trim()
        if (!(u.startsWith("http://") || u.startsWith("https://"))) throw MusicException("只支持 http/https 链接")
        val r = ScriptHttp.send("GET", u, emptyMap(), null, null, 20_000)
        if (r.status !in 200..299) throw MusicException("下载失败：HTTP ${r.status}")
        return decodeText(r.bytes)
    }

    fun subscriptionEntries(text: String): List<JsonObject>? = when (val n = parseJsonOrNull(text.trim())) {
        is JsonObject -> (n.optJSONArray("plugins") ?: n.optJSONArray("plugin"))?.mapNotNull { it as? JsonObject }
        is JsonArray -> n.mapNotNull { it as? JsonObject }
        else -> null
    }

    /**
     * 订阅 JSON 文本导入（本地 .json 文件 / 粘贴的订阅）：形状与链接订阅同一套
     * （{plugins:[{name,url,version}]}、{plugin:[...]} 或裸数组，见 subscriptionEntries），
     * 逐条下载安装、单条失败只记那一行不中断其余。不是订阅形状回 null，调用方自己报错 / 当脚本。
     */
    suspend fun importSubscriptionText(store: MusicStore, text: String): List<String>? {
        val entries = subscriptionEntries(text) ?: return null
        if (entries.isEmpty()) throw MusicException("订阅里没有插件条目")
        return importSubscriptionEntries(store, entries)
    }

    /** 链接导入：订阅 JSON（{plugins:[{name,url,version}]} 或数组）就逐个装，否则当单个插件脚本。 */
    suspend fun importAuto(store: MusicStore, url: String): List<String> {
        val text = download(url)
        val entries = subscriptionEntries(text) ?: run {
            val m = importPlugin(store, text)
            return listOf("${m.name}：已安装 v${m.version}")
        }
        if (entries.isEmpty()) throw MusicException("订阅里没有插件条目")
        return importSubscriptionEntries(store, entries)
    }

    private suspend fun importSubscriptionEntries(store: MusicStore, entries: List<JsonObject>): List<String> {
        return withTimeoutOrNull(120_000) {
            coroutineScope {
                entries.map { e ->
                    async {
                        val name = e.optString("name").ifEmpty { e.optString("platform") }.ifEmpty { "未命名插件" }
                        val u = e.optString("url").ifEmpty { e.optString("srcUrl") }
                        if (u.isEmpty()) return@async "$name：跳过（条目里没有 url）"
                        try {
                            val m = importPlugin(store, download(u))
                            "${m.name}：已安装 v${m.version}"
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Throwable) {
                            "$name：失败（${(ex.message ?: "").take(60)}）"
                        }
                    }
                }.awaitAll()
            }
        } ?: throw MusicException("订阅导入总超时（120 秒）")
    }

}
