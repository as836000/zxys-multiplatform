package com.linas.zxys.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import org.videolan.libvlc.util.VLCVideoLayout

@Composable
actual fun PlayerSurface(engine: PlayerEngine, modifier: Modifier) {
    DisposableEffect(engine) { onDispose { engine.attachSurface(null) } }
    AndroidView(
        factory = { ctx -> VLCVideoLayout(ctx).also { engine.attachSurface(it) } },
        modifier = modifier
    )
}
