package com.linas.zxys.data

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.content.TextContent
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.CancellationException
import kotlinx.io.readByteArray

/*
 * 网络层。来源 VodClient.kt 的 getTextResult / fetchBytesResult / openGet / readLimited /
 * charsetOf / mapNetworkError / describeFailure（HttpURLConnection → Ktor）。
 * 行为保持：跨协议重定向最多 5 跳（审查第 10 条）、大小上限（第 9 条）、Content-Type 带 charset 时按它解码
 *（第 44 条）、失败带真实原因、CancellationException 原样抛。
 */

/** 网络层错误分类：调用方按类型给文案。 */
sealed interface FetchError {
    data object Network : FetchError
    data object Http : FetchError
    data object Empty : FetchError
    data object Parse : FetchError
    /** 爬虫引擎启动失败（Python 起不来）。 */
    data object Engine : FetchError
    /** 源本身暂不支持（或本平台跑不了，如桌面/iOS 的 jar/py 源）。 */
    data object Unsupported : FetchError
}

/** Result 失败时带的异常：error 是分类，detail 是给用户看的真实原因（可空）。 */
class FetchException(val error: FetchError, val detail: String = "") : Exception(detail.ifBlank { null })

/** py 源要嗅探（playerContent 回 parse=1 / jx=1）。来源 SpiderEngine.kt。0.4.17：flag 是线路名，解析接口按它匹配。 */
class NeedsSniffingException(val pageUrl: String = "", val flag: String = "") : Exception()

/** jar 爬虫在当前设备上跑不了（x86 / 非安卓），message 就是给用户看的文案。来源 JarEngine.kt。 */
class JarUnavailableException(override val message: String) : Exception(message)

object Http {
    /** 0.4.1：默认 UA 按端走旧版（安卓 fix16 / 旧 iOS·Mac Safari / 旧 WPF Chrome 126），见 [PlatformProfile]。 */
    val UA: String get() = PlatformProfile.userAgent

    /** 文本响应上限（CMS 列表 / 配置 JSON / 台单）。 */
    const val MAX_TEXT_BYTES = 32 * 1024 * 1024

    /** fetchBytesResult 默认上限（EPG、台单等）。 */
    const val DEFAULT_MAX_BYTES = 64 * 1024 * 1024

    /** 测试可替换（commonTest 用 MockEngine）。 */
    var clientOverride: HttpClient? = null

    val client: HttpClient by lazy {
        createPlatformHttpClient().config {
            // 审查第 10 条：http↔https 跨协议重定向也要跟（Ktor 默认不许 https→http 降级）。
            install(HttpRedirect) {
                checkHttpMethod = false
                allowHttpsDowngrade = true
            }
            install(HttpTimeout)
            followRedirects = true
            expectSuccess = false
        }
    }

    /** 海报专用客户端（Coil 用）：同一套平台引擎（TlsTrust），默认补浏览器 UA。 */
    val imageClient: HttpClient by lazy {
        client.config {
            install(io.ktor.client.plugins.DefaultRequest) { header(HttpHeaders.UserAgent, UA) }
        }
    }

    private fun current(): HttpClient = clientOverride ?: client

    // 响应头小写键表（优酷直取要读 mmstat 的 etag 作 utid）。
    private fun headerMap(resp: io.ktor.client.statement.HttpResponse): Map<String, String> =
        resp.headers.entries().associate { (k, v) -> k.lowercase() to (v.firstOrNull() ?: "") }

    data class RawResponse(val code: Int, val bytes: ByteArray, val contentType: String?, val finalUrl: String, val headers: Map<String, String> = emptyMap())

