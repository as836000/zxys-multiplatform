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
        val isWin = System.getProperty("os.name").lowercase().contains("win")
        // 01-01：Windows 备用内核换 MPV（libmpv），删 VLC；Mac 本轮维持 VLC
        PlayerEngines.factory = { live ->
            if (isWin) com.linas.zxys.engine.MpvDesktopEngine(if (live) VlcjProfile.LIVE else VlcjProfile.VOD)
            else VlcjPlayerEngine(if (live) VlcjProfile.LIVE else VlcjProfile.VOD)
        }
        // 0.4.9：背景图按窗口像素预先烤好（CPU 渲染时每帧不再整窗缩放）
        // 0.4.9：系统原生内核（zxnative：Windows Media Foundation / macOS AVPlayer）；组件缺失 / 加载失败就只有 vlcj
        if (System.getenv("ZXYS_NO_NATIVE") != "1" && com.linas.zxys.engine.ZxNative.get() != null) {
            NativePlayers.factory = { live -> com.linas.zxys.engine.DesktopNativePlayerEngine(live) }
            val mac = System.getProperty("os.name").lowercase().contains("mac")
            NativePlayers.nativeName = if (mac) "AVPlayer" else "Media Foundation"
            // 系统播放器不认的容器直接用 VLC（Media Foundation 不认 FLV / RMVB；AVPlayer 另外不认 MKV / AVI / WMV / 裸 TS）
            NativePlayers.canPlay = NativePlayers.httpOrFileWithout(
                if (mac) setOf("flv", "f4v", "mkv", "avi", "wmv", "rm", "rmvb", "webm", "ts", "mpg", "mpeg", "vob")
                else setOf("flv", "f4v", "rm", "rmvb", "webm", "vob")
            )
            // 0.4.28：Windows 默认备用 VLC 先播（Lin 实测很多片总要等系统原生超时自动切备用才播得动）；系统原生退兜底。
            // 2027-01-01：Mac 也默认备用先播（旧 Mac 版视频全走 MPV，没有 AVPlayer 先播再换的逻辑；以前每次都先弹「已换内核」）。
            NativePlayers.defaultKernel = PlayerKernel.Backup
        }
        NativePlayers.backupName = if (isWin) "MPV" else "VLC"
        // 0.4.11：下集预载 / 段落磁盘缓存（本机代理里）
        com.linas.zxys.data.MediaPrefetch.impl = { r -> com.linas.zxys.engine.SegmentPrefetcher.prefetchNext(r) }
        com.linas.zxys.data.MediaPrefetch.clear = { com.linas.zxys.engine.SegmentDiskCache.clear() }
        com.linas.zxys.data.MediaPrefetch.usedBytes = { com.linas.zxys.engine.SegmentDiskCache.usedBytes() }
        com.linas.zxys.ui.kit.PerfFlags.defaultBake = true
        com.linas.zxys.ui.kit.PerfFlags.bakeBackdrop = true
        // 0.4.9：原生崩溃（JVM 写的 hs_err_pid*.log）下次启动读出来
        com.linas.zxys.data.CrashLog.nativeLogProvider = { findHsErr() }
        ScanPush.start = { onText -> startScanPushServer(onText) }
        LanSync.start = { onPayload -> startLanSyncServer(onPayload) }
        // 自动发现：接收页期间 UDP 广播自己；发现电视（桌面不用 MulticastLock）
        LanSync.startReceiver = { onPayload, onPushPayload ->
            startLanSyncReceiver(DeviceInfo.name.ifBlank { "ZXYS 电脑" }, onPayload, onPushPayload)
        }
        LanSync.discover = { pairCode -> discoverSyncTvs(pairCode) }
        // 4期：设备名（投屏列表里显示）、工具箱选 APK、存截图
        DeviceInfo.name = runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrNull()?.takeIf { it.isNotBlank() && it != "localhost" }
            ?: (System.getProperty("os.name") + " 电脑")
        FilePicker.pickApk = { pickApkDesktop() }
        FilePicker.pickWallpaperFile = { pickFileDesktop("选择要上传到电视壁纸的图片或 mp4", listOf(".jpg", ".jpeg", ".png", ".webp", ".gif", ".mp4")) }
        FilePicker.pickScriptFiles = { pickScriptFilesDesktop() }
        ImageSaver.save = { bytes, name ->
            runCatching {
                val dir = java.io.File(System.getProperty("user.home"), "Pictures/ZXYS").apply { mkdirs() }
                val f = java.io.File(dir, name)
                f.writeBytes(bytes)
                f.absolutePath
            }.getOrNull()
        }
        DeviceControls.getVolume = { if (isWin) com.linas.zxys.engine.MpvDesktopEngine.volume else VlcjPlayerEngine.volume }
        DeviceControls.setVolume = { v ->
            VlcjPlayerEngine.volume = v.coerceIn(0f, 1f)
            com.linas.zxys.engine.MpvDesktopEngine.volume = v.coerceIn(0f, 1f)
            VlcjPlayerEngine.current?.applyVolume()
            com.linas.zxys.engine.MpvDesktopEngine.current?.applyVolume()
            com.linas.zxys.engine.DesktopNativePlayerEngine.current_?.applyVolume()
        }
    }
}

