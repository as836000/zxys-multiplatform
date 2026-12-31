package com.linas.zxys.music

import com.linas.zxys.data.Http
import com.linas.zxys.data.decodeText
import com.linas.zxys.data.optBoolean
import com.linas.zxys.data.optJSONArray
import com.linas.zxys.data.optJSONObject
import com.linas.zxys.data.optString
import com.linas.zxys.data.parseJsonOrNull
import com.linas.zxys.res.Res
import io.ktor.http.ContentType
import kotlinx.coroutines.CancellationException
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.jetbrains.compose.resources.ExperimentalResourceApi

/** 脚本要的 HTTP（两种脚本共用）。 */
internal object ScriptHttp {
    data class Resp(val status: Int, val headers: Map<String, String>, val bytes: ByteArray, val contentType: String)

    suspend fun send(method: String, url: String, headers: Map<String, String>, body: String?, contentType: String?, timeoutMs: Long): Resp {
        val h = headers.filterKeys { k -> k.lowercase() !in setOf("content-type", "content-length", "host") }.toMutableMap()
        if (h.keys.none { it.equals("User-Agent", true) }) h["User-Agent"] = Http.UA
        val ct = try { ContentType.parse(contentType ?: "text/plain; charset=utf-8") } catch (_: Throwable) { ContentType.Text.Plain }
        val r = try {
            Http.rawRequest(method.uppercase(), url, body, ct, h, timeoutMs.coerceIn(1000, 30_000))
        } catch (e: CancellationException) {
            if (e::class.simpleName?.contains("Timeout") == true) throw MusicException("请求超时") else throw e
        }
        return Resp(r.code, r.headers.mapKeys { it.key.lowercase() }, r.bytes, r.contentType.orEmpty())
    }

    fun formEncode(o: JsonObject): String = o.entries.joinToString("&") { (k, v) ->
        com.linas.zxys.data.library.LibUrl.encodeSegment(k) + "=" + com.linas.zxys.data.library.LibUrl.encodeSegment(plain(v))
    }

    fun plain(v: JsonElement?): String = when (v) {
        null, JsonNull -> ""
        is JsonPrimitive -> v.content
        else -> v.toString()
    }
}

@OptIn(ExperimentalResourceApi::class)
internal object MusicAssets {
    private var lx: String? = null
    private var mf: String? = null
    suspend fun lxPreload(): String = lx ?: Res.readBytes("files/js/lx-preload.js").decodeToString().also { lx = it }
    suspend fun mfBootstrap(): String = mf ?: Res.readBytes("files/js/mf-bootstrap.js").decodeToString().also { mf = it }

    /** 单测注入（JVM 测试读 composeResources 原文件）。 */
    fun inject(lxText: String?, mfText: String?) { lx = lxText; mf = mfText }
}

/**
 * 洛雪自定义源运行时（照旧 Windows LX.cs LXRuntime / iOS LXScriptRuntime）：
 * 预加载 lx-preload.js（原样照抄旧版）→ lx_setup → 跑用户脚本 → 等脚本 send(inited) 声明支持的平台 / 音质；
 * 取地址通过 __lx_native__(key, 'request', …) 发给脚本，脚本回 response。
 * 搜歌走播放器内置的 LxSearch（脚本普遍只声明取流），这里的 search 只留作兼容。
 */
class LxRuntime(private val src: LxSource, private val raw: String) {
    private val key = com.linas.zxys.data.randomId()
    private val box = JsBox("lx-" + src.id.take(8))
    private var initD: CompletableDeferred<Map<String, List<String>>>? = null
    private val musicReqs = HashMap<String, CompletableDeferred<String>>()
    private val searchReqs = HashMap<String, Pair<CompletableDeferred<List<MusicTrack>>, String>>()
    private val lyricReqs = HashMap<String, CompletableDeferred<MusicLyricText>>()
    private val http = HashMap<String, Job>()
    private val lock = kotlinx.atomicfu.locks.reentrantLock()
    var supported: Map<String, List<String>> = emptyMap()
        private set
    var initialized = false
        private set

