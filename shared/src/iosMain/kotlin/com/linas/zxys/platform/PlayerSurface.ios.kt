package com.linas.zxys.platform

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.viewinterop.UIKitInteropProperties
import androidx.compose.ui.viewinterop.UIKitView
import com.linas.zxys.engine.MpvPlayerEngine
import com.linas.zxys.ui.kit.LocalUiScale
import kotlinx.cinterop.ExperimentalForeignApi

/** 0.4.7：模拟器版面探针用（-zxysProbeNoFix 时关掉密度修正，复现 0.4.6 的错位做对照）。正常运行恒为 true。 */
object IosLayoutProbe {
    var densityFix: Boolean = true
}

/**
 * 0.4.7：UIKitView 把 Compose 里的像素矩形换成 UIKit 点（frame）时用的是「调用处的 LocalDensity」。
 * AppRoot 在宽屏布局（iPhone 横屏 ≥840pt、iPad）里把 LocalDensity 乘了设计稿缩放系数（≥0.62），
 * 于是原生画面视图的 frame = 像素 ÷ (屏幕倍率 × 系数) = 整屏 ÷ 0.62 ≈ 1.6 倍大（iPhone 13 Pro 横屏 1361×629pt，
 * 原点 0,0）→ mpv 在这块大画布里居中 letterbox：左边黑 ~121pt、右边和下边被屏幕裁掉（用户截图正是这样）。
 * 这里把密度还原成真实屏幕倍率（= 缩放前的密度），原生视图 frame 就等于 Compose 里的位置和大小。
 */
@Composable
internal fun nativeInteropDensity(): Density {
    val d = LocalDensity.current
    val k = LocalUiScale.current
    return if (IosLayoutProbe.densityFix && k > 0f && k != 1f) Density(d.density / k, d.fontScale) else d
}

/**
 * 3期 iOS：MPV 的 OpenGL ES 画面（Swift MPVGLViewLite）用 UIKitView 挂进 Compose。
 * 不接触摸（isInteractive=false）：点按/双击/滑动手势全部留给 Compose 播放页（和安卓、桌面一套）。
 * 画面比例由引擎改 mpv 属性（keepaspect / video-aspect-override / video-unscaled），这里只铺满。
 */
@OptIn(ExperimentalForeignApi::class, ExperimentalComposeUiApi::class)
@Composable
actual fun PlatformPlayerSurface(engine: PlayerEngine, modifier: Modifier) {
    // 0.4.9：系统原生 AVPlayer（AVPlayerLayer 宿主视图），同样还原真实屏幕密度
    if (engine is com.linas.zxys.engine.AvPlayerEngine) {
        Box(modifier.background(Color.Black)) {
            CompositionLocalProvider(LocalDensity provides nativeInteropDensity()) {
                UIKitView(
                    factory = { engine.view() },
                    modifier = Modifier.matchParentSize(),
                    properties = UIKitInteropProperties(isInteractive = false, isNativeAccessibilityEnabled = false)
                )
            }
        }
        return
    }
    val mpv = engine as? MpvPlayerEngine
    if (mpv == null) {
        Box(modifier.background(Color.Black))
        return
    }
    Box(modifier.background(Color.Black)) {
        CompositionLocalProvider(LocalDensity provides nativeInteropDensity()) {
            UIKitView(
                factory = { mpv.view() },
                modifier = Modifier.matchParentSize(),
                properties = UIKitInteropProperties(isInteractive = false, isNativeAccessibilityEnabled = false)
            )
        }
    }
}
