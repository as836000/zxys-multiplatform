package com.linas.zxys.desktop

import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.linas.zxys.App

fun main() = application {
    // 0.2.1：全局崩溃捕获（堆栈写 crash/last_crash.txt，下次启动弹窗）
    com.linas.zxys.data.installCrashHandler()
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
