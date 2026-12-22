package com.linas.zxys.engine

import com.linas.zxys.data.CrashLog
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

/** 桌面 VLC 解码模式：HW 硬件优先（avcodec-hw=any），SOFT 纯软件（avcodec-hw=none，多线程）。 */
enum class VlcjHwMode { HW, SOFT }

/**
 * 0.4.26 硬解→软解回退判定（纯函数，可测）：只在硬解这一路、首帧前、每次播放还没回退过时触发。
 * - 纯绿帧：回调帧诊断连续 [VideoFrameSink] 纯绿样 [pureGreenStreak]>=3 且在起播后 20 秒内（硬解绿屏一上来就绿）；
 * - 无画面帧：[frames]==0 且已过 [noFrameTimeoutMs]，且（已收到 Playing，或 [activityIdleMs]>=6 秒连缓冲动静都没有）
 *   ——还在正常缓冲（有动静、没 Playing）的不打断，交给原有看门狗/换线流程。
 * 返回非空 = 该退软解的原因。
 */
internal fun vlcHwFallbackReason(
    mode: VlcjHwMode, fallbackUsed: Boolean, paused: Boolean, frames: Int, everPlayed: Boolean,
    elapsedMs: Long, noFrameTimeoutMs: Long, activityIdleMs: Long, pureGreenStreak: Int
): String? {
    if (mode != VlcjHwMode.HW || fallbackUsed || paused) return null
    if (pureGreenStreak >= 3 && elapsedMs in 0..20_000L) return "硬解持续纯绿帧"
    if (frames == 0 && elapsedMs >= noFrameTimeoutMs && (everPlayed || activityIdleMs >= 6_000L)) {
        return "硬解无画面帧（${elapsedMs}ms）"
    }
    return null
}

/** 0.4.27 冻帧守护的恢复动作：小跳冲一下 / 同地址原地重开 / 再不行升级（硬解退软解，软解则停手交给原有卡死链）。 */
internal enum class VlcjFreezeAction { SEEK_FLUSH, REOPEN, ESCALATE }

/**
 * 0.4.27 暂停恢复后画面冻结守护（纯函数，可测）。
 *
 * 现象（桌面 VLC 3.0.24 硬解已知回归一类）：暂停再继续后，进度与声音正常往前走、画面却冻在最后一帧。
 * 旧看门狗只认「进度也不动」，这一类症状永远等不到处理。命中条件必须同时满足：
 * - 点播（VOD）、非纯音频、已经出过首帧（[everPlayed] 且 [frames]>0）、正在播放（[playing]）；
 * - 不是用户暂停、不是缓冲中、不是片尾最后 4 秒（[nearEnd]，片尾交给 Ended 处理）；
 * - 画面帧数已经停住 [framesStagnantMs]（引擎测：帧计数自上次变化以来没动）；
 * - 同期播放进度至少前进 [positionAdvancedMs]——进度停着的真缓冲【不】触发，交给 VodWatchdog。
 * [recoveryLevel] 是本次冻帧已走到的恢复台阶（0 还没动、1 已小跳、2 已原地重开），决定返回哪一阶；
 * [exhausted] 为真表示本路已走完整条梯子停手（再次暂停/拖动/换集由引擎清零），一律不触发防死循环。
 */
internal fun vlcFrozenFrameAction(
    profile: VlcjProfile, audioOnly: Boolean, everPlayed: Boolean, paused: Boolean,
    buffering: Boolean, playing: Boolean, nearEnd: Boolean, frames: Int,
    framesStagnantMs: Long, positionAdvancedMs: Long, recoveryLevel: Int, exhausted: Boolean,
    stagnantMs: Long = VlcjPlayerEngine.FREEZE_STAGNANT_MS,
    minAdvanceMs: Long = VlcjPlayerEngine.FREEZE_MIN_POS_ADVANCE_MS
): VlcjFreezeAction? {
    if (profile != VlcjProfile.VOD || audioOnly || !everPlayed || paused || buffering ||
        !playing || nearEnd || exhausted || frames <= 0
    ) return null
    if (framesStagnantMs < stagnantMs || positionAdvancedMs < minAdvanceMs) return null
    return when (recoveryLevel) {
        0 -> VlcjFreezeAction.SEEK_FLUSH
        1 -> VlcjFreezeAction.REOPEN
        else -> VlcjFreezeAction.ESCALATE
    }
}

