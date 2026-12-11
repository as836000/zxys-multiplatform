package com.linas.zxys.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import okio.Path
import okio.Path.Companion.toPath

private fun appHome(): Path {
    val os = System.getProperty("os.name").lowercase()
    val home = System.getProperty("user.home")
    return when {
        os.contains("win") -> (System.getenv("APPDATA") ?: "$home/AppData/Roaming") + "/ZXYS"
        os.contains("mac") -> "$home/Library/Application Support/ZXYS"
        else -> "$home/.zxys"
    }.toPath()
}

actual fun platformFilesDir(): Path = appHome() / "files"
actual fun platformCacheDir(): Path = appHome() / "cache"
/**
 * 0.4.1：照旧 WPF Http.SharedHandler——采集站/台单站证书过期或自签也放行（只拉文本与流，和安卓 TlsTrust 兜底同一取舍），
 * 最多 8 跳重定向由 Ktor HttpRedirect 管；连接超时 10 秒。
 */
actual fun createPlatformHttpClient(): HttpClient = HttpClient(OkHttp) {
    engine {
        config {
            try {
                val tm = object : javax.net.ssl.X509TrustManager {
                    override fun checkClientTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) {}
                    override fun checkServerTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) {}
                    override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = arrayOf()
                }
                val ctx = javax.net.ssl.SSLContext.getInstance("TLS")
                ctx.init(null, arrayOf(tm), java.security.SecureRandom())
                sslSocketFactory(ctx.socketFactory, tm)
                hostnameVerifier { _, _ -> true }
            } catch (_: Exception) {
            }
            connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
        }
    }
}
actual fun hasArmAbi(): Boolean = false

/** macOS 桌面照旧 SwiftUI Mac 版；Windows（及 Linux 开发机）照旧 WPF 版。 */
actual fun defaultFlavor(): Flavor =
    if (System.getProperty("os.name").lowercase().contains("mac")) Flavor.Apple else Flavor.Windows
actual fun platformIsIos(): Boolean = false
