package com.linas.zxys.desktop

import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.linas.zxys.App
import com.linas.zxys.platform.BackBridge
import com.linas.zxys.platform.DeviceControls
import com.linas.zxys.platform.ZxysDesktop
import java.awt.AWTEvent
import java.awt.Toolkit
import java.awt.event.AWTEventListener
import java.awt.event.MouseEvent

/**
 * 0.4.3：CI 冒烟用。设了环境变量 ZXYS_SMOKE_FILE 时，把 JVM 信息写进该文件（能写出来 = JVM 初始化成功），
 * 窗口画出第一帧后再追加 WINDOW_OK；再设 ZXYS_SMOKE_EXIT=1 则 3 秒后自动退出。普通用户不受影响。
 */
private val smokeFile: java.io.File? = System.getenv("ZXYS_SMOKE_FILE")?.takeIf { it.isNotBlank() }?.let { java.io.File(it) }

private fun smoke(line: String) {
    val f = smokeFile ?: return
    runCatching { f.appendText(line + "\n") }
}

fun main() {
    smoke("JVM_OK java.version=${System.getProperty("java.version")} java.home=${System.getProperty("java.home")} " +
        "resources.dir=${System.getProperty("compose.application.resources.dir")} file.encoding=${System.getProperty("file.encoding")}")
    zxysMain()
}

private fun zxysMain() = application {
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

    /** 0.4.2：返回 = 关浮层 / 退出当前页（播放页退出时顺带退全屏）；已经在首页时若还在全屏就退全屏。 */
    fun goBack(): Boolean {
        val done = try { BackBridge.dispatch?.invoke() ?: false } catch (_: Throwable) { false }
        if (!done && state.placement == WindowPlacement.Fullscreen) { state.placement = WindowPlacement.Floating; return true }
        return done
    }

    Window(
        onCloseRequest = ::exitApplication,
        title = "ZXYS",
        state = state,
        // 0.4.2：Esc 放到窗口级处理（不依赖页面里有没有拿到焦点）——Windows / Mac 直播页以前退不出来
        onPreviewKeyEvent = {
            if (it.key == Key.Escape || it.key == Key.Back) {
                if (it.type == KeyEventType.KeyUp) goBack()
                true
            } else false
        },
    ) {
        // 0.4.2：鼠标侧键「后退」（Windows XButton1 / Mac 第 4 键 = AWT button 4）= 返回
        DisposableEffect(Unit) {
            val listener = AWTEventListener { e ->
                if (e is MouseEvent && e.id == MouseEvent.MOUSE_RELEASED && e.button == 4) {
                    e.consume()
                    goBack()
                }
            }
            Toolkit.getDefaultToolkit().addAWTEventListener(listener, AWTEvent.MOUSE_EVENT_MASK)
            onDispose { Toolkit.getDefaultToolkit().removeAWTEventListener(listener) }
        }
        if (smokeFile != null) {
            androidx.compose.runtime.LaunchedEffect(Unit) {
                smoke("WINDOW_OK vlc=${com.linas.zxys.engine.VlcjRuntime.bundledDirs().joinToString()}")
                if (System.getenv("ZXYS_SMOKE_EXIT") == "1") { kotlinx.coroutines.delay(3000); exitApplication() }
            }
        }
        App(isTv = false)
    }
}