/**
 * 3期：桌面 libVLC 运行库（vlcj 4.8 + VLC 3.0.x）。
 *
 * 找库顺序：
 * 1. 安装包自带：`compose.application.resources.dir/vlc`（Windows：vlc/libvlc.dll + vlc/plugins；
 *    macOS：vlc/lib/libvlc.dylib + vlc/plugins，CI 从 VLC 官方包里拷出来，见 .github/workflows/desktop.yml）；
 * 2. 开发机：-Dzxys.vlc.dir=… 或环境变量 ZXYS_VLC_DIR；
 * 3. 系统装的 VLC（vlcj 自带的 Windows/macOS/Linux 探测）。
 *
 * libVLC 参数来源：安卓 VlcEngine（fix15 缓存数字）+ 浏览器 UA（有的 CDN 只认浏览器）。画面走 vlcj
 * CallbackVideoSurface（RV32）自己画进 Compose，不用 vout，所以不用再挑 direct3d/wingdi。
 *
 * 0.4.26 解码模式：默认硬解优先（--avcodec-hw=any），硬解首帧前不可用（EncounteredError / 无画面帧 /
 * 持续纯绿帧）才由 VlcjPlayerEngine 退软解工厂（--avcodec-hw=none + --avcodec-threads=0 多线程）同地址重播一次。
 * 历史注记纠正（用户 2026-12-19 核实）：老机器硬解绿屏是该机 GPU/驱动硬解路径的普遍问题（每个播放器都绿），
 * 不是本 App 独有缺陷，故不再拿它当强制软解的理由；绿屏/无帧这两类「软错误」靠会话内回退接住，原生真崩溃
 * 靠 [HW_SENTINEL_KEY] 哨兵在下次启动自动落软解（防崩循环），与安卓 vlc:hw 哨兵同款机制。
 */
object VlcjRuntime {
    const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    /** 硬解原生崩溃哨兵 key（CrashLog 体系）：起播硬解前写、稳播 3 秒后收；下次启动还留着 = 死在硬解，已被 CrashLog 记进 blocked。 */
    const val HW_SENTINEL_KEY = "vlc:hw-desktop"

    /** 本次进程内硬解被确诊不可用（无帧/纯绿帧）后记下，后续起播直接软解；进程重启清零（真崩溃则由哨兵跨启动续命）。 */
    @Volatile private var hwBrokenThisSession = false

    fun markHwBroken(reason: String) {
        if (!hwBrokenThisSession) jvmLog("VLC", "本机硬解确诊不可用（$reason），本次运行后续起播直接软解")
        hwBrokenThisSession = true
    }

    /** 上次是不是死在桌面硬解上（哨兵未被收掉被 CrashLog 转成 blocked）。桌面 Main 启动时已调 onAppStart，这里再调一次只读不重做。 */
    fun hwCrashBlocked(): Boolean = try {
        CrashLog.onAppStart()
        CrashLog.isBlocked(HW_SENTINEL_KEY)
    } catch (_: Throwable) {
        false
    }

    /** 本次（这台机器当前状态）起播默认模式：硬解崩过或本会话确诊坏了 → 软解；否则硬解优先。 */
    fun defaultHwMode(): VlcjHwMode =
        if (hwBrokenThisSession || hwCrashBlocked()) VlcjHwMode.SOFT else VlcjHwMode.HW

