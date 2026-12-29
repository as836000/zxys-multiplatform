package com.linas.zxys.engine


import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 3期：从 androidMain 挪到 jvmShared（安卓 jar 代理 + 桌面请求头代理共用；日志走 jvmLog）。
 * fix11：TVBox / OK影视（FongMi）宿主同款的本地代理服务（127.0.0.1:9978 起）。
 *
 * 根因：fty.json 的 csp_T4Guard 等 Guard 爬虫 playerContent 回的是
 * `http://127.0.0.1:<port>/proxy?...`，port 由 jar 自己探测（FongMi spider 的 Proxy.adjustPort：
 * 依次请求 http://127.0.0.1:9978..9999/proxy?do=ck，回 "ok" 的就是宿主端口；探不到 port 留 -1）。
 * 我们 App 之前没有这个服务 → 地址是 127.0.0.1:-1 → VLC 立刻失败、自动换源死循环。
 *
 * 这里起一个最小 HTTP/1.1 服务（只绑回环），/proxy 请求按 FongMi Nano 的做法组参数：
 * query 参数（URL 解码）+ 请求头（名字小写，NanoHTTPD 同款）+ remote-addr，交给 [handler]
 * （JarEngine 接到 jar 的 com.github.catvod.spider.Proxy.proxy(Map) → Object[]）。
 * 回包 Object[]：{code:Int, mime:String, body:InputStream|ByteArray|String|null, headers:Map?}。
 * do=ck 直接回 "ok"（端口探测，不经过爬虫）。每个连接回完就关（Connection: close）。
 */
object LocalProxyServer {
    private const val TAG = "LocalProxy"
    const val FIRST_PORT = 9978
    // FongMi spider 的 adjustPort 只探 9978..9999，别超出这个范围。
    const val LAST_PORT = 9999
    private const val MAX_HEADER_BYTES = 64 * 1024
    private const val MAX_POST_BYTES = 4 * 1024 * 1024

    @Volatile
    var port: Int = -1
        private set

    /** /proxy 的真正处理者（JarEngine 设）；返回 null 表示没有 jar 接得住。 */
    @Volatile
    var handler: ((MutableMap<String, String>) -> Array<Any?>?)? = null

    /** 0.4.34 资源库（SMB / FTP）流：`/proxy/…?do=lib&t=令牌`，参数 (query, Range 头, 是否 HEAD) → {code, mime, body, headers}。 */
    @Volatile
    var libHandler: ((Map<String, String>, String?, Boolean) -> Array<Any?>)? = null

    private var server: ServerSocket? = null

    /** fix13：jar 的 proxy() 调用最多等这么久（卡在 JNI/上游里时给 VLC 回 504，别让它无限等）。 */
    private const val HANDLER_TIMEOUT_MS = 25_000L
    /** fix13：回流时上游这么久一个字节都没读到 → 断开（VLC 读 HTTP 没超时，会一直卡画面）。
     *  只算“在等上游”的时间，VLC 暂停不读（写阻塞）不算。 */
    private const val UPSTREAM_IDLE_MS = 30_000L

    private val handlerPool: ThreadPoolExecutor by lazy {
        ThreadPoolExecutor(
            1, 64, 60L, TimeUnit.SECONDS, SynchronousQueue()
        ) { r -> Thread(r, "local-proxy-jar").apply { isDaemon = true } }
    }

