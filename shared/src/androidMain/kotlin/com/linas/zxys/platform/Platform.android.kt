package com.linas.zxys.platform

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable

actual fun platformName(): String = "Android ${android.os.Build.VERSION.RELEASE}"

/** TODO(第二期)：搬入 VlcEngine（libVLC 3.6 + fix13–16 的守护逻辑）。 */
actual fun createPlayerEngine(): PlayerEngine = StubPlayerEngine("libVLC（安卓，待接入）")

/** TODO(第二期)：jar / py(Chaquopy) / Guard .so 本地引擎。 */
actual fun createSpiderEngine(): SpiderEngine = StubSpiderEngine(supportsJar = true, supportsPy = true)

/** TODO(第四期)：NsdManager。 */
actual fun createLanDiscovery(): LanDiscovery = StubLanDiscovery()

/** TODO：Android Keystore + EncryptedFile。 */
actual fun createSecureStore(): SecureStore = InMemorySecureStore()

@Composable
actual fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit) = BackHandler(enabled, onBack)
