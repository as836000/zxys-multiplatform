package com.linas.zxys.platform

import com.linas.zxys.net.localIpv4s
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.posix.AF_INET
import platform.posix.INADDR_ANY
import platform.posix.SO_BROADCAST
import platform.posix.SO_RCVTIMEO
import platform.posix.SO_REUSEADDR
import platform.posix.SOCK_DGRAM
import platform.posix.SOL_SOCKET
import platform.posix.bind
import platform.posix.close
import platform.posix.recvfrom
import platform.posix.sendto
import platform.posix.setsockopt
import platform.posix.sockaddr
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar
import platform.posix.timeval

/*
 * iOS 发送端按配对码发现接收端（0.4.20，Lin 实测 iPhone 发现不了电脑后补）：
 * 之前 iOS 没注入 LanSync.discover，手机只能扫码/手动填，扫 zxys:// 二维码系统相机还不认。
 * 这里用 POSIX UDP socket 广播带配对码标识的查询（ZXYS-SYNC?<标识>，端口 9961），
 * 收接收端的应答/周期广播（ZXYS-SYNC/2），只认标识对上的，约 3.5 秒。
 * 广播是普通 UDP 广播（非组播），不需要 multicast entitlement；
 * 首次用会弹本地网络权限（Info.plist 已有 NSLocalNetworkUsageDescription）。
 * iOS 当不了接收端（不注入 startReceiver），发送端发现+直推各平台一致。
 */
private const val DISCOVERY_PORT = 9961

/** 端口转网络字节序（小端机器字节交换）。 */
private fun htons16(port: Int): UShort = (((port and 0xff) shl 8) or ((port shr 8) and 0xff)).toUShort()

/** IPv4 点分转 s_addr（网络序字节排进小端 UInt）。 */
private fun ipv4ToSAddr(ip: String): UInt {
    val p = ip.split('.').map { it.toIntOrNull() ?: 0 }
    if (p.size != 4) return 0u
    return (p[0] or (p[1] shl 8) or (p[2] shl 16) or (p[3] shl 24)).toUInt()
}

private fun sAddrToIpv4(v: UInt): String =
    "${(v and 0xffu).toInt()}.${((v shr 8) and 0xffu).toInt()}.${((v shr 16) and 0xffu).toInt()}.${((v shr 24) and 0xffu).toInt()}"

@OptIn(ExperimentalForeignApi::class)
suspend fun discoverSyncTvsIos(pairCode: String): List<SyncTvDevice> = withContext(Dispatchers.IO) {
    val codeId = syncPairCodeId(pairCode)
    val ownIps = localIpv4s().toSet()
    val found = LinkedHashMap<String, SyncTvDevice>()
    val fd = socket(AF_INET, SOCK_DGRAM, 0)
    if (fd < 0) return@withContext emptyList()
    try {
        memScoped {
            val one = alloc<IntVar>()
            one.value = 1
            setsockopt(fd, SOL_SOCKET, SO_BROADCAST, one.ptr, sizeOf<IntVar>().toUInt())
            setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, one.ptr, sizeOf<IntVar>().toUInt())
            val tv = alloc<timeval>()
            tv.tv_sec = 0
            tv.tv_usec = 300_000
            setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, tv.ptr, sizeOf<timeval>().toUInt())
            // 绑发现端口：既收查询应答，也收接收端的周期广播
            val bindAddr = alloc<sockaddr_in>()
            bindAddr.sin_len = sizeOf<sockaddr_in>().toUByte()
            bindAddr.sin_family = AF_INET.toUByte()
            bindAddr.sin_port = htons16(DISCOVERY_PORT)
            bindAddr.sin_addr.s_addr = INADDR_ANY
            if (bind(fd, bindAddr.ptr.reinterpret<sockaddr>(), sizeOf<sockaddr_in>().toUInt()) != 0) {
                return@withContext emptyList()
            }
            val query = "ZXYS-SYNC?$codeId".encodeToByteArray()
            val queryBuf = allocArray<ByteVar>(query.size)
            query.forEachIndexed { i, b -> queryBuf[i] = b }
            // 广播地址：全局广播 + 本机网段广播（有些路由器拦全局广播）
            val targets = mutableListOf("255.255.255.255")
            ownIps.forEach { ip ->
                val p = ip.split('.')
                if (p.size == 4) targets += "${p[0]}.${p[1]}.${p[2]}.255"
            }
            val deadlineMs = platform.Foundation.NSDate().timeIntervalSince1970 * 1000 + 3_500
            var nextQueryAt = 0.0
            val recvBuf = allocArray<ByteVar>(512)
            while (platform.Foundation.NSDate().timeIntervalSince1970 * 1000 < deadlineMs) {
                val nowMs = platform.Foundation.NSDate().timeIntervalSince1970 * 1000
                if (nowMs >= nextQueryAt) {
                    nextQueryAt = nowMs + 700
                    for (t in targets.distinct()) {
                        val dest = alloc<sockaddr_in>()
                        dest.sin_len = sizeOf<sockaddr_in>().toUByte()
                        dest.sin_family = AF_INET.toUByte()
                        dest.sin_port = htons16(DISCOVERY_PORT)
                        dest.sin_addr.s_addr = ipv4ToSAddr(t)
                        sendto(fd, queryBuf, query.size.toULong(), 0, dest.ptr.reinterpret<sockaddr>(), sizeOf<sockaddr_in>().toUInt())
                    }
                }
                val from = alloc<sockaddr_in>()
                val fromLen = alloc<socklen_tVar>()
                fromLen.value = sizeOf<sockaddr_in>().toUInt()
                val n = recvfrom(fd, recvBuf, 512uL, 0, from.ptr.reinterpret<sockaddr>(), fromLen.ptr)
                if (n <= 0) continue
                val host = sAddrToIpv4(from.sin_addr.s_addr)
                if (host in ownIps || host == "0.0.0.0") continue
                val text = recvBuf.toKString().trim()
                val parts = text.split('\t')
                if (parts.size < 4 || parts[0] != "ZXYS-SYNC/2" || parts[3] != codeId) continue
                val port = parts[1].toIntOrNull() ?: continue
                if (port !in 1..65535) continue
                found["$host:$port"] = SyncTvDevice(parts[2].ifBlank { "ZXYS 电视" }, host, port)
            }
        }
    } catch (_: Throwable) {
        // 发现失败回已找到的（可能为空），界面会提示检查 WiFi/配对码
    } finally {
        close(fd)
    }
    found.values.toList()
}
