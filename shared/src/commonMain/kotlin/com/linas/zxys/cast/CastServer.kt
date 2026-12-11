package com.linas.zxys.cast

import com.linas.zxys.net.HttpHead
import com.linas.zxys.net.Net
import com.linas.zxys.net.WsConn
import com.linas.zxys.net.readHttpHead
import io.ktor.network.sockets.ServerSocket
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.copyTo
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.atomicfu.locks.withLock

/** 电视上的选择：本次允许（不记住）/ 总是允许此设备 / 拒绝。 */
enum class PairDecision { Once, Always, Deny }

/** 电视端要实现的：配对确认、收片源、遥控、状态、借引擎。 */
interface CastHost {
    fun tvInfo(): TvInfo
    /** 电视上弹框：本次允许 / 总是允许 / 拒绝（超时视为拒绝）。 */
    suspend fun confirmPair(clientName: String, code: String): PairDecision
    fun onCast(media: CastMedia, from: String)
    fun onControl(c: CastMsg.Control)
    fun status(): CastMsg.Status
    /** [relayBase] = http://<电视在这条连接上的 IP>:9958/relay/<令牌>，jar 本地代理地址改写用。 */
    suspend fun engine(req: CastMsg.EngineReq, relayBase: String): CastMsg.EngineRes
    fun onSessionsChanged(names: List<String>) {}
}

/**
 * 4期：ZXYS Cast 接收端（电视）。一个端口同时管：/zxys/info、/zxys/ws（WebSocket）、/relay（转发 jar 本地代理）。
 * 纯 Kotlin（ktor-network），安卓 TV 正式用；桌面也能开（沙箱冒烟 / 以后投到电脑）。
 */
