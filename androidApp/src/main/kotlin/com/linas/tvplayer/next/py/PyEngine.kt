package com.linas.tvplayer.next.py

import com.linas.zxys.data.FetchError
import com.linas.zxys.data.FetchException
import com.linas.zxys.data.NeedsSniffingException
import com.linas.zxys.data.ParseResolver
import com.linas.zxys.data.SpiderEngineApi
import com.linas.zxys.data.Stores
import com.linas.zxys.data.VodClient
import com.linas.zxys.data.VodDetail
import com.linas.zxys.data.VodItem
import com.linas.zxys.data.VodSource
import com.linas.zxys.engine.extractPlayUrl

import android.content.Context
import android.os.Build
import android.util.Log
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException


/**
 * 来源 android data/SpiderEngine.kt（fix16，原样搬入，object 改名 PyEngine）。
 * Chaquopy 插件只能挂在 application 模块，所以放 androidApp；ZxysApp 启动时注册到 ZxysAndroid.pyEngine。
 * 脚本缓存路径 filesDir/spider/ 与旧版一致（粘贴脚本 pasted-<sha12>.py 由 shared 的 PastedScripts 写）。
 *
 * 爬虫引擎（v12，嵌 Python）：Chaquopy 在 App 进程内跑 Python 3.10，
 * 调 app/src/main/python/spider_host.py 的 invoke/check_base。
 * 零服务器依赖；py 脚本按 URL 下载缓存到 filesDir/spider/。
 *
 * 已知限制：withTimeoutOrNull 只能放弃等待、杀不死 Python 线程；
 * 调用走 5 线程池 dispatcher（12.23：OK 的普通 executor 同款数；之前单线程排队，
 * 与 jar 引擎同款毛病），卡住只堵爬虫队列、不堵 UI。
 */
object PyEngine : SpiderEngineApi {
    // 12.23：30 秒（OK 的数；之前 20 秒）。
    private const val TIMEOUT_MS = 30_000L
    private const val MAX_SCRIPT_BYTES = 5 * 1024 * 1024

    @Volatile
    private var appCtx: Context? = null
    private val started = AtomicBoolean(false)
    private val startMutex = Mutex()
    // 12.23：OK 的普通 executor 同款 5 线程池（之前单线程串行排队）；Python 启动
    // 仍由 startMutex 串行保护（ensureStarted 只调一次）。
    private val engineDispatcher =
        Executors.newFixedThreadPool(5).asCoroutineDispatcher()
    // 审查第 3 条：阻塞的 Python 调用跑在不属于调用方的作用域里，调用方只 await，超时才真的生效。
    private val engineScope = CoroutineScope(SupervisorJob() + engineDispatcher)

    /** 只存 applicationContext，不启动 Python（冷启动 1–3 秒，首次引擎调用时才启动）。 */
    fun init(context: Context) {
        appCtx = context.applicationContext
    }

    private fun requireContext(): Context =
        appCtx ?: throw FetchException(FetchError.Engine)

