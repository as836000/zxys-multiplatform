package com.linas.zxys.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier

/** 播放画面（各平台画法见 PlatformPlayerSurface）。0.4.9：双内核时画当前内核的画面，换内核时换画面。 */
@Composable
fun PlayerSurface(engine: PlayerEngine, modifier: Modifier = Modifier) {
    val sw = engine as? SwitchingPlayerEngine
    if (sw == null) {
        PlatformPlayerSurface(engine, modifier)
        return
    }
    val cur by sw.current.collectAsState()
    key(cur) { PlatformPlayerSurface(cur, modifier) }
}

/** 平台画面：建好后自动 attachSurface。 */
@Composable
expect fun PlatformPlayerSurface(engine: PlayerEngine, modifier: Modifier = Modifier)
