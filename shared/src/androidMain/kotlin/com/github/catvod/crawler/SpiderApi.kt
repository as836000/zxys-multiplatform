package com.github.catvod.crawler

import android.util.Log
import com.github.catvod.net.Net
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 12.9：宿主提供的 TVBox jar 爬虫宿主 API。
 * jar（DexClassLoader 加载）链接时需要这个类存在，包名类名必须一字不差。
 * 方法签名按 Dex 的 method 表逐项对得上：
 * getAddress(Boolean) / getPort() / log(String) / multiReq(JsonArray) / webParse(String, String)。
 * JarEngine 建出爬虫实例后调 spider.initApi(SpiderApi())，XBPQ 的 I 字段就此接上——
 * 不接的话 XBPQ 的 multiReq/webParse 分支走 I==null 的兜底（能跑，但多线程并发拿不到）。
 *
 * 各方法的取舍（按 TVBox 宿主的常规语义，能委托给现有代码的就委托）：
 * - log：写 logcat。
 * - multiReq：真实现。入参是 [{url, data:{method, postType, headers, data}}]，
 *   出参是 [{content}] 的 JSON 串（XBPQ 只读 content 字段）。5 路并行、单条 20 秒超时，
 *   单条失败只填空串，不拖垮整批。
 * - getAddress / getPort：fix11 起报本地代理的真地址（http://127.0.0.1:PORT）与端口。
 * - webParse：返回空串（最小实现）。真实现需要一个本地 WebView 解析服务（TVBox 的做法：
 *   本地起 HTTP 服务、用 WebView 跑 JS 再回结果），那是一个独立功能，不在这一批里；
 *   只有播放地址需要 JS 求值（带 Jb/J 标记）的 XBPQ 源会走到这条路，那种地址目前解析不到。
 */
class SpiderApi {
    private val net = Net()

    // fix11：本地代理（LocalProxyServer，127.0.0.1:9978 起）已实现，报真地址/端口；起不来才是空串。
    fun getAddress(local: Boolean): String = com.linas.zxys.engine.LocalProxyServer.address()

    fun getPort(): String =
        com.linas.zxys.engine.LocalProxyServer.ensureStarted().let { if (it > 0) it.toString() else "" }

    // 审查第 18 条：jar 传进来的参数一律可空。
    fun log(msg: String?) {
        Log.d("SpiderApi", msg ?: "null")
    }

    fun multiReq(array: JsonArray?): String {
        val results = JsonArray()
        if (array == null) return Gson().toJson(results)
        val pool = Executors.newFixedThreadPool(5)
        try {
            val futures = (0 until array.size()).map { i ->
                pool.submit<String> {
                    try {
                        requestOne(array[i].asJsonObject)
                    } catch (_: Exception) {
                        ""
                    }
                }
            }
            // 审查第 39 条：按总截止时间等（之前逐个 get(20s)，N 个请求最坏要等 20s × 若干轮）。
            val deadline = System.currentTimeMillis() + 20_000L
            for (f in futures) {
                val content = try {
                    val left = deadline - System.currentTimeMillis()
                    if (left <= 0) {
                        if (f.isDone) f.get() else ""
                    } else {
                        f.get(left, TimeUnit.MILLISECONDS)
                    }
                } catch (_: Exception) {
                    ""
                }
                results.add(JsonObject().apply { addProperty("content", content) })
            }
        } finally {
            pool.shutdownNow()
        }
        return Gson().toJson(results)
    }

    fun webParse(url: String?, extra: String?): String = ""

    private fun requestOne(obj: JsonObject): String {
        val url = obj["url"]?.takeIf { it.isJsonPrimitive }?.asString ?: return ""
        val data = obj["data"]?.takeIf { it.isJsonObject }?.asJsonObject
        val method = data?.get("method")?.takeIf { it.isJsonPrimitive }?.asString?.uppercase() ?: "GET"
        val headers = mutableMapOf<String, String>()
        data?.get("headers")?.takeIf { it.isJsonObject }?.asJsonObject?.entrySet()?.forEach { (k, v) ->
            if (v.isJsonPrimitive) headers[k] = v.asString
        }
        // 审查第 16 条：postType 为 json 时按 application/json 发（对象/数组原样序列化）。
        val postType = data?.get("postType")?.takeIf { it.isJsonPrimitive }?.asString?.lowercase() ?: ""
        return if (method == "POST") {
            val bodyEl = data?.get("data")
            val (body, contentType) = when {
                bodyEl == null || bodyEl.isJsonNull -> "" to null
                postType == "json" -> (if (bodyEl.isJsonPrimitive) bodyEl.asString else bodyEl.toString()) to
                    "application/json; charset=utf-8"
                bodyEl.isJsonObject -> formEncode(bodyEl.asJsonObject) to
                    "application/x-www-form-urlencoded"
                bodyEl.isJsonPrimitive -> bodyEl.asString to null
                else -> bodyEl.toString() to null
            }
            net.post(url, headers, body, contentType)
        } else {
            // 审查第 16 条：GET 也带上解析好的 headers（Referer/Cookie），之前被丢掉。
            net.get(url, headers)
        }
    }

    private fun formEncode(obj: JsonObject): String {
        return obj.entrySet().joinToString("&") { (k, v) ->
            val value = if (v.isJsonPrimitive) v.asString else v.toString()
            URLEncoder.encode(k, "UTF-8") + "=" + URLEncoder.encode(value, "UTF-8")
        }
    }
}
