package com.linas.zxys.engine

import com.sun.jna.NativeLibrary
import uk.co.caprica.vlcj.binding.lib.LibC
import uk.co.caprica.vlcj.binding.support.runtime.RuntimeUtil
import uk.co.caprica.vlcj.factory.MediaPlayerFactory
import uk.co.caprica.vlcj.factory.discovery.NativeDiscovery
import uk.co.caprica.vlcj.factory.discovery.strategy.BaseNativeDiscoveryStrategy
import uk.co.caprica.vlcj.factory.discovery.strategy.LinuxNativeDiscoveryStrategy
import uk.co.caprica.vlcj.factory.discovery.strategy.OsxNativeDiscoveryStrategy
import uk.co.caprica.vlcj.factory.discovery.strategy.WindowsNativeDiscoveryStrategy
import java.io.File

/** 桌面播放档：直播换台快（缓存 1s）、点播求稳（缓存 5s）。同安卓 VlcProfile.LIVE / VOD 的数字。 */
enum class VlcjProfile { LIVE, VOD }

/**
 * 3期：桌面 libVLC 运行库（vlcj 4.8 + VLC 3.0.x）。
 *
 * 找库顺序：
 * 1. 安装包自带：`compose.application.resources.dir/vlc`（Windows：vlc/libvlc.dll + vlc/plugins；
 *    macOS：vlc/lib/libvlc.dylib + vlc/plugins，CI 从 VLC 官方包里拷出来，见 .github/workflows/desktop.yml）；
 * 2. 开发机：-Dzxys.vlc.dir=… 或环境变量 ZXYS_VLC_DIR；
 * 3. 系统装的 VLC（vlcj 自带的 Windows/macOS/Linux 探测）。
 *
 * libVLC 参数来源：安卓 VlcEngine（fix15 缓存数字）+ 旧 Windows 版 VlcBootstrap（强制软解：那台 Mac mini
 * Boot Camp 的 GPU 硬解绿屏；桌面 Chrome UA：有的 CDN 只认浏览器）。画面走 vlcj CallbackVideoSurface（RV32）
 * 自己画进 Compose，不用 vout，所以不用再挑 direct3d/wingdi。
 */
object VlcjRuntime {
    const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    private val factories = HashMap<VlcjProfile, MediaPlayerFactory>()
    private var factoriesPassthrough: Boolean? = null
    @Volatile private var discovery: Boolean? = null

    /** 上一次找库/建实例失败的原因（给播放页报错用）。 */
    @Volatile var lastError: String = ""
        private set

    /** 找到的 libvlc 目录（诊断用）。 */
    @Volatile var foundDir: String = ""
        private set

    /** 安装包自带 / 开发机指定的 VLC 目录。 */
    fun bundledDirs(): List<File> {
        val out = ArrayList<File>()
        System.getProperty("zxys.vlc.dir")?.takeIf { it.isNotBlank() }?.let { out += File(it) }
        System.getenv("ZXYS_VLC_DIR")?.takeIf { it.isNotBlank() }?.let { out += File(it) }
        System.getProperty("compose.application.resources.dir")?.takeIf { it.isNotBlank() }?.let { out += File(it, "vlc") }
        // createDistributable 之外（gradle run）：desktopApp/resources/<os>/vlc
        val os = if (RuntimeUtil.isWindows()) "windows" else if (RuntimeUtil.isMac()) "macos" else "linux"
        out += File("resources/$os/vlc")
        out += File("desktopApp/resources/$os/vlc")
        return out.filter { it.isDirectory }
    }

    /** 自带目录优先的探测策略：Windows 的 libvlc.dll 直接在 vlc/ 下；macOS 的在 vlc/lib 下（插件在 ../plugins）。 */
    private class BundledStrategy : BaseNativeDiscoveryStrategy(
        if (RuntimeUtil.isWindows()) arrayOf("libvlc\\.dll", "libvlccore\\.dll")
        else if (RuntimeUtil.isMac()) arrayOf("libvlc\\.dylib", "libvlccore\\.dylib")
        else arrayOf("libvlc\\.so(?:\\.\\d)*", "libvlccore\\.so(?:\\.\\d)*"),
        if (RuntimeUtil.isWindows()) arrayOf("%s\\plugins", "%s\\vlc\\plugins")
        else arrayOf("%s/../plugins", "%s/plugins", "%s/vlc/plugins")
    ) {
        override fun supported(): Boolean = bundledDirs().isNotEmpty()

        override fun discoveryDirectories(): List<String> = bundledDirs().flatMap { d ->
            listOf(File(d, "lib"), d).filter { it.isDirectory }.map { it.absolutePath }
        }

        override fun onFound(path: String): Boolean {
            // macOS：libvlc 依赖 @rpath/libvlccore，要先手动载入（vlcj 的 OsxNativeDiscoveryStrategy 同款）。
            if (RuntimeUtil.isMac()) {
                try {
                    NativeLibrary.addSearchPath(RuntimeUtil.getLibVlcCoreLibraryName(), path)
                    NativeLibrary.getInstance(RuntimeUtil.getLibVlcCoreLibraryName())
                } catch (t: Throwable) {
                    jvmLog("VLC", "预载 libvlccore 失败：$t")
                }
            }
            return true
        }

        override fun setPluginPath(pluginPath: String): Boolean = try {
            if (RuntimeUtil.isWindows()) LibC.INSTANCE._putenv("$PLUGIN_ENV_NAME=$pluginPath") == 0
            else LibC.INSTANCE.setenv(PLUGIN_ENV_NAME, pluginPath, 1) == 0
        } catch (t: Throwable) {
            false
        }
    }