    private val factories = HashMap<String, MediaPlayerFactory>() // key = 档 + 解码模式 + 画质增强开关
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
     * 0.4.1：照旧 WPF App.CreateLibVLC + PlayerView.CreateMediaAndPlay 的参数（浏览器 UA、缓存数字），
     * 唯独解码模式在 0.4.26 改：默认硬解优先（HW：--avcodec-hw=any，avcodec 内部硬解不行也会自己退软）；
     * SOFT 才是纯软解（--avcodec-hw=none），并加 --avcodec-threads=0——VLC 3.0 avcodec 模块的真选项
     * （3.0.x avcodec.c add_integer "avcodec-threads"，0 = 按核数自动多线程；FF_THREAD_FRAME 构建下存在，已核源码）。
     * 0.4.25：HLS 主列表保留多档交给 VLC 自适应升降（不再经代理只留最高清），点播网络缓存从 1500 回到 5000ms 扛慢源抖动；
     * 直播仍是 1500ms 换台优先。画面走 vlcj 回调自己画（Compose），所以没有 WPF 的 --vout 选择。
     */
    fun options(profile: VlcjProfile, hwMode: VlcjHwMode = VlcjHwMode.HW): List<String> {
        val base = arrayListOf(
            "--no-video-title-show",
            "--no-snapshot-preview",
            "--no-osd",
            "--http-reconnect",
            if (hwMode == VlcjHwMode.HW) "--avcodec-hw=any" else "--avcodec-hw=none",
            "--drop-late-frames",
            "--skip-frames",
            "--http-user-agent=$BROWSER_UA",
            "--quiet"
        )
        // 软解多线程：0=自动（按逻辑核数）；只在软解档加，硬解档不掺和（硬解的线程归驱动/avcodec-hw）。
        if (hwMode == VlcjHwMode.SOFT) base += "--avcodec-threads=0"
        // 音量均衡（默认开）：normvol 动态归一，响压低小拉高
        if (com.linas.zxys.data.AudioNormalize.enabled) {
            base += listOf("--audio-filter=normvol", "--norm-max-level=0.9")
        }
        // 画质增强（默认关）：VLC sharpen 锐化滤镜（桌面软解，过滤镜代价可控）
        if (com.linas.zxys.data.VideoEnhance.enabled) {
            base += listOf("--video-filter=sharpen", "--sharpen-sigma=0.12")
        }
        base += when (profile) {
            VlcjProfile.LIVE -> listOf("--network-caching=1500", "--live-caching=300", "--file-caching=300")
            VlcjProfile.VOD -> listOf("--network-caching=5000", "--live-caching=300", "--file-caching=1000") // 0.4.25 缓存回升：1500 太薄，慢源一抖冻住转圈
        }
        return base
    }

    /** 旧 WPF IsCctvOrigin：央视来源（host 含 cctv / kcdnvip）的流按媒体带 Referer https://tv.cctv.com/。 */
    fun isCctvOrigin(url: String): Boolean {
        val host = url.substringAfter("://", "").substringBefore('/').substringBefore('?').lowercase()
        return host.contains("cctv") || host.contains("kcdnvip")
    }

    /**
     * 每个档+模式一个 libVLC 实例（进程内复用，不释放；播放器每一路新建、后台释放）。失败返回 null，原因在 [lastError]。
     * [hwMode] 为 null 时按 [defaultHwMode]（崩过/确诊坏了 → 软解）；引擎会话内回退软解时显式传 SOFT。
     */
    @Synchronized
    fun factory(profile: VlcjProfile, hwMode: VlcjHwMode? = null): MediaPlayerFactory? {
        val mode = hwMode ?: defaultHwMode()
        val key = profile.name + "+" + mode.name + (if (com.linas.zxys.data.VideoEnhance.enabled) "+enh" else "") + (if (com.linas.zxys.data.AudioNormalize.enabled) "+norm" else "")
        factories[key]?.let { return it }
        if (!discover()) return null
        return try {
            // 已经 discover 过：这里传 null 不再重复探测
            MediaPlayerFactory(null as NativeDiscovery?, *options(profile, mode).toTypedArray()).also { factories[key] = it }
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
