package com.linas.zxys.net

import com.linas.zxys.platform.LanDevice
import com.linas.zxys.platform.LanDiscovery
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener

/** 4期：桌面 mDNS（JmDNS）。绑在首选局域网网卡上（多网卡的 Windows 上默认网卡常是虚拟网卡）。 */
class JmdnsDiscovery : LanDiscovery {
    private var jmdns: JmDNS? = null

    @Synchronized
    private fun dns(): JmDNS? {
        jmdns?.let { return it }
        return runCatching {
            val ip = localIpv4s().firstOrNull()
            (if (ip != null) JmDNS.create(InetAddress.getByName(ip), "zxys-" + ip.replace('.', '-')) else JmDNS.create())
        }.getOrNull()?.also { jmdns = it }
    }

    override fun discover(serviceType: String): Flow<List<LanDevice>> = callbackFlow {
        val d = dns() ?: run { trySend(emptyList()); close(); return@callbackFlow }
        val type = serviceType.trimEnd('.') + ".local."
        val found = ConcurrentHashMap<String, LanDevice>()
        val l = object : ServiceListener {
            override fun serviceAdded(e: ServiceEvent) { runCatching { d.requestServiceInfo(e.type, e.name, 3000) } }
            override fun serviceRemoved(e: ServiceEvent) {
                if (found.remove(e.name) != null) trySend(found.values.toList())
            }
            override fun serviceResolved(e: ServiceEvent) {
                val info = e.info ?: return
                val host = info.inet4Addresses.firstOrNull()?.hostAddress ?: return
                found[e.name] = LanDevice(e.name, host, info.port, "zxys")
                trySend(found.values.toList())
            }
        }
        d.addServiceListener(type, l)
        awaitClose { runCatching { d.removeServiceListener(type, l) } }
    }

    override fun advertise(name: String, port: Int) {
        val d = dns() ?: return
        runCatching { d.registerService(ServiceInfo.create("_zxys._tcp.local.", name, port, "ZXYS Cast")) }
    }

    override fun stop() {
        val d = jmdns ?: return
        jmdns = null
        Thread { runCatching { d.unregisterAllServices(); d.close() } }.apply { isDaemon = true }.start()
    }
}
