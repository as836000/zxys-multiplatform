package com.linas.zxys.platform

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf

/** 各平台 actual 在第一期都委托给这些空实现。 */
open class StubPlayerEngine(override val name: String) : PlayerEngine {
    private val _state = MutableStateFlow(PlayState.Idle)
    override val state: StateFlow<PlayState> = _state
    override fun open(url: String, headers: Map<String, String>) { _state.value = PlayState.Loading }
    override fun play() { _state.value = PlayState.Playing }
    override fun pause() { _state.value = PlayState.Paused }
    override fun seekTo(positionMs: Long) {}
    override fun release() { _state.value = PlayState.Idle }
}

open class StubSpiderEngine(
    override val supportsJar: Boolean = false,
    override val supportsPy: Boolean = false,
) : SpiderEngine {
    override suspend fun home(sourceKey: String) = "{}"
    override suspend fun category(sourceKey: String, tid: String, page: Int) = "{}"
    override suspend fun detail(sourceKey: String, ids: List<String>) = "{}"
    override suspend fun search(sourceKey: String, keyword: String) = "{}"
    override suspend fun playerContent(sourceKey: String, flag: String, id: String) = "{}"
}

open class StubLanDiscovery : LanDiscovery {
    override fun discover(serviceType: String): Flow<List<LanDevice>> = flowOf(emptyList())
    override fun advertise(name: String, port: Int) {}
    override fun stop() {}
}

/** 仅内存，占位用；正式实现必须落到平台安全存储。 */
open class InMemorySecureStore : SecureStore {
    private val map = mutableMapOf<String, String>()
    override fun get(key: String) = map[key]
    override fun put(key: String, value: String) { map[key] = value }
    override fun remove(key: String) { map.remove(key) }
}