    /**
     * 底层 GET：不抛网络异常以外的东西；超过 maxBytes 抛 FetchException(Parse, "文件过大…")。
     * headers 里给的 User-Agent 优先，否则用默认 UA。
     */
    suspend fun rawGet(
        url: String,
        timeoutMs: Long = 30_000,
        maxBytes: Int = DEFAULT_MAX_BYTES,
        headers: Map<String, String> = emptyMap()
    ): RawResponse {
        return current().prepareGet(url) {
            timeout {
                connectTimeoutMillis = timeoutMs
                socketTimeoutMillis = timeoutMs
                requestTimeoutMillis = timeoutMs * 2
            }
            if (headers.keys.none { it.equals(HttpHeaders.UserAgent, true) }) header(HttpHeaders.UserAgent, UA)
            if (headers.keys.none { it.equals(HttpHeaders.Accept, true) }) header(HttpHeaders.Accept, "*/*")
            headers.forEach { (k, v) -> if (v.isNotBlank()) header(k, v) }
        }.execute { resp ->
            val code = resp.status.value
            val bytes = if (code in 200..299) {
                val src = resp.bodyAsChannel().readRemaining(maxBytes.toLong() + 1)
                val arr = src.readByteArray()
                if (arr.size > maxBytes) {
                    throw FetchException(FetchError.Parse, "文件过大（超过 ${maxBytes / 1024 / 1024}MB）")
                }
                arr
            } else ByteArray(0)
            RawResponse(code, bytes, resp.headers[HttpHeaders.ContentType], resp.call.request.url.toString(), headerMap(resp))
        }
    }

    /** 0.4.20 多端同步用：POST JSON 文本，返回原始响应（状态码不抛，调用方看 ok/msg）。 */
    suspend fun rawPost(
        url: String,
        jsonBody: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = 30_000
    ): RawResponse {
        return current().preparePost(url) {
            timeout {
                connectTimeoutMillis = timeoutMs
                socketTimeoutMillis = timeoutMs
                requestTimeoutMillis = timeoutMs * 2
            }
            header(HttpHeaders.UserAgent, UA)
            headers.forEach { (k, v) -> if (v.isNotBlank()) header(k, v) }
            setBody(TextContent(jsonBody, ContentType.Application.Json))
        }.execute { resp ->
            val bytes = resp.bodyAsChannel().readRemaining(MAX_TEXT_BYTES.toLong() + 1).readByteArray()
            RawResponse(resp.status.value, bytes, resp.headers[HttpHeaders.ContentType], resp.call.request.url.toString(), headerMap(resp))
        }
    }

    /** 表单 POST（解析站 api.php 这类 x-www-form-urlencoded 接口用），返回原始响应不抛状态码。 */
    suspend fun rawPostForm(
        url: String,
        formBody: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = 30_000
    ): RawResponse {
        return current().preparePost(url) {
            timeout {
                connectTimeoutMillis = timeoutMs
                socketTimeoutMillis = timeoutMs
                requestTimeoutMillis = timeoutMs * 2
            }
            header(HttpHeaders.UserAgent, UA)
            headers.forEach { (k, v) -> if (v.isNotBlank()) header(k, v) }
            setBody(TextContent(formBody, ContentType.Application.FormUrlEncoded))
        }.execute { resp ->
            val bytes = resp.bodyAsChannel().readRemaining(1024 * 1024L + 1).readByteArray()
            RawResponse(resp.status.value, bytes, resp.headers[HttpHeaders.ContentType], resp.call.request.url.toString(), headerMap(resp))
        }
    }

    /**
     * 0.4.34 资源库：任意方法（WebDAV PROPFIND、Emby 登录 POST 等），状态码不抛。[body] 为 null 不带请求体。
     * 不打日志（请求头里可能有 Authorization）。
     */
    suspend fun rawRequest(
        method: String,
        url: String,
        body: String? = null,
        contentType: ContentType = ContentType.Application.Json,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = 20_000,
        maxBytes: Int = MAX_TEXT_BYTES,
    ): RawResponse {
        return current().prepareRequest(url) {
            this.method = io.ktor.http.HttpMethod(method)
            timeout {
                connectTimeoutMillis = timeoutMs
                socketTimeoutMillis = timeoutMs
                requestTimeoutMillis = timeoutMs * 2
            }
            if (headers.keys.none { it.equals(HttpHeaders.UserAgent, true) }) header(HttpHeaders.UserAgent, UA)
            headers.forEach { (k, v) -> if (v.isNotBlank()) header(k, v) }
            if (body != null) setBody(TextContent(body, contentType))
        }.execute { resp ->
            val arr = resp.bodyAsChannel().readRemaining(maxBytes.toLong() + 1).readByteArray()
            if (arr.size > maxBytes) throw FetchException(FetchError.Parse, "响应过大（超过 ${maxBytes / 1024 / 1024}MB）")
            RawResponse(resp.status.value, arr, resp.headers[HttpHeaders.ContentType], resp.call.request.url.toString(), headerMap(resp))
        }
    }

