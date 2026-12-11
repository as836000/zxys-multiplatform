package com.linas.zxys.cast

import com.linas.zxys.net.LanScan
import com.linas.zxys.platform.LanDiscovery
import com.linas.zxys.platform.createLanDiscovery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 投屏设备列表里的一台电视。[via]：mdns / scan / known / manual。 */
data class TvDevice(
    val id: String,
    val name: String,
    val host: String,
    val port: Int = CAST_PORT,
    val paired: Boolean = false,
    val engine: Boolean = false,
    val via: String = "",
    val online: Boolean = true,
)

/**
 * 4期：发送端总管（手机 / 电脑 / iOS 共用，App 启动时 [init]）。
 * 设备发现（mDNS + 记住的 + 扫局域网 + 手输）、当前投屏连接、「电视当引擎」的连接保活。
 */
object Cast {
    private var _store: CastStore? = null
    val store: CastStore get() = _store ?: CastStore({ null }, {}).also { _store = it }
    var clientName: String = "ZXYS"
        private set
    private val scope = CoroutineScope(SupervisorJob() + com.linas.zxys.data.ioDispatcher)

    private val _devices = MutableStateFlow<List<TvDevice>>(emptyList())
    val devices: StateFlow<List<TvDevice>> = _devices
    private val _session = MutableStateFlow<CastSession?>(null)
    val session: StateFlow<CastSession?> = _session
    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning
    private val _engineAvailable = MutableStateFlow(false)
    /** 局域网里有配好对、能跑 jar/py 的电视连着（桌面/iOS 的 jar/py 源据此解除灰显）。 */
    val engineAvailable: StateFlow<Boolean> = _engineAvailable

    private var discovery: LanDiscovery? = null
    private var discoveryJob: Job? = null
    private var keeperJob: Job? = null
    private val connectLock = Mutex()
    private var lastEngineTry = 0L

    fun init(store: CastStore, clientName: String) {
        _store = store
        this.clientName = clientName
        refreshKnown()
    }

    private fun refreshKnown() {
        val known = store.knownTvs().map { TvDevice(it.id, it.name, it.host, it.port, paired = it.token.isNotBlank(), engine = it.engine, via = "known", online = false) }
        merge(known, replaceOnline = false)
    }

    private fun merge(list: List<TvDevice>, replaceOnline: Boolean = true) {
        val cur = _devices.value.associateBy { it.id }.toMutableMap()
        for (d in list) {
            val old = cur[d.id]
            cur[d.id] = if (old == null) d else d.copy(
                paired = d.paired || old.paired,
                engine = d.engine || old.engine,
                online = if (replaceOnline) d.online || old.online else old.online || d.online,
                via = if (d.via == "known") old.via else d.via,
                name = d.name.ifBlank { old.name },
            )
        }
        val pairedIds = store.knownTvs().filter { it.token.isNotBlank() }.map { it.id }.toSet()
        _devices.value = cur.values.map { it.copy(paired = it.id in pairedIds) }
            .sortedWith(compareByDescending<TvDevice> { it.online }.thenByDescending { it.paired }.thenBy { it.name })
    }

    /** 打开投屏面板时调：mDNS 发现 + 认一遍记住的电视在不在线。 */
    fun startDiscovery() {
        refreshKnown()
        if (discoveryJob?.isActive == true) return
        discoveryJob = scope.launch {
            launch { pingKnown() }
            val d = runCatching { createLanDiscovery() }.getOrNull() ?: return@launch
            discovery = d
            runCatching {
                d.discover(CAST_SERVICE).collect { found ->
                    for (f in found) {
                        val info = CastSession.info(f.host, f.port) ?: continue
                        merge(listOf(TvDevice(info.id, info.name, f.host, f.port, engine = info.engine, via = "mdns")))
                    }
                }
            }
        }
    }

    fun stopDiscovery() {
        discoveryJob?.cancel(); discoveryJob = null
        runCatching { discovery?.stop() }; discovery = null
    }

    private suspend fun pingKnown() {
        for (k in store.knownTvs()) {
            val info = CastSession.info(k.host, k.port, 1500)
            if (info != null && info.id == k.id) merge(listOf(TvDevice(k.id, info.name, k.host, k.port, engine = info.engine, via = "known")))
        }
    }

