package com.linas.zxys.data.library

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.linas.zxys.data.decodeUtf8Strict
import com.linas.zxys.data.decodeWithCharset
import com.linas.zxys.engine.LocalProxyServer
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 0.4.34 资源库：SMB（smbj，SMB2/3）与 FTP（自带小客户端）在安卓 / Mac / Windows 上的实现。
 * 播放 / 海报经本地代理 LocalProxyServer（127.0.0.1，`/proxy/v.<后缀>?do=lib&t=<令牌>`）：令牌只在本进程内存里对应
 *（资源 + 路径），地址和日志里都不出现账号密码；支持 Range（拖进度 / 断点续播）。
 */
actual object LibNative {
    actual val supportsSmb: Boolean = true
    actual val supportsFtp: Boolean = true

    actual fun list(s: LibServer, loc: String): List<LibEntry> = when (s.kind) {
        LibKind.Smb -> SmbAccess.list(s, loc)
        LibKind.Ftp -> FtpAccess.list(s, loc)
        else -> emptyList()
    }

    actual fun streamUrl(s: LibServer, loc: String): String? {
        if (s.kind != LibKind.Smb && s.kind != LibKind.Ftp) return null
        LibStreams.install()
        val base = LocalProxyServer.address()
        if (base.isEmpty()) return null
        val token = LibStreams.register(s, loc)
        val ext = LibFiles.ext(loc).filter { it.isLetterOrDigit() }.ifBlank { "bin" }
        return "$base/proxy/v.$ext?do=lib&t=$token"
    }
}

/** 本地代理里的资源库流：令牌 → (资源, 路径)。 */
internal object LibStreams {
    private val map = ConcurrentHashMap<String, Pair<LibServer, String>>()
    private val byKey = ConcurrentHashMap<String, String>()
    @Volatile private var installed = false

    fun register(s: LibServer, loc: String): String {
        val key = s.id + "\u0000" + s.hashCode() + "\u0000" + loc
        byKey[key]?.let { if (map.containsKey(it)) return it }
        val t = java.util.UUID.randomUUID().toString().replace("-", "")
        map[t] = s to loc
        byKey[key] = t
        return t
    }

    @Synchronized
    fun install() {
        if (installed) return
        LocalProxyServer.libHandler = { params, range, head -> serve(params, range, head) }
        installed = true
    }

    private fun mime(name: String): String = when (LibFiles.ext(name)) {
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "avi" -> "video/x-msvideo"
        "mov" -> "video/quicktime"
        "ts", "m2ts", "mts" -> "video/mp2t"
        "flv" -> "video/x-flv"
        "wmv" -> "video/x-ms-wmv"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        else -> "application/octet-stream"
    }

    /** 回 LocalProxyServer 约定的 {code, mime, body, headers}。 */
    fun serve(params: Map<String, String>, rangeHeader: String?, head: Boolean): Array<Any?> {
        val t = params["t"].orEmpty()
        val (s, loc) = map[t] ?: return arrayOf(404, "text/plain", "gone", null)
        val total = when (s.kind) {
            LibKind.Smb -> SmbAccess.size(s, loc)
            LibKind.Ftp -> FtpAccess.size(s, loc)
            else -> -1L
        }
        val range = com.linas.zxys.engine.ProxyHttp.parseRange(rangeHeader)
        val m = mime(loc)
        if (range == null || total <= 0) {
            if (head) return arrayOf(200, m, ByteArrayInputStream(ByteArray(0)), if (total > 0) mapOf("Content-Length" to total.toString()) else null)
            val st = open(s, loc, 0L)
            return arrayOf(200, m, st, if (total > 0) mapOf("Content-Length" to total.toString()) else null)
        }
        val start = range.first
        if (start >= total) return arrayOf(416, "text/plain", ByteArray(0), mapOf("Content-Range" to "bytes */$total"))
        val end = if (range.second in start until total) range.second else total - 1
        val len = end - start + 1
        val hdr = mapOf("Content-Range" to "bytes $start-$end/$total", "Content-Length" to len.toString())
        if (head) return arrayOf(206, m, ByteArrayInputStream(ByteArray(0)), hdr)
        return arrayOf(206, m, Bounded(open(s, loc, start), len), hdr)
    }

