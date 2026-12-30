package com.linas.zxys.engine

import android.annotation.SuppressLint
import android.content.Context
import com.linas.zxys.data.SpiderEngineApi

/**
 * 安卓端初始化入口：Application.onCreate 里调 [init] 一次（androidApp 的 ZxysApp）。
 * 对应旧版 MainActivity.onCreate 里的 TlsTrust.init / JarEngine.init / SpiderEngine.init。
 */
@SuppressLint("StaticFieldLeak")
object ZxysAndroid {
    @Volatile
    private var ctx: Context? = null

    /**
     * py 爬虫引擎（Chaquopy）。Chaquopy 插件只能挂在 application 模块，所以 PyEngine 在 androidApp 里，
     * 启动时注册到这里；没注册时 py 源报“py 引擎未接入”。
     */
    @Volatile
    var pyEngine: SpiderEngineApi? = null

    val appContext: Context
        get() = ctx ?: throw IllegalStateException("ZxysAndroid.init(context) 还没调用（应在 Application.onCreate 里调）")

    val isInitialized: Boolean get() = ctx != null

    /** UDP 广播收发要的 MulticastLock（不拿的话很多安卓机收不到广播包）。 */
    private fun acquireMulticastLock(app: Context): android.net.wifi.WifiManager.MulticastLock? = try {
        val wm = app.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
        wm?.createMulticastLock("zxys-sync")?.apply { setReferenceCounted(false); acquire() }
    } catch (_: Throwable) {
        null
    }

    private fun releaseMulticastLock(lock: android.net.wifi.WifiManager.MulticastLock?) {
        try { if (lock?.isHeld == true) lock.release() } catch (_: Throwable) { }
    }