    private fun <T> locked(b: () -> T): T = lock.withLock(b)

    suspend fun init(): Map<String, List<String>> {
        val d = CompletableDeferred<Map<String, List<String>>>()
        initD = d
        box.define("__lx_native_call__") { a ->
            if (JsBox.str(a, 0) == key) handleNative(JsBox.str(a, 1), JsBox.str(a, 2))
            null
        }
        box.define("__lx_native_call__set_timeout") { a ->
            val id = JsBox.num(a, 0).toLong()
            val ms = JsBox.num(a, 1).toLong().coerceIn(0, 60_000)
            box.scope.launch { kotlinx.coroutines.delay(ms); callJs("__set_timeout__", id.toString()) }
            null
        }
        box.define("__lx_native_call__utils_str2b64") { a -> MusicCrypto.toB64(JsBox.str(a, 0).encodeToByteArray()) }
        box.define("__lx_native_call__utils_b642buf") { a -> MusicCrypto.fromB64(JsBox.str(a, 0)).joinToString(",", "[", "]") { (it.toInt() and 0xFF).toString() } }
        box.define("__lx_native_call__utils_str2md5") { a -> MusicCrypto.hex(MusicCrypto.digest("md5", JsBox.str(a, 0).encodeToByteArray())) }
        box.define("__lx_native_call__utils_aes_encrypt") { a ->
            try { MusicCrypto.lxAesEncrypt(JsBox.str(a, 0), JsBox.str(a, 1), JsBox.str(a, 2), JsBox.str(a, 3)) } catch (_: Throwable) { "" }
        }
        box.define("__lx_native_call__utils_rsa_encrypt") { a -> MusicCrypto.lxRsaEncrypt(JsBox.str(a, 0), JsBox.str(a, 1), JsBox.str(a, 2)) }
        box.define("__lx_native_call__utils_random_bytes") { a ->
            MusicCrypto.randomBytes(JsBox.num(a, 0).toInt()).joinToString(",", "[", "]") { (it.toInt() and 0xFF).toString() }
        }
        try {
            box.exec(JsBox.PRELUDE, "prelude.js")
            box.exec(MusicAssets.lxPreload(), "lx-preload.js")
            box.exec(
                "lx_setup(" + listOf(key, src.id, src.name, src.description, src.version, src.author, src.homepage, raw).joinToString(",") { JsBox.lit(it) } + ")",
                "setup.js",
            )
            box.exec(raw, "source.js")
        } catch (e: Throwable) {
            runCatching { callJsNow("__run_error__", null) }
            throw MusicException("脚本初始化失败：" + (e.message ?: "").take(200))
        }
        val r = withTimeoutOrNull(20_000) { d.await() } ?: throw MusicException("脚本初始化超时（20 秒没回 inited）")
        supported = r
        initialized = true
        return r
    }

    private suspend fun callJsNow(action: String, payloadJson: String?) {
        box.exec("__lx_native__(" + JsBox.lit(key) + "," + JsBox.lit(action) + (if (payloadJson != null) "," + JsBox.lit(payloadJson) else "") + ")")
    }

    private fun callJs(action: String, payloadJson: String?) {
        box.post("__lx_native__(" + JsBox.lit(key) + "," + JsBox.lit(action) + (if (payloadJson != null) "," + JsBox.lit(payloadJson) else "") + ")")
    }

    suspend fun musicUrl(platform: String, musicInfo: JsonObject, quality: String): String {
        val rk = com.linas.zxys.data.randomId()
        val d = CompletableDeferred<String>()
        locked { musicReqs[rk] = d }
        val payload = buildJsonObject {
            put("requestKey", rk)
            putJsonObject("data") {
                put("source", platform); put("action", "musicUrl")
                putJsonObject("info") { put("type", quality); put("musicInfo", musicInfo) }
            }
        }
        callJsNow("request", payload.toString())
        return withTimeoutOrNull(20_000) { d.await() } ?: run {
            locked { musicReqs.remove(rk) }
            callJs("__cancel_music_request__", JsBox.lit(rk))
            throw MusicException("音源脚本 20 秒没返回地址")
        }
    }