    private val watchdog: java.util.concurrent.ScheduledExecutorService by lazy {
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "local-proxy-watch").apply { isDaemon = true }
        }
    }

    private val pool: ThreadPoolExecutor by lazy {
        ThreadPoolExecutor(
            2, 64, 60L, TimeUnit.SECONDS, SynchronousQueue()
        ) { r -> Thread(r, "local-proxy").apply { isDaemon = true } }
    }

    /** 懒启动；已经在跑就直接返回端口。起不来返回 -1（不抛）。 */
    @Synchronized
    fun ensureStarted(): Int {
        val s = server
        if (s != null && !s.isClosed && port > 0) return port
        val loopback = InetAddress.getByName("127.0.0.1")
        for (p in FIRST_PORT..LAST_PORT) {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(java.net.InetSocketAddress(loopback, p), 64)
                server = ss
                port = p
                Thread({ acceptLoop(ss) }, "local-proxy-accept").apply { isDaemon = true }.start()
                jvmLog(TAG, "本地代理已启动：http://127.0.0.1:$p")
                return p
            } catch (e: Exception) {
                // 端口被占（比如装了 OK影视且它正在跑）：换下一个。
            }
        }
        jvmLog(TAG, "本地代理起不来：$FIRST_PORT..$LAST_PORT 都被占用")
        port = -1
        return -1
    }

    /** `http://127.0.0.1:PORT`（无结尾斜杠，FongMi Server.getAddress 同款）；没起来时空串。 */
    fun address(): String {
        val p = ensureStarted()
        return if (p > 0) "http://127.0.0.1:$p" else ""
    }

    /** 兜底：爬虫在服务起来前算出的 127.0.0.1:-1 / localhost:-1 地址改成真端口。 */
    fun fixUrl(url: String): String {
        if (!url.contains(":-1")) return url
        val p = ensureStarted()
        if (p <= 0) return url
        return url.replace(Regex("""(?i)(://(?:127\.0\.0\.1|localhost|0\.0\.0\.0)):-1(?=[/?#]|$)"""), "$1:$p")
    }

    /**
     * 本机代理地址（http://127.0.0.1|localhost:合法端口/proxy…）：没有媒体后缀也算可播
     * （jar 的 /proxy 回的就是流或 m3u8），换源去重时整条地址（含 query）当键。
     */
    fun isLocalProxyUrl(url: String): Boolean {
        val m = PROXY_URL_RE.find(url.trim()) ?: return false
        val p = m.groupValues[2].toIntOrNull() ?: return false
        return p in 1..65535
    }

    private val PROXY_URL_RE =
        Regex("""^https?://(127\.0\.0\.1|localhost):(\d{1,5})/proxy(?:[/?#]|$)""", RegexOption.IGNORE_CASE)

    private fun acceptLoop(ss: ServerSocket) {
        while (!ss.isClosed) {
            val client = try {
                ss.accept()
            } catch (e: Exception) {
                if (ss.isClosed) break
                continue
            }
            try {
                pool.execute { serve(client) }
            } catch (_: RejectedExecutionException) {
                closeQuietly(client)
            }
        }
        synchronized(this) {
            if (server === ss) {
                server = null
                port = -1
            }
        }
    }

    private fun closeQuietly(c: java.io.Closeable?) {
        try {
            c?.close()
        } catch (_: Exception) {
        }
    }

    private fun serve(socket: Socket) {
        try {
            socket.soTimeout = 30_000
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream())
            val out = socket.getOutputStream()
            val req = ProxyHttp.parseRequest(input, MAX_HEADER_BYTES)
            if (req == null) {
                ProxyHttp.writeSimple(out, 400, "text/plain", "bad request", false)
                return
            }
            val isHead = req.method == "HEAD"
            if (req.method == "POST") {
                val len = req.headers["content-length"]?.trim()?.toLongOrNull() ?: 0L
                if (len in 1..MAX_POST_BYTES.toLong()) {
                    val body = ProxyHttp.readFully(input, len.toInt())
                    req.params["postData"] = String(body, Charsets.UTF_8)
                }
            }
            // 读完请求后取消读超时：回大文件时写可能很久（VLC 慢速消费）。
            socket.soTimeout = 0
            val path = req.path
            if (path == "/" || path.isEmpty()) {
                ProxyHttp.writeSimple(out, 200, "text/plain; charset=utf-8", "ok", isHead)
                return
            }
            if (!path.startsWith("/proxy")) {
                ProxyHttp.writeSimple(out, 404, "text/plain", "not found", isHead)
                return
            }
            // FongMi spider 的端口探测：直接回 ok，不经过爬虫（爬虫可能正在 init，别死锁）。
            if (req.params["do"] == "ck") {
                ProxyHttp.writeSimple(out, 200, "text/plain; charset=utf-8", "ok", isHead)
                return
            }
            // 0.4.34 资源库：不经过 jar（不受 25 秒 handler 超时限制，回的是带 Range 的大文件流）
            if (req.params["do"] == "lib") {
                val lh = libHandler
                val lrs = try {
                    lh?.invoke(req.params, req.headers["range"], isHead)
                } catch (e: Throwable) {
                    jvmLog(TAG, "资源库流打开失败：${e.javaClass.simpleName}")
                    ProxyHttp.writeSimple(out, 502, "text/plain; charset=utf-8", "library error", isHead)
                    return
                }
                if (lrs == null) { ProxyHttp.writeSimple(out, 404, "text/plain", "not found", isHead); return }
                val lw = ProxyHttp.Watch()
                val lt = watchdog.scheduleWithFixedDelay({
                    if (lw.isStuck(UPSTREAM_IDLE_MS)) { lw.abort(); closeQuietly(socket) }
                }, 5, 5, TimeUnit.SECONDS)
                try { ProxyHttp.writeResult(out, lrs, isHead, null, lw) } finally { lt.cancel(false) }
                return
            }
            val h = handler
            val rs = try {
                if (h == null) null else {
                    // fix13：带超时调 jar（以前同步无限等，jar 卡住 VLC 就卡住）。
                    val f = handlerPool.submit(java.util.concurrent.Callable { h.invoke(req.params) })
                    try {
                        f.get(HANDLER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    } catch (e: java.util.concurrent.TimeoutException) {
                        f.cancel(true)
                        jvmLog(TAG, "proxy 调用超时")
                        ProxyHttp.writeSimple(out, 504, "text/plain; charset=utf-8", "proxy timeout", isHead)
                        return
                    } catch (e: java.util.concurrent.ExecutionException) {
                        throw e.cause ?: e
                    }
                }
            } catch (e: Throwable) {
                jvmLog(TAG, "proxy 调用失败：$e")
                ProxyHttp.writeSimple(out, 500, "text/plain; charset=utf-8", "proxy error: ${e.javaClass.simpleName}", isHead)
                return
            }
            if (rs == null || rs.isEmpty()) {
                ProxyHttp.writeSimple(out, 404, "text/plain; charset=utf-8", "no proxy handler", isHead)
                return
            }
            val watch = ProxyHttp.Watch()
            val task = watchdog.scheduleWithFixedDelay({
                if (watch.isStuck(UPSTREAM_IDLE_MS)) {
                    jvmLog(TAG, "上游 ${UPSTREAM_IDLE_MS / 1000} 秒没数据，断开让播放器重连")
                    watch.abort()
                    closeQuietly(socket)
                }
            }, 5, 5, TimeUnit.SECONDS)
            try {
                ProxyHttp.writeResult(out, rs, isHead, req.headers["range"], watch)
            } finally {
                task.cancel(false)
            }
        } catch (_: Throwable) {
            // 客户端断开（VLC seek 时常见）等：静默。
        } finally {
            closeQuietly(socket)
        }
    }
}

