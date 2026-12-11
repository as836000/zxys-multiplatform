package com.linas.zxys.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import com.linas.zxys.engine.ZxysAndroid
import com.linas.zxys.platform.LanDevice
import com.linas.zxys.platform.LanDiscovery
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 4期：安卓 mDNS（NsdManager）。电视端 advertise 注册 `_zxys._tcp`；手机端 discover 找电视。
 * 解析（resolveService）同一时间只能一个，排队做。
 */
class NsdDiscovery : LanDiscovery {
    private val ctx: Context get() = ZxysAndroid.appContext
    private val nsd: NsdManager? get() = ctx.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private var regListener: NsdManager.RegistrationListener? = null
    private var discListener: NsdManager.DiscoveryListener? = null
    private var mlock: WifiManager.MulticastLock? = null
    private val resolver = Executors.newSingleThreadExecutor()

    override fun discover(serviceType: String): Flow<List<LanDevice>> = callbackFlow {
        val mgr = nsd ?: run { trySend(emptyList()); close(); return@callbackFlow }
        acquireLock()
        val found = ConcurrentHashMap<String, LanDevice>()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(t: String?, code: Int) { close() }
            override fun onStopDiscoveryFailed(t: String?, code: Int) {}
            override fun onDiscoveryStarted(t: String?) {}
            override fun onDiscoveryStopped(t: String?) {}
            override fun onServiceLost(info: NsdServiceInfo?) {
                val n = info?.serviceName ?: return
                if (found.remove(n) != null) trySend(found.values.toList())
            }
            override fun onServiceFound(info: NsdServiceInfo?) {
                info ?: return
                resolver.execute {
                    val latch = java.util.concurrent.CountDownLatch(1)
                    try {
                        @Suppress("DEPRECATION")
                        mgr.resolveService(info, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(i: NsdServiceInfo?, code: Int) { latch.countDown() }
                            override fun onServiceResolved(i: NsdServiceInfo?) {
                                @Suppress("DEPRECATION")
                                val host = i?.host?.hostAddress
                                if (i != null && host != null && !host.contains(':')) {
                                    found[i.serviceName] = LanDevice(i.serviceName, host, i.port, "zxys")
                                    trySend(found.values.toList())
                                }
                                latch.countDown()
                            }
                        })
                        latch.await(6, java.util.concurrent.TimeUnit.SECONDS)
                    } catch (_: Throwable) {
                    }
                }
            }
        }
        discListener = listener
        try {
            mgr.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Throwable) {
            trySend(emptyList())
        }
        awaitClose {
            runCatching { mgr.stopServiceDiscovery(listener) }
            discListener = null
            releaseLock()
        }
    }

    override fun advertise(name: String, port: Int) {
        val mgr = nsd ?: return
        if (regListener != null) return
        val info = NsdServiceInfo().apply {
            serviceName = name
            serviceType = "_zxys._tcp"
            setPort(port)
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onRegistrationFailed(i: NsdServiceInfo?, code: Int) { regListener = null }
            override fun onUnregistrationFailed(i: NsdServiceInfo?, code: Int) {}
            override fun onServiceRegistered(i: NsdServiceInfo?) {}
            override fun onServiceUnregistered(i: NsdServiceInfo?) {}
        }
        regListener = l
        runCatching { mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, l) }.onFailure { regListener = null }
    }

    override fun stop() {
        val mgr = nsd ?: return
        regListener?.let { runCatching { mgr.unregisterService(it) } }
        regListener = null
        discListener?.let { runCatching { mgr.stopServiceDiscovery(it) } }
        discListener = null
        releaseLock()
    }

    private fun acquireLock() {
        if (mlock != null) return
        runCatching {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            mlock = wm?.createMulticastLock("zxys-cast")?.apply { setReferenceCounted(false); acquire() }
        }
    }

    private fun releaseLock() {
        runCatching { mlock?.release() }
        mlock = null
    }
}