    /** 找 libvlc（只做一次）。 */
    @Synchronized
    fun discover(): Boolean {
        discovery?.let { return it }
        val nd = NativeDiscovery(BundledStrategy(), WindowsNativeDiscoveryStrategy(), OsxNativeDiscoveryStrategy(), LinuxNativeDiscoveryStrategy())
        val ok = try {
            nd.discover()
        } catch (t: Throwable) {
            lastError = "找 VLC 运行库出错：${t.javaClass.simpleName} ${t.message ?: ""}"
            false
        }
        foundDir = nd.discoveredPath() ?: ""
        if (!ok && lastError.isBlank()) lastError = "没找到 VLC 播放组件（libvlc）。安装包已自带；源码运行请装 VLC 3.0.x 或设 ZXYS_VLC_DIR"
        jvmLog("VLC", if (ok) "libvlc：$foundDir" else lastError)
        discovery = ok
        return ok
    }

    /**
     * 0.4.1：照旧 WPF App.CreateLibVLC + PlayerView.CreateMediaAndPlay：软解、--adaptive-logic=highest（HLS 主列表锁最高清）、
     * 浏览器 UA（WPF 用 Chrome/120 那条）、网络缓存 5 秒（WPF 点播直播都是 5000：“30 秒等太久，5 秒实测又顺又不卡”）。
     * 画面走 vlcj 回调自己画（Compose），所以没有 WPF 的 --vout 选择。
     */
    fun options(profile: VlcjProfile): List<String> {
        val base = arrayListOf(
            "--no-video-title-show",
            "--no-snapshot-preview",
            "--no-osd",
            "--http-reconnect",
            "--avcodec-hw=none",
            "--drop-late-frames",
            "--skip-frames",
            "--http-user-agent=$BROWSER_UA",
            "--quiet"
        )
        base += when (profile) {
            VlcjProfile.LIVE -> listOf("--network-caching=5000", "--live-caching=300", "--file-caching=300")
            VlcjProfile.VOD -> listOf("--network-caching=1500", "--live-caching=300", "--file-caching=1000") // 起播优化：旧 5000 固定多等几秒
        }
        // 杜比直通（设置开关）：AC3/EAC3 原码输出给电视/功放；关 = VLC 本机解码下混出声
        if (com.linas.zxys.platform.NativePlayers.audioPassthrough) base += "--spdif"
        return base
    }

    /** 旧 WPF IsCctvOrigin：央视来源（host 含 cctv / kcdnvip）的流按媒体带 Referer https://tv.cctv.com/。 */
    fun isCctvOrigin(url: String): Boolean {
        val host = url.substringAfter("://", "").substringBefore('/').substringBefore('?').lowercase()
        return host.contains("cctv") || host.contains("kcdnvip")
    }

    /** 每个档一个 libVLC 实例（进程内复用，不释放；播放器每一路新建、后台释放）。失败返回 null，原因在 [lastError]。 */
    @Synchronized
    fun factory(profile: VlcjProfile): MediaPlayerFactory? {
        // 杜比直通开关变了：旧实例选项里没带/带了 --spdif，丢弃重建（旧实例不释放，同进程复用策略）
        if (factoriesPassthrough != com.linas.zxys.platform.NativePlayers.audioPassthrough) {
            factories.clear()
            factoriesPassthrough = com.linas.zxys.platform.NativePlayers.audioPassthrough
        }
        factories[profile]?.let { return it }
        if (!discover()) return null
        return try {
            // 已经 discover 过：这里传 null 不再重复探测
            MediaPlayerFactory(null as NativeDiscovery?, *options(profile).toTypedArray()).also { factories[profile] = it }
        } catch (t: Throwable) {
            lastError = "VLC 初始化失败：${t.javaClass.simpleName} ${t.message ?: ""}"
            jvmLog("VLC", lastError)
            null
        }
    }

    /** libVLC 版本（诊断）。 */
    fun version(): String = try {
        factory(VlcjProfile.VOD)?.application()?.version() ?: ""
    } catch (_: Throwable) {
        ""
    }
}