    suspend fun search(platform: String, query: String, page: Int = 1, limit: Int = 20): List<MusicTrack> {
        val rk = com.linas.zxys.data.randomId()
        val d = CompletableDeferred<List<MusicTrack>>()
        locked { searchReqs[rk] = d to platform }
        val payload = buildJsonObject {
            put("requestKey", rk)
            putJsonObject("data") {
                put("source", platform); put("action", "search")
                putJsonObject("info") { put("key", query); put("limit", limit); put("page", page) }
            }
        }
        callJsNow("request", payload.toString())
        return withTimeoutOrNull(20_000) { d.await() } ?: run {
            locked { searchReqs.remove(rk) }
            callJs("__cancel_music_request__", JsBox.lit(rk))
            throw MusicException("音源脚本 20 秒没返回搜索结果")
        }
    }

    /**
     * 取歌词：action=lyric，info 只带 musicInfo（洛雪自定义源协议）。
     * 脚本没实现 lyric 会回错误 / 超时，调用方按「暂无歌词」处理，不影响播放。
     */
    suspend fun lyric(platform: String, musicInfo: JsonObject): MusicLyricText {
        val rk = com.linas.zxys.data.randomId()
        val d = CompletableDeferred<MusicLyricText>()
        locked { lyricReqs[rk] = d }
        val payload = buildJsonObject {
            put("requestKey", rk)
            putJsonObject("data") {
                put("source", platform); put("action", "lyric")
                putJsonObject("info") { put("musicInfo", musicInfo) }
            }
        }
        try {
            callJsNow("request", payload.toString())
            return withTimeoutOrNull(6_000) { d.await() } ?: run {
                callJs("__cancel_music_request__", JsBox.lit(rk))
                throw MusicException("音源脚本 6 秒没返回歌词")
            }
        } catch (e: CancellationException) {
            // 切歌 / 离开播放页：通知脚本丢弃迟到回包
            callJs("__cancel_music_request__", JsBox.lit(rk))
            throw e
        } finally {
            locked { lyricReqs.remove(rk) }
        }
    }

    fun teardown() {
        initD?.completeExceptionally(MusicException("音源已卸载"))
        locked {
            musicReqs.values.forEach { it.completeExceptionally(MusicException("音源已卸载")) }
            searchReqs.values.forEach { it.first.completeExceptionally(MusicException("音源已卸载")) }
            lyricReqs.values.forEach { it.completeExceptionally(MusicException("音源已卸载")) }
            musicReqs.clear(); searchReqs.clear(); lyricReqs.clear()
            http.values.forEach { it.cancel() }; http.clear()
        }
        box.close()
    }

    private fun handleNative(action: String, json: String) {
        val o = parseJsonOrNull(json) as? JsonObject ?: return
        when (action) {
            "init" -> handleInit(o)
            "request" -> handleHttp(o)
            "cancelRequest" -> o.optString("requestKey").takeIf { it.isNotEmpty() }?.let { k -> locked { http.remove(k) }?.cancel() }
            "response" -> {
                val k = o.optString("requestKey")
                val search = locked { searchReqs.remove(k) }
                val lyric = if (search == null) locked { lyricReqs.remove(k) } else null
                when {
                    search != null -> handleSearchResponse(o, search.first, search.second)
                    lyric != null -> handleLyricResponse(o, lyric)
                    else -> locked { musicReqs.remove(k) }?.let { handleMusicResponse(o, it) }
                }
            }
        }
    }