    /** 带错误分类的文本 GET（VodClient.getTextResult）。 */
    suspend fun getTextResult(url: String, timeoutMs: Long = 30_000, ua: String = ""): Result<String> = try {
        val r = rawGet(url, timeoutMs, MAX_TEXT_BYTES, if (ua.isNotBlank()) mapOf(HttpHeaders.UserAgent to ua) else emptyMap())
        if (r.code !in 200..299) Result.failure(FetchException(FetchError.Http, "服务器回了 HTTP ${r.code}"))
        else {
            // 0.4.1：没标 charset 时先严格 UTF-8，解不出按 GBK/GB18030（旧 iOS LivePlaylistFetcher.decode 同款）；
            // 没标 Content-Encoding 的 gzip 文件自己解（旧 WPF MaybeGunzip 同款，只认魔数）。
            val bytes = maybeGunzip(r.bytes)
            val text = charsetOf(r.contentType)?.let { decodeWithCharset(bytes, it) } ?: decodeText(bytes)
            if (text.isBlank()) Result.failure(FetchException(FetchError.Empty, "服务器回了空内容（HTTP ${r.code}）")) else Result.success(text)
        }
    } catch (e: CancellationException) {
        if (isTimeout(e)) Result.failure(FetchException(FetchError.Network, "连接超时")) else throw e
    } catch (e: FetchException) {
        Result.failure(e)
    } catch (e: Throwable) {
        Result.failure(mapNetworkError(e))
    }

    /**
     * 取回原始字节（订阅可能是 GBK）。ua 非空时用订阅自带的 UA（12.4 遗留），空时默认 UA。
     * 来源 VodClient.fetchBytesResult。
     */
    suspend fun fetchBytesResult(url: String, ua: String = "", maxBytes: Int = DEFAULT_MAX_BYTES, timeoutMs: Long = 30_000): Result<ByteArray> = try {
        val r = rawGet(url, timeoutMs, maxBytes, if (ua.isNotBlank()) mapOf(HttpHeaders.UserAgent to ua) else emptyMap())
        if (r.code !in 200..299) Result.failure(FetchException(FetchError.Http, "服务器回了 HTTP ${r.code}"))
        else if (r.bytes.isEmpty()) Result.failure(FetchException(FetchError.Empty, "服务器回了空内容"))
        else Result.success(maybeGunzip(r.bytes))
    } catch (e: CancellationException) {
        if (isTimeout(e)) Result.failure(FetchException(FetchError.Network, "连接超时")) else throw e
    } catch (e: FetchException) {
        Result.failure(e)
    } catch (e: Throwable) {
        Result.failure(mapNetworkError(e))
    }

    /** Ktor 超时异常（不同版本里有的是 CancellationException 子类、有的是 IOException 子类）。 */
    private fun isTimeout(e: Throwable): Boolean =
        e::class.simpleName in setOf("HttpRequestTimeoutException", "ConnectTimeoutException", "SocketTimeoutException")

    /** Content-Type 里的 charset（审查第 44 条）。 */
    fun charsetOf(contentType: String?): String? {
        if (contentType.isNullOrBlank()) return null
        val m = Regex("charset\\s*=\\s*\"?([A-Za-z0-9._-]+)", RegexOption.IGNORE_CASE).find(contentType) ?: return null
        return m.groupValues[1]
    }

    /** 网络异常 → 带真实原因的 FetchException（只做分类与文案）。 */
    fun mapNetworkError(e: Throwable): FetchException {
        val detail = describePlatformNetworkError(e) ?: when {
            isTimeout(e) -> "连接超时"
            else -> {
                val name = e::class.simpleName ?: "Exception"
                val msg = (e.message ?: "").trim().replace(Regex("\\s+"), " ").take(80)
                if (msg.isEmpty()) name else "$name：$msg"
            }
        }
        return FetchException(FetchError.Network, detail)
    }
}
