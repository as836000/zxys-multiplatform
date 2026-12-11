package com.linas.zxys.cast

import com.linas.zxys.data.Http
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.content.TextContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/** SSDP 搜 AVTransport 渲染器，返回各设备描述 XML 的地址（LOCATION）。安卓/桌面 UDP 组播；iOS 无组播权限 → 空。 */
expect suspend fun ssdpSearch(timeoutMs: Long): List<String>

data class DlnaDevice(val name: String, val location: String, val controlUrl: String)

/**
 * 4期后备：DLNA（UPnP AVTransport）最简发送端——只推一个直链 + 播放/暂停/停止，不能换集、不能带请求头。
 * 给没装 ZXYS 的普通电视（小米/海信等自带投屏接收）。
 */
object Dlna {
    const val AVT = "urn:schemas-upnp-org:service:AVTransport:1"

    suspend fun discover(timeoutMs: Long = 3000): List<DlnaDevice> = coroutineScope {
        val locs = runCatching { ssdpSearch(timeoutMs) }.getOrDefault(emptyList()).distinct()
        locs.map { loc -> async { withTimeoutOrNull(4000) { describe(loc) } } }.awaitAll().filterNotNull().distinctBy { it.controlUrl }
    }

    suspend fun describe(location: String): DlnaDevice? = try {
        val r = Http.rawGet(location, 4000)
        if (r.code != 200) null else parseDescription(location, r.bytes.decodeToString())
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    /** 从设备描述里找 AVTransport 的 controlURL（相对地址按 URLBase / LOCATION 补全）。 */
    fun parseDescription(location: String, xml: String): DlnaDevice? {
        val name = tag(xml, "friendlyName") ?: "DLNA 设备"
        val services = Regex("<service>([\\s\\S]*?)</service>").findAll(xml).map { it.groupValues[1] }
        val avt = services.firstOrNull { (tag(it, "serviceType") ?: "").startsWith("urn:schemas-upnp-org:service:AVTransport") } ?: return null
        val ctl = tag(avt, "controlURL") ?: return null
        val base = tag(xml, "URLBase")?.trimEnd('/') ?: location.substringBefore("://") + "://" + location.substringAfter("://").substringBefore('/')
        val url = when {
            ctl.startsWith("http") -> ctl
            ctl.startsWith("/") -> base + ctl
            else -> "$base/$ctl"
        }
        return DlnaDevice(unescape(name), location, url)
    }

    private fun tag(xml: String, name: String): String? =
        Regex("<(?:\\w+:)?$name[^>]*>([\\s\\S]*?)</(?:\\w+:)?$name>").find(xml)?.groupValues?.get(1)?.trim()

    fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
    private fun unescape(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&amp;", "&")

    fun envelope(action: String, args: String): String =
        """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:$action xmlns:u="$AVT"><InstanceID>0</InstanceID>$args</u:$action></s:Body></s:Envelope>"""

    fun didl(title: String, url: String): String {
        val mime = if (url.contains(".m3u8", true)) "application/vnd.apple.mpegurl" else "video/mp4"
        return """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"><item id="0" parentID="-1" restricted="1"><dc:title>${escape(title)}</dc:title><upnp:class>object.item.videoItem</upnp:class><res protocolInfo="http-get:*:$mime:*">${escape(url)}</res></item></DIDL-Lite>"""
    }

    private suspend fun soap(dev: DlnaDevice, action: String, args: String) {
        val resp = Http.client.post(dev.controlUrl) {
            header("SOAPACTION", "\"$AVT#$action\"")
            setBody(TextContent(envelope(action, args), ContentType.parse("text/xml; charset=\"utf-8\"")))
        }
        if (resp.status.value !in 200..299) {
            val body = runCatching { resp.bodyAsText() }.getOrDefault("")
            val err = Regex("<errorDescription>(.*?)</errorDescription>").find(body)?.groupValues?.get(1)
            throw CastException("电视拒绝了 $action（HTTP ${resp.status.value}${err?.let { "：$it" } ?: ""}）")
        }
    }

    suspend fun play(dev: DlnaDevice, url: String, title: String) {
        soap(dev, "SetAVTransportURI", "<CurrentURI>${escape(url)}</CurrentURI><CurrentURIMetaData>${escape(didl(title, url))}</CurrentURIMetaData>")
        soap(dev, "Play", "<Speed>1</Speed>")
    }

    suspend fun resume(dev: DlnaDevice) = soap(dev, "Play", "<Speed>1</Speed>")
    suspend fun pause(dev: DlnaDevice) = soap(dev, "Pause", "")
    suspend fun stop(dev: DlnaDevice) = soap(dev, "Stop", "")

    /** DLNA 能不能推：本机代理地址（127.0.0.1）电视够不着；要请求头的流大概率播不了。 */
    fun problemOf(url: String, headers: Map<String, String>): String? = when {
        !url.startsWith("http") -> "不是 http 直链"
        Regex("^https?://(127\\.0\\.0\\.1|localhost)").containsMatchIn(url) -> "这是本机代理地址，DLNA 电视访问不到（用 ZXYS Cast 投到装了 ZXYS 的电视）"
        headers.keys.any { it.equals("Referer", true) || it.equals("Cookie", true) || it.equals("Authorization", true) } -> "这个片源要带请求头，DLNA 电视可能播不了"
        else -> null
    }
}
