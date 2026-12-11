package com.linas.zxys.cast

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException

/** 安卓 / 桌面：SSDP M-SEARCH（发两遍，收单播回复里的 LOCATION）。 */
actual suspend fun ssdpSearch(timeoutMs: Long): List<String> = withContext(Dispatchers.IO) {
    val out = LinkedHashSet<String>()
    try {
        DatagramSocket().use { s ->
            s.soTimeout = 400
            val group = InetAddress.getByName("239.255.255.250")
            for (st in listOf(Dlna.AVT, "urn:schemas-upnp-org:device:MediaRenderer:1")) {
                val msg = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $st\r\n\r\n".toByteArray()
                runCatching { s.send(DatagramPacket(msg, msg.size, group, 1900)) }
            }
            val deadline = System.currentTimeMillis() + timeoutMs
            val buf = ByteArray(4096)
            while (System.currentTimeMillis() < deadline) {
                val p = DatagramPacket(buf, buf.size)
                try {
                    s.receive(p)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val text = String(p.data, 0, p.length)
                text.lineSequence().firstOrNull { it.startsWith("LOCATION:", true) }?.substringAfter(':')?.trim()?.let { out += it }
            }
        }
    } catch (_: Throwable) {
    }
    out.toList()
}
