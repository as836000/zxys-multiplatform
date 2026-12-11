package com.linas.zxys.net

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import platform.posix.AF_INET
import platform.posix.INET_ADDRSTRLEN
import platform.darwin.freeifaddrs
import platform.darwin.getifaddrs
import platform.darwin.ifaddrs
import platform.darwin.inet_ntop
import platform.posix.sockaddr_in

/** iOS：getifaddrs 枚举 IPv4（en0 = WiFi 优先）。 */
@OptIn(ExperimentalForeignApi::class)
actual fun localIpv4s(): List<String> = try {
    val out = mutableListOf<Pair<Int, String>>()
    memScoped {
        val ifap = alloc<CPointerVar<ifaddrs>>()
        if (getifaddrs(ifap.ptr) == 0) {
            var p: CPointer<ifaddrs>? = ifap.value
            while (p != null) {
                val ifa = p.pointed
                val addr = ifa.ifa_addr
                if (addr != null && addr.pointed.sa_family.toInt() == AF_INET) {
                    val name = ifa.ifa_name?.toKString() ?: ""
                    val sin = addr.reinterpret<sockaddr_in>()
                    val buf = allocArray<ByteVar>(INET_ADDRSTRLEN)
                    inet_ntop(AF_INET, sin.pointed.sin_addr.ptr, buf, INET_ADDRSTRLEN.toUInt())
                    val ip = buf.toKString()
                    if (!ip.startsWith("127.") && !ip.startsWith("169.254.")) {
                        out += ((if (name == "en0") 2 else 0) + (if (LanScan.isPrivate(ip)) 4 else 0)) to ip
                    }
                }
                p = ifa.ifa_next
            }
            freeifaddrs(ifap.value)
        }
    }
    out.sortedByDescending { it.first }.map { it.second }.distinct()
} catch (_: Throwable) {
    emptyList()
}

/** iOS：ktor 原生实现里 hostname 就是 inet_ntop 出来的数字地址。 */
actual fun socketIp(addr: io.ktor.network.sockets.SocketAddress): String =
    (addr as? io.ktor.network.sockets.InetSocketAddress)?.hostname ?: ""