    private fun open(s: LibServer, loc: String, offset: Long): InputStream = when (s.kind) {
        LibKind.Smb -> SmbAccess.open(s, loc, offset)
        LibKind.Ftp -> FtpAccess.open(s, loc, offset)
        else -> ByteArrayInputStream(ByteArray(0))
    }

    private class Bounded(private val inner: InputStream, private var left: Long) : InputStream() {
        override fun read(): Int {
            if (left <= 0) return -1
            val r = inner.read()
            if (r >= 0) left--
            return r
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val n = inner.read(b, off, minOf(len.toLong(), left).toInt())
            if (n > 0) left -= n
            return n
        }
        override fun close() = inner.close()
    }
}

/* ---------------- SMB（smbj） ---------------- */

internal object SmbAccess {
    private class Handle(val client: SMBClient, val conn: Connection, val session: Session, val share: DiskShare) : Closeable {
        override fun close() {
            runCatching { share.close() }; runCatching { session.close() }; runCatching { conn.close() }; runCatching { client.close() }
        }
        val alive: Boolean get() = runCatching { conn.isConnected && share.isConnected }.getOrDefault(false)
    }

    private val handles = ConcurrentHashMap<String, Handle>()

    /** 路径栏「共享名/子目录」→ (共享名, 子目录)。 */
    fun splitShare(path: String): Pair<String, String> {
        val p = path.replace('\\', '/').trim('/')
        return p.substringBefore('/') to p.substringAfter('/', "")
    }

    private fun key(s: LibServer) = s.id + "|" + s.hashCode()

    private fun connect(s: LibServer): Handle {
        val (shareName, _) = splitShare(s.path)
        if (shareName.isBlank()) throw LibException("SMB 要在「路径」填共享名，如 movies 或 movies/电影")
        val cfg = SmbConfig.builder().withTimeout(20, TimeUnit.SECONDS).withSoTimeout(30, TimeUnit.SECONDS).build()
        val client = SMBClient(cfg)
        try {
            val conn = client.connect(s.host.trim('[', ']'), s.effectivePort)
            val session = if (s.useAuth) {
                val u = s.user.replace('/', '\\')
                val domain = if (u.contains('\\')) u.substringBefore('\\') else ""
                val user = u.substringAfter('\\')
                conn.authenticate(AuthenticationContext(user, s.password.toCharArray(), domain))
            } else {
                runCatching { conn.authenticate(AuthenticationContext.guest()) }.getOrNull()
                    ?: conn.authenticate(AuthenticationContext.anonymous())
            }
            val share = session.connectShare(shareName) as? DiskShare
                ?: throw LibException("「$shareName」不是文件共享")
            return Handle(client, conn, session, share)
        } catch (e: Throwable) {
            runCatching { client.close() }
            throw e
        }
    }

    private fun <T> withShare(s: LibServer, block: (DiskShare) -> T): T {
        val k = key(s)
        var h = handles[k]?.takeIf { it.alive }
        if (h == null) { h = connect(s); handles.put(k, h)?.close() }
        return try {
            block(h.share)
        } catch (e: LibException) {
            throw e
        } catch (e: Throwable) {
            // 连接断了：重连一次
            handles.remove(k)?.close()
            val h2 = connect(s)
            handles[k] = h2
            block(h2.share)
        }
    }

    private fun smbPath(s: LibServer, loc: String): String {
        val (_, sub) = splitShare(s.path)
        return LibFiles.join(sub, loc).replace('/', '\\')
    }