    private fun handleInit(o: JsonObject) {
        val d = initD ?: return
        if (d.isCompleted) return
        if (!o.optBoolean("status", false)) {
            d.completeExceptionally(MusicException(o.optString("errorMessage").ifBlank { "脚本返回初始化失败" }))
            return
        }
        val out = LinkedHashMap<String, List<String>>()
        o.optJSONObject("info")?.optJSONObject("sources")?.forEach { (p, meta) ->
            out[p] = ((meta as? JsonObject)?.optJSONArray("qualitys") ?: JsonArray(emptyList())).mapNotNull { (it as? JsonPrimitive)?.content?.takeIf { s -> s.isNotEmpty() } }
        }
        d.complete(out)
    }

    private fun handleMusicResponse(o: JsonObject, d: CompletableDeferred<String>) {
        if (!o.optBoolean("status", false)) {
            d.completeExceptionally(MusicException(o.optString("errorMessage").ifBlank { "脚本未返回有效地址" })); return
        }
        val url = o.optJSONObject("result")?.optJSONObject("data")?.optString("url").orEmpty()
        if (url.startsWith("http://") || url.startsWith("https://")) d.complete(url)
        else d.completeExceptionally(MusicException("脚本返回的不是有效的播放地址"))
    }

    private fun handleLyricResponse(o: JsonObject, d: CompletableDeferred<MusicLyricText>) {
        if (!o.optBoolean("status", false)) {
            d.completeExceptionally(MusicException(o.optString("errorMessage").ifBlank { "脚本未返回歌词" })); return
        }
        // 常见形状 result.data = { lyric, tlyric }；也有脚本直接回字符串、或把歌词字段放在 result 层，MusicLyrics.fromJson 容错抠
        val data = o.optJSONObject("result")?.get("data")
        val text = MusicLyrics.fromJson(data).takeIf { !it.isEmpty } ?: MusicLyrics.fromJson(o.optJSONObject("result"))
        if (text.isEmpty) d.completeExceptionally(MusicException("脚本返回的歌词是空的"))
        else d.complete(text)
    }

    private fun handleSearchResponse(o: JsonObject, d: CompletableDeferred<List<MusicTrack>>, platform: String) {
        if (!o.optBoolean("status", false)) {
            val msg = o.optString("errorMessage").ifBlank { "脚本搜索失败" }
            d.completeExceptionally(
                MusicException(
                    when {
                        msg.contains("暂不支持搜索") -> "${LxPlatforms.name(platform)}：脚本暂不支持搜索"
                        msg.contains("服务器连接异常") -> "${LxPlatforms.name(platform)}：脚本的搜索服务连不上"
                        else -> msg
                    }
                )
            )
            return
        }
        val list = o.optJSONObject("result")?.optJSONObject("data")?.optJSONArray("list")
        if (list == null) { d.completeExceptionally(MusicException("脚本返回的搜索结果格式不对")); return }
        d.complete(list.mapNotNull { trackFromScriptItem(it as? JsonObject, platform) })
    }

