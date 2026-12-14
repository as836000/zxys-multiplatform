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
 *   主列表 VIDEO-RANGE 解析不到时靠 CODECS（杜比视界）/ 解码格式的 colorInfo 认。
 * - 真彩：片源是 10 bit / BT.2020 / HDR 且屏幕广色域时，播放期间把窗口切到 COLOR_MODE_WIDE_COLOR_GAMUT（安卓 8+），
 *   退出恢复；低内存盒子不切（广色域窗口的界面层要用 16 bit 缓冲，老盒子吃带宽）。
 * - 丝滑优先：正在放 HDR / 10 bit 时 10 秒内掉帧 ≥24 帧（起播 / 拖动后 6 秒不算）→ 本次运行改优先 SDR 档、窗口色彩恢复默认，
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

    fun reset(p: ExoPlayer) {
        policyKey = null
        markSeek()
        lastDropped = -1
        drops.clear()
        // 上一集的轨道覆盖清掉（新片源的轨道组不同）
        try { p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO).build() } catch (_: Throwable) { }
    }

    fun markSeek() { startAt = SystemClock.elapsedRealtime() }

    /** 轨道出来后按 [HdrInfo.score] 复核：组里有 HDR 档时才动（纯 SDR 照旧交给 DefaultTrackSelector：最高清、≤1080p）。 */
    fun applyHdrPolicy(p: ExoPlayer, tracks: Tracks) {
        for (g in tracks.groups) {
            if (g.type != C.TRACK_TYPE_VIDEO || g.length < 2) continue
            if ((0 until g.length).none { isHdr(g.getTrackFormat(it)) }) continue
            var best = -1
            var bestScore = -1L
            for (i in 0 until g.length) {
                if (!g.isTrackSupported(i, false)) continue
                val f = g.getTrackFormat(i)
                val sc = HdrInfo.score(f.width.coerceAtLeast(0).toLong(), f.height.coerceAtLeast(0).toLong(), f.bitrate.coerceAtLeast(0).toLong(), isHdr(f))
                if (sc > bestScore) { bestScore = sc; best = i }
            }
            if (best < 0 || g.isTrackSelected(best)) return
            val key = Triple(g.mediaTrackGroup, best, DisplayCaps.preferHdr)
            if (policyKey == key) return
            policyKey = key
            try {
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, best)).build()
            } catch (_: Throwable) { }
            return
        }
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