/** fix11：本地代理的 HTTP 解析/回写（纯 JVM，不依赖 Android，方便单测）。 */
object ProxyHttp {
    class Request(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val params: MutableMap<String, String>
    )

    /** 读请求行 + 请求头到空行为止；params = query（解码）+ 请求头（小写名）+ remote-addr。 */
    fun parseRequest(input: InputStream, maxBytes: Int): Request? {
        val buf = ByteArrayOutputStream()
        var lastWasLf = false
        while (true) {
            val b = input.read()
            if (b < 0) {
                if (buf.size() == 0) return null
                break
            }
            buf.write(b)
            if (buf.size() > maxBytes) return null
            if (b == '\n'.code) {
                if (lastWasLf) break
                lastWasLf = true
            } else if (b != '\r'.code) {
                lastWasLf = false
            }
        }
        val text = String(buf.toByteArray(), Charsets.ISO_8859_1)
        val lines = text.split("\n").map { it.trimEnd('\r') }
        val first = lines.firstOrNull()?.trim().orEmpty()
        val parts = first.split(" ").filter { it.isNotEmpty() }
        if (parts.size < 2) return null
        val method = parts[0].uppercase()
        var target = parts[1]
        // 绝对形式 http://host:port/path?x
        if (target.startsWith("http://", true) || target.startsWith("https://", true)) {
            val i = target.indexOf('/', target.indexOf("://") + 3)
            target = if (i < 0) "/" else target.substring(i)
        }
        val q = target.indexOf('?')
        val rawPath = if (q < 0) target else target.substring(0, q)
        val query = if (q < 0) "" else target.substring(q + 1)
        val headers = LinkedHashMap<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isEmpty()) continue
            val c = line.indexOf(':')
            if (c <= 0) continue
            val name = line.substring(0, c).trim().lowercase()
            val value = line.substring(c + 1).trim()
            // 头里可能是 UTF-8 字节（ISO_8859_1 读进来的）：还原一下。
            headers[name] = String(value.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
        }
        val params = HashMap<String, String>()
        params.putAll(parseQuery(query))
        // FongMi：params.putAll(session.getHeaders())——头名小写，覆盖同名 query。
        params.putAll(headers)
        params["remote-addr"] = "127.0.0.1"
        params["http-client-ip"] = "127.0.0.1"
        return Request(method, decode(rawPath), headers, params)
    }

    fun parseQuery(query: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        if (query.isEmpty()) return out
        for (pair in query.split("&")) {
            if (pair.isEmpty()) continue
            val e = pair.indexOf('=')
            val k = decode(if (e < 0) pair else pair.substring(0, e)).trim()
            val v = if (e < 0) "" else decode(pair.substring(e + 1))
            if (k.isNotEmpty()) out[k] = v
        }
        return out
    }

    private fun decode(s: String): String = try {
        URLDecoder.decode(s, "UTF-8")
    } catch (_: Exception) {
        s
    }

    fun readFully(input: InputStream, len: Int): ByteArray {
        val out = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = input.read(out, off, len - off)
            if (n < 0) break
            off += n
        }
        return if (off == len) out else out.copyOf(off)
    }

    fun reason(code: Int): String = when (code) {
        200 -> "OK"
        204 -> "No Content"
        206 -> "Partial Content"
        301 -> "Moved Permanently"
        302 -> "Found"
        303 -> "See Other"
        304 -> "Not Modified"
        307 -> "Temporary Redirect"
        308 -> "Permanent Redirect"
        400 -> "Bad Request"
        403 -> "Forbidden"
        404 -> "Not Found"
        416 -> "Range Not Satisfiable"
        500 -> "Internal Server Error"
        502 -> "Bad Gateway"
        else -> "Status"
    }

    fun writeSimple(out: OutputStream, code: Int, mime: String, body: String, head: Boolean) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n")
        sb.append("Content-Type: ").append(mime).append("\r\n")
        sb.append("Content-Length: ").append(bytes.size).append("\r\n")
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
        if (!head) out.write(bytes)
        out.flush()
    }

    /** fix13：回流看门狗——只在“等上游 read”时计时；abort 关掉上游流把卡住的 read 顶出来。 */
    class Watch {
        @Volatile var readingSince = 0L
        @Volatile var stream: InputStream? = null
        fun isStuck(limitMs: Long): Boolean {
            val t = readingSince
            return t > 0L && System.currentTimeMillis() - t >= limitMs
        }
        fun abort() {
            try { stream?.close() } catch (_: Exception) { }
        }
    }

    /** 解析 `bytes=a-b` / `bytes=a-`（只认单段）；返回 (start, endInclusive 或 -1)。 */
    fun parseRange(range: String?): Pair<Long, Long>? {
        val r = range?.trim() ?: return null
        if (!r.startsWith("bytes=", true)) return null
        val spec = r.substring(6).trim()
        if (spec.contains(',')) return null
        val dash = spec.indexOf('-')
        if (dash <= 0) return null
        val a = spec.substring(0, dash).trim().toLongOrNull() ?: return null
        val bStr = spec.substring(dash + 1).trim()
        val b = if (bStr.isEmpty()) -1L else bStr.toLongOrNull() ?: return null
        if (a < 0 || (b >= 0 && b < a)) return null
        return a to b
    }

    private fun skipFully(input: InputStream, n: Long): Boolean {
        var left = n
        val buf = ByteArray(64 * 1024)
        while (left > 0) {
            val skipped = input.skip(left)
            if (skipped > 0) { left -= skipped; continue }
            val r = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (r < 0) return false
            left -= r
        }
        return true
    }

    /**
     * 按 FongMi 的 Object[] 约定回写：{code, mime, body, headers?}。
     * fix13：VLC 发了 Range、jar 却回 200 整段且总长已知时，这里补做 206（跳过前面的字节），
     * 并在总长已知时报 Accept-Ranges——以前 VLC 拿到的是从头开始的数据却当成从断点开始，
     * 续播/拖动后花屏卡住；不报 Accept-Ranges 时 VLC 认为不能 seek，断点续播直接失败。
     */
    fun writeResult(out: OutputStream, rs: Array<Any?>, head: Boolean, rangeHeader: String? = null, watch: Watch? = null) {
        val code = (rs.getOrNull(0) as? Number)?.toInt()
            ?: (rs.getOrNull(0) as? String)?.trim()?.toIntOrNull()
            ?: 500
        val mime = (rs.getOrNull(1) as? String)?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
        val bodyObj = rs.getOrNull(2)
        val extra = LinkedHashMap<String, String>()
        (rs.getOrNull(3) as? Map<*, *>)?.forEach { (k, v) ->
            val key = k?.toString()?.trim().orEmpty()
            if (key.isNotEmpty() && v != null) extra[key] = v.toString()
        }
        var stream: InputStream? = null
        var length: Long = -1
        when (bodyObj) {
            is InputStream -> stream = bodyObj
            is ByteArray -> {
                stream = ByteArrayInputStream(bodyObj); length = bodyObj.size.toLong()
            }
            is String -> {
                val b = bodyObj.toByteArray(Charsets.UTF_8)
                stream = ByteArrayInputStream(b); length = b.size.toLong()
            }
            null -> length = 0
            else -> {
                val b = bodyObj.toString().toByteArray(Charsets.UTF_8)
                stream = ByteArrayInputStream(b); length = b.size.toLong()
            }
        }
        var outCode = code
        var limit = -1L
        val jarLen = extra.entries.firstOrNull { it.key.equals("content-length", true) }?.value?.trim()?.toLongOrNull()
        val totalLen = if (length >= 0) length else jarLen ?: -1L
        val range = parseRange(rangeHeader)
        var contentRange: String? = null
        if (code == 200 && stream != null && totalLen > 0 && range != null && !head &&
            extra.keys.none { it.equals("content-range", true) }) {
            val start = range.first
            val end = if (range.second in 0 until totalLen) range.second else totalLen - 1
            if (start >= totalLen) {
                try { stream.close() } catch (_: Exception) { }
                val sb = StringBuilder()
                sb.append("HTTP/1.1 416 ").append(reason(416)).append("\r\n")
                sb.append("Content-Range: bytes */").append(totalLen).append("\r\n")
                sb.append("Content-Length: 0\r\nConnection: close\r\n\r\n")
                out.write(sb.toString().toByteArray(Charsets.UTF_8))
                out.flush()
                return
            }
            if (start == 0L || skipFully(stream, start)) {
                outCode = 206
                limit = end - start + 1
                contentRange = "bytes $start-$end/$totalLen"
            }
        }
        if (outCode == 206 && contentRange != null) {
            extra.keys.filter { it.equals("content-length", true) || it.equals("content-range", true) }.forEach { extra.remove(it) }
            length = limit
        }
        watch?.stream = stream
        try {
            val sb = StringBuilder()
            sb.append("HTTP/1.1 ").append(outCode).append(' ').append(reason(outCode)).append("\r\n")
            if (contentRange != null) sb.append("Content-Range: ").append(contentRange).append("\r\n")
            if ((outCode == 200 && totalLen > 0 || outCode == 206) && extra.keys.none { it.equals("accept-ranges", true) }) {
                sb.append("Accept-Ranges: bytes\r\n")
            }
            val lowerKeys = extra.keys.map { it.lowercase() }.toSet()
            if ("content-type" !in lowerKeys) sb.append("Content-Type: ").append(mime).append("\r\n")
            for ((k, v) in extra) {
                val lk = k.lowercase()
                // 连接管理头由我们定；Content-Length 只在 body 长度未知时用 jar 给的。
                if (lk == "connection" || lk == "transfer-encoding" || lk == "keep-alive") continue
                if (lk == "content-length" && length >= 0) continue
                sb.append(k).append(": ").append(v.replace("\r", "").replace("\n", "")).append("\r\n")
            }
            if (length >= 0) sb.append("Content-Length: ").append(length).append("\r\n")
            if ("access-control-allow-origin" !in lowerKeys) sb.append("Access-Control-Allow-Origin: *\r\n")
            sb.append("Connection: close\r\n\r\n")
            out.write(sb.toString().toByteArray(Charsets.UTF_8))
            out.flush()
            if (!head && stream != null && outCode != 304 && outCode != 204) {
                val buffer = ByteArray(64 * 1024)
                var left = limit
                while (limit < 0 || left > 0) {
                    val want = if (limit < 0) buffer.size else minOf(buffer.size.toLong(), left).toInt()
                    watch?.readingSince = System.currentTimeMillis()
                    val n = stream.read(buffer, 0, want)
                    watch?.readingSince = 0L
                    if (n < 0) break
                    if (n > 0) {
                        out.write(buffer, 0, n)
                        if (limit >= 0) left -= n
                    }
                }
            }
            out.flush()
        } finally {
            try {
                stream?.close()
            } catch (_: Exception) {
            }
        }
    }
}