    /** lx.request 的原生 HTTP（旧 HandleHttp）：headers / body(json|string) / form / formData / binary。 */
    private fun handleHttp(o: JsonObject) {
        val rk = o.optString("requestKey")
        val url = o.optString("url")
        if (rk.isEmpty() || url.isEmpty()) return
        if (!(url.startsWith("http://") || url.startsWith("https://"))) { sendHttp(rk, "无效的请求地址", null); return }
        val opts = o.optJSONObject("options") ?: JsonObject(emptyMap())
        val timeout = opts["timeout"]?.let { (it as? JsonPrimitive)?.content?.toDoubleOrNull() }?.toLong() ?: 20_000L
        val method = opts.optString("method", "GET").uppercase()
        val headers = LinkedHashMap<String, String>()
        var contentType: String? = null
        opts.optJSONObject("headers")?.forEach { (k, v) ->
            val value = ScriptHttp.plain(v)
            if (k.equals("content-type", true)) contentType = value else headers[k] = value
        }
        var body: String? = null
        val b = opts["body"]
        val form = opts.optJSONObject("form")
        val formData = opts.optJSONObject("formData")
        when {
            b != null && b != JsonNull -> {
                body = if (b is JsonPrimitive && b.isString) b.content else b.toString()
                if (contentType == null) contentType = if (b is JsonPrimitive) "text/plain; charset=utf-8" else "application/json; charset=utf-8"
            }
            form != null -> { body = ScriptHttp.formEncode(form); if (contentType == null) contentType = "application/x-www-form-urlencoded" }
            formData != null -> {
                val boundary = "LXBoundary-" + com.linas.zxys.data.randomId()
                body = formData.entries.joinToString("") { (k, v) -> "--$boundary\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n${ScriptHttp.plain(v)}\r\n" } + "--$boundary--\r\n"
                contentType = "multipart/form-data; boundary=$boundary"
            }
        }
        val binary = opts.optBoolean("binary", false)
        val job = box.scope.launch {
            try {
                val r = ScriptHttp.send(method, url, headers, body, contentType, timeout)
                val bodyNode: JsonElement = if (binary) JsonPrimitive(MusicCrypto.toB64(r.bytes)) else {
                    val txt = decodeText(r.bytes)
                    parseJsonOrNull(txt) ?: JsonPrimitive(txt)
                }
                val resp = buildJsonObject {
                    put("statusCode", r.status); put("statusMessage", "")
                    put("headers", JsonObject(r.headers.mapValues { JsonPrimitive(it.value) }))
                    put("body", bodyNode)
                }
                locked { http.remove(rk) }
                sendHttp(rk, null, resp)
            } catch (e: CancellationException) {
                locked { http.remove(rk) }
                if (!box.closed) sendHttp(rk, "请求已取消", null)
                throw e
            } catch (e: Throwable) {
                locked { http.remove(rk) }
                sendHttp(rk, e.message?.take(120) ?: "请求失败", null)
            }
        }
        locked { http[rk] = job }
    }

    private fun sendHttp(rk: String, error: String?, response: JsonObject?) {
        val p = buildJsonObject {
            put("requestKey", rk)
            put("error", error?.let { JsonPrimitive(it) } ?: JsonNull)
            put("response", response ?: JsonNull)
        }
        callJs("response", p.toString())
    }

    companion object {
        /** 脚本 search 单项 → 曲目（旧 LXTrack.FromScriptItem）：songmid 当 id，interval（毫秒）/1000 或 "03:45"。 */
        fun trackFromScriptItem(d: JsonObject?, platform: String): MusicTrack? {
            if (d == null) return null
            fun s(k: String) = ScriptHttp.plain(d[k])
            val songmid = s("songmid")
            val hash = s("hash")
            val pid = songmid.ifEmpty { hash }
            val title = s("name")
            if (pid.isEmpty() || title.isEmpty()) return null
            val iv = s("interval")
            var dur = (iv.toDoubleOrNull() ?: 0.0).toInt() / 1000
            if (dur == 0 && iv.contains(':')) dur = iv.split(':').fold(0) { acc, p -> acc * 60 + (p.trim().toIntOrNull() ?: 0) }
            // 原始条目整份留作 musicInfo 交还脚本：取地址 / 歌词常要 albumId、types 等搜索时给的字段，只留几个字段会取不到
            val info = JsonObject(
                d + mapOf(
                    "songmid" to JsonPrimitive(songmid),
                    "hash" to JsonPrimitive(hash.ifEmpty { songmid }),
                    "source" to JsonPrimitive(platform),
                )
            )
            return MusicTrack(MusicKind.LX, platform, LxPlatforms.name(platform), title, s("singer"), s("album"), dur, MusicCover.from(d, MusicCover.LX_KEYS), info.toString())
        }
    }
}

/** 洛雪引擎：每个音源一个运行时（旧 LXEngine）。 */
object LxEngine {
    private val runtimes = HashMap<String, LxRuntime>()
    private val mutex = Mutex()

    fun unload(id: String) {
        runtimes.remove(id)?.teardown()
    }