    fun list(s: LibServer, loc: String): List<LibEntry> = withShare(s) { share ->
        share.list(smbPath(s, loc)).mapNotNull { f ->
            val n = f.fileName
            if (n == "." || n == ".." || n.isEmpty()) return@mapNotNull null
            val dir = (f.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
            val hidden = (f.fileAttributes and FileAttributes.FILE_ATTRIBUTE_HIDDEN.value) != 0L
            if (hidden && n.startsWith(".")) return@mapNotNull null
            LibEntry(n, LibFiles.join(loc, n), dir, if (dir) -1 else f.endOfFile)
        }
    }

    fun size(s: LibServer, loc: String): Long = withShare(s) { share ->
        share.getFileInformation(smbPath(s, loc)).standardInformation.endOfFile
    }

    fun open(s: LibServer, loc: String, offset: Long): InputStream = withShare(s) { share ->
        val f = share.openFile(
            smbPath(s, loc), EnumSet.of(AccessMask.GENERIC_READ), null, SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN, null,
        )
        object : InputStream() {
            var pos = offset
            val one = ByteArray(1)
            override fun read(): Int = if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xFF
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                val n = f.read(b, pos, off, minOf(len, 1024 * 1024))
                if (n <= 0) return -1
                pos += n
                return n
            }
            override fun close() { runCatching { f.close() } }
        }
    }
}

/* ---------------- FTP（被动模式小客户端） ---------------- */

internal class FtpLite(private val host: String, private val port: Int, private val user: String, private val pass: String) : Closeable {
    data class Reply(val code: Int, val text: String)

    private val ctrl = Socket()
    private lateinit var input: java.io.BufferedInputStream
    private lateinit var out: java.io.OutputStream
    var utf8 = true
        private set

    private val charset get() = if (utf8) Charsets.UTF_8 else java.nio.charset.Charset.forName("GBK")

    fun open(): FtpLite {
        ctrl.connect(InetSocketAddress(host, port), 12_000)
        ctrl.soTimeout = 20_000
        input = java.io.BufferedInputStream(ctrl.getInputStream())
        out = ctrl.getOutputStream()
        val hello = read()
        if (hello.code != 220) throw IOException("FTP 服务器没响应（${hello.code}）")
        var r = cmd("USER " + user.ifBlank { "anonymous" })
        if (r.code == 331 || r.code == 332) r = cmd("PASS " + if (user.isBlank()) "anonymous@" else pass)
        if (r.code !in 200..299) throw LibException("FTP 登录失败：用户名或密码不对（${r.code}）")
        val feat = cmd("FEAT")
        val o = cmd("OPTS UTF8 ON")
        utf8 = o.code in 200..299 || feat.text.contains("UTF8", true)
        cmd("TYPE I")
        return this
    }

    private fun decode(bytes: ByteArray): String =
        if (utf8) (decodeUtf8Strict(bytes) ?: String(bytes, Charsets.UTF_8))
        else decodeUtf8Strict(bytes) ?: decodeWithCharset(bytes, "GBK") ?: String(bytes, Charsets.ISO_8859_1)

    private fun readLine(): String {
        val buf = ByteArrayOutputStream()
        while (true) {
            val c = input.read()
            if (c < 0) { if (buf.size() == 0) throw IOException("FTP 连接断开"); break }
            if (c == '\n'.code) break
            if (c != '\r'.code) buf.write(c)
        }
        return decode(buf.toByteArray())
    }

    fun read(): Reply {
        val first = readLine()
        val code = first.take(3).toIntOrNull() ?: return Reply(0, first)
        val sb = StringBuilder(first)
        if (first.length > 3 && first[3] == '-') {
            while (true) {
                val l = readLine()
                sb.append('\n').append(l)
                if (l.length >= 4 && l.startsWith(code.toString()) && l[3] == ' ') break
            }
        }
        return Reply(code, sb.toString())
    }

    fun cmd(c: String): Reply {
        out.write((c + "\r\n").toByteArray(charset))
        out.flush()
        return read()
    }

