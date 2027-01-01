package com.linas.zxys.platform

import androidx.compose.runtime.Composable
import com.linas.zxys.engine.VlcjPlayerEngine
import com.linas.zxys.engine.VlcjProfile

actual fun platformName(): String = "Desktop (${System.getProperty("os.name")} ${System.getProperty("os.arch")})"

/** 3期：vlcj + 自带 VLC 3.0.x 运行库（直播档见 ZxysDesktop.init 注入的工厂）。 */
actual fun createPlayerEngine(): PlayerEngine =
    if (System.getProperty("os.name").lowercase().contains("win")) com.linas.zxys.engine.MpvDesktopEngine(VlcjProfile.VOD)
    else VlcjPlayerEngine(VlcjProfile.VOD)

/** py 源本机跑（随包 Python，DesktopPyEngine）；jar 借已配对的安卓电视跑（电视当引擎）。 */
actual fun createSpiderEngine(): SpiderEngine = com.linas.zxys.cast.TvBackedSpiderEngine(com.linas.zxys.engine.DesktopSpiderEngine)

/** 4期：JmDNS（mDNS _zxys._tcp）。 */
actual fun createLanDiscovery(): LanDiscovery = com.linas.zxys.net.JmdnsDiscovery()

/** TODO：本地加密文件（Windows DPAPI / macOS 钥匙串可选）。 */
actual fun createSecureStore(): SecureStore = InMemorySecureStore()

@Composable
actual fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit) { /* 桌面在 App 根部监听 Esc */ }
