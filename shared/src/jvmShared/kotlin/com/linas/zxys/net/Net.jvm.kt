package com.linas.zxys.net

import io.ktor.network.sockets.toJavaAddress
import java.net.Inet4Address
import java.net.NetworkInterface

/** 安卓 / 桌面：枚举网卡（跳过回环、虚拟网卡优先级靠后）。 */
actual fun localIpv4s(): List<String> = try {
    val out = mutableListOf<Pair<Int, String>>()
    for (ni in NetworkInterface.getNetworkInterfaces().toList()) {
        if (!ni.isUp || ni.isLoopback) continue
        val name = (ni.name + " " + (ni.displayName ?: "")).lowercase()
        val virtual = listOf("docker", "veth", "vmnet", "vbox", "virtual", "hyper-v", "tun", "tap", "utun", "br-", "zt").any { name.contains(it) }
        val wifi = listOf("wlan", "wi-fi", "wifi", "en0", "eth0", "wireless").any { name.contains(it) }
        for (a in ni.inetAddresses.toList()) {
            if (a !is Inet4Address || a.isLoopbackAddress || a.isLinkLocalAddress) continue
            val ip = a.hostAddress ?: continue
            val score = (if (virtual) 0 else 2) + (if (wifi) 1 else 0) + (if (LanScan.isPrivate(ip)) 4 else 0)
            out += score to ip
        }
    }
    out.sortedByDescending { it.first }.map { it.second }.distinct()
} catch (_: Throwable) {
    emptyList()
}

actual fun socketIp(addr: io.ktor.network.sockets.SocketAddress): String {
    val j = addr.toJavaAddress() as? java.net.InetSocketAddress ?: return ""
    return j.address?.hostAddress ?: j.hostString ?: ""
}
