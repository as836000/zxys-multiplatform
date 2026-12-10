package com.linas.zxys.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** 播放画面（安卓：VLCVideoLayout；桌面/iOS 第三期接 vlcj / MPV，现在是黑底占位）。建好后自动 attachSurface。 */
@Composable
expect fun PlayerSurface(engine: PlayerEngine, modifier: Modifier = Modifier)