/** 桌面选 APK / zip（AWT 文件对话框，在 EDT 上弹）。 */
private suspend fun pickApkDesktop(): com.linas.zxys.adb.ApkSource? =
    pickFileDesktop("选择要装到电视的 APK", listOf(".apk", ".zip"))

/** 桌面选任意指定扩展名的文件（AWT 文件对话框，在 EDT 上弹）。 */
private suspend fun pickFileDesktop(title: String, exts: List<String>): com.linas.zxys.adb.ApkSource? {
    val path = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
        val fd = java.awt.FileDialog(null as java.awt.Frame?, title, java.awt.FileDialog.LOAD)
        fd.setFilenameFilter { _, n -> exts.any { n.endsWith(it, true) } }
        fd.isVisible = true
        val f = fd.file ?: return@withContext null
        java.io.File(fd.directory, f).absolutePath
    } ?: return null
    return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        com.linas.zxys.adb.TvToolbox.fromFile(path.toPath())
    }
}

/**
 * 本地文件导入音源脚本：AWT 文件对话框多选 .js / .json，逐个读成文本；
 * 取消回 null；读不出来 / 太大 / 扩展名不对只记那一个的 error、不中断其余
 * （Windows 的 AWT 对话框不认文件名过滤器，扩展名靠这里代码验）。
 */
private suspend fun pickScriptFilesDesktop(): List<PickedScriptFile>? {
    val files = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
        val fd = java.awt.FileDialog(null as java.awt.Frame?, "选择音源脚本（.js / .json，可多选）", java.awt.FileDialog.LOAD)
        fd.isMultipleMode = true
        fd.setFilenameFilter { _, n -> n.endsWith(".js", true) || n.endsWith(".json", true) }
        fd.isVisible = true
        fd.files?.toList().orEmpty()
    }
    if (files.isEmpty()) return null
    return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        files.map { f ->
            val name = f.name.ifBlank { "未命名文件" }
            val ext = name.substringAfterLast('.', "").lowercase()
            if (ext != "js" && ext != "json") {
                return@map PickedScriptFile(name, error = "跳过，不是 .js / .json 文件")
            }
            try {
                if (f.length() > 10L * 1024 * 1024) {
                    PickedScriptFile(name, error = "文件太大（超过 10MB），不像音源脚本")
                } else {
                    PickedScriptFile(name, com.linas.zxys.data.decodeText(f.readBytes()))
                }
            } catch (e: Throwable) {
                PickedScriptFile(name, error = "读不出来：${(e.message ?: "").take(60)}")
            }
        }
    }
}

/** 0.4.9：找最近 3 天内的 JVM 原生崩溃日志（程序目录 / 当前目录 / 用户目录 / 临时目录），取前 80 行。 */
private fun findHsErr(): String? = runCatching {
    val dirs = listOfNotNull(
        System.getProperty("compose.application.resources.dir")?.let { java.io.File(it).parentFile },
        System.getProperty("compose.application.resources.dir")?.let { java.io.File(it).parentFile?.parentFile },
        java.io.File(System.getProperty("user.dir") ?: "."),
        java.io.File(System.getProperty("user.home") ?: "."),
        java.io.File(System.getProperty("java.io.tmpdir") ?: "."),
    ).distinct()
    val cutoff = System.currentTimeMillis() - 3L * 24 * 3600 * 1000
    val f = dirs.flatMap { d -> d.listFiles { x -> x.name.startsWith("hs_err_pid") && x.name.endsWith(".log") }?.toList() ?: emptyList() }
        .filter { it.lastModified() > cutoff }.maxByOrNull { it.lastModified() } ?: return@runCatching null
    "JVM 原生崩溃日志 ${f.absolutePath}\n" + f.readLines().take(80).joinToString("\n")
}.getOrNull()
