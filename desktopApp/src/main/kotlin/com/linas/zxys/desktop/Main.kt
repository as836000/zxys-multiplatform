package com.linas.zxys.desktop

import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.linas.zxys.App
import com.linas.zxys.platform.DeviceControls
import com.linas.zxys.platform.ZxysDesktop

fun main() = application {
    // 0.2.1：全局崩溃捕获（堆栈写 crash/last_crash.txt，下次启动弹窗）
    com.linas.zxys.data.installCrashHandler()
    // 3期：vlcj 播放器工厂、扫码推送、播放器音量
    ZxysDesktop.init()
    val state = rememberWindowState(width = 1280.dp, height = 800.dp)
    // 播放页 F / F11 / 「全屏」胶囊切换；离开播放页自动退出全屏（进播放页不自动全屏）
    DeviceControls.toggleFullscreen = {
        state.placement = if (state.placement == WindowPlacement.Fullscreen) WindowPlacement.Floating else WindowPlacement.Fullscreen
    }
    DeviceControls.fullscreen = { on -> if (!on && state.placement == WindowPlacement.Fullscreen) state.placement = WindowPlacement.Floating }
    Window(
        onCloseRequest = ::exitApplication,
        title = "ZXYS",
        state = state,
    ) {
        App(isTv = false)
    }
}