    /**
     * 0.4.10：一行内存读数（崩溃足迹用）：Java 堆已用 / 上限、原生堆已用、系统可用内存（低内存标记）。
     * 蓝叠转译机上直播中途无 Java 堆栈地退出，下次启动的崩溃日志里能看出是不是内存涨上去被杀。
     */
    fun memLine(): String = try {
        val rt = Runtime.getRuntime()
        val mi = android.app.ActivityManager.MemoryInfo()
        (appContext.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(mi)
        "内存 Java ${(rt.totalMemory() - rt.freeMemory()) shr 20}/${rt.maxMemory() shr 20}M · 原生 ${android.os.Debug.getNativeHeapAllocatedSize() shr 20}M · 系统可用 ${mi.availMem shr 20}M${if (mi.lowMemory) "（低内存）" else ""}"
    } catch (_: Throwable) { "内存读数失败" }

    fun init(context: Context) {
        if (ctx != null) return
        val app = context.applicationContext
        ctx = app
        // 老设备系统库缺新根证书时用内置根补（旧版 TlsTrust，审查第 33/34 条）。
        TlsTrust.init(app)
        // jar 引擎只存 context，首次调用时才下载/加载。
        JarEngine.init(app)
        // HEVC 硬解探针：老盒子/转译机没有时平台直取只拿 H.264 档（H.265 软解会卡/崩）
        com.linas.zxys.data.DisplayCaps.hevcHw = try {
            android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                !info.isEncoder && info.supportedTypes.any { it.equals("video/hevc", true) } &&
                    if (android.os.Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated
                    else {
                        val n = info.name.lowercase()
                        // 老系统没有 isHardwareAccelerated：只认明确的软件解码器名。
                        // 别用 contains("sw")：魔盒 Amlogic 硬解叫 OMX.amlogic.hevc.decoder.awesome，
                        // awesome 里有 sw 子串，会被误判成软件解码、直取被迫降 H.264（Lin 2026-12-24 纠正魔盒支持 265）。
                        val sw = n.startsWith("omx.google.") || n.startsWith("c2.android.") ||
                            n.startsWith("omx.android.") || n.contains(".sw.") || n.endsWith(".sw") ||
                            n.contains("ffmpeg") || n.contains("soft")
                        !sw
                    }
            }
        } catch (_: Throwable) { false }
        // 2b：直播用 LIVE 档 VLC；扫码推送导入的局域网小服务。
        com.linas.zxys.platform.PlayerEngines.factory = { live -> VlcPlayerEngine(if (live) VlcProfile.LIVE else VlcProfile.VOD) }
        // 内核顺序 0.4.28 起：默认先播备用 libVLC，系统原生 ExoPlayer 退兜底（播不了自动换，播放页可手动切）；见下方 defaultKernel
        com.linas.zxys.platform.NativePlayers.nativeName = "ExoPlayer"
        com.linas.zxys.platform.NativePlayers.backupName = "libVLC"
        // 0.4.28：全版本（手机 + 电视共用这条路径）没选过内核时默认备用 libVLC 先播。0.4.15 起安卓 6.0 以下本就默认备用，口径统一到全版本。
        // 已在设置里选过内核的老用户以存档为准（AppModel 优先读存档、空了才读 defaultKernel），这里不覆盖显式选择；
        // Media3Probe 判不可用时下面 disable() 置空工厂、只用备用，结果不变。
        com.linas.zxys.platform.NativePlayers.defaultKernel = com.linas.zxys.platform.PlayerKernel.Backup
        // 0.4.15：天猫魔盒 YunOS 系统框架带旧 Guava 盖住 APK 里的 → Media3 一建播放器就 NoSuchMethodError 闪退。
        // 启动时探一次：用不了就不注册系统原生内核（只用 libVLC），预载/段落缓存（Media3 SimpleCache）也不接。
        val exoProblem = Media3Probe.problem()
        if (exoProblem == null && android.os.Build.VERSION.SDK_INT >= 23) {
            com.linas.zxys.platform.NativePlayers.factory = { live -> ExoPlayerEngine(live) }
            // 0.4.11：下集预载 / 段落磁盘缓存
            com.linas.zxys.data.MediaPrefetch.impl = { r -> AndroidPrefetch.prefetch(r) }
            com.linas.zxys.data.MediaPrefetch.clear = { MediaCache.clear() }
            com.linas.zxys.data.MediaPrefetch.usedBytes = { MediaCache.usedBytes() }
        } else {
            // 0.4.36：盒子路径（Media3 不可用）上 libVLC 播本地 m3u8 先试 avformat（ffmpeg hls），避开 adaptive 时间戳断言
            VlcBoxHls.enabled = true
            // 0.4.35：先逐个反射核对盒子内核起播路径上躲不开的 Guava 调用（Exo2GuavaProbe，清单由单测对 jar 重扫保证不漏）。
            // 魔盒系统自带的是裁剪过的旧 Guava（连 ImmutableList.of 五参都没有），缺一项就别启用盒子内核——
            // 在播放线程上撞 VerifyError/NoSuchMethodError 会直接打崩进程，主线程起播失败也白耽误。
            val guava = try { Exo2GuavaProbe.check(ZxysAndroid::class.java.classLoader) } catch (_: Throwable) { null }
            val coreMissing = guava?.coreMissing.orEmpty()
            if (coreMissing.isNotEmpty()) {
                // 0.4.36：Guava 已重定位进 APK（系统旧 Guava 碰不到），还缺只可能是 APK 里那份不全（R8 裁了 / 打包出错）。
                // 0.4.35 足迹用 substringAfterLast('/') 截成了「List;」——改为逐项写完整签名，一项不省。
                val reason = "盒子内核 ExoPlayer2 自检未过（APK 内重定位 Guava 缺 ${coreMissing.size} 项），本机固定用 libVLC"
                com.linas.zxys.platform.NativePlayers.disable(reason)
                try {
                    com.linas.zxys.data.CrashLog.trail(reason + "：" + coreMissing.joinToString("；") { Exo2GuavaProbe.describe(it) })
                } catch (_: Throwable) { }
            } else {
            if (guava != null) {
                Exo2GuavaProbe.mergeOk = guava.mergeMissing.isEmpty()
                if (guava.mergeMissing.isNotEmpty() || guava.rareMissing.isNotEmpty()) {
                    try {
                        com.linas.zxys.data.CrashLog.trail("盒子内核 Guava 自检：外挂字幕缺 ${guava.mergeMissing.size} 项、少见格式缺 ${guava.rareMissing.size} 项：" +
                            (guava.mergeMissing + guava.rareMissing).joinToString("；") { Exo2GuavaProbe.describe(it) })
                    } catch (_: Throwable) { }
                }
            } else {
                try { com.linas.zxys.data.CrashLog.trail("盒子内核 Guava 自检本身出错，照旧启用 ExoPlayer2（起播失败会自动换 libVLC）") } catch (_: Throwable) { }
            }
            // 盒子专用内核 ExoPlayer2 2.13.3（起播路径不碰缺 Guava 的类，见 Exo2PlayerEngine 头注释）：
            // 替代原来「固定 libVLC」，默认先播它、播不了自动换 libVLC，设置里也能手动切回。
            // 起播守护放宽到点播 25 秒 / 直播 15 秒（盒子起播慢，10 秒会误切，今早换源事故同款教训）。
            com.linas.zxys.platform.NativePlayers.factory = { live -> Exo2PlayerEngine(live) }
            com.linas.zxys.platform.NativePlayers.nativeName = "ExoPlayer2（盒子）"
            com.linas.zxys.platform.NativePlayers.defaultKernel = com.linas.zxys.platform.PlayerKernel.Native
            com.linas.zxys.platform.NativePlayers.boxLegacyKernel = true
            // 2026-12-29 魔盒潮剧闪退：ExoPlayer2 DefaultBandwidthMeter 在魔盒旧 Guava 上 VerifyError，盒子内核没起播
            // 就翻 libVLC，libVLC 又撞时间戳断言崩。0.4.34 只换了 setBandwidthMeter（2 参 Builder 构造时已调
            // DefaultBandwidthMeter.getSingletonInstance，没生效）；0.4.35 改 7 参全参构造 + 固定选轨 + 自写数据源。
            // 编码无罪（Lin 实测 265/264 都能用），HEVC 硬解探针照常，平台直取拿最高档。
            com.linas.zxys.platform.NativePlayers.vodTimeoutMs = 25_000L
            com.linas.zxys.platform.NativePlayers.liveTimeoutMs = 15_000L
            try { com.linas.zxys.data.CrashLog.trail("盒子内核 ExoPlayer2 上岗（Guava 已重定位进 APK；Media3 不可用：" + (exoProblem ?: "SDK<23") + "）") } catch (_: Throwable) { }
            }
        }
        // 0.4.16：spider parse=1 / CMS 解析页网页嗅探（fix16 WebSniffScreen：不挂界面的 WebView）
        com.linas.zxys.platform.WebSniff.host = { url, onUrl, onError -> com.linas.zxys.platform.AndroidWebSniffer(url, onUrl, onError) }
        com.linas.zxys.platform.ScanPush.start = { onText -> com.linas.zxys.platform.startScanPushServer(onText) }
        com.linas.zxys.platform.LanSync.start = { onPayload -> com.linas.zxys.platform.startLanSyncServer(onPayload) }
        // 自动发现：UDP 广播收发在安卓要 MulticastLock（魔盒安卓 5.1 同样），接收页开着期间持有、发现期间持有。
        com.linas.zxys.platform.LanSync.startReceiver = { onPayload, onPushPayload ->
            val lock = acquireMulticastLock(app)
            val h = com.linas.zxys.platform.startLanSyncReceiver(
                com.linas.zxys.platform.DeviceInfo.name.ifBlank { "ZXYS 电视" }, onPayload, onPushPayload
            )
            if (h == null) {
                releaseMulticastLock(lock); null
            } else object : com.linas.zxys.platform.ScanPushHandle {
                override val url: String get() = h.url
                override val pairCode: String get() = h.pairCode
                override val addressText: String get() = h.addressText
                override fun qrMatrix(): Array<BooleanArray>? = h.qrMatrix()
                override fun stop() { h.stop(); releaseMulticastLock(lock) }
            }
        }
        com.linas.zxys.platform.LanSync.discover = { pairCode ->
            val lock = acquireMulticastLock(app)
            try {
                com.linas.zxys.platform.discoverSyncTvs(pairCode)
            } finally {
                releaseMulticastLock(lock)
            }
        }
        // 4期：设备名（投屏列表）、截图存相册
        com.linas.zxys.platform.DeviceInfo.name = listOf(android.os.Build.MANUFACTURER, android.os.Build.MODEL)
            .filter { !it.isNullOrBlank() }.distinct().joinToString(" ").ifBlank { "安卓设备" }
        com.linas.zxys.platform.ImageSaver.save = { bytes, name -> saveImageToGallery(app, bytes, name) }
    }
}

/** 4期：截图存到 相册/Pictures/ZXYS（安卓 10+ 走 MediaStore；老系统写 app 专属图片目录）。 */
private fun saveImageToGallery(ctx: Context, bytes: ByteArray, name: String): String? = try {
    if (android.os.Build.VERSION.SDK_INT >= 29) {
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name)
            put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/ZXYS")
        }
        val uri = ctx.contentResolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        if (uri == null) null else {
            ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            "相册 / Pictures/ZXYS/$name"
        }
    } else {
        val dir = java.io.File(ctx.getExternalFilesDir(android.os.Environment.DIRECTORY_PICTURES), "ZXYS").apply { mkdirs() }
        val f = java.io.File(dir, name)
        f.writeBytes(bytes)
        f.absolutePath
    }
} catch (_: Throwable) {
    null
}


/**
 * 0.4.15：Media3 能不能在本机跑（只看 Guava：系统启动类路径上的旧 Guava 会盖住 APK 自带的）。
 * 判定规则在 commonMain 的 NativeKernelProbe.decide（有单测）。
 */
object Media3Probe {
    fun problem(): String? {
        val appLoader = ZxysAndroid::class.java.classLoader
        return try {
            val b = Class.forName("com.google.common.collect.ImmutableMap\$Builder", false, appLoader)
            val has = try { b.getMethod("buildOrThrow"); true } catch (_: Throwable) { false }
            val fromSystem = b.classLoader !== appLoader
            com.linas.zxys.platform.NativeKernelProbe.decide(has, fromSystem)
        } catch (_: Throwable) {
            com.linas.zxys.platform.NativeKernelProbe.decide(false, false, probeFailed = true)
        }
    }
}
