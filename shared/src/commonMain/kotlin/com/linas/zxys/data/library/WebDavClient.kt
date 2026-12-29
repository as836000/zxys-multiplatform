package com.linas.zxys.data.library

import com.linas.zxys.data.Http
import com.linas.zxys.data.XmlHandler
import com.linas.zxys.data.XmlLite
import com.linas.zxys.data.decodeText
import io.ktor.http.ContentType

/** 给用户看的资源库错误（文案里不带密码）。 */
class LibException(msg: String) : Exception(msg)

object LibUrl {
    private const val HEX = "0123456789ABCDEF"

    /** 路径段百分号编码（UTF-8；保留 RFC 3986 非保留字符）。中文、空格、#、? 都编码。 */
    fun encodeSegment(s: String): String {
        val sb = StringBuilder()
        for (b in s.encodeToByteArray()) {
            val c = b.toInt() and 0xFF
            val ch = c.toChar()
            if (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' || ch == '.' || ch == '_' || ch == '~') sb.append(ch)
            else { sb.append('%'); sb.append(HEX[c shr 4]); sb.append(HEX[c and 0xF]) }
        }
        return sb.toString()
    }

    fun encodePath(path: String): String = path.split('/').filter { it.isNotEmpty() }.joinToString("/") { encodeSegment(it) }

    /** 百分号解码（UTF-8；坏序列原样留）。 */
    fun decode(s: String): String {
        if (!s.contains('%')) return s
        val out = ArrayList<Byte>(s.length)
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch == '%' && i + 2 < s.length) {
                val v = s.substring(i + 1, i + 3).toIntOrNull(16)
                if (v != null) { out.add(v.toByte()); i += 3; continue }
            }
            ch.toString().encodeToByteArray().forEach { out.add(it) }
            i++
        }
        return out.toByteArray().decodeToString()
    }

    /** http(s)://host:port（默认端口不写）。 */
    fun origin(s: LibServer): String {
        val scheme = if (s.https) "https" else "http"
        val p = s.effectivePort
        val def = if (s.https) 443 else 80
        return "$scheme://${s.host}" + (if (p != def) ":$p" else "")
    }

    /** WebDAV：起始路径 + 相对路径 → 完整地址。[dir] 为真时末尾补 /。 */
    fun webDav(s: LibServer, loc: String, dir: Boolean): String {
        val full = LibFiles.join(s.path, loc)
        val enc = encodePath(full)
        return origin(s) + "/" + enc + (if (dir && enc.isNotEmpty()) "/" else "")
    }

    /** Emby/Jellyfin 根（反代子路径时带上 path）。 */
    fun mediaBase(s: LibServer): String {
        val p = encodePath(s.path)
        return origin(s) + (if (p.isNotEmpty()) "/$p" else "")
    }
}

object WebDavClient {
    private const val PROPFIND_BODY =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?><d:propfind xmlns:d=\"DAV:\"><d:prop>" +
            "<d:displayname/><d:resourcetype/><d:getcontentlength/><d:getcontenttype/></d:prop></d:propfind>"

    suspend fun list(s: LibServer, loc: String): List<LibEntry> {
        val url = LibUrl.webDav(s, loc, dir = true)
        val r = Http.rawRequest(
            "PROPFIND", url, PROPFIND_BODY, ContentType.Application.Xml,
            LibAuth.webDavHeaders(s) + mapOf("Depth" to "1"),
        )
        when (r.code) {
            207, 200 -> {}
            401, 403 -> throw LibException("用户名或密码不对（HTTP ${r.code}）")
            404 -> throw LibException("路径不存在（HTTP 404）")
            405 -> throw LibException("这个地址不是 WebDAV（HTTP 405）")
            else -> throw LibException("服务器返回 HTTP ${r.code}")
        }
        val all = parseMultiStatus(decodeText(r.bytes), requestPath(url))
        return all.map { it.copy(loc = LibFiles.join(loc, it.name)) }
    }

    private fun requestPath(url: String): String = url.substringAfter("://").substringAfter('/', "").substringBefore('?')

    /** 一项 WebDAV 回包的解析结果（loc = 文件名，由调用方拼成相对路径）。 */
    fun parseMultiStatus(xml: String, requestPath: String): List<LibEntry> {
        val self = LibUrl.decode(requestPath).trim('/')
        val out = ArrayList<LibEntry>()
        var inResponse = false
        var first = true
        var href = ""; var display = ""; var isDir = false; var size = -1L
        val buf = StringBuilder()
        XmlLite.parse(xml, object : XmlHandler {
            override fun start(name: String, attrs: Map<String, String>) {
                val n = name.lowercase()
                when (n) {
                    "response" -> { inResponse = true; href = ""; display = ""; isDir = false; size = -1L }
                    "collection" -> if (inResponse) isDir = true
                }
                buf.clear()
            }

            override fun text(text: String) { if (inResponse) buf.append(text) }
            override fun end(name: String) {
                val n = name.lowercase()
                val t = buf.toString().trim()
                when (n) {
                    "href" -> if (inResponse && href.isEmpty()) href = t
                    "displayname" -> if (inResponse) display = t
                    "getcontentlength" -> if (inResponse) size = t.toLongOrNull() ?: -1L
                    "response" -> {
                        inResponse = false
                        val path = LibUrl.decode(href.substringAfter("://").let { if (href.contains("://")) it.substringAfter('/', "") else href })
                            .substringBefore('?').trim('/')
                        // 第一条通常是目录自己（反代后 href 前缀可能和请求的不一样：按「第一条、目录、同名」再认一次）
                        val selfLike = path == self || (first && isDir && self.isNotEmpty() && path.substringAfterLast('/') == self.substringAfterLast('/'))
                        first = false
                        if (!selfLike && !(self.isEmpty() && path.isEmpty())) {
                            val nm = path.substringAfterLast('/').ifBlank { display }
                            if (nm.isNotBlank()) out.add(LibEntry(nm, nm, isDir, if (isDir) -1 else size))
                        }
                    }
                }
                buf.clear()
            }
        })
        return out
    }
}