    /** 扫局域网 /24 的 9958（mDNS 被路由器挡掉时用）。 */
    suspend fun scanLan(onProgress: ((Int, Int) -> Unit)? = null): Int {
        _scanning.value = true
        try {
            val found = LanScan.scan(CAST_PORT, onProgress = onProgress) { h -> CastSession.info(h, CAST_PORT, 1500)?.let { h to it } }
            merge(found.map { (h, info) -> TvDevice(info.id, info.name, h, CAST_PORT, engine = info.engine, via = "scan") })
            return found.size
        } finally {
            _scanning.value = false
        }
    }

    /** 手输「IP」或「IP:端口」。 */
    suspend fun addManual(text: String): TvDevice? {
        val t = text.trim().removePrefix("http://").trimEnd('/')
        val host = t.substringBefore(':')
        val port = t.substringAfter(':', "").toIntOrNull() ?: CAST_PORT
        if (host.isBlank()) return null
        val info = CastSession.info(host, port, 3000) ?: return null
        val d = TvDevice(info.id, info.name, host, port, engine = info.engine, via = "manual")
        merge(listOf(d))
        return d
    }

    /** 连一台电视（关掉上一条）。首次配对时 [onPairing] 拿到配对码。 */
    suspend fun connect(dev: TvDevice, onPairing: (String) -> Unit): CastSession = connectLock.withLock {
        _session.value?.let { if (it.isOpen && it.tv.id == dev.id) return@withLock it }
        _session.value?.close()
        _session.value = null
        val s = CastSession.open(dev.host, dev.port, store, clientName, dev.id, onPairing)
        _session.value = s
        merge(listOf(dev.copy(paired = true, online = true, engine = s.tv.engine, name = s.tv.name)))
        _engineAvailable.value = s.tv.engine
        watch(s)
        s
    }

    private fun watch(s: CastSession) {
        scope.launch {
            s.connected.collect { ok ->
                if (!ok && _session.value === s) {
                    _session.value = null
                    _engineAvailable.value = false
                }
            }
        }
    }

    fun disconnect() {
        _session.value?.close()
        _session.value = null
        _engineAvailable.value = false
    }

    fun forget(dev: TvDevice) {
        if (_session.value?.tv?.id == dev.id) disconnect()
        store.forgetTv(dev.id)
        _devices.value = _devices.value.filter { it.id != dev.id }
    }

    /**
     * 「电视当引擎」要用的连接：有开着的就用；没有就静默连记住的、能跑引擎的电视（不弹配对，失败 20 秒内不重试）。
     */
    suspend fun engineSession(): CastSession? {
        _session.value?.takeIf { it.isOpen && it.tv.engine }?.let { return it }
        if (!store.load().useTvEngine) return null
        val now = com.linas.zxys.data.nowMs()
        if (now - lastEngineTry < 20_000) return null
        lastEngineTry = now
        return connectLock.withLock {
            _session.value?.takeIf { it.isOpen && it.tv.engine }?.let { return@withLock it }
            for (k in store.knownTvs().filter { it.engine && it.token.isNotBlank() }) {
                val s = try {
                    CastSession.open(k.host, k.port, store, clientName, k.id, allowPairing = false)
                } catch (e: CancellationException) { throw e } catch (_: Throwable) { null } ?: continue
                _session.value?.close()
                _session.value = s
                _engineAvailable.value = s.tv.engine
                watch(s)
                return@withLock s
            }
            null
        }
    }

    /** 桌面/iOS 启动后：后台每 45 秒保一次「电视当引擎」的连接（局域网里没电视就安静地不可用）。 */
    fun startEngineKeeper() {
        if (keeperJob?.isActive == true) return
        keeperJob = scope.launch {
            delay(1500)
            while (isActive) {
                if (store.load().useTvEngine && store.knownTvs().any { it.engine && it.token.isNotBlank() }) {
                    lastEngineTry = 0
                    runCatching { engineSession() }
                }
                _engineAvailable.value = _session.value?.let { it.isOpen && it.tv.engine } == true
                delay(45_000)
            }
        }
    }

    fun setUseTvEngine(on: Boolean) {
        store.update { it.copy(useTvEngine = on) }
        if (!on) _engineAvailable.value = false else { lastEngineTry = 0; scope.launch { runCatching { engineSession() } } }
    }
}
