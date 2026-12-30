package com.linas.zxys.platform

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * 局域网直连同步的接收服务（0.4.20，Lin 定不依附外部服务）：
 * 电视/电脑端「接收同步」时起，端口 9960 起（避开投屏 9958、扫码推送/本地代理 9978 起）。
 * 配对码（Lin 实测后定：别二维码了）：接收页大字显示 6 位配对码，手机输码后广播查询
 * 只匹配这个码的接收端，找到 POST /sync-push 直连推送（把关靠接收端弹窗确认+记住设备，
 * 在 AppModel.onSyncPush）。手动填地址兜底走 POST /sync/<一次性令牌>，[onPayload]
 * 合并导入并回结果 JSON；令牌一次性，成功收一包就作废并停服务，10 分钟没收到自动过期。
 * 安卓与桌面共用（jvmShared）；iOS 只做发送端发现，接收入口会提示不支持。
 *
 * 接收页模式（persistent）：只在打开「接收同步」页期间运行，关页即停、不常驻广播；
 * UDP 9961 广播自己（设备名+接收端口+配对码标识）并应答带配对码标识的发现查询。
 * UDP 广播安卓 5.1 魔盒可用，不靠 mDNS。
 */
class LanSyncServer(
    private val onPayload: suspend (String) -> String,
    private val persistent: Boolean = false,
    private val deviceName: String = "",
    private val onPushPayload: (suspend (String) -> String)? = null
) : ScanPushHandle {
    var port: Int = -1
        private set
    val token: String = newToken()
    /** 这次接收的 6 位配对码（接收页大字显示，手机输这个码找这台）。 */
    override val pairCode: String = "%06d".format(SecureRandom().nextInt(1_000_000))
    @Volatile private var server: ServerSocket? = null
    @Volatile private var udp: DatagramSocket? = null
    @Volatile private var running = false
    @Volatile private var pool: ExecutorService? = null
    @Volatile private var consumed = false
    private val startedAt = System.currentTimeMillis()

    /** 接收地址（zxys://sync 深链，旧扫码路保留兼容；界面不再显示二维码）。拿不到局域网 IP 时为空。 */
    override var url: String = ""
        private set

    /** 地址文字（手动填兜底用，接收页显示）：IP:端口/令牌。 */
    override val addressText: String get() = lanIpv4()?.let { "$it:$port/$token" } ?: ""

    fun tryStart(): Int {
        for (p in 9960..9977) {
            try {
                val s = ServerSocket(p)
                server = s
                port = p
                running = true
                val exec = Executors.newFixedThreadPool(2)
                pool = exec
                thread(name = "lan-sync", isDaemon = true) { acceptLoop(s, exec) }
                url = lanIpv4()?.let { "zxys://sync?h=$it&p=$p&t=$token" } ?: ""
                if (persistent) thread(name = "lan-sync-beacon", isDaemon = true) { beaconLoop() }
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
        try { udp?.close() } catch (_: Exception) { }
        udp = null
        try { pool?.shutdownNow() } catch (_: Exception) { }
        pool = null
        port = -1
    }

    /** 广播报文：ZXYS-SYNC/2 + 接收端口 + 设备名 + 配对码标识（制表符分隔，名字先洗掉分隔符；标识是哈希不露明文码）。 */
    private fun beaconBytes(): ByteArray {
        val name = deviceName.replace(Regex("[\\t\\r\\n]"), " ").trim().take(40).ifBlank { "ZXYS 电视" }
        return "ZXYS-SYNC/2\t$port\t$name\t${syncPairCodeId(pairCode)}".toByteArray(StandardCharsets.UTF_8)
    }

    /** 接收页期间广播：每 2 秒广播一次自己，同时应答带本机配对码标识的发现查询。 */
    private fun beaconLoop() {
        val sock = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(java.net.InetSocketAddress(DISCOVERY_PORT))
                soTimeout = 500
            }
        } catch (_: Throwable) {
            return
        }
        udp = sock
        var lastBeacon = 0L
        val buf = ByteArray(256)
        while (running) {
            try {
                val now = System.currentTimeMillis()
                if (now - lastBeacon >= 2_000) {
                    lastBeacon = now
                    val data = beaconBytes()
                    for (addr in broadcastAddrs()) {
                        try { sock.send(DatagramPacket(data, data.size, addr, DISCOVERY_PORT)) } catch (_: Throwable) { }
                    }
                }
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    sock.receive(pkt)
                } catch (_: java.net.SocketTimeoutException) {
                    continue
                }
                val text = String(pkt.data, 0, pkt.length, StandardCharsets.UTF_8).trim()
                if (text == QUERY + syncPairCodeId(pairCode)) {
                    val data = beaconBytes()
                    try { sock.send(DatagramPacket(data, data.size, pkt.address, pkt.port)) } catch (_: Throwable) { }
                }
            } catch (_: Throwable) {
                if (!running) break
            }
        }
        try { sock.close() } catch (_: Exception) { }
    }

    override fun qrMatrix(): Array<BooleanArray>? = qrMatrixOf(url)

    private fun expired(): Boolean = System.currentTimeMillis() - startedAt > EXPIRE_MS

    private fun acceptLoop(s: ServerSocket, exec: ExecutorService) {
        while (running) {
            try {
                // 10 分钟过期：accept 带超时轮询，到期自己停。
                s.soTimeout = 5_000
                val client = try {
                    s.accept()
                } catch (_: java.net.SocketTimeoutException) {
                    if (!persistent && expired()) { stop(); break } else continue
                }
                try {
                    exec.execute { handle(client) }
                } catch (_: Throwable) {
                    try { client.close() } catch (_: Exception) { }
                }
            } catch (_: Throwable) {
                break
            }
        }
    }

    private fun handle(client: Socket) {
        try {
            client.soTimeout = 15_000
            val input = BufferedInputStream(client.getInputStream())
            val out = client.getOutputStream()
            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(" ")
            val method = parts.getOrNull(0) ?: ""
            val path = (parts.getOrNull(1) ?: "/").substringBefore('?')
            var contentLength = 0L
            var host = ""
            var headerCount = 0
            while (true) {
                val l = readAsciiLine(input) ?: break
                if (l.isEmpty()) break
                if (++headerCount > MAX_HEADERS) {
                    sendJson(out, 431, """{"ok":false,"msg":"请求头太多"}""")
                    return
                }
                val name = l.substringBefore(':').trim()
                val value = l.substringAfter(':', "").trim()
                when {
                    name.equals("Content-Length", ignoreCase = true) -> contentLength = value.toLongOrNull() ?: -1L
                    name.equals("Host", ignoreCase = true) -> host = value
                }
            }
            // Host 必须是 IPv4 字面量，防 DNS rebinding（与扫码推送同规矩）。
            if (!IPV4.matches(host.substringBefore(':'))) {
                sendJson(out, 403, """{"ok":false,"msg":"Forbidden"}""")
                return
            }
            val expectPath = "/sync/$token"
            val tokenOk = constantTimeEquals(path, expectPath)
            when {
                // 接收页模式（配对码直推）：无令牌，把关在 onPushPayload（弹窗确认/记住设备）。
                persistent && method == "GET" && path == "/sync-info" -> {
                    val name = deviceName.replace("\\", "").replace("\"", "").take(40)
                    sendJson(out, 200, """{"ok":true,"name":"$name","port":$port}""")
                }
                persistent && method == "POST" && path == "/sync-push" -> {
                    if (contentLength < 0 || contentLength > MAX_BODY) {
                        sendJson(out, 413, """{"ok":false,"msg":"同步包太大（上限 16MB）"}""")
                    } else {
                        val body = String(readBytes(input, contentLength.toInt()), StandardCharsets.UTF_8)
                        // 串行处理；首次确认要等电视上点允许，连接先挂着（手机等 65 秒）。
                        val handler = onPushPayload ?: onPayload
                        val result = synchronized(applyLock) {
                            kotlinx.coroutines.runBlocking { handler(body) }
                        }
                        sendJson(out, 200, result)
                    }
                }
                method == "GET" && tokenOk -> {
                    sendHtml(
                        out, 200,
                        "<!DOCTYPE html><html><head><meta charset=\"utf-8\">" +
                            "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
                            "<title>同步到电视</title></head><body style=\"font-family:sans-serif;padding:16px\">" +
                            "<h2>同步到电视</h2><p>在手机 ZXYS「设置 → 多端同步 → 同步到电视」里输入接收页显示的 6 位配对码；" +
                            "或手动填接收页显示的地址。</p></body></html>"
                    )
                }
                method == "POST" && tokenOk -> {
                    when {
                        consumed || expired() -> sendJson(out, 403, """{"ok":false,"msg":"令牌已用过或已过期，接收端重新点「接收同步」"}""")
                        contentLength < 0 || contentLength > MAX_BODY ->
                            sendJson(out, 413, """{"ok":false,"msg":"同步包太大（上限 16MB）"}""")
                        else -> {
                            val body = String(readBytes(input, contentLength.toInt()), StandardCharsets.UTF_8)
                            // 串行处理：两台手机同时推也不会同时写 Stores。
                            val result = synchronized(applyLock) {
                                if (consumed) """{"ok":false,"msg":"令牌已用过"}"""
                                else {
                                    consumed = true
                                    kotlinx.coroutines.runBlocking { onPayload(body) }
                                }
                            }
                            sendJson(out, 200, result)
                            // 一次性：收完就停服务，令牌作废。
                            thread(name = "lan-sync-stop", isDaemon = true) {
                                try { Thread.sleep(300) } catch (_: Exception) { }
                                stop()
                            }
                        }
                    }
                }
                else -> sendJson(out, 403, """{"ok":false,"msg":"令牌不对"}""")
            }
        } catch (_: Throwable) {
            // 连接断了、超时等一律丢掉这条连接，不崩进程。
        } finally {
            try { client.close() } catch (_: Exception) { }
        }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(StandardCharsets.UTF_8), b.toByteArray(StandardCharsets.UTF_8))

    private fun sendJson(out: OutputStream, code: Int, json: String) {
        val bytes = json.toByteArray(StandardCharsets.UTF_8)
        out.write("HTTP/1.1 $code OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun sendHtml(out: OutputStream, code: Int, html: String) {
        val bytes = html.toByteArray(StandardCharsets.UTF_8)
        out.write("HTTP/1.1 $code OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private val applyLock = Any()

    companion object {
        // body 上限 16MB：带音乐音源脚本的同步包 2MB 装不下（与 MultiSync.MAX_PAYLOAD_BYTES 同值）。
        private const val MAX_BODY = 16L * 1024 * 1024
        private const val MAX_LINE = 8 * 1024
        private const val MAX_HEADERS = 64
        private const val EXPIRE_MS = 10L * 60 * 1000
        /** 自动发现 UDP 端口（广播+查询应答）。 */
        const val DISCOVERY_PORT = 9961
        /** 发现查询前缀，后面拼配对码标识，只应答码对上的查询。 */
        const val QUERY = "ZXYS-SYNC?"
        private val IPV4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

        /** 广播地址：全局广播 + 本机网段广播（有些路由器拦全局广播，网段的更稳）。 */
        fun broadcastAddrs(): List<InetAddress> {
            val out = mutableListOf<InetAddress>()
            try { out += InetAddress.getByName("255.255.255.255") } catch (_: Throwable) { }
            lanIpv4()?.let { ip ->
                val p = ip.split('.')
                if (p.size == 4) {
                    try { out += InetAddress.getByName("${p[0]}.${p[1]}.${p[2]}.255") } catch (_: Throwable) { }
                }
            }
            return out
        }

        private fun newToken(): String {
            val bytes = ByteArray(9)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        }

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
    }
}

/** 给 [LanSync.start] 用的工厂。 */
fun startLanSyncServer(onPayload: suspend (String) -> String): ScanPushHandle? {
    val s = LanSyncServer(onPayload)
    return if (s.tryStart() > 0) s else null
}

/** 给 [LanSync.startReceiver] 用的工厂：接收页期间广播自己 + 收配对码直推/令牌兜底。 */
fun startLanSyncReceiver(
    deviceName: String,
    onPayload: suspend (String) -> String,
    onPushPayload: suspend (String) -> String
): ScanPushHandle? {
    val s = LanSyncServer(onPayload, persistent = true, deviceName = deviceName, onPushPayload = onPushPayload)
    return if (s.tryStart() > 0) s else null
}

/**
 * 手机端按配对码发现接收端：UDP 广播带码标识的查询 + 收应答/广播，约 2.5 秒，
 * 只认配对码标识对上的接收端。绑发现端口（reuse）既能收周期广播，也能收查询应答；本机自己不列。
 */
suspend fun discoverSyncTvs(pairCode: String): List<SyncTvDevice> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
    val found = LinkedHashMap<String, SyncTvDevice>()
    val sock = try {
        DatagramSocket(null).apply {
            reuseAddress = true
            broadcast = true
            bind(java.net.InetSocketAddress(LanSyncServer.DISCOVERY_PORT))
            soTimeout = 300
        }
    } catch (_: Throwable) {
        return@withContext emptyList()
    }
    try {
        val query = (LanSyncServer.QUERY + syncPairCodeId(pairCode)).toByteArray(StandardCharsets.UTF_8)
        val deadline = System.currentTimeMillis() + 2_500
        var nextQuery = 0L
        val buf = ByteArray(512)
        while (System.currentTimeMillis() < deadline) {
            val now = System.currentTimeMillis()
            if (now >= nextQuery) {
                nextQuery = now + 700
                for (addr in LanSyncServer.broadcastAddrs()) {
                    try { sock.send(DatagramPacket(query, query.size, addr, LanSyncServer.DISCOVERY_PORT)) } catch (_: Throwable) { }
                }
            }
            val pkt = DatagramPacket(buf, buf.size)
            try {
                sock.receive(pkt)
            } catch (_: java.net.SocketTimeoutException) {
                continue
            } catch (_: Throwable) {
                break
            }
            val host = pkt.address?.hostAddress ?: continue
            if (host.contains(':') || host == lanIpv4()) continue
            val parts = String(pkt.data, 0, pkt.length, StandardCharsets.UTF_8).trim().split('\t')
            if (parts.size < 4 || parts[0] != "ZXYS-SYNC/2" || parts[3] != syncPairCodeId(pairCode)) continue
            val port = parts[1].toIntOrNull() ?: continue
            if (port !in 1..65535) continue
            found["$host:$port"] = SyncTvDevice(parts[2].ifBlank { "ZXYS 电视" }, host, port)
        }
    } finally {
        try { sock.close() } catch (_: Exception) { }
    }
    found.values.toList()
}
