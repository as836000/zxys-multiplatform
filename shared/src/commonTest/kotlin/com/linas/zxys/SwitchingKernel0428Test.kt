package com.linas.zxys

import com.linas.zxys.data.WatchdogTarget
import com.linas.zxys.platform.PlayRequest
import com.linas.zxys.platform.PlayerEngine
import com.linas.zxys.platform.PlayerEvent
import com.linas.zxys.platform.PlayerKernel
import com.linas.zxys.platform.SwitchingPlayerEngine
import com.linas.zxys.platform.startedSignal
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 0.4.28：双内核双向自动回落一次 + 防乒乓。
 * Windows / 安卓默认备用先播后，备用播不了要能自动换系统原生；换过去之后本轮不再自动翻回来。
 * 起播信号以真帧为准（VLC 的 Playing 在首帧前就到）。
 */
class SwitchingKernel0428Test {

    // 0.4.32：SwitchingPlayerEngine 用 Dispatchers.Main 收事件；安卓单测（JVM）没有主线程调度器，
    // 以前这几项在 testDebugUnitTest 上一直报「Dispatchers.Main was accessed…」。没有 Main 时临时借 Default，测完复原；
    // 桌面（Swing Main）/ iOS 有 Main 不动。
    private var mainPatched = false

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @BeforeTest fun patchMainIfMissing() {
        val ok = runCatching { kotlinx.coroutines.Dispatchers.Main.isDispatchNeeded(kotlin.coroutines.EmptyCoroutineContext) }.isSuccess
        if (!ok) { kotlinx.coroutines.Dispatchers.setMain(kotlinx.coroutines.Dispatchers.Default); mainPatched = true }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @AfterTest fun restoreMain() {
        if (mainPatched) { kotlinx.coroutines.Dispatchers.resetMain(); mainPatched = false }
    }

    private class FakeEngine(override val name: String) : PlayerEngine, WatchdogTarget {
        private val _state = MutableStateFlow(com.linas.zxys.platform.PlayState.Idle)
        override val state: StateFlow<com.linas.zxys.platform.PlayState> = _state
        private val _events = MutableSharedFlow<PlayerEvent>(extraBufferCapacity = 32)
        override val events: SharedFlow<PlayerEvent> = _events
        override var positionMs: Long = 0
        override var durationMs: Long = 0
        override var isBuffering: Boolean = false
        override var userPaused: Boolean = false
        override var isPlaying: Boolean = false
        var started: Boolean = false
        override val hasStarted: Boolean get() = started
        var frames: Int = 0
        override fun displayedFrames(): Int = frames
        override var lastActivityMs: Long = 0
        override var playCalledWallMs: Long = 0
        val plays = mutableListOf<PlayRequest>()
        var released: Boolean = false

        fun emit(ev: PlayerEvent) { _events.tryEmit(ev) }
        override fun attachSurface(surface: Any?) {}
        override fun open(url: String, headers: Map<String, String>) = play(PlayRequest(url, headers))
        override fun play(request: PlayRequest) { plays += request }
        override fun play() {}
        override fun pause() {}
        override fun togglePause(): Boolean = false
        override fun seekTo(positionMs: Long) {}
        override fun seekBy(deltaMs: Long) {}
        override fun setSpeed(speed: Float) {}
        override fun stop() {}
        override fun release() { released = true }
        override fun nudge() {}
        override fun reopenAtCurrent(keepPosition: Boolean): Boolean = true
    }

    private fun await(cond: () -> Boolean) = runBlocking {
        val t0 = System.nanoTime()
        while (!cond()) {
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 5_000, "等待超时")
            delay(50)
        }
    }

    @Test fun startedSignalPrefersRealFrames() {
        assertTrue(startedSignal(5, hasStarted = false))
        assertFalse(startedSignal(0, hasStarted = true)) // Playing 已到但零帧 = 没起播
        assertTrue(startedSignal(-1, hasStarted = true))  // 读不到帧计数退回 hasStarted
        assertFalse(startedSignal(-1, hasStarted = false))
    }

    /** 等 pipe 的事件收集器订阅上（replay=0：订阅前到的事件会丢；真机报错远晚于起播，这里手动等）。 */
    private fun settle() { runBlocking { delay(500) } }

