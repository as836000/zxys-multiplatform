package com.linas.zxys.engine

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
import com.linas.zxys.data.mapJson
import com.linas.zxys.data.optJSONArray
import com.linas.zxys.data.optInt
import com.linas.zxys.data.optString
import com.linas.zxys.data.parseJsonObjectOrNull
import com.linas.zxys.data.platformFilesDir
import com.linas.zxys.platform.SpiderEngine
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/*
 * 桌面 py 爬虫引擎（0.4.20，Lin 问 Windows 没法看 py 源后接上）：
 * 不依赖用户装 Python——Windows 包随带嵌入式 Python（resources/windows/python，
 * CI 下载 python.org embeddable + requests 依赖轮子），Mac 用系统 /usr/bin/python3。
 * 子进程长驻跑 resources/common/py/runner.py（spider_host 与安卓 Chaquopy 版同源），
 * stdin/stdout 单行 JSON 协议；调用串行（同一子进程），超时杀进程、下次调用自动重启，
 * 比安卓 Chaquopy 杀不死线程还干净。脚本下载/缓存规则与安卓 PyEngine 同款
 * （files/spider/<sha256(url|md5)>.py、pasted: 粘贴脚本、5MB 上限、md5 校验）。
 * jar 源桌面仍跑不了（Guard .so 只有 ARM），只接 py。
 */
object DesktopPyEngine : SpiderEngineApi {
    private const val TIMEOUT_MS = 30_000L
    private const val MAX_SCRIPT_BYTES = 5 * 1024 * 1024

    private val mutex = Mutex()
    @Volatile private var process: Process? = null
    @Volatile private var stdin: BufferedWriter? = null
    @Volatile private var stdout: BufferedReader? = null

    /** 随包 Python（Windows）或系统 python3（Mac）；找不到回 null = py 源不可用。 */
    fun pythonExe(): File? {
        System.getenv("ZXYS_PYTHON")?.takeIf { it.isNotBlank() }?.let {
            val f = File(it)
            if (f.isFile) return f
        }
        val resDir = System.getProperty("compose.application.resources.dir")
        if (!resDir.isNullOrBlank()) {
            for (name in listOf("python/python.exe", "python/python3", "python/python")) {
                val f = File(resDir, name)
                if (f.isFile) return f
            }
        }
        val os = System.getProperty("os.name").lowercase()
        if (os.contains("mac") || os.contains("linux")) {
            for (p in listOf("/usr/bin/python3", "/opt/homebrew/bin/python3", "/usr/local/bin/python3")) {
                val f = File(p)
                if (f.isFile) return f
            }
        }
        return null
    }

    val available: Boolean get() = pythonExe() != null && runnerFile() != null

    private fun runnerFile(): File? {
        val resDir = System.getProperty("compose.application.resources.dir")
        if (!resDir.isNullOrBlank()) {
            val f = File(resDir, "py/runner.py")
            if (f.isFile) return f
        }
        // 开发运行（gradle run）时从仓库资源目录找
        for (p in listOf("desktopApp/resources/common/py/runner.py", "../desktopApp/resources/common/py/runner.py")) {
            val f = File(p)
            if (f.isFile) return f.absoluteFile
        }
        return null
    }