    /** 被动模式数据连接：先 EPSV，再 PASV；数据都连控制连接的主机（PASV 回内网地址的 NAT 情况也能通）。 */
    private fun dataSocket(): Socket {
        var r = cmd("EPSV")
        val p: Int = if (r.code == 229) {
            Regex("""\(\|\|\|(\d+)\|\)""").find(r.text)?.groupValues?.get(1)?.toIntOrNull() ?: -1
        } else {
            r = cmd("PASV")
            if (r.code != 227) throw IOException("FTP 不支持被动模式（${r.code}）")
            val n = Regex("""(\d+),(\d+),(\d+),(\d+),(\d+),(\d+)""").find(r.text)?.groupValues ?: throw IOException("PASV 回包看不懂")
            n[5].toInt() * 256 + n[6].toInt()
        }
        if (p !in 1..65535) throw IOException("被动端口不对")
        val s = Socket()
        s.connect(InetSocketAddress(host, p), 12_000)
        s.soTimeout = 30_000
        return s
    }

    fun list(dir: String): String {
        val cwd = cmd("CWD " + dir.ifBlank { "/" })
        if (cwd.code !in 200..299) throw LibException("目录不存在或没权限（${cwd.code}）")
        val d = dataSocket()
        d.use { ds ->
            val r = cmd("LIST")
            if (r.code != 150 && r.code != 125) throw IOException("LIST 失败（${r.code}）")
            val bytes = ds.getInputStream().readBytes()
            val text = decode(bytes)
            read()
            return text
        }
    }

    fun size(path: String): Long {
        val r = cmd("SIZE $path")
        return if (r.code == 213) r.text.substring(4).trim().toLongOrNull() ?: -1L else -1L
    }

    /** 从 [offset] 开始读；关流时把控制连接也关掉。 */
    fun retr(path: String, offset: Long): InputStream {
        val d = dataSocket()
        try {
            if (offset > 0) {
                val r = cmd("REST $offset")
                if (r.code != 350) throw IOException("服务器不支持断点（${r.code}）")
            }
            val r = cmd("RETR $path")
            if (r.code != 150 && r.code != 125) throw IOException("打不开文件（${r.code}）")
        } catch (e: Throwable) {
            runCatching { d.close() }; close(); throw e
        }
        val din = d.getInputStream()
        return object : InputStream() {
            override fun read(): Int = din.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = din.read(b, off, len)
            override fun close() { runCatching { d.close() }; this@FtpLite.close() }
        }
    }

    override fun close() { runCatching { ctrl.close() } }
}

internal object FtpAccess {
    private fun absPath(s: LibServer, loc: String): String = "/" + LibFiles.join(s.path, loc)

    private fun <T> session(s: LibServer, block: (FtpLite) -> T): T {
        val f = FtpLite(s.host.trim('[', ']'), s.effectivePort, if (s.useAuth) s.user else "", if (s.useAuth) s.password else "").open()
        return try { block(f) } finally { runCatching { f.cmd("QUIT") }; f.close() }
    }

    fun list(s: LibServer, loc: String): List<LibEntry> = session(s) { f ->
        FtpListParser.parse(f.list(absPath(s, loc))).map { it.copy(loc = LibFiles.join(loc, it.name)) }
    }

    fun size(s: LibServer, loc: String): Long = session(s) { it.size(absPath(s, loc)) }

    fun open(s: LibServer, loc: String, offset: Long): InputStream {
        val f = FtpLite(s.host.trim('[', ']'), s.effectivePort, if (s.useAuth) s.user else "", if (s.useAuth) s.password else "").open()
        return f.retr(absPath(s, loc), offset)
    }
}

/** 安卓：系统 http.agent（Dalvik/2.1.0 …，旧 fix16 HttpURLConnection 默认 UA）；桌面 JVM 没有该属性 → ZXYS/1.0。 */
actual fun libClientUa(): String = System.getProperty("http.agent")?.filter { it.code in 0x20..0x7E }?.takeIf { it.isNotBlank() } ?: "ZXYS/1.0"
