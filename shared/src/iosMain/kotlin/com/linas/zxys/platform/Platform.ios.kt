package com.linas.zxys.platform

import androidx.compose.runtime.Composable
import platform.UIKit.UIDevice

actual fun platformName(): String = "iOS ${UIDevice.currentDevice.systemVersion}"

/** TODO(第三期)：MPVKit，由 Swift 包一层注入。 */
actual fun createPlayerEngine(): PlayerEngine = StubPlayerEngine("MPVKit（iOS，待接入）")

/** jar/py 源：2a 返回「仅安卓可用」（第四期接电视当引擎 / SpiderBridgeClient）。 */
actual fun createSpiderEngine(): SpiderEngine = UnsupportedSpiderEngine("仅安卓可用")

/** TODO(第四期)：Bonjour（NSNetServiceBrowser / Network.framework）。 */
actual fun createLanDiscovery(): LanDiscovery = StubLanDiscovery()

/** TODO：钥匙串 Keychain。 */
actual fun createSecureStore(): SecureStore = InMemorySecureStore()

@Composable
actual fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit) { /* iOS 用页面内返回按钮 / 侧滑后续再加 */ }
