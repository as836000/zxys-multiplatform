package com.linas.zxys.platform

import androidx.compose.runtime.Composable

actual fun platformName(): String = "Desktop (${System.getProperty("os.name")} ${System.getProperty("os.arch")})"

/** TODO(第三期)：vlcj + 自带 VLC 运行库。 */
actual fun createPlayerEngine(): PlayerEngine = StubPlayerEngine("vlcj（桌面，待接入）")

/** jar/py 源：2a 返回「仅安卓可用」（第四期接电视当引擎 / 远程桥接）。 */
actual fun createSpiderEngine(): SpiderEngine = UnsupportedSpiderEngine("仅安卓可用")

/** TODO(第四期)：JmDNS。 */
actual fun createLanDiscovery(): LanDiscovery = StubLanDiscovery()

/** TODO：本地加密文件（Windows DPAPI / macOS 钥匙串可选）。 */
actual fun createSecureStore(): SecureStore = InMemorySecureStore()

@Composable
actual fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit) { /* 桌面在 App 根部监听 Esc */ }
