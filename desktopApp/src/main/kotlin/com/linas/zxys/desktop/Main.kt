package com.linas.zxys.desktop

import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.linas.zxys.App

fun main() = application {
    Window(
        onCloseRequest = ::exitApplication,
        title = "ZXYS",
        state = rememberWindowState(width = 1280.dp, height = 800.dp),
    ) {
        App(isTv = false)
    }
}
