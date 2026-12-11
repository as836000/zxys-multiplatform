package com.linas.zxys.platform

import androidx.compose.runtime.Composable
import com.linas.zxys.engine.VlcjPlayerEngine
import com.linas.zxys.engine.VlcjProfile

actual fun platformName(): String = "Desktop (${System.getProperty("os.name")} ${System.getProperty("os.arch")})"

/** 3期：vlcj + 自带 VLC 3.0.x 运行库（直播档见 ZxysDesktop.init 注入的工厂）。 */
actual fun createPlayerEngine(): PlayerEngine = VlcjPlayerEngine(VlcjProfile.VOD)

/** jar/py 源：返回「仅安卓可用」（第四期接电视当引擎 / 远程桥接）。 */
actual fun createSpiderEngine(): SpiderEngine = UnsupportedSpiderEngine("仅安卓可用")

/** TODO(第四期)：JmDNS。 */
actual fun createLanDiscovery(): LanDiscovery = StubLanDiscovery()

/** TODO：本地加密文件（Windows DPAPI / macOS 钥匙串可选）。 */
actual fun createSecureStore(): SecureStore = InMemorySecureStore()

@Composable
actual fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit) { /* 桌面在 App 根部监听 Esc */ }