    suspend fun initialize(store: MusicStore, id: String, force: Boolean = true): Map<String, List<String>> = mutex.withLock {
        val src = store.lxGet(id) ?: throw MusicException("音源脚本不存在")
        if (!src.enabled) throw MusicException("音源已停用")
        val raw = store.lxScript(id) ?: run {
            store.lxUpdate(id) { it.copy(initState = "failed", initError = "脚本文件缺失", supported = emptyMap()) }
            throw MusicException("脚本文件缺失")
        }
        runtimes[id]?.takeIf { !force && it.initialized }?.let { return@withLock it.supported }
        unload(id)
        val rt = LxRuntime(src, raw)
        runtimes[id] = rt
        try {
            val sup = rt.init()
            store.lxUpdate(id) { it.copy(initState = "initialized", initError = "", supported = sup) }
            sup
        } catch (e: Throwable) {
            store.lxUpdate(id) { it.copy(initState = "failed", initError = (e.message ?: "初始化失败").take(120), supported = emptyMap()) }
            runtimes.remove(id)?.teardown()
            throw e
        }
    }

    suspend fun initializeAllEnabled(store: MusicStore) {
        val enabled = store.lxEnabled()
        val ids = enabled.map { it.id }.toSet()
        runtimes.keys.filter { it !in ids }.forEach { unload(it) }
        for (s in enabled) {
            if (s.initState == "initialized" && runtimes[s.id]?.initialized == true) continue
            runCatching { initialize(store, s.id, force = s.initState == "uninitialized") }
        }
    }

    private suspend fun ready(store: MusicStore, id: String): LxRuntime {
        runtimes[id]?.takeIf { it.initialized }?.let { return it }
        initialize(store, id, force = false)
        return runtimes[id] ?: throw MusicException("音源未加载")
    }

    /** 按平台搜：支持该平台的已启用源挨个试，第一个出结果的赢。 */
    suspend fun searchPlatform(store: MusicStore, platform: String, query: String): List<MusicTrack> {
        val sources = store.lxSupporting(platform)
        if (sources.isEmpty()) throw MusicException("没有音源支持${LxPlatforms.name(platform)}")
        var last: Throwable? = null
        for (s in sources) {
            try {
                val r = ready(store, s.id).search(platform, query)
                if (r.isNotEmpty()) return r
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                last = e
            }
        }
        last?.let { throw it }
        return emptyList()
    }

    /** 取播放地址：支持该平台的已启用源挨个试（音质按「最高 → 最低」里脚本声明有的挑，默认 320k）。 */
    suspend fun resolve(store: MusicStore, t: MusicTrack, desired: String = "320k"): String {
        val sources = store.lxSupporting(t.source)
        if (sources.isEmpty()) throw MusicException("没有音源支持${LxPlatforms.name(t.source)}")
        val info = parseJsonOrNull(t.raw) as? JsonObject ?: JsonObject(emptyMap())
        var last: Throwable = MusicException("脚本没返回有效地址")
        for (s in sources) {
            try {
                val rt = ready(store, s.id)
                val q = rt.supported[t.source] ?: emptyList()
                if (q.isEmpty()) continue
                val final = if (desired in q) desired else LxPlatforms.QUALITY_DESC.firstOrNull { it in q } ?: desired
                return rt.musicUrl(t.source, info, final)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                last = e
            }
        }
        throw last
    }

    /**
     * 取歌词：支持该平台的已启用源挨个试，单源 6 秒、总预算 12 秒封顶；
     * 脚本只回外链时宿主下载文本。全拿不到回 null（调用方走设备端兜底，不报错打扰）。
     */
    suspend fun lyric(store: MusicStore, t: MusicTrack): MusicLyricText? {
        val info = parseJsonOrNull(t.raw) as? JsonObject ?: return null
        return withTimeoutOrNull(12_000) {
            for (s in store.lxSupporting(t.source)) {
                try {
                    val text = ready(store, s.id).lyric(t.source, info)
                    if (text.lyric.isNotBlank()) return@withTimeoutOrNull text
                    if (text.link.isNotBlank()) {
                        val downloaded = MusicLyricFallback.downloadLink(text.link)
                        if (downloaded != null) {
                            return@withTimeoutOrNull downloaded.copy(
                                tlyric = downloaded.tlyric.ifBlank { text.tlyric }
                            )
                        }
                    }
                    if (text.tlyric.isNotBlank()) return@withTimeoutOrNull text
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    // 这个源没歌词 / 没实现 lyric，试下一个
                }
            }
            null
        }
    }

