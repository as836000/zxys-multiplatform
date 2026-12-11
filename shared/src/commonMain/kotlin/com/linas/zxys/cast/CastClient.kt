package com.linas.zxys.cast

import com.linas.zxys.net.Bytes
import com.linas.zxys.net.Net
import com.linas.zxys.net.WsConn
import com.linas.zxys.net.readHttpHead
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.readRemaining
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray

class CastException(msg: String) : Exception(msg)

/**
 * 4期：发送端的一条投屏连接（手机 / 电脑 / iOS → 电视）。
 * [open]：握手 + 配对（首次在电视上确认）→ 之后推片源、遥控、借引擎；电视每秒回状态。
 */
class CastSession private constructor(
    val host: String,
    val port: Int,
    private val conn: WsConn,
    val tv: TvInfo,
    val token: String,
) {
    private val scope = CoroutineScope(SupervisorJob() + com.linas.zxys.data.ioDispatcher)
    private val _status = MutableStateFlow<CastMsg.Status?>(null)
    val status: StateFlow<CastMsg.Status?> = _status
    private val _connected = MutableStateFlow(true)
    val connected: StateFlow<Boolean> = _connected
    /** 电视最近一次带上的集名列表（状态里只在变了时带）。 */
    private val _episodes = MutableStateFlow<List<String>>(emptyList())
    val episodes: StateFlow<List<String>> = _episodes
    private val pending = mutableMapOf<String, CompletableDeferred<CastMsg.EngineRes>>()
    private val lock = kotlinx.atomicfu.locks.reentrantLock()
    private var reader: Job? = null
    private var seq = 0

    private fun start() {
        reader = scope.launch {
            while (isActive) {
                val text = conn.receiveText() ?: break
                when (val m = CastMsg.decode(text)) {
                    is CastMsg.Status -> {
                        m.episodes?.let { _episodes.value = it }
                        _status.value = m
                    }
                    is CastMsg.EngineRes -> lock.withLockK { pending.remove(m.id) }?.complete(m)
                    is CastMsg.Bye -> break
                    else -> {}
                }
            }
            markClosed()
        }
        scope.launch {
            while (isActive && !conn.closed) {
                delay(15_000)
                runCatching { conn.sendText(CastMsg.Ping(com.linas.zxys.data.nowMs()).encode()) }.onFailure { markClosed() }
            }
        }
    }

    private fun markClosed() {
        _connected.value = false
        conn.close()
        val list = lock.withLockK { pending.values.toList().also { pending.clear() } }
        list.forEach { it.complete(CastMsg.EngineRes("", false, "和电视的连接断了")) }
    }

    val isOpen: Boolean get() = _connected.value && !conn.closed

    suspend fun send(m: CastMsg) {
        try {
            conn.sendText(m.encode())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            markClosed()
            throw CastException("和电视的连接断了")
        }
    }

    suspend fun cast(media: CastMedia) = send(CastMsg.Cast(media))
    suspend fun control(action: String, value: Long = 0, f: Float = 0f) = send(CastMsg.Control(action, value, f))

    /** 借电视跑一次爬虫（默认 60 秒超时）。 */
    suspend fun engine(op: String, source: CastSource, a1: String = "", a2: String = "", page: Int = 1, timeoutMs: Long = 60_000): CastMsg.EngineRes {
        val id = lock.withLockK { "e${++seq}" }
        val d = CompletableDeferred<CastMsg.EngineRes>()
        lock.withLockK { pending[id] = d }
        try {
            send(CastMsg.EngineReq(id, op, source, a1, a2, page))
            return withTimeoutOrNull(timeoutMs) { d.await() } ?: CastMsg.EngineRes(id, false, "电视 ${timeoutMs / 1000} 秒没回应")
        } finally {
            lock.withLockK { pending.remove(id) }
        }
    }

    fun close() {
        scope.launch { runCatching { conn.sendText(CastMsg.Bye().encode()) }; conn.close() }
        _connected.value = false
        scope.launch { delay(300); scope.cancel() }
    }

    companion object {
        /**
         * 连电视。[known] 里有这台的令牌就直接进；没有（或令牌失效）→ 电视弹确认框，
         * 这时 [onPairing] 收到配对码（发送端显示「请在电视上确认，配对码 1234」），等电视上点允许（最长 [pairWaitMs]）。
         */
        suspend fun open(
            host: String,
            port: Int,
            store: CastStore,
            clientName: String,
            tvIdHint: String = "",
            onPairing: (String) -> Unit = {},
            pairWaitMs: Long = 75_000,
            allowPairing: Boolean = true,
        ): CastSession {
            val conn = try { WsConn.connect(host, port) } catch (e: CancellationException) { throw e } catch (e: Throwable) {
                throw CastException("连不上 $host:$port（${e.message ?: "超时"}）")
            }
            try {
                val token = if (tvIdHint.isNotBlank()) store.tokenFor(tvIdHint)
                else store.knownTvs().firstOrNull { it.host == host && it.port == port }?.token ?: ""
                val code = Bytes.pairCode()
                conn.sendText(CastMsg.Hello(store.selfId, clientName, token, code, com.linas.zxys.platform.AppInfo.VERSION_NAME).encode())
                val welcome = withTimeout(pairWaitMs + 10_000) {
                    var w: CastMsg.Welcome? = null
                    while (w == null) {
                        val t = conn.receiveText() ?: throw CastException("电视断开了连接")
                        when (val m = CastMsg.decode(t)) {
                            is CastMsg.Welcome -> w = m
                            is CastMsg.Pairing -> {
                                if (!allowPairing) throw CastException("这台电视还没配对")
                                onPairing(m.code.ifBlank { code })
                            }
                            is CastMsg.Denied -> throw CastException(m.reason.ifBlank { "电视拒绝了连接" })
                            else -> {}
                        }
                    }
                    w
                }
                store.remember(welcome.tv, host, port, welcome.token)
                return CastSession(host, port, conn, welcome.tv, welcome.token).also { it.start() }
            } catch (e: Throwable) {
                conn.close()
                if (e is kotlinx.coroutines.TimeoutCancellationException) throw CastException("等电视确认超时")
                throw e
            }
        }

        /** GET /zxys/info（扫局域网 / 手输 IP 时认电视）。不是 ZXYS 电视返回 null。 */
        suspend fun info(host: String, port: Int = CAST_PORT, timeoutMs: Long = 2500): TvInfo? = try {
            withTimeout(timeoutMs) {
                val s = Net.connect(host, port, timeoutMs)
                try {
                    val r = s.openReadChannel()
                    val w = s.openWriteChannel(autoFlush = false)
                    w.writeFully("GET /zxys/info HTTP/1.1\r\nHost: $host:$port\r\nConnection: close\r\n\r\n".encodeToByteArray())
                    w.flush()
                    val head = readHttpHead(r) ?: return@withTimeout null
                    if (head.path != "200") return@withTimeout null
                    val body = r.readRemaining().readByteArray().decodeToString()
                    CastJson.decodeFromString(TvInfo.serializer(), body).takeIf { it.app == "zxys" }
                } finally {
                    runCatching { s.close() }
                }
            }
        } catch (e: CancellationException) {
            if (e is kotlinx.coroutines.TimeoutCancellationException) null else throw e
        } catch (_: Throwable) {
            null
        }
    }
}

internal inline fun <T> kotlinx.atomicfu.locks.ReentrantLock.withLockK(block: () -> T): T {
    lock()
    try { return block() } finally { unlock() }
}
