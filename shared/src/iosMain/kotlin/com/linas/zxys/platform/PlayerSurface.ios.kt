package com.linas.zxys.platform

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color

@Composable
actual fun PlayerSurface(engine: PlayerEngine, modifier: Modifier) {
    Box(modifier.background(Color.Black))
}
