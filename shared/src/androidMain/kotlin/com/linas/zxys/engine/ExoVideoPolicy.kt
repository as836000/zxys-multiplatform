package com.linas.zxys.engine

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.os.Build
import android.os.SystemClock
import android.view.Display
import android.view.View
import android.view.WindowManager
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.linas.zxys.data.DisplayCaps
import com.linas.zxys.data.HdrInfo

/**
 * 0.4.11：安卓画面策略（HDR / 真彩 / 帧率），ExoPlayerEngine 用。
 *
 * - HDR 输出：画面是 SurfaceView（解码器直接出到合成层，10 bit / HDR 元数据原样交给系统，不经过 8 bit 的 TextureView），
 *   屏幕 / 电视支持 HDR 时系统直接按 HDR 输出（盒子会把 HDMI 切到 HDR）。这里负责选档：
 *   屏幕支持 HDR → HDR 档优先（可到屏幕分辨率，最高 4K）；不支持 → 有 SDR 档就选 SDR（免得系统硬转色调又灰又暗）。
 *   0.4.25：覆盖锁的是整组档位（HDR 组 / SDR 组）、组内由保守 ABR 自适应升降，不再单轨锁死最高档；
 *   播中反复缓冲或带宽估算持续偏低 → 让位 SDR 组，再扛不住清覆盖整组自由降档。
 *   主列表 VIDEO-RANGE 解析不到时靠 CODECS（杜比视界）/ 解码格式的 colorInfo 认。
 * - 真彩：片源是 10 bit / BT.2020 / HDR 且屏幕广色域时，播放期间把窗口切到 COLOR_MODE_WIDE_COLOR_GAMUT（安卓 8+），
 *   退出恢复；低内存盒子不切（广色域窗口的界面层要用 16 bit 缓冲，老盒子吃带宽）。
 * - 丝滑优先：正在放 HDR / 10 bit 时 10 秒内掉帧 ≥24 帧（起播 / 拖动后 6 秒不算）→ 本次运行改优先 SDR 档、窗口色彩恢复默认；
 *   0.4.25 同一让位也由播中缓冲次数（[onBuffering]）与带宽估算（[checkBandwidth]）触发，
 *   提示「HDR 掉帧，已切回 SDR」。片源只有 HDR 一档时没有 SDR 可换，只恢复窗口。
 * - 帧率：ExoPlayer 在安卓 11+ 用 Surface.setFrameRate 做无缝刷新率匹配；电视上另外按片源帧率切显示模式
 *  （同分辨率、刷新率是帧率整数倍的模式，如 25fps → 50Hz、23.976 → 23.976/47.95Hz），当前模式已经是整数倍就不切；
 *   退出播放页恢复。切模式时电视可能黑一两秒（HDMI 重新同步），这是换来不抖动的代价。
 */
@OptIn(UnstableApi::class)
class ExoVideoPolicy(private val engine: ExoPlayerEngine) {
    private var policyKey: Any? = null
    private var windowChanged = false
    private var prevColorMode = 0 // = ActivityInfo.COLOR_MODE_DEFAULT（API 26 常量；0.4.12 minSdk 21 用字面值，只在 26+ 写回）
    private var modeChanged = false
    private var startAt = 0L
    private var lastDropped = -1
    private val drops = ArrayDeque<Pair<Long, Int>>()
    private val rebuffers = ArrayDeque<Long>()
    private var lowBandwidthSince = 0L
    private var yieldedAll = false