    private fun ensureProcess(): Pair<BufferedWriter, BufferedReader> {
        val p = process
        val w = stdin
        val r = stdout
        if (p != null && p.isAlive && w != null && r != null) return w to r
        stopProcess()
        val exe = pythonExe() ?: throw FetchException(FetchError.Engine, "py 引擎不可用：包里没找到 Python 运行时")
        val runner = runnerFile() ?: throw FetchException(FetchError.Engine, "py 引擎不可用：没找到 runner.py")
        val pb = ProcessBuilder(exe.absolutePath, "-u", runner.absolutePath)
        pb.directory(runner.parentFile)
        pb.redirectError(ProcessBuilder.Redirect.DISCARD)
        pb.environment()["PYTHONUTF8"] = "1"
        pb.environment()["PYTHONDONTWRITEBYTECODE"] = "1"
        val proc = try {
            pb.start()
        } catch (e: Exception) {
            throw FetchException(FetchError.Engine, "py 引擎启动失败：" + (e.message ?: e.javaClass.simpleName))
        }
        process = proc
        val writer = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))
        val reader = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
        stdin = writer
        stdout = reader
        return writer to reader
    }

    private fun stopProcess() {
        try { process?.destroyForcibly() } catch (_: Exception) { }
        process = null
        stdin = null
        stdout = null
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).toHex()

    private fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).toHex()

    private fun splitMd5(rawSpec: String): Pair<String, String?> {
        val idx = rawSpec.lowercase().indexOf(";md5;")
        if (idx <= 0) return rawSpec.trim() to null
        return rawSpec.substring(0, idx).trim() to rawSpec.substring(idx + 5).trim().ifEmpty { null }
    }

    private fun scriptFileFor(api: String): File {
        val dir = File(platformFilesDir().toString(), "spider").apply { mkdirs() }
        if (api.startsWith("pasted:")) return File(dir, "pasted-${api.removePrefix("pasted:")}.py")
        val (url, expectedMd5) = splitMd5(api)
        return File(dir, "${sha256Hex("$url|${expectedMd5?.lowercase() ?: ""}")}.py")
    }

    private suspend fun ensureScript(api: String): Result<String> {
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

    /** 调一次子进程 runner，返回解析后的 JSON；超时杀进程（下次自动重启）。 */
    private suspend fun invoke(action: String, source: VodSource, params: JsonObject, parseDetail: Boolean = false): Result<JsonObject> {
        val scriptPath = ensureScript(source.api).getOrElse { return Result.failure(it) }
        val req = buildJsonObject {
            put("script", scriptPath)
            put("action", action)
            put("params", params)
        }.toString()
        val text: String = try {
            mutex.withLock {
                withTimeoutOrNull(TIMEOUT_MS) {
                    withContext(Dispatchers.IO) {
                        val (w, r) = ensureProcess()
                        w.write(req)
                        w.newLine()
                        w.flush()
                        r.readLine() ?: throw FetchException(FetchError.Engine, "py 引擎进程退出了")
                    }
                } ?: run {
                    stopProcess()
                    return Result.failure(FetchException(FetchError.Network, "爬虫 ${TIMEOUT_MS / 1000} 秒没响应"))
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: FetchException) {
            stopProcess()
            return Result.failure(e)
        } catch (e: Exception) {
            stopProcess()
            return Result.failure(FetchException(FetchError.Parse, e.javaClass.simpleName + "：" + (e.message ?: "").take(80)))
        }
        if (parseDetail && text.isBlank()) {
            return Result.failure(FetchException(FetchError.Parse, "搜索返回空内容"))
        }
        val obj = parseJsonObjectOrNull(text)
            ?: return Result.failure(
                FetchException(FetchError.Parse, if (parseDetail) "返回内容不是 JSON：" + text.take(80) else "返回内容不是 JSON")
            )
        val bridgeError = obj.optString("__bridge_error__")
        if (bridgeError.isNotBlank()) {
            return Result.failure(FetchException(FetchError.Parse, bridgeError.replace(Regex("\\s+"), " ").take(120)))
        }
        return Result.success(obj)
    }

    private fun baseParams(source: VodSource): JsonObject = buildJsonObject {
        put("ext", source.ext); put("tid", ""); put("pg", "1")
        put("id", ""); put("key", ""); put("flag", "")
    }

    private fun withParams(source: VodSource, vararg kv: Pair<String, String>): JsonObject = buildJsonObject {
        baseParams(source).forEach { (k, v) -> put(k, v) }
        kv.forEach { (k, v) -> put(k, v) }
    }

    private fun mapVodItems(arr: JsonArray?, sourceName: String): List<VodItem> {
        if (arr == null) return emptyList()
        return arr.mapJson { o ->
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

    private fun parsePageCount(obj: JsonObject): Int {
        val n = obj.optInt("pagecount", 1)
        return if (n < 1) 1 else n
    }

    override suspend fun home(source: VodSource): Result<List<Pair<String, String>>> =
        invoke("home", source, baseParams(source)).map { obj ->
            (obj.optJSONArray("class") ?: JsonArray(emptyList())).mapJson { o ->
                o.optString("type_id").trim() to o.optString("type_name").trim()
            }.filter { it.first.isNotBlank() && it.second.isNotBlank() }
        }

    override suspend fun browse(source: VodSource, tid: String, pg: Int): Result<Pair<List<VodItem>, Int>> =
        invoke("category", source, withParams(source, "tid" to tid, "pg" to pg.toString())).map { obj ->
            mapVodItems(obj.optJSONArray("list"), source.name) to parsePageCount(obj)
        }

    override suspend fun search(source: VodSource, wd: String): Result<List<VodItem>> =
        invoke("search", source, withParams(source, "key" to wd), parseDetail = true).map { obj ->
            mapVodItems(obj.optJSONArray("list"), source.name)
        }

    override suspend fun detail(source: VodSource, vodId: String): Result<VodDetail> =
        invoke("detail", source, withParams(source, "id" to vodId)).fold(
            onSuccess = { obj ->
                val first = obj.optJSONArray("list")?.firstOrNull() as? JsonObject
                    ?: return Result.failure(FetchException(FetchError.Empty))
                VodClient.parseDetailJson(first.toString())
            },
            onFailure = { Result.failure(it) }
        )

    private fun isParseRequired(obj: JsonObject): Boolean {
        val v = obj["parse"] as? JsonPrimitive ?: return false
        return v.content.trim().lowercase() in setOf("1", "true")
    }

    private fun extractPlayUrl(obj: JsonObject): String {
        val v = obj["url"] ?: return ""
        return when (v) {
            is JsonPrimitive -> v.content
            is JsonArray -> (v.lastOrNull() as? JsonPrimitive)?.content ?: ""
            else -> ""
        }
    }

    private fun parseHeaders(obj: JsonObject): Map<String, String> {
        val v = obj["header"] ?: return emptyMap()
        if (v is JsonObject) {
            return v.entries.mapNotNull { (k, value) ->
                val s = (value as? JsonPrimitive)?.content?.trim().orEmpty()
                if (k.isNotBlank() && s.isNotBlank()) k.trim() to s else null
            }.toMap()
        }
        val text = (v as? JsonPrimitive)?.content?.trim().orEmpty()
        if (text.isEmpty()) return emptyMap()
        if (text.startsWith("{")) parseJsonObjectOrNull(text)?.let { return parseHeaders(buildJsonObject { put("header", it) }) }
        return text.lines().mapNotNull { line ->
            val colon = line.indexOf(':')
            if (colon < 0) null
            else {
                val k = line.substring(0, colon).trim()
                val s = line.substring(colon + 1).trim()
                if (k.isNotEmpty() && s.isNotEmpty()) k to s else null
            }
        }.toMap()
    }

    override suspend fun resolvePlay(source: VodSource, flag: String, playId: String): Result<Pair<String, Map<String, String>>> {
        val obj = invoke("play", source, withParams(source, "flag" to flag, "id" to playId))
            .getOrElse { return Result.failure(it) }
        if (isParseRequired(obj)) {
            val pageUrl = extractPlayUrl(obj)
            val hit = try {
                ParseResolver.tryType1(Stores(), flag, pageUrl)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (hit != null) return Result.success(hit)
            return Result.failure(NeedsSniffingException(pageUrl, flag))
        }
        val url = extractPlayUrl(obj)
        if (url.isEmpty()) return Result.failure(FetchException(FetchError.Empty))
        return Result.success(url to parseHeaders(obj))
    }
}

/** 桌面 SpiderEngine：py 本机跑（随包 Python），jar 跑不了（Guard .so 只有 ARM）。 */
object DesktopSpiderEngine : SpiderEngine {
    override val supportsJar: Boolean = false
    override val supportsPy: Boolean get() = DesktopPyEngine.available
    override val unavailableReason: String = "jar 源仅安卓可用；py 源需要随包 Python"
    override fun canRun(source: VodSource): Boolean = source.kind == "spider" && DesktopPyEngine.available
    private fun <T> none(source: VodSource): Result<T> =
        Result.failure(FetchException(FetchError.Unsupported, if (source.kind == "jar") "jar 源仅安卓可用" else unavailableReason))
    override suspend fun home(source: VodSource) = if (canRun(source)) DesktopPyEngine.home(source) else none(source)
    override suspend fun browse(source: VodSource, tid: String, pg: Int) = if (canRun(source)) DesktopPyEngine.browse(source, tid, pg) else none(source)
    override suspend fun search(source: VodSource, wd: String) = if (canRun(source)) DesktopPyEngine.search(source, wd) else none(source)
    override suspend fun detail(source: VodSource, vodId: String) = if (canRun(source)) DesktopPyEngine.detail(source, vodId) else none(source)
    override suspend fun resolvePlay(source: VodSource, flag: String, playId: String) =
        if (canRun(source)) DesktopPyEngine.resolvePlay(source, flag, playId) else none(source)
}
