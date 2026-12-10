package com.linas.zxys.platform

import com.linas.zxys.data.FetchError
import com.linas.zxys.data.FetchException
import com.linas.zxys.data.VodDetail
import com.linas.zxys.data.VodItem
import com.linas.zxys.data.VodSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf

/** 桌面/iOS 播放内核在第三期接入（vlcj / MPVKit）；现在是只改状态的占位。 */
open class StubPlayerEngine(override val name: String) : PlayerEngine {
    private val _state = MutableStateFlow(PlayState.Idle)
    override val state: StateFlow<PlayState> = _state
    private val _events = MutableSharedFlow<PlayerEvent>(extraBufferCapacity = 16)
    override val events: SharedFlow<PlayerEvent> = _events
    override val positionMs: Long get() = 0L
    override val durationMs: Long get() = 0L
    override val isBuffering: Boolean get() = false
    override var userPaused: Boolean = false
        protected set

    override fun attachSurface(surface: Any?) {}
    override fun open(url: String, headers: Map<String, String>) { _state.value = PlayState.Loading }
    override fun play(request: PlayRequest) { _state.value = PlayState.Loading }
    override fun play() { userPaused = false; _state.value = PlayState.Playing }
    override fun pause() { userPaused = true; _state.value = PlayState.Paused }
    override fun togglePause(): Boolean { if (userPaused) play() else pause(); return userPaused }
    override fun seekTo(positionMs: Long) {}
    override fun seekBy(deltaMs: Long) {}
    override fun setSpeed(speed: Float) {}
    override fun stop() { _state.value = PlayState.Idle }
    override fun release() { _state.value = PlayState.Idle }
}

/**
 * jar/py 源在非安卓平台：一律失败为 FetchException(Unsupported, "仅安卓可用")，界面据 canRun 灰显，不报错。
 * 第四期改成“电视当引擎”（局域网借电视跑）+ 远程桥接。
 */
open class UnsupportedSpiderEngine(
    override val unavailableReason: String = "仅安卓可用"
) : SpiderEngine {
    override val supportsJar: Boolean = false
    override val supportsPy: Boolean = false
    override fun canRun(source: VodSource): Boolean = false
    private fun <T> no(): Result<T> = Result.failure(FetchException(FetchError.Unsupported, unavailableReason))
    override suspend fun home(source: VodSource): Result<List<Pair<String, String>>> = no()
    override suspend fun browse(source: VodSource, tid: String, pg: Int): Result<Pair<List<VodItem>, Int>> = no()
    override suspend fun search(source: VodSource, wd: String): Result<List<VodItem>> = no()
    override suspend fun detail(source: VodSource, vodId: String): Result<VodDetail> = no()
    override suspend fun resolvePlay(source: VodSource, flag: String, playId: String): Result<Pair<String, Map<String, String>>> = no()
}

open class StubLanDiscovery : LanDiscovery {
    override fun discover(serviceType: String): Flow<List<LanDevice>> = flowOf(emptyList())
    override fun advertise(name: String, port: Int) {}
    override fun stop() {}
}

/** 仅内存，占位用；正式实现必须落到平台安全存储（安卓已接 SecretStore）。 */
open class InMemorySecureStore : SecureStore {
    private val map = mutableMapOf<String, String>()
    override fun get(key: String) = map[key]
    override fun put(key: String, value: String) { map[key] = value }
    override fun remove(key: String) { map.remove(key) }
}

