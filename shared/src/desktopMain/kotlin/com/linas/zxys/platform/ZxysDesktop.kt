package com.linas.zxys.platform

import com.linas.zxys.engine.VlcjPlayerEngine
import com.linas.zxys.engine.VlcjProfile
import okio.Path.Companion.toPath

/**
 * 3期：桌面启动注入（desktopApp Main 调一次）：vlcj 播放器工厂（直播 LIVE 档 / 点播 VOD 档）、扫码推送、
 * 播放音量（手势右半边上下拖 / 滚轮 / +- 键调的都是播放器音量）。全屏由 desktopApp 按窗口状态注入。
 */
object ZxysDesktop {
    fun init() {
        // 0.4.4：Windows 滚轮每格 56 → 120（用户：滑动速度慢）；Mac 触控板 / 鼠标保持原手感
        if (!System.getProperty("os.name").lowercase().contains("mac")) com.linas.zxys.ui.kit.ScrollTuning.wheelStepDp = 120f
        else com.linas.zxys.ui.kit.ScrollTuning.wheelStepDp = 56f
        PlayerEngines.factory = { live -> VlcjPlayerEngine(if (live) VlcjProfile.LIVE else VlcjProfile.VOD) }
        ScanPush.start = { onText -> startScanPushServer(onText) }
        // 4期：设备名（投屏列表里显示）、工具箱选 APK、存截图
        DeviceInfo.name = runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrNull()?.takeIf { it.isNotBlank() && it != "localhost" }
            ?: (System.getProperty("os.name") + " 电脑")
        FilePicker.pickApk = { pickApkDesktop() }
        ImageSaver.save = { bytes, name ->
            runCatching {
                val dir = java.io.File(System.getProperty("user.home"), "Pictures/ZXYS").apply { mkdirs() }
                val f = java.io.File(dir, name)
                f.writeBytes(bytes)
                f.absolutePath
            }.getOrNull()
        }
        DeviceControls.getVolume = { VlcjPlayerEngine.volume }
        DeviceControls.setVolume = { v ->
            VlcjPlayerEngine.volume = v.coerceIn(0f, 1f)
            VlcjPlayerEngine.current?.applyVolume()
        }
    }
}

/** 桌面选 APK / zip（AWT 文件对话框，在 EDT 上弹）。 */
private suspend fun pickApkDesktop(): com.linas.zxys.adb.ApkSource? {
    val path = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
        val fd = java.awt.FileDialog(null as java.awt.Frame?, "选择要装到电视的 APK", java.awt.FileDialog.LOAD)
        fd.setFilenameFilter { _, n -> n.endsWith(".apk", true) || n.endsWith(".zip", true) }
        fd.isVisible = true
        val f = fd.file ?: return@withContext null
        java.io.File(fd.directory, f).absolutePath
    } ?: return null
    return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        com.linas.zxys.adb.TvToolbox.fromFile(path.toPath())
    }
}
