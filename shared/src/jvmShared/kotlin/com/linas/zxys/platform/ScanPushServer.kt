package com.linas.zxys.platform

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * 扫码推送的局域网小服务（旧版 ui/ScanPushServer.kt，Task 11 + 审查安全修复，逻辑照搬）：
 * GET /<token>/ 给手机一个粘贴表单页，POST /<token>/push 收文本 → [onText]（导入），回结果页。
 * 只在导入页打开时跑；端口 9978 起，被占就 +1。安卓与桌面共用（jvmShared）。
 */
class ScanPushServer(
    private val onText: suspend (String) -> String,
    private val onResult: (String) -> Unit = {}
) : ScanPushHandle {
    var port: Int = -1
        private set
    val token: String = newToken()
    val pathPrefix: String get() = "/$token/"
    @Volatile private var server: ServerSocket? = null
    @Volatile private var running = false
    @Volatile private var pool: ExecutorService? = null

    override var url: String = ""
        private set

    /** 起服务：返回实际端口，-1 表示起不来（9978–9998 全被占）。 */
    fun tryStart(): Int {
        for (p in 9978..9998) {
            try {
                val s = ServerSocket(p)
                server = s
                port = p
                running = true
                val exec = Executors.newFixedThreadPool(4)
                pool = exec
                thread(name = "scan-push", isDaemon = true) { acceptLoop(s, exec) }
                url = lanIpv4()?.let { "http://$it:$p$pathPrefix" } ?: ""
                return p
            } catch (_: Exception) {
            }
        }
        return -1
    }

    override fun stop() {
        running = false
        try { server?.close() } catch (_: Exception) { }
        server = null
        try { pool?.shutdownNow() } catch (_: Exception) { }
        pool = null
        port = -1
    }

    override fun qrMatrix(): Array<BooleanArray>? = qrMatrixOf(url)

    private fun acceptLoop(s: ServerSocket, exec: ExecutorService) {
        while (running) {
            try {
                val client = s.accept()
                try {
                    exec.execute { handle(client) }
                } catch (_: Throwable) {
                    // 线程池已关（stop 了）：直接丢掉连接。
                    try { client.close() } catch (_: Exception) { }
                }
            } catch (_: Throwable) {
                break
            }
        }
    }

    private fun handle(client: Socket) {
        try {
            client.soTimeout = 10_000
            val input = BufferedInputStream(client.getInputStream())
            val out = client.getOutputStream()
            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(" ")
            val method = parts.getOrNull(0) ?: ""
            // 微信会给地址加 ?from=... 之类的参数：先去掉 query 再匹配。
            val path = (parts.getOrNull(1) ?: "/").substringBefore('?')
            var contentLength = 0L
            var host = ""
            var origin: String? = null
            var headerCount = 0
            while (true) {
                val l = readAsciiLine(input) ?: break
                if (l.isEmpty()) break
                if (++headerCount > MAX_HEADERS) {
                    sendText(out, 431, "Request Header Fields Too Large", "Too many headers")
                    return
                }
                val name = l.substringBefore(':').trim()
                val value = l.substringAfter(':', "").trim()
                when {
                    name.equals("Content-Length", ignoreCase = true) -> contentLength = value.toLongOrNull() ?: -1L
                    name.equals("Host", ignoreCase = true) -> host = value
                    name.equals("Origin", ignoreCase = true) -> origin = value
                }
            }
            if (!hostAllowed(host, origin)) {
                sendText(out, 403, "Forbidden", "Forbidden")
                return
            }
            val formPath = pathPrefix
            val pushPath = pathPrefix + "push"
            if (method == "GET" && (path == formPath || path == formPath.trimEnd('/'))) {
                sendHtml(out, 200, "OK", FORM_HTML.replace("{{ACTION}}", pushPath))
            } else if (method == "POST" && path == pushPath) {
                if (contentLength < 0 || contentLength > MAX_BODY) {
                    sendHtml(out, 413, "Payload Too Large", RESULT_HTML.replace("{{RESULT}}", "内容太大（上限 2MB）").replace("{{BACK}}", formPath))
                    return
                }
                val body = readBytes(input, contentLength.toInt())
                val form = String(body, StandardCharsets.UTF_8)
                val rawText = form.split("&")
                    .firstOrNull { it.startsWith("text=") }
                    ?.substringAfter("text=")
                val text: String? = try {
                    rawText?.let { URLDecoder.decode(it, "UTF-8") } ?: ""
                } catch (_: IllegalArgumentException) {
                    null
                }
                val result = when {
                    text == null -> "内容格式不对（编码有误），请重新粘贴"
                    text.isBlank() -> "先粘贴点东西"
                    !running -> "电视上的导入弹窗已关闭，没有导入"
                    else -> {
                        // ImportStore 是 suspend 函数，这里在后台线程跑：runBlocking 桥一下
                        //（服务线程本来就是后台线程，不占 UI）。同一服务内的导入串行，
                        // 手机连点两次提交也不会两条线程同时写 Stores。
                        synchronized(importLock) {
                            kotlinx.coroutines.runBlocking { onText(text) }
                        }
                    }
                }
                val html = RESULT_HTML.replace("{{RESULT}}", escapeHtml(result)).replace("{{BACK}}", formPath)
                sendHtml(out, 200, "OK", html)
                if (running) onResult(result)
            } else {
                sendText(out, 404, "Not Found", "Not Found")
            }
        } catch (_: Throwable) {
            // 连接断了、超时、OOM 等一律丢掉这条连接，不崩进程。
        } finally {
            try { client.close() } catch (_: Exception) { }
        }
    }

    /** Host 必须是 IPv4 字面量（可带端口），防 DNS rebinding；带 Origin 时其主机:端口须与 Host 一致。 */
    private fun hostAllowed(host: String, origin: String?): Boolean {
        if (host.isEmpty()) return false
        val hostOnly = host.substringBefore(':')
        if (!IPV4.matches(hostOnly)) return false
        if (origin == null) return true
        if (origin == "null") return false
        val o = origin.substringAfter("://", "")
        return o.equals(host, ignoreCase = true)
    }

    private fun sendHtml(out: OutputStream, code: Int, reason: String, html: String) {
        val bytes = html.toByteArray(StandardCharsets.UTF_8)
        out.write("HTTP/1.1 $code $reason\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun sendText(out: OutputStream, code: Int, reason: String, text: String) {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        out.write("HTTP/1.1 $code $reason\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun escapeHtml(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;")

    private val importLock = Any()

    companion object {
        /** body 上限 2MB（大 JSON 配置也够用）。 */
        private const val MAX_BODY = 2L * 1024 * 1024
        private const val MAX_LINE = 8 * 1024
        private const val MAX_HEADERS = 64
        private val IPV4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

        private fun newToken(): String {
            val bytes = ByteArray(9)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        }

        /** 按字节读一行 HTTP 头（到 \n，去掉 \r），超过 MAX_LINE 抛异常；流结束且没读到东西返 null。 */
        private fun readAsciiLine(input: InputStream): String? {
            val buf = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) {
                    return if (buf.size() == 0) null else buf.toString("ISO-8859-1").trimEnd('\r')
                }
                if (b == '\n'.code) break
                buf.write(b)
                if (buf.size() > MAX_LINE) throw IllegalStateException("header line too long")
            }
            return buf.toString("ISO-8859-1").trimEnd('\r')
        }

        /** 按字节读 body，最多 len 字节（len 已校验 ≤ MAX_BODY）；对端提前断开就返回读到的部分。 */
        private fun readBytes(input: InputStream, len: Int): ByteArray {
            val buf = ByteArray(len)
            var read = 0
            while (read < len) {
                val n = input.read(buf, read, len - read)
                if (n <= 0) break
                read += n
            }
            return if (read == len) buf else buf.copyOf(read)
        }

        private const val FORM_HTML = """<!DOCTYPE html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>推送到电视</title></head><body style="font-family:sans-serif;padding:16px"><h2>推送到电视</h2><p>粘贴点播源 / 直播订阅 / 采集接口的链接或 JSON，点提交，电视上就会导入。可一次贴多行批量导入，一行一个，行首可写名字，如：非凡,https://api.ffzyapi.com/api.php/provide/vod/</p><form method="post" action="{{ACTION}}" accept-charset="utf-8"><textarea name="text" rows="8" autocorrect="off" autocapitalize="off" autocomplete="off" spellcheck="false" style="width:100%;font-size:16px" placeholder="粘贴链接或 JSON"></textarea><br><br><button type="submit" style="font-size:18px;padding:10px 24px">提交</button></form></body></html>"""
        private const val RESULT_HTML = """<!DOCTYPE html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>推送结果</title></head><body style="font-family:sans-serif;padding:16px"><h2>推送结果</h2><p>{{RESULT}}</p><p><a href="{{BACK}}">再推一条</a></p></body></html>"""
    }
}


/** 二维码点阵（zxing）。 */
fun qrMatrixOf(content: String): Array<BooleanArray>? = try {
    if (content.isBlank()) null else {
        val m = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 1))
        Array(m.height) { y -> BooleanArray(m.width) { x -> m.get(x, y) } }
    }
} catch (_: Throwable) { null }

