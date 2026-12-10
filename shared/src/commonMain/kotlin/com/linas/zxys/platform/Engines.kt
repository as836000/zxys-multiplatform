package com.linas.zxys.platform

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/* ---------- 平台能力接口（第一期只有占位实现） ---------- */

enum class PlayState { Idle, Loading, Playing, Paused, Ended, Error }

/** 播放内核：安卓 libVLC / 桌面 vlcj / iOS MPVKit。 */
interface PlayerEngine {
    val name: String
    val state: StateFlow<PlayState>
    fun open(url: String, headers: Map<String, String> = emptyMap())
    fun play()
    fun pause()
    fun seekTo(positionMs: Long)
    fun release()
}

/** 爬虫引擎：安卓本地跑 jar/py/Guard；其他端借电视或远程桥接。 */
interface SpiderEngine {
    val supportsJar: Boolean
    val supportsPy: Boolean
    suspend fun home(sourceKey: String): String
    suspend fun category(sourceKey: String, tid: String, page: Int): String
    suspend fun detail(sourceKey: String, ids: List<String>): String
    suspend fun search(sourceKey: String, keyword: String): String
    suspend fun playerContent(sourceKey: String, flag: String, id: String): String
}

data class LanDevice(val name: String, val host: String, val port: Int, val kind: String)

/** 局域网发现：mDNS _zxys._tcp（NSD / Bonjour / JmDNS）。 */
interface LanDiscovery {
    fun discover(serviceType: String = "_zxys._tcp"): Flow<List<LanDevice>>
    fun advertise(name: String, port: Int = 9958)
    fun stop()
}

/** 安全存储：安卓 Keystore / iOS 钥匙串 / 桌面本地加密文件。 */
interface SecureStore {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(key: String)
}

/** 当前平台名，例如 "Android" / "Android TV" / "Desktop (Windows)" / "iOS"。 */
expect fun platformName(): String

expect fun createPlayerEngine(): PlayerEngine
expect fun createSpiderEngine(): SpiderEngine
expect fun createLanDiscovery(): LanDiscovery
expect fun createSecureStore(): SecureStore