class CastServer(
    private val store: CastStore,
    private val host: CastHost,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + com.linas.zxys.data.ioDispatcher),
    private val pairTimeoutMs: Long = 60_000,
) {
    private var server: ServerSocket? = null
    private var acceptJob: Job? = null
    private val sessions = mutableListOf<Session>()
    var port: Int = 0
        private set
    val running: Boolean get() = server != null

    inner class Session(val conn: WsConn, val clientId: String, val name: String, val token: String) {
        var lastEpisodesKey = ""
    }

    /** 起服务；端口被占返回 false。 */
    suspend fun start(port: Int = CAST_PORT): Boolean {
        if (server != null) return true
        return try {
            val ss = aSocket(Net.selector).tcp().bind("0.0.0.0", port) { reuseAddress = true }
            server = ss
            this.port = (ss.localAddress as? io.ktor.network.sockets.InetSocketAddress)?.port ?: port
            acceptJob = scope.launch {
                while (isActive) {
                    val s = try { ss.accept() } catch (e: CancellationException) { throw e } catch (_: Throwable) { break }
                    launch { runCatching { handle(s) }; runCatching { s.close() } }
                }
            }
            true
        } catch (_: Throwable) {
            server = null
            false
        }
    }

    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        runCatching { server?.close() }
        server = null
        synchronizedSessions { list -> list.forEach { it.conn.close() }; list.clear() }
        host.onSessionsChanged(emptyList())
    }

    fun close() { stop(); scope.cancel() }

    fun connectedNames(): List<String> = synchronizedSessions { it.map { s -> s.name } }

    /** 撤销配对后把那台的连接也断掉。 */
    fun kick(clientId: String? = null) {
        synchronizedSessions { list ->
            list.filter { clientId == null || it.clientId == clientId }.forEach { it.conn.close() }
        }
    }

    private val lock = kotlinx.atomicfu.locks.reentrantLock()
    private fun <T> synchronizedSessions(f: (MutableList<Session>) -> T): T = lock.withLock { f(sessions) }

    private suspend fun handle(s: Socket) {
        val input = s.openReadChannel()
        val output = s.openWriteChannel(autoFlush = false)
        val head = withTimeoutOrNull(10_000) { readHttpHead(input) } ?: return
        when {
            head.path.startsWith("/zxys/ws") && head.header("upgrade").equals("websocket", true) -> {
                val conn = WsConn.accept(s, input, output, head)
                runSession(conn)
            }
            head.path.startsWith("/zxys/info") || head.path == "/" -> {
                val body = CastJson.encodeToString(TvInfo.serializer(), host.tvInfo())
                respond(output, 200, "application/json; charset=utf-8", body)
            }
            head.path.startsWith("/relay/") -> relay(head, input, output)
            else -> respond(output, 404, "text/plain; charset=utf-8", "not found")
        }
    }

    private suspend fun respond(out: ByteWriteChannel, code: Int, type: String, body: String) {
        val b = body.encodeToByteArray()
        val msg = if (code == 200) "OK" else if (code == 403) "Forbidden" else "Not Found"
        out.writeFully("HTTP/1.1 $code $msg\r\nContent-Type: $type\r\nContent-Length: ${b.size}\r\nConnection: close\r\nAccess-Control-Allow-Origin: *\r\n\r\n".encodeToByteArray())
        out.writeFully(b)
        out.flush()
    }

    /** /relay/<令牌>/<端口>/<路径> → 127.0.0.1:<端口>/<路径>（原样转发请求头，Range 等都在）。 */
    private suspend fun relay(head: HttpHead, input: ByteReadChannel, output: ByteWriteChannel) {
        val (token, port, path) = CastRelay.parse(head.path) ?: return respond(output, 404, "text/plain", "bad relay path")
        if (!store.tokenValid(token)) return respond(output, 403, "text/plain", "not paired")
        val up = try { Net.connect("127.0.0.1", port, 5000) } catch (e: CancellationException) { throw e } catch (_: Throwable) {
            return respond(output, 404, "text/plain", "upstream down")
        }
        try {
            val upIn = up.openReadChannel()
            val upOut = up.openWriteChannel(autoFlush = false)
            val sb = StringBuilder()
            sb.append(head.method).append(' ').append(path).append(" HTTP/1.1\r\n")
            for (l in head.rawLines) {
                val k = l.substringBefore(':').trim().lowercase()
                if (k == "host" || k == "connection" || k == "keep-alive" || k == "proxy-connection") continue
                sb.append(l).append("\r\n")
            }
            sb.append("Host: 127.0.0.1:").append(port).append("\r\nConnection: close\r\n\r\n")
            upOut.writeFully(sb.toString().encodeToByteArray())
            upOut.flush()
            val pump = scope.launch { runCatching { input.copyTo(upOut); upOut.flush() } }
            runCatching { upIn.copyTo(output); output.flush() }
            pump.cancel()
        } finally {
            runCatching { up.close() }
        }
    }

    private suspend fun runSession(conn: WsConn) {
        val firstText = withTimeoutOrNull(10_000) { conn.receiveText() } ?: return conn.close()
        val hello = CastMsg.decode(firstText) as? CastMsg.Hello ?: run {
            conn.sendText(CastMsg.Denied("协议不对").encode()); return conn.close()
        }
        val info = host.tvInfo()
        var token = hello.token
        if (!store.isPaired(hello.clientId, token)) {
            conn.sendText(CastMsg.Pairing(hello.code).encode())
            val d = withTimeoutOrNull(pairTimeoutMs) { host.confirmPair(hello.clientName.ifBlank { "未知设备" }, hello.code) } ?: PairDecision.Deny
            if (d == PairDecision.Deny) {
                runCatching { conn.sendText(CastMsg.Denied("电视上拒绝了或没有确认").encode()) }
                return conn.close()
            }
            token = if (d == PairDecision.Always) store.issue(hello.clientId, hello.clientName) else store.issueTemp(hello.clientId)
        }
        conn.sendText(CastMsg.Welcome(info, token).encode())
        val session = Session(conn, hello.clientId, hello.clientName, token)
        synchronizedSessions { it.add(session) }
        host.onSessionsChanged(connectedNames())
        val myIp = conn.localHost.takeIf { com.linas.zxys.net.LanScan.isIpv4(it) } ?: com.linas.zxys.net.localIpv4s().firstOrNull() ?: "127.0.0.1"
        val relayBase = "http://$myIp:$port/relay/$token"
        val ticker = scope.launch {
            while (isActive && !conn.closed) {
                runCatching { conn.sendText(statusFor(session).encode()) }
                delay(1000)
            }
        }
        try {
            while (true) {
                val text = conn.receiveText() ?: break
                when (val m = CastMsg.decode(text)) {
                    is CastMsg.Cast -> {
                        host.onCast(m.media, hello.clientName)
                        session.lastEpisodesKey = ""
                    }
                    is CastMsg.Control -> host.onControl(m)
                    is CastMsg.EngineReq -> scope.launch {
                        val res = try { host.engine(m, relayBase) } catch (e: CancellationException) { throw e } catch (e: Throwable) {
                            CastMsg.EngineRes(m.id, false, e.message ?: "电视端出错")
                        }
                        runCatching { conn.sendText(res.copy(id = m.id).encode()) }
                    }
                    is CastMsg.Ping -> conn.sendText(CastMsg.Pong(m.t).encode())
                    is CastMsg.Bye -> break
                    else -> {}
                }
            }
        } finally {
            ticker.cancel()
            conn.close()
            synchronizedSessions { it.remove(session) }
            host.onSessionsChanged(connectedNames())
        }
    }

    /** 集名列表只在变了时带上。 */
    private fun statusFor(s: Session): CastMsg.Status {
        val st = runCatching { host.status() }.getOrDefault(CastMsg.Status())
        val eps = st.episodes ?: return st
        val key = st.title + "|" + eps.size + "|" + eps.firstOrNull() + "|" + eps.lastOrNull()
        return if (key == s.lastEpisodesKey) st.copy(episodes = null) else { s.lastEpisodesKey = key; st }
    }
}