/**
 * 局域网 IPv4：枚举网卡找非 loopback IPv4（旧版 getWifiIp 的兜底分支；审查第 24 条：
 * 跳过没启用/虚拟/回环网卡，优先 wlan*、eth*、en*）。
 */
fun lanIpv4(): String? {
    try {
        val candidates = mutableListOf<Pair<String, String>>()
        val ifs = NetworkInterface.getNetworkInterfaces()
        while (ifs != null && ifs.hasMoreElements()) {
            val ni = ifs.nextElement()
            val usable = try { ni.isUp && !ni.isVirtual && !ni.isLoopback } catch (_: Exception) { false }
            if (!usable) continue
            val addrs = ni.inetAddresses
            while (addrs.hasMoreElements()) {
                val a = addrs.nextElement()
                if (a is Inet4Address && !a.isLoopbackAddress && !a.isLinkLocalAddress) {
                    val h = a.hostAddress
                    // 跳过 0.0.0.0 / 169.254.x.x：前者不可达，后者是没拿到 DHCP 时的自分配地址，
                    // 手机扫码打开必然连不上，电视上二维码更不能指向它们。
                    if (h != null && h != "0.0.0.0" && !h.startsWith("169.254.")) candidates += (ni.name ?: "") to h
                }
            }
        }
        fun isPrivate(h: String): Boolean {
            val parts = h.split('.').mapNotNull { it.toIntOrNull() }
            if (parts.size != 4) return false
            return parts[0] == 10 ||
                (parts[0] == 172 && parts[1] in 16..31) ||
                (parts[0] == 192 && parts[1] == 168) ||
                (parts[0] == 100 && parts[1] in 64..127) // CGNAT 100.64/10，局域网常见兜底
        }
        fun isPreferredIface(n: String) = n.startsWith("wlan") || n.startsWith("eth") || n.startsWith("en")
        // 优先：首选网卡(wlan/eth/en)上的私有地址 > 任意网卡私有地址 > 首选网卡任意地址 > 第一个
        val picked = candidates.firstOrNull { isPreferredIface(it.first) && isPrivate(it.second) }
            ?: candidates.firstOrNull { isPrivate(it.second) }
            ?: candidates.firstOrNull { isPreferredIface(it.first) }
            ?: candidates.firstOrNull()
        return picked?.second
    } catch (_: Exception) { }
    return null
}

/** 给 [ScanPush.start] 用的工厂。 */
fun startScanPushServer(onText: suspend (String) -> String): ScanPushHandle? {
    val s = ScanPushServer(onText)
    return if (s.tryStart() > 0) s else null
}