    @Test fun backupFirstErrorFallsBackToNativeOnceNoPingpong() {
        val backup = FakeEngine("backup")
        val native = FakeEngine("native")
        val sw = SwitchingPlayerEngine(false, { native }, { backup }, PlayerKernel.Backup)
        try {
            sw.play(PlayRequest("https://example.com/a.m3u8"))
            assertEquals(1, backup.plays.size)
            settle()
            backup.emit(PlayerEvent.Error("boom"))
            // kernel 先翻、play 紧随其后（跨线程可见性窗口），一起等
            await { sw.kernel.value == PlayerKernel.Native && native.plays.size == 1 }
            assertEquals("https://example.com/a.m3u8", native.plays.single().url)
            // 换过去的内核再报错：本轮不再自动翻回备用（防乒乓）
            settle()
            native.emit(PlayerEvent.Error("boom2"))
            await { native.plays.size == 1 && backup.plays.size == 1 }
            // 再等一会确认没有迟到的翻转
            runBlocking { delay(300) }
            assertEquals(PlayerKernel.Native, sw.kernel.value)
            assertEquals(1, backup.plays.size)
        } finally { sw.release() }
    }

    @Test fun backupEndedBeforeAnyFrameFallsBackToNative() {
        val backup = FakeEngine("backup")
        val native = FakeEngine("native")
        val sw = SwitchingPlayerEngine(false, { native }, { backup }, PlayerKernel.Backup)
        try {
            sw.play(PlayRequest("https://example.com/a.m3u8"))
            // 模拟 VLC：Playing 到过（hasStarted=true）但帧计数仍 0，紧接着 Ended = 没出画面就结束
            backup.started = true
            backup.frames = 0
            settle()
            backup.emit(PlayerEvent.Playing)
            backup.emit(PlayerEvent.Ended)
            await { sw.kernel.value == PlayerKernel.Native && native.plays.size == 1 }
        } finally { sw.release() }
    }

    @Test fun nativeFirstErrorStillFallsBackToBackup() {
        val backup = FakeEngine("backup")
        val native = FakeEngine("native")
        val sw = SwitchingPlayerEngine(false, { native }, { backup }, PlayerKernel.Native)
        try {
            sw.play(PlayRequest("https://example.com/a.m3u8"))
            assertEquals(1, native.plays.size)
            settle()
            native.emit(PlayerEvent.Error("boom"))
            await { sw.kernel.value == PlayerKernel.Backup && backup.plays.size == 1 }
        } finally { sw.release() }
    }

    @Test fun backupFailureIsStickyForNextEpisodeAndManualSwitchClearsIt() {
        val backup = FakeEngine("backup")
        val native = FakeEngine("native")
        val sw = SwitchingPlayerEngine(false, { native }, { backup }, PlayerKernel.Backup)
        try {
            sw.play(PlayRequest("https://example.com/a.m3u8"))
            settle()
            backup.emit(PlayerEvent.Error("boom"))
            await { sw.kernel.value == PlayerKernel.Native && native.plays.isNotEmpty() }
            val nativePlaysAfterFlip = native.plays.size
            // 下一集：停在系统原生，不再先试备用
            settle()
            sw.play(PlayRequest("https://example.com/b.m3u8"))
            assertEquals(PlayerKernel.Native, sw.kernel.value)
            assertEquals(nativePlaysAfterFlip + 1, native.plays.size)
            assertEquals(1, backup.plays.size)
            // 用户手动切回备用：清掉本页备用失败标记并重播
            sw.selectKernel(PlayerKernel.Backup)
            assertEquals(PlayerKernel.Backup, sw.kernel.value)
            assertEquals(2, backup.plays.size)
        } finally { sw.release() }
    }

    /** 2027-01-01：备用（旧版唯一内核）先播时不做「几秒没画面就换」；系统原生先播（盒子/转译机）超时仍翻备用。 */
    @Test fun backupFirstNoTimeoutFlipNativeFirstStillDoes() {
        val oldLive = com.linas.zxys.platform.NativePlayers.liveTimeoutMs
        com.linas.zxys.platform.NativePlayers.liveTimeoutMs = 300L
        try {
            val backup = FakeEngine("backup"); val native = FakeEngine("native")
            val sw = SwitchingPlayerEngine(true, { native }, { backup }, PlayerKernel.Backup)
            try {
                sw.play(PlayRequest("https://example.com/live.m3u8"))
                settle(); backup.playCalledWallMs = 123L // 守护协程先记下起点，再模拟内核真起播
                runBlocking { delay(1500) }
                assertEquals(PlayerKernel.Backup, sw.kernel.value)
                assertEquals(0, native.plays.size)
            } finally { sw.release() }
            val backup2 = FakeEngine("backup"); val native2 = FakeEngine("native")
            val sw2 = SwitchingPlayerEngine(true, { native2 }, { backup2 }, PlayerKernel.Native)
            try {
                sw2.play(PlayRequest("https://example.com/live.m3u8"))
                settle(); native2.playCalledWallMs = 123L
                await { sw2.kernel.value == PlayerKernel.Backup && backup2.plays.size == 1 }
            } finally { sw2.release() }
        } finally { com.linas.zxys.platform.NativePlayers.liveTimeoutMs = oldLive }
    }
}
