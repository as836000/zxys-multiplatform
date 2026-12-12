package com.linas.zxys.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** 看门狗需要从引擎读/对引擎做的事（VlcEngine 实现；第三期 vlcj/MPV 也实现）。 */
interface WatchdogTarget {
    val positionMs: Long
    val durationMs: Long
    val isBuffering: Boolean
    val isPlaying: Boolean
    /** 这一路收到过 Playing。 */
    val hasStarted: Boolean
    val userPaused: Boolean
    /** 引擎最后一次有动静（Opening / 缓冲百分比变化 / 时间前进）的墙钟。 */
    val lastActivityMs: Long
    /** 这一路真正调 play() 的墙钟（去广告预取之后）。 */
    val playCalledWallMs: Long
    /** 已显示画面帧数（读不到 -1）。 */
    fun displayedFrames(): Int
    /** 软恢复（暂停→继续）。 */
    fun nudge()
    /** 同一地址从当前进度原地重开。 */
    fun reopenAtCurrent(keepPosition: Boolean = true): Boolean
}

/**
 * fix13–16 点播看门狗的 500ms 轮询，从 PlayerActivity.kt 的 LaunchedEffect(vlcActive) 里抽出：
 * - 起播判死：[PlaybackGuardState.vodStartStalled]（35s 无 Playing 且 20s 无动静，硬顶 75s）→ onStartFailed
 * - 播中卡死：[PlaybackGuardState.tick] → SOFT 调 nudge()、REOPEN 调 reopenAtCurrent() + afterReopen()、GIVE_UP 回调
 * 换源/换线（兜底链）不在这里，由播放页（2b）收到 onStartFailed / onGiveUp 后决定（fix16：只试同源其他线路）。
 *
 * 直播的 5 秒死流判定、mid-stall、dead-zone 留给播放页（它们决定的是换台，不是引擎动作）。
 */
class VodWatchdog(
    private val target: WatchdogTarget,
    private val guard: PlaybackGuardState = PlaybackGuard,
    private val onAction: (PlaybackGuardState.Action, String) -> Unit = { _, _ -> },
    private val onStartFailed: (String) -> Unit = {}
) {
    private var job: Job? = null
    /** 起表时间（含去广告预取）；播放页每次 playVlcAt 时调 [markStart]。 */
    private var watchStart = 0L
    private var lastStallFireMs = 0L
    /** 换源进行中（播放页设置），期间不判卡死。 */
    var switching = false

    fun markStart(now: Long = nowMs()) {
        watchStart = now
        guard.onStart(now)
    }

    fun start(scope: CoroutineScope) {
        job?.cancel()
        job = scope.launch {
            while (isActive) {
                step(nowMs())
                delay(500)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    /** 单步（可测试）。 */
    fun step(now: Long) {
        val noFrame = !target.hasStarted
        if (!target.userPaused && noFrame && !switching) {
            if (guard.vodStartStalled(now, watchStart, target.playCalledWallMs, target.lastActivityMs) &&
                now - lastStallFireMs >= PlayerConfig.bufferTimeoutMs
            ) {
                lastStallFireMs = now
                val msg = "${(now - watchStart) / 1000} 秒还没播起来，未收到播放器报错"
                onStartFailed(msg)
                watchStart = now
            }
        }
        val act = guard.tick(
            now, target.positionMs, target.durationMs, target.hasStarted,
            target.userPaused, target.isBuffering, switching, target.displayedFrames()
        )
        when (act) {
            PlaybackGuardState.Action.SOFT -> {
                onAction(act, "播中卡住：进度/画面 7 秒以上不动，软恢复（暂停→继续）")
                target.nudge()
            }
            PlaybackGuardState.Action.REOPEN -> {
                onAction(act, "软恢复后仍卡住：同地址从当前进度原地重开（不换源）")
                if (target.reopenAtCurrent(true)) guard.afterReopen(nowMs())
            }
            PlaybackGuardState.Action.GIVE_UP -> onAction(act, "原地重开额度用完仍卡住，停下等用户操作")
            PlaybackGuardState.Action.NONE -> {}
        }
    }

    /** 卡着的时候也转圈（以前 isPlaying 为真、画面卡住也不转）。 */
    // 0.4.5：看门狗没在跑（直播 / 音乐 / 已停）时不算卡——PlaybackGuard 是全局单例，直播时它还留着上一集点播的
    // 进度基线，以前直播一直判「卡着」→ 画面中间圈一直转。
    fun looksStalled(now: Long = nowMs()): Boolean = job != null && !target.userPaused && guard.looksStalled(now)
}
