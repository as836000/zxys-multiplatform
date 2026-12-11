package com.linas.zxys.platform

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.UIKitInteropProperties
import androidx.compose.ui.viewinterop.UIKitView
import com.linas.zxys.engine.MpvPlayerEngine
import kotlinx.cinterop.ExperimentalForeignApi

/**
 * 3期 iOS：MPV 的 OpenGL ES 画面（Swift MPVGLViewLite）用 UIKitView 挂进 Compose。
 * 不接触摸（isInteractive=false）：点按/双击/滑动手势全部留给 Compose 播放页（和安卓、桌面一套）。
 * 画面比例由引擎改 mpv 属性（keepaspect / video-aspect-override / video-unscaled），这里只铺满。
 */
@OptIn(ExperimentalForeignApi::class, ExperimentalComposeUiApi::class)
@Composable
actual fun PlayerSurface(engine: PlayerEngine, modifier: Modifier) {
    val mpv = engine as? MpvPlayerEngine
    if (mpv == null) {
        Box(modifier.background(Color.Black))
        return
    }
    Box(modifier.background(Color.Black)) {
        UIKitView(
            factory = { mpv.view() },
            modifier = Modifier.matchParentSize(),
            properties = UIKitInteropProperties(isInteractive = false, isNativeAccessibilityEnabled = false)
        )
    }
}
