package com.linas.zxys.net

import com.linas.zxys.data.ioDispatcher
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout

/**
 * 4期：局域网小网络层（ktor-network 原生套接字，安卓 / 桌面 / iOS 同一份）。
 * ZXYS Cast（WebSocket）和电视工具箱（ADB）都从这里连。
 */
object Net {
    val selector: SelectorManager by lazy { SelectorManager(ioDispatcher) }

    suspend fun connect(host: String, port: Int, timeoutMs: Long = 4000): Socket =
        withTimeout(timeoutMs) { aSocket(selector).tcp().connect(host, port) { noDelay = true; keepAlive = true } }

    /** 端口通不通（连上立刻关）。 */
    suspend fun probe(host: String, port: Int, timeoutMs: Long = 450): Boolean = try {
        connect(host, port, timeoutMs).close()
        true
    } catch (e: CancellationException) {
        // withTimeout 超时也是 CancellationException 的子类：外层没取消就当连不上
        if (e is kotlinx.coroutines.TimeoutCancellationException) false else throw e
    } catch (_: Throwable) {
        false
    }

    /** 对端 / 本端的数字 IP（JVM 上 hostname 可能是反查出来的名字，如 localhost）。 */
    fun remoteHost(s: Socket): String = runCatching { socketIp(s.remoteAddress) }.getOrDefault("")
    fun localHost(s: Socket): String = runCatching { socketIp(s.localAddress) }.getOrDefault("")
}

/** 套接字地址里的数字 IP。 */
expect fun socketIp(addr: io.ktor.network.sockets.SocketAddress): String

/** 本机局域网 IPv4（私网段优先，排除 127.x / 169.254.x）。安卓 / 桌面 NetworkInterface，iOS getifaddrs。 */
expect fun localIpv4s(): List<String>

object LanScan {
    /** 只扫私网段：10.x / 172.16–31.x / 192.168.x。 */
    fun isPrivate(ip: String): Boolean {
        val p = ip.split('.').mapNotNull { it.toIntOrNull() }
        if (p.size != 4) return false
        return p[0] == 10 || (p[0] == 172 && p[1] in 16..31) || (p[0] == 192 && p[1] == 168)
    }

    fun subnetPrefix(ip: String): String? {
        val p = ip.split('.')
        return if (p.size == 4 && p.all { it.toIntOrNull() != null }) "${p[0]}.${p[1]}.${p[2]}." else null
    }

    fun isIpv4(s: String): Boolean {
        val p = s.split('.')
        return p.size == 4 && p.all { x -> x.toIntOrNull()?.let { it in 0..255 } == true }
    }

    /** 扫本机所在 /24 网段的 [port]，[check] 对通的主机做二次确认（返回 null = 不是要找的）。 */
    suspend fun <T : Any> scan(
        port: Int,
        timeoutMs: Long = 500,
        concurrency: Int = 48,
        onProgress: ((Int, Int) -> Unit)? = null,
        check: suspend (String) -> T?,
    ): List<T> = coroutineScope {
        val mine = localIpv4s().filter { isPrivate(it) }
        val prefixes = mine.mapNotNull { subnetPrefix(it) }.distinct().take(2)
        val hosts = prefixes.flatMap { pre -> (1..254).map { "$pre$it" } }.filter { it !in mine }
        val sem = Semaphore(concurrency)
        var done = 0
        hosts.map { h ->
            async {
                sem.withPermit {
                    val ok = Net.probe(h, port, timeoutMs)
                    val r = if (ok) runCatching { check(h) }.getOrNull() else null
                    done++
                    onProgress?.invoke(done, hosts.size)
                    r
                }
            }
        }.awaitAll().filterNotNull()
    }
}
