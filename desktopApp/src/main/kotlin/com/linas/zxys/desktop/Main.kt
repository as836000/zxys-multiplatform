package com.linas.zxys.desktop

import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.linas.zxys.App

fun main() = application {
    // 扫码推送导入（局域网小服务，和安卓同一份实现）
    com.linas.zxys.platform.ScanPush.start = { onText -> com.linas.zxys.platform.startScanPushServer(onText) }
    Window(
        onCloseRequest = ::exitApplication,
        title = "ZXYS",
        state = rememberWindowState(width = 1280.dp, height = 800.dp),
    ) {
        App(isTv = false)
    }
}
