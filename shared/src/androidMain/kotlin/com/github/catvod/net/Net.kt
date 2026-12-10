package com.github.catvod.net

import com.linas.zxys.engine.TlsTrust
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 12.9：宿主提供的 TVBox jar 爬虫网络层。
 * jar（DexClassLoader 加载）链接时需要这个类存在，包名类名必须一字不差。
 * 方法签名按 Dex 的 method 表：get(String)、get(String, Int)、sleep(Long)。
 * Spider 基类上的 net 字段（Dex 里有 Spider.net 的字段引用）默认就指向一个 Net 实例，
 * jar 里的 JS 引擎（merge/js/）拿到它做 HTTP。
 * 失败时抛 IOException（TVBox 同款语义），绝不返回 null——调用方有 .contains() 这类直接取值，
 * 返回 null 会在 jar 里 NPE。
 * 注意：这里走默认系统证书库，没接 TlsTrust 的内置根；若某个爬虫站的证书在老设备上不认，
 * 下一步是把 TlsTrust 的 SSLContext 接进来（见 SpiderApi 的注释）。
 */
class Net {
    // 审查第 17 条：OkHttpClient 进程内共享一个（之前每个 Spider 实例各 new 一个，
    // 上百个源就是上百套连接池/Dispatcher/线程）。
    // 审查第 33 条：接上 TlsTrust 的“系统库 + 内置根”，老盒子上 jar 也认 Let's Encrypt/GTS 站点。
    companion object {
        private val sharedClient: OkHttpClient by lazy {
            val builder = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .followRedirects(true)
            try {
                val factory = TlsTrust.socketFactory()
                val tm = TlsTrust.trustManager()
                if (factory != null && tm != null) builder.sslSocketFactory(factory, tm)
            } catch (_: Throwable) {
                // 接不上就走系统默认，不影响联网。
            }
            builder.build()
        }
    }

    private val client: OkHttpClient get() = sharedClient

    private val browserUa =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    // 审查第 18 条：jar 传进来的参数一律可空；url 为空时抛 IOException（与失败语义一致）。
    fun get(url: String?): String = get(url, 15000)

    fun get(url: String?, timeout: Int): String {
        val request = Request.Builder().url(requireUrl(url)).header("User-Agent", browserUa).build()
        return execute(request, timeout)
    }

    /** 审查第 16 条：带请求头的 GET（SpiderApi.multiReq 用；Dex 不直接调，多一个重载不影响链接）。 */
    fun get(url: String?, headers: Map<String, String>?): String {
        val builder = Request.Builder().url(requireUrl(url)).header("User-Agent", browserUa)
        headers?.forEach { (k, v) -> builder.header(k, v) }
        return execute(builder.build(), 15000)
    }

    private fun requireUrl(url: String?): String {
        val u = url?.trim().orEmpty()
        if (u.isEmpty()) throw IOException("url 为空")
        return u
    }

    /** SpiderApi.multiReq 用的 POST（Dex 不直接调，多一个方法不影响链接）。 */
    fun post(url: String?, headers: Map<String, String>?, body: String?, contentType: String?): String {
        val builder = Request.Builder().url(requireUrl(url)).header("User-Agent", browserUa)
        headers?.forEach { (k, v) -> builder.header(k, v) }
        val mediaType = contentType?.toMediaTypeOrNull()
        builder.post((body ?: "").toRequestBody(mediaType))
        return execute(builder.build(), 15000)
    }

    private fun execute(request: Request, timeout: Int): String {
        // newBuilder 与原 client 共用连接池/调度器，只改超时，开销很小。
        val call = client.newBuilder()
            .connectTimeout(timeout.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(timeout.toLong(), TimeUnit.MILLISECONDS)
            .build().newCall(request)
        call.execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} ${request.url}")
            return resp.body?.string() ?: ""
        }
    }

    fun sleep(millis: Long) {
        try {
            Thread.sleep(millis)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
