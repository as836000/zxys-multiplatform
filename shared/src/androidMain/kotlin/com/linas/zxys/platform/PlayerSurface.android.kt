package com.linas.zxys.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import org.videolan.libvlc.util.VLCVideoLayout

/**
 * 0.2.2：画面挂载跟 AndroidView 自己的生命周期走。
 * - factory 只建 VLCVideoLayout，不在这里 attachSurface（factory 时 View 还没进窗口）；
 * - update 里绑定（幂等，同一个 layout 重复调没副作用）；
 * - onRelease 里解绑：View 真正被拿掉时立刻 detachViews，别让 VLC 往已经摘掉的 surface 上画
 *  （旧写法 DisposableEffect 只把引用置空，VLC 仍挂在死掉的 View 上）。
 * 引擎侧（VlcPlayerEngine / VlcEngine）在 layout 还没进窗口时会先排队，进了窗口再起播。
 */
@Composable
actual fun PlatformPlayerSurface(engine: PlayerEngine, modifier: Modifier) {
    // 0.4.9：系统原生内核（ExoPlayer）用自己的 SurfaceView 画面
    if (engine is com.linas.zxys.engine.Exo2PlayerEngine) {
        AndroidView(
            factory = { ctx -> com.linas.zxys.engine.Exo2VideoLayout(ctx) },
            modifier = modifier,
            onRelease = { engine.attachSurface(null) },
            update = { engine.attachSurface(it) }
        )
        return
    }
    if (engine is com.linas.zxys.engine.ExoPlayerEngine) {
        AndroidView(
            factory = { ctx -> com.linas.zxys.engine.ExoVideoLayout(ctx) },
            modifier = modifier,
            onRelease = { engine.attachSurface(null) },
            update = { engine.attachSurface(it) }
        )
        return
    }
    AndroidView(
        factory = { ctx -> VLCVideoLayout(ctx) },
        modifier = modifier,
        onRelease = { engine.attachSurface(null) },
        update = { engine.attachSurface(it) }
    )
}