    private suspend fun ensureStarted() {
        if (started.get()) return
        startMutex.withLock {
            if (started.get()) return
            // 0.2.1：Python 运行库启动是原生操作，上次在这一步闪退过就先停用（设置 → 上次崩溃日志 → 解除停用）
            if (com.linas.zxys.data.CrashLog.isBlocked("py:engine")) throw FetchException(FetchError.Engine, "py 引擎上次在本机启动时闪退，已暂停使用")
            try {
                com.linas.zxys.data.CrashLog.beginRisky("py:engine", "启动 py 爬虫引擎（Chaquopy）")
                try {
                    withContext(Dispatchers.IO) {
                        Python.start(AndroidPlatform(requireContext()))
                    }
                } finally {
                    com.linas.zxys.data.CrashLog.endRisky("py:engine")
                }
                started.set(true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                throw FetchException(FetchError.Engine, "py 引擎启动失败：" + (e.message ?: e.javaClass.simpleName))
            }
        }
    }

    private fun ByteArray.toHex(): String {
        val hexChars = "0123456789abcdef"
        val sb = StringBuilder(size * 2)
        for (b in this) {
            val v = b.toInt() and 0xFF
            sb.append(hexChars[v ushr 4]).append(hexChars[v and 0x0F])
        }
        return sb.toString()
    }

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8)).toHex()

    private fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).toHex()

    /** api 可带 `;md5;` 后缀（同服务器 PyRunner 的规则）：拆出脚本 URL 与期望 md5。 */
    private fun splitMd5(rawSpec: String): Pair<String, String?> {
        val idx = rawSpec.lowercase().indexOf(";md5;")
        if (idx <= 0) return rawSpec.trim() to null
        val url = rawSpec.substring(0, idx).trim()
        val md5Part = rawSpec.substring(idx + 5).trim()
        return url to md5Part.ifEmpty { null }
    }

    private fun scriptFileFor(api: String): File {
        val dir = File(requireContext().filesDir, "spider").apply { mkdirs() }
        // 粘贴的脚本原文：api 是 "pasted:<sha12>"，文件就是 pasted-<sha12>.py（不下载）。
        if (api.startsWith("pasted:")) {
            return File(dir, "pasted-${api.removePrefix("pasted:")}.py")
        }
        val (url, expectedMd5) = splitMd5(api)
        val cacheKey = sha256Hex("$url|${expectedMd5?.lowercase() ?: ""}")
        return File(dir, "$cacheKey.py")
    }

    /** 粘贴的脚本原文存本地文件，返回 api "pasted:<sha12>"（删源时 deleteScript 按 pasted: 分支删）。 */
    suspend fun savePastedScript(text: String): String = withContext(Dispatchers.IO) {
        // 粘贴的脚本也按 5MB 卡（与下载脚本同一上限），超大粘贴不写盘。
        if (text.toByteArray(Charsets.UTF_8).size > MAX_SCRIPT_BYTES) {
            throw IllegalArgumentException("脚本太大了，超过 5MB")
        }
        val sha = sha256Hex(text).take(12)
        val file = scriptFileFor("pasted:$sha")
        file.writeText(text)
        "pasted:$sha"
    }

    /** 按 URL 下载并缓存 .py 脚本（缓存键同服务器 PyRunner：sha256(url|md5)）。 */
    private suspend fun ensureScript(api: String): Result<String> {
        // 粘贴的脚本原文：本地文件直接用，不下载、不校验 md5。
        if (api.startsWith("pasted:")) {
            val file = scriptFileFor(api)
            return if (file.exists() && file.length() > 0) Result.success(file.absolutePath)
            else Result.failure(FetchException(FetchError.Parse))
        }
        val (url, expectedMd5) = splitMd5(api)
        val file = scriptFileFor(api)
        try {
            if (file.exists() && file.length() > 0) {
                if (expectedMd5 == null || expectedMd5.equals(md5Hex(file.readBytes()), ignoreCase = true)) {
                    return Result.success(file.absolutePath)
                }
                file.delete()
            }
        } catch (_: Exception) {
            return Result.failure(FetchException(FetchError.Network))
        }
        // 审查第 4 条：py 脚本在 App 进程内执行。明文 http 下载只记警告不拦（拦了现有 http 源全坏），
        // 配置写了 md5 的照常校验。
        if (url.startsWith("http://", ignoreCase = true)) {
            Log.w("SpiderEngine", "py 脚本走明文 http 下载，存在被篡改风险" +
                (if (expectedMd5 == null) "（且配置未给 md5）" else "") + "：$url")
        }
        // 审查第 9 条：下载时按上限截断。
        return VodClient.fetchBytesResult(url, maxBytes = MAX_SCRIPT_BYTES).fold(
            onSuccess = { bytes ->
                if (bytes.size > MAX_SCRIPT_BYTES) {
                    return Result.failure(FetchException(FetchError.Parse, "脚本文件过大"))
                }
                if (expectedMd5 != null && !expectedMd5.equals(md5Hex(bytes), ignoreCase = true)) {
                    return Result.failure(FetchException(FetchError.Parse, "脚本的 md5 和配置里写的对不上"))
                }
                val tmp = File(file.parentFile, "${file.name}.tmp")
                try {
                    tmp.writeBytes(bytes)
                    if (!tmp.renameTo(file)) {
                        tmp.delete()
                        return Result.failure(FetchException(FetchError.Network))
                    }
                    Result.success(file.absolutePath)
                } catch (_: Exception) {
                    tmp.delete()
                    Result.failure(FetchException(FetchError.Network))
                }
            },
            onFailure = { Result.failure(it) }
        )
    }

    /**
     * 调一次 spider_host.invoke，返回解析后的 JSON 对象；超时按 Network 失败。
     * parseDetail 只给 search 传 true（12.23）：搜索的 JSON 解析失败时把原始串前 80 字
     * 带回去确诊（空串写“搜索返回空内容”）；浏览/详情/首页不传，解析失败仍是无 detail
     * 的 Parse，错误文案一行不动。
     */
    private suspend fun invoke(action: String, source: VodSource, params: JSONObject, parseDetail: Boolean = false): Result<JSONObject> {
        // 审查第 3 条：Python 调用跑在 engineScope，调用方只等 Deferred，超时立即返回（结果丢弃）。
        // 另：spider_host.invoke 的签名是 (script_path, action, params_json)，之前漏传 action，
        // 每次调用都 TypeError，这里补上。
        val deferred = engineScope.async {
            runCatching {
                ensureStarted()
                val scriptPath = ensureScript(source.api).getOrThrow()
                Python.getInstance().getModule("spider_host")
                    .callAttr("invoke", scriptPath, action, params.toString()).toString()
            }
        }
        val raw: Result<String> = try {
            withTimeoutOrNull(TIMEOUT_MS) { deferred.await() }
        } catch (e: CancellationException) {
            deferred.cancel()
            throw e
        } ?: run {
            deferred.cancel()
            // 审查第 38 条：超时写明是爬虫没响应。
            return Result.failure(FetchException(FetchError.Network, "爬虫 ${TIMEOUT_MS / 1000} 秒没响应"))
        }
        val text = raw.getOrElse { e ->
            if (e is CancellationException) throw e
            if (e is FetchException) return Result.failure(e)
            // 12.23：py 调用抛出的非 FetchException 也带真原因，别再折成无 detail 的 Parse。
            val detail = e.javaClass.simpleName + "：" + (e.message ?: "").trim().replace(Regex("\\s+"), " ").take(80)
            return Result.failure(FetchException(FetchError.Parse, detail))
        }
        if (parseDetail && text.isBlank()) {
            return Result.failure(FetchException(FetchError.Parse, "搜索返回空内容"))
        }
        return try {
            val obj = JSONObject(text)
            // 审查第 13 条：把 Python 侧的报错原因带出来。
            if (obj.has("__bridge_error__")) Result.failure(
                FetchException(
                    FetchError.Parse,
                    obj.optString("__bridge_error__").trim().replace(Regex("\\s+"), " ").take(120)
                )
            )
            else Result.success(obj)
        } catch (_: Exception) {
            if (parseDetail) Result.failure(FetchException(FetchError.Parse, "返回内容不是 JSON：" + text.take(80)))
            else Result.failure(FetchException(FetchError.Parse))
        }
    }

    // 审查第 12 条：py 源的 ext 原样传给脚本的 init（之前恒为空串）。
    private fun baseParams(source: VodSource): JSONObject = JSONObject().apply {
        put("ext", source.ext); put("tid", ""); put("pg", "1")
        put("id", ""); put("key", ""); put("flag", "")
    }

    /** 爬虫回包的 list 数组 → VodItem（字段与 VodClient.parseList 同款；typeName 不填）。 */
    private fun mapVodItems(arr: JSONArray?, sourceName: String): List<VodItem> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            VodItem(
                id = o.optString("vod_id"),
                name = o.optString("vod_name"),
                pic = o.optString("vod_pic"),
                remarks = o.optString("vod_remarks"),
                year = o.optString("vod_year"),
                sourceName = sourceName,
                typeName = ""
            )
        }
    }

    /** pagecount 接受数字或数字字符串，缺省 1。 */
    private fun parsePageCount(obj: JSONObject): Int {
        val v = obj.opt("pagecount") ?: return 1
        val n = when (v) {
            is Number -> v.toInt()
            is String -> v.trim().toIntOrNull()
            else -> null
        } ?: return 1
        return if (n < 1) 1 else n
    }

    override suspend fun home(source: VodSource): Result<List<Pair<String, String>>> {
        return invoke("home", source, baseParams(source)).map { obj ->
            val arr = obj.optJSONArray("class") ?: return@map emptyList()
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("type_id").trim()
                val name = o.optString("type_name").trim()
                if (id.isBlank() || name.isBlank()) null else id to name
            }
        }
    }

    override suspend fun browse(source: VodSource, tid: String, pg: Int): Result<Pair<List<VodItem>, Int>> {
        val params = baseParams(source).apply {
            put("tid", tid)
            put("pg", pg.toString())
        }
        return invoke("category", source, params).map { obj ->
            mapVodItems(obj.optJSONArray("list"), source.name) to parsePageCount(obj)
        }
    }

    override suspend fun search(source: VodSource, wd: String): Result<List<VodItem>> {
        val params = baseParams(source).apply { put("key", wd) }
        // 12.23：解析失败带原始串前 80 字（见 invoke 的 parseDetail）。
        return invoke("search", source, params, parseDetail = true).map { obj ->
            mapVodItems(obj.optJSONArray("list"), source.name)
        }
    }

    override suspend fun detail(source: VodSource, vodId: String): Result<VodDetail> {
        val params = baseParams(source).apply { put("id", vodId) }
        return invoke("detail", source, params).fold(
            onSuccess = { obj ->
                val first = obj.optJSONArray("list")?.optJSONObject(0)
                    ?: return Result.failure(FetchException(FetchError.Empty))
                VodClient.parseDetailJson(first.toString())
            },
            onFailure = { Result.failure(it) }
        )
    }

    /** parse 字段三种形态都按 iOS isParseRequired 判：数字 1、字符串 "1"/"true"、布尔 true。 */
    private fun isParseRequired(value: Any?): Boolean = when (value) {
        is Boolean -> value
        is Number -> value.toInt() == 1
        is String -> value.trim().lowercase() in setOf("1", "true")
        else -> false
    }

    /** header 三种形态（与 iOS parseHeaders 同款）：JSON 对象、JSON 字符串、"Key: Value" 换行文本。 */
    private fun parseHeaders(value: Any?): Map<String, String> {
        if (value == null || value == JSONObject.NULL) return emptyMap()
        if (value is JSONObject) {
            val out = mutableMapOf<String, String>()
            val keys = value.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = value.optString(k, "").trim()
                if (k.isNotBlank() && v.isNotBlank()) out[k.trim()] = v
            }
            return out
        }
        if (value is String) {
            val trimmed = value.trim()
            if (trimmed.isEmpty()) return emptyMap()
            if (trimmed.startsWith("{")) {
                try {
                    return parseHeaders(JSONObject(trimmed))
                } catch (_: Exception) {
                }
            }
            val out = mutableMapOf<String, String>()
            for (line in trimmed.lines()) {
                val clean = line.trim()
                if (clean.isEmpty()) continue
                val colon = clean.indexOf(':')
                if (colon < 0) continue
                val k = clean.substring(0, colon).trim()
                val v = clean.substring(colon + 1).trim()
                if (k.isNotEmpty() && v.isNotEmpty()) out[k] = v
            }
            return out
        }
        return emptyMap()
    }

    override suspend fun resolvePlay(source: VodSource, flag: String, playId: String): Result<Pair<String, Map<String, String>>> {
        val params = baseParams(source).apply {
            put("flag", flag)
            put("id", playId)
        }
        val obj = invoke("play", source, params).getOrElse { return Result.failure(it) }
        if (isParseRequired(obj.opt("parse"))) {
            // Task 20：parse=1 时把回包里的 url（嗅探页面地址）带给调用方开 WebView 嗅探。
            // 12.51：url 也可能是 [名字, 地址] 数组，同款拆法，别 toString 糊住。
            val pageUrl = extractPlayUrl(obj.opt("url"))
            // 0.4.17：会员站页面链接先过 type 1 解析接口，解出直链直接播；解不出来才抛嗅探走 type 0 队列。
            val hit = try { ParseResolver.tryType1(Stores(), flag, pageUrl) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
            if (hit != null) return Result.success(hit)
            return Result.failure(NeedsSniffingException(pageUrl, flag))
        }
        val url = extractPlayUrl(obj.opt("url"))
        if (url.isEmpty()) return Result.failure(FetchException(FetchError.Empty))
        return Result.success(url to parseHeaders(obj.opt("header")))
    }

    /** 删 filesDir/spider/<sha256(api)>.py 与 .tmp（删源时调，脚本更新 = 删源重导）。 */
    fun deleteScript(api: String) {
        try {
            val file = scriptFileFor(api)
            file.delete()
            File(file.parentFile, "${file.name}.tmp").delete()
        } catch (_: Exception) {
        }
    }

    /** 多行自检报告：Python 版本、首选 ABI、脚本缓存、base 垫片；失败时返回原因文本，不抛异常。 */
    suspend fun selfCheck(): String {
        return try {
            ensureStarted()
            val pyVersion = withContext(engineDispatcher) {
                // sys.version 是字符串属性，不可调用；取属性用 PyObject.get（Chaquopy 没有 getAttr 方法）。
                Python.getInstance().getModule("sys").get("version").toString()
            }.substringBefore(" ").ifBlank { "未知" }
            val baseRes = withContext(engineDispatcher) {
                Python.getInstance().getModule("spider_host").callAttr("check_base").toString()
            }
            val baseObj = try {
                JSONObject(baseRes)
            } catch (_: Exception) {
                null
            }
            val baseOk = baseObj?.optBoolean("ok", false) ?: false
            val methodCount = baseObj?.optJSONArray("methods")?.length() ?: 0
            val dir = File(requireContext().filesDir, "spider")
            val files = dir.listFiles()?.filter { it.isFile } ?: emptyList()
            val totalBytes = files.sumOf { it.length() }
            buildString {
                appendLine("Python: $pyVersion")
                appendLine("ABI: ${Build.SUPPORTED_ABIS.firstOrNull() ?: "未知"}")
                appendLine("脚本缓存：${files.size} 个文件，共 $totalBytes 字节")
                appendLine("base 垫片：${if (baseOk) "ok" else "异常"}（方法 $methodCount 个）")
            }.trimEnd()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            "自检失败：${e.message ?: e.toString()}"
        }
    }
}