    fun reset(p: ExoPlayer) {
        policyKey = null
        markSeek()
        lastDropped = -1
        drops.clear()
        rebuffers.clear()
        lowBandwidthSince = 0L
        yieldedAll = false
        // 上一集的轨道覆盖清掉（新片源的轨道组不同）
        try { p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO).build() } catch (_: Throwable) { }
    }

    fun markSeek() { startAt = SystemClock.elapsedRealtime() }

    /**
     * 轨道出来后按档位组复核：组里有 HDR 档时才动（纯 SDR 照旧交给 DefaultTrackSelector）。
     * 0.4.25：不再用单轨 TrackSelectionOverride 锁死最高档（慢源送速跟不上就冻住转圈、永不降档），
     * 改成整组覆盖——HDR 优先时只放行 HDR 档、让位后只放行 SDR 档，组内仍由保守 ABR（AbrPolicy）自适应升降。
     */
    fun applyHdrPolicy(p: ExoPlayer, tracks: Tracks) {
        for (g in tracks.groups) {
            if (g.type != C.TRACK_TYPE_VIDEO || g.length < 2) continue
            val hdrIdx = mutableListOf<Int>()
            val sdrIdx = mutableListOf<Int>()
            for (idx in 0 until g.length) {
                if (!g.isTrackSupported(idx, false)) continue
                if (isHdr(g.getTrackFormat(idx))) hdrIdx.add(idx) else sdrIdx.add(idx)
            }
            if (hdrIdx.isEmpty()) continue
            val wantHdr = DisplayCaps.preferHdr
            val tier = if (wantHdr) hdrIdx else sdrIdx.ifEmpty { hdrIdx }
            if (tier.size >= g.length) return // 整组同一档，无需覆盖
            val key = Triple(g.mediaTrackGroup, tier.toList(), wantHdr)
            if (policyKey == key) return
            policyKey = key
            try {
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, *tier.toIntArray())).build()
            } catch (_: Throwable) { }
            return
        }
    }

    /** 让位第一步：HDR 优先 → 只放行 SDR 档（组内仍可自适应）；已让位则无动作。 */
    private fun yieldToSdr(p: ExoPlayer, why: String, tip: String) {
        if (DisplayCaps.hdrBlockedByDrops) return
        DisplayCaps.hdrBlockedByDrops = true
        policyKey = null
        applyHdrPolicy(p, p.currentTracks)
        com.linas.zxys.data.CrashLog.trail("HDR 让位 SDR：$why")
        engine.emitGuard("HDR_SDR", tip)
    }

    /** 让位第二步：SDR 档里还转圈 → 清掉视频轨道覆盖，整组交回保守 ABR 自由降到最低档保流畅。 */
    private fun clearVideoOverride(p: ExoPlayer, why: String) {
        if (yieldedAll) return
        yieldedAll = true
        policyKey = null
        try { p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO).build() } catch (_: Throwable) { }
        com.linas.zxys.data.CrashLog.trail("已清视频轨道覆盖交回自适应：$why")
        engine.emitGuard("HDR_SDR", "缓冲跟不上，已放开自动降档保流畅")
    }

    /**
     * 0.4.25：首帧之后的缓冲（播中转圈）计数——30 秒内第 2 次就让位 SDR，第 4 次说明 SDR 档也扛不住，清覆盖自由降档。
     * 起播缓冲不算（调用方只在首帧后调）。
     */
    fun onBuffering(p: ExoPlayer) {
        val now = SystemClock.elapsedRealtime()
        rebuffers.addLast(now)
        while (rebuffers.isNotEmpty() && now - rebuffers.first() > 30_000L) rebuffers.removeFirst()
        when {
            rebuffers.size >= 4 -> clearVideoOverride(p, "30 秒内 ${rebuffers.size} 次播中缓冲")
            rebuffers.size >= 2 -> yieldToSdr(p, "30 秒内 ${rebuffers.size} 次播中缓冲", "缓冲跟不上，已切回 SDR 档保流畅")
        }
    }

    /**
     * 0.4.25：带宽估算持续低于初始保守估算（2.5M）→ 源送速不够喂当前档，提前让位 SDR（不等转满圈才动）。
     * aheadJob 每 2 秒喂一次实测估算；估算为 0（还没样本）不算。
     */
    fun checkBandwidth(p: ExoPlayer, host: View?, estimateBps: Long) {
        if (estimateBps <= 0L) return
        val now = SystemClock.elapsedRealtime()
        if (estimateBps >= com.linas.zxys.data.AbrPolicy.INITIAL_BITRATE_ESTIMATE_BPS) { lowBandwidthSince = 0L; return }
        if (lowBandwidthSince == 0L) { lowBandwidthSince = now; return }
        if (now - lowBandwidthSince < 4_000L) return
        lowBandwidthSince = 0L
        if (DisplayCaps.hdrBlockedByDrops) {
            clearVideoOverride(p, "带宽估算持续低于门槛（$estimateBps bps）")
            return
        }
        yieldToSdr(p, "带宽估算持续低于门槛（$estimateBps bps）", "网速跟不上，已切回 SDR 档保流畅")
        restoreWindow(host)
    }

    /** 当前解码格式变了：真彩窗口 / 电视显示模式。 */
    fun onVideoFormat(p: ExoPlayer, host: View?) {
        val f = p.videoFormat ?: return
        val act = host?.context?.findActivity() ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            val want = isDeep(f) && DisplayCaps.wideColor && !DisplayCaps.hdrBlockedByDrops && !MediaCache.lowRam && !NativeLibGuard.nativeBridge
            try {
                if (want && !windowChanged) {
                    prevColorMode = act.window.colorMode
                    act.window.colorMode = ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT
                    windowChanged = true
                } else if (!want && windowChanged) restoreWindow(host)
            } catch (_: Throwable) { }
        }
        if (isTv(act) && f.frameRate > 1f) matchDisplayMode(act, host, f.frameRate)
    }

    fun restoreWindow(host: View?) {
        val act = host?.context?.findActivity() ?: return
        try {
            if (windowChanged && Build.VERSION.SDK_INT >= 26) act.window.colorMode = prevColorMode
            windowChanged = false
            if (modeChanged && Build.VERSION.SDK_INT >= 23) {
                act.window.attributes = act.window.attributes.apply { preferredDisplayModeId = 0 }
                modeChanged = false
            }
        } catch (_: Throwable) { }
    }

    /** HDR / 10 bit 掉帧 → 回 SDR（丝滑优先）。 */
    fun checkDrops(p: ExoPlayer, host: View?) {
        val f = p.videoFormat ?: return
        val c = p.videoDecoderCounters ?: return
        val now = SystemClock.elapsedRealtime()
        val d = c.droppedBufferCount
        if (lastDropped < 0 || d < lastDropped || now - startAt < 6_000 || !p.isPlaying) { lastDropped = d; drops.clear(); return }
        if (d > lastDropped) drops.addLast(now to (d - lastDropped))
        lastDropped = d
        while (drops.isNotEmpty() && now - drops.first().first > 10_000) drops.removeFirst()
        if (!isDeep(f) || DisplayCaps.hdrBlockedByDrops) return
        if (drops.sumOf { it.second } < 24) return
        DisplayCaps.hdrBlockedByDrops = true
        drops.clear()
        restoreWindow(host)
        policyKey = null
        applyHdrPolicy(p, p.currentTracks)
        com.linas.zxys.data.CrashLog.trail("HDR/10bit 掉帧（${f.width}x${f.height} ${f.codecs ?: f.sampleMimeType}）→ 改优先 SDR")
        engine.emitGuard("HDR_SDR", if (isHdr(f)) "HDR 画面掉帧，已切回 SDR 保流畅" else "10 bit 画面掉帧，已恢复普通色彩")
    }

    private fun matchDisplayMode(act: Activity, host: View?, fps: Float) {
        if (Build.VERSION.SDK_INT < 23) return
        try {
            val d: Display = host?.display ?: return
            val cur = d.mode
            fun multiple(r: Float): Boolean { val k = r / fps; return k >= 0.99f && kotlin.math.abs(k - kotlin.math.round(k)) < 0.01f }
            if (multiple(cur.refreshRate)) return
            val cand = d.supportedModes
                .filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight && multiple(it.refreshRate) }
                .maxByOrNull { it.refreshRate } ?: return
            act.window.attributes = act.window.attributes.apply { preferredDisplayModeId = cand.modeId }
            modeChanged = true
            com.linas.zxys.data.CrashLog.trail("电视显示模式按片源 ${fps}fps 切到 ${cand.refreshRate}Hz")
        } catch (_: Throwable) { }
    }

    companion object {
        fun isHdr(f: Format): Boolean {
            val t = f.colorInfo?.colorTransfer
            return t == C.COLOR_TRANSFER_ST2084 || t == C.COLOR_TRANSFER_HLG ||
                f.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION || HdrInfo.isHdrCodecs(f.codecs)
        }

        fun isDeep(f: Format): Boolean = isHdr(f) || f.colorInfo?.colorSpace == C.COLOR_SPACE_BT2020 || HdrInfo.isTenBitCodecs(f.codecs)

        /** 读屏幕能力写进 [DisplayCaps]（进播放页时调；电视换了 HDMI 口 / 显示器也能跟上）。 */
        fun refreshDisplayCaps(v: View) {
            try {
                val d: Display = v.display ?: (v.context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay
                if (NativeLibGuard.nativeBridge) { DisplayCaps.hdr = false; return }
                if (Build.VERSION.SDK_INT >= 24) {
                    @Suppress("DEPRECATION")
                    val types = d.hdrCapabilities?.supportedHdrTypes ?: intArrayOf()
                    DisplayCaps.hdr = types.isNotEmpty()
                    DisplayCaps.hdrTypes = types.map {
                        when (it) {
                            Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> "DV"
                            Display.HdrCapabilities.HDR_TYPE_HDR10 -> "HDR10"
                            Display.HdrCapabilities.HDR_TYPE_HLG -> "HLG"
                            4 -> "HDR10+"
                            else -> "HDR?$it"
                        }
                    }.toSet()
                }
                if (Build.VERSION.SDK_INT >= 26) DisplayCaps.wideColor = d.isWideColorGamut
                if (Build.VERSION.SDK_INT >= 23) d.mode?.let { DisplayCaps.maxPixels = it.physicalWidth.toLong() * it.physicalHeight }
            } catch (_: Throwable) { }
        }

        private fun isTv(c: Context): Boolean = try {
            (c.getSystemService(Context.UI_MODE_SERVICE) as android.app.UiModeManager).currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
                c.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)
        } catch (_: Throwable) { false }
    }
}

internal fun Context.findActivity(): Activity? {
    var c: Context? = this
    var n = 0
    while (c != null && n < 10) {
        if (c is Activity) return c
        c = (c as? ContextWrapper)?.baseContext
        n++
    }
    return null
}
