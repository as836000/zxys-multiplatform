package com.linas.zxys.data

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile

/**
 * fix13：点播起播判定 + 播中卡死看门狗（纯状态机）。来源 android data/PlaybackGuard.kt（fix16），逐行照搬。
 *
 * - 起播判死：引擎 play() 后 [PlayerConfig.vodStartTimeoutMs]（35s）还没 Playing、且 [PlayerConfig.vodStartIdleMs]（20s）
 *   没有任何缓冲动静才算失败；硬顶 [PlayerConfig.vodStartHardMs]（75s）。
 * - 本集一旦真正播起来（首帧后进度走了 ≥3 秒，[startedOk]），本集不再自动换源/换线，只原地救。
 * - 播中卡死：进度/画面不动 ≥7s（缓冲 12s）→ SOFT（暂停→继续）；再 8s → REOPEN（同地址从当前进度重开）；额度用完 → GIVE_UP。
 *
 * 旧版是全局单例（同一时刻只有一个播放页）；这里保留单例 [PlaybackGuard]，也可 `PlaybackGuardState()` 自建（测试/多窗口）。
 */
open class PlaybackGuardState {
    enum class Action { NONE, SOFT, REOPEN, GIVE_UP }

    private val lock = reentrantLock()

    /** 本集已真正播起来过。为真后本集禁止自动换源/换线。 */
    @Volatile
    var startedOk = false
        private set

    private var reopenCount = 0
    private var stage = 0          // 0 正常；1 已软恢复；2 已重开；3 已放弃
    private var stageAt = 0L
    private var lastPos = -1L
    private var startPos = -1L
    private var lastAdvanceAt = 0L
    private var lastActionAt = 0L
    private var lastFrames = -1
    private var lastFramesAt = 0L
    private var framesSeenMoving = false
    private val errorRetried = HashSet<String>()

    /** 进播放页 / 换集：本集预算全清。 */
    fun onNewEpisode(now: Long = nowMs()) = lock.withLock {
        startedOk = false
        reopenCount = 0
        errorRetried.clear()
        onStart(now)
    }

    /** 每次起播（含原地重开）：卡死基线从头算。 */
    fun onStart(now: Long) = lock.withLock {
        stage = 0
        stageAt = now
        lastPos = -1L
        startPos = -1L
        lastAdvanceAt = now
        lastFrames = -1
        lastFramesAt = now
        framesSeenMoving = false
    }

    /** 起播前报错：同一条地址先原地重试一次；同地址第二次报错返回 false（可以进兜底）。 */
    fun shouldRetrySameUrl(url: String): Boolean = lock.withLock {
        if (url.isBlank()) false else errorRetried.add(url)
    }

    /** 播中出错 / 提前结束：还能不能原地重开。 */
    fun takeReopen(now: Long): Boolean = lock.withLock {
        if (reopenCount >= PlayerConfig.stallMaxReopens) false
        else {
            reopenCount++
            lastActionAt = now
            true
        }
    }

    /** 点播起播判死（还没 Playing 的阶段）。base=起表；engineStart=引擎真正 play()；activity=引擎最后动静。 */
    fun vodStartStalled(now: Long, base: Long, engineStart: Long, activity: Long): Boolean {
        if (base <= 0L) return false
        if (now - base >= PlayerConfig.vodStartHardMs) return true
        if (engineStart < base) return false // 新的一路还没真正 play()（还在去广告预取）
        val quiet = now - maxOf(activity, engineStart)
        return now - engineStart >= PlayerConfig.vodStartTimeoutMs && quiet >= PlayerConfig.vodStartIdleMs
    }

    /** 0.4.30：一次起播尝试的 10 秒门——从 attemptStartMs 起过了 vodSwitchStartTimeoutMs 且还没首帧才算播不了。 */
    fun startAttemptTimedOut(now: Long, attemptStartMs: Long, firstFrameSeen: Boolean): Boolean =
        attemptStartMs > 0L && !firstFrameSeen && now - attemptStartMs >= PlayerConfig.vodSwitchStartTimeoutMs