    /**
     * 一键测试：临时运行时初始化 + 每个声明的平台用内置搜索搜一首，
     * 再拿第一首真试一次脚本取流（脚本只管取流，搜歌是播放器内置的，不影响正在用的）。
     */
    suspend fun test(store: MusicStore, src: LxSource): String {
        val raw = store.lxScript(src.id) ?: return "脚本文件缺失"
        val rt = LxRuntime(src, raw)
        return try {
            val sup = rt.init()
            if (sup.isEmpty()) return "初始化成功，但没声明任何平台"
            store.lxUpdate(src.id) { it.copy(initState = "initialized", initError = "", supported = sup) }
            val parts = ArrayList<String>()
            var firstTrack: MusicTrack? = null
            for (p in sup.keys.sortedBy { LxPlatforms.ALL.indexOf(it) }) {
                parts += try {
                    val r = LxSearch.search(p, "周杰伦 晴天", 3)
                    if (firstTrack == null) firstTrack = r.firstOrNull()
                    "${LxPlatforms.name(p)} ${if (r.isNotEmpty()) "✓" else "✕ 搜不到"}"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    "${LxPlatforms.name(p)} ✕ ${(e.message ?: "").take(40)}"
                }
            }
            firstTrack?.let { t ->
                val info = parseJsonOrNull(t.raw) as? JsonObject ?: JsonObject(emptyMap())
                val q = sup[t.source] ?: emptyList()
                val quality = if ("320k" in q) "320k" else LxPlatforms.QUALITY_DESC.firstOrNull { it in q }
                if (quality != null) {
                    parts += try {
                        rt.musicUrl(t.source, info, quality)
                        "取流 ✓"
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        "取流 ✕ ${(e.message ?: "").take(40)}"
                    }
                }
            }
            parts.joinToString("；")
        } catch (e: Throwable) {
            "初始化失败：" + (e.message ?: "").take(120)
        } finally {
            rt.teardown()
        }
    }

    /** 导入脚本（文本）：校验像不像洛雪源、解析头注释、入库（旧 ImportScript）。 */
    fun importScript(store: MusicStore, rawScript: String, fallbackName: String = ""): LxSource {
        val t = rawScript.trim().trimStart('\uFEFF')
        if (t.isEmpty()) throw MusicException("脚本内容是空的")
        if (!t.contains("lx") && !t.contains("globalThis") && !t.contains("EVENT_NAMES")) throw MusicException("这不像洛雪音源脚本（找不到 lx 的接口调用）")
        var meta = LxSource.parseHeader(t)
        if (meta.name.isEmpty()) meta = meta.copy(name = fallbackName.removeSuffix(".js").trim().ifEmpty { "自定义音源" })
        store.lxAdd(meta, t)
        return meta
    }

    suspend fun importFromUrl(store: MusicStore, url0: String): LxSource {
        val url = url0.trim()
        if (!(url.startsWith("http://") || url.startsWith("https://"))) throw MusicException("链接要以 http:// 或 https:// 开头")
        val r = ScriptHttp.send("GET", url, emptyMap(), null, null, 20_000)
        if (r.status !in 200..299) throw MusicException("下载失败：HTTP ${r.status}")
        val text = decodeText(r.bytes)
        val head = text.trimStart().take(200).lowercase()
        if (head.startsWith("<!doctype html") || head.startsWith("<html")) throw MusicException("链接返回的是网页而不是 .js 脚本")
        return importScript(store, text, url.substringAfterLast('/').substringBefore('?'))
    }

}
