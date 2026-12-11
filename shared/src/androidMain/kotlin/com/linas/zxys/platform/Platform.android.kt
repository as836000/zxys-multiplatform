package com.linas.zxys.platform

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import com.linas.zxys.engine.AndroidSecureStore
import com.linas.zxys.engine.AndroidSpiderEngine
import com.linas.zxys.engine.VlcPlayerEngine

actual fun platformName(): String = "Android ${android.os.Build.VERSION.RELEASE}"

/** libVLC 3.6 + fix13–16 看门狗 + 点播去广告（VlcPlayerEngine）。 */
actual fun createPlayerEngine(): PlayerEngine = VlcPlayerEngine()

/** jar（JarEngine：DexClassLoader + Guard .so + 本地代理 9978–9999）/ py（Chaquopy PyEngine，androidApp 注册）。 */
actual fun createSpiderEngine(): SpiderEngine = AndroidSpiderEngine

/** 4期：NsdManager（mDNS _zxys._tcp）。 */
actual fun createLanDiscovery(): LanDiscovery = com.linas.zxys.net.NsdDiscovery()

/** EncryptedSharedPreferences（旧版 SecretStore）。 */
actual fun createSecureStore(): SecureStore = AndroidSecureStore()

@Composable
actual fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit) = BackHandler(enabled, onBack)
