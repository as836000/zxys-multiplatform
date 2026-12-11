package com.linas.zxys.data

import android.os.Build
import com.linas.zxys.engine.TlsTrust
import com.linas.zxys.engine.ZxysAndroid
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import okio.Path
import okio.Path.Companion.toOkioPath

/** 与旧版 Stores 同一处：context.filesDir（迁移后包名改回 com.linas.tvplayer 时数据原地可读）。 */
actual fun platformFilesDir(): Path = ZxysAndroid.appContext.filesDir.toOkioPath()

actual fun platformCacheDir(): Path = ZxysAndroid.appContext.cacheDir.toOkioPath()

/** OkHttp 引擎；HTTPS 接 TlsTrust（系统库 + 内置根，旧版 VodClient.openGet 的 TlsTrust.applyTo 同款）。 */
actual fun createPlatformHttpClient(): HttpClient = HttpClient(OkHttp) {
    engine {
        config {
            val sf = TlsTrust.socketFactory()
            val tm = TlsTrust.trustManager()
            if (sf != null && tm != null) sslSocketFactory(sf, tm)
            // 重定向交给 Ktor 的 HttpRedirect（见 Http.kt），这样 finalUrl 是跳转后的地址（AdFilter 拼相对地址要用）。
        }
    }
}

actual fun hasArmAbi(): Boolean {
    val abis = Build.SUPPORTED_ABIS
    return "arm64-v8a" in abis || "armeabi-v7a" in abis
}

actual fun defaultFlavor(): Flavor = Flavor.Android
actual fun platformIsIos(): Boolean = false
