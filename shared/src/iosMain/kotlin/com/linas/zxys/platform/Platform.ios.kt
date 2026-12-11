package com.linas.zxys.platform

import androidx.compose.runtime.Composable
import platform.UIKit.UIDevice

actual fun platformName(): String = "iOS ${UIDevice.currentDevice.systemVersion}"

/** 3期：MPVKit，由 Swift 包一层注入（IosPlayers.nativeFactory）；没注入 / MPV 起不来时占位。 */
actual fun createPlayerEngine(): PlayerEngine = createIosEngine(live = false)

fun createIosEngine(live: Boolean): PlayerEngine {
    val native = try { IosPlayers.nativeFactory?.create(live) } catch (_: Throwable) { null }
        ?: return StubPlayerEngine("MPV 不可用")
    return com.linas.zxys.engine.MpvPlayerEngine(native, live)
}

/** jar/py 源：2a 返回「仅安卓可用」（第四期接电视当引擎 / SpiderBridgeClient）。 */
actual fun createSpiderEngine(): SpiderEngine = com.linas.zxys.cast.TvBackedSpiderEngine(UnsupportedSpiderEngine("仅安卓可用"))

/** 4期：iOS 不做 Bonjour 浏览（发现靠扫局域网 9958 + 记住的电视 + 手输 / 扫码深链）。 */
actual fun createLanDiscovery(): LanDiscovery = StubLanDiscovery()

/** TODO：钥匙串 Keychain。 */
actual fun createSecureStore(): SecureStore = InMemorySecureStore()

@Composable
actual fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit) { /* iOS 用页面内返回按钮 / 侧滑后续再加 */ }