    /** 播中“看起来卡着”（给转圈用）。 */
    fun looksStalled(now: Long): Boolean = lock.withLock { stage in 1..2 || (lastPos >= 0 && now - lastAdvanceAt >= 2500L) }

    /** 500ms 一轮的卡死判定。started=引擎已 Playing 过；frames=已显示帧数（读不到 -1）。 */
    fun tick(
        now: Long,
        pos: Long,
        dur: Long,
        started: Boolean,
        userPaused: Boolean,
        buffering: Boolean,
        switching: Boolean,
        frames: Int
    ): Action = lock.withLock {
        if (!started || userPaused || switching) {
            lastAdvanceAt = now
            lastFramesAt = now
            if (stage == 2 && !started && now - stageAt >= PlayerConfig.vodStartHardMs) {
                stage = 3
                return@withLock Action.GIVE_UP
            }
            if (stage != 2) stage = 0
            if (started) lastPos = pos
            return@withLock Action.NONE
        }
        if (pos != lastPos) {
            lastAdvanceAt = now
            if (startPos < 0) startPos = pos
            lastPos = pos
            if (!startedOk && startPos >= 0 && pos - startPos >= 3000L) startedOk = true
            // 稳稳播了 60 秒：重开额度回满。
            if (now - lastActionAt >= 60_000L) reopenCount = 0
        }
        if (frames >= 0) {
            if (frames != lastFrames) {
                if (lastFrames >= 0 && frames > lastFrames) framesSeenMoving = true
                lastFrames = frames
                lastFramesAt = now
            }
        }
        // 片尾几秒不管（EndReached 会接）。
        if (dur > 0L && dur - pos in 0..4000L) return@withLock Action.NONE
        val frozenSince = if (framesSeenMoving) minOf(lastAdvanceAt, lastFramesAt) else lastAdvanceAt
        val idle = now - frozenSince
        if (idle < 1500L) {
            stage = 0
            return@withLock Action.NONE
        }
        when (stage) {
            0 -> {
                val limit = if (buffering) PlayerConfig.stallSoftBufferingMs else PlayerConfig.stallSoftMs
                if (idle >= limit) {
                    stage = 1
                    stageAt = now
                    lastActionAt = now
                    return@withLock Action.SOFT
                }
            }
            1 -> if (now - stageAt >= PlayerConfig.stallReopenMs) {
                if (reopenCount < PlayerConfig.stallMaxReopens) {
                    reopenCount++
                    stage = 2
                    stageAt = now
                    lastActionAt = now
                    return@withLock Action.REOPEN
                }
                stage = 3
                return@withLock Action.GIVE_UP
            }
            2 -> if (now - stageAt >= PlayerConfig.stallReopenMs + PlayerConfig.stallSoftBufferingMs) {
                stage = 0
                lastAdvanceAt = now
            }
        }
        Action.NONE
    }

    /** 引擎原地重开后调用（REOPEN 执行完）：保留 stage=2 的计时，只清位置基线。 */
    fun afterReopen(now: Long) = lock.withLock {
        lastPos = -1L
        startPos = -1L
        lastAdvanceAt = now
        lastFrames = -1
        lastFramesAt = now
        framesSeenMoving = false
        stage = 2
        stageAt = now
    }
}

/** 全局单例（旧版 object PlaybackGuard 的用法）。 */
object PlaybackGuard : PlaybackGuardState()

/** fix16：换同源线路时，解析出的是播放页就先抓页面里的 m3u8/mp4 再播，抓不到原样返回。 */
suspend fun sniffIfPage(url: String): String {
    if (url.isBlank() || !url.startsWith("http")) return url
    if (MediaUrls.isPlayableMediaUrl(url)) return url
    return try {
        withTimeoutOrNull(PlayerConfig.sniffTimeoutMs) {
            VideoSniffer.sniff(url).let { l -> l.firstOrNull { it.contains(".m3u8", true) } ?: l.firstOrNull() }
        } ?: url
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        url
    }
}
