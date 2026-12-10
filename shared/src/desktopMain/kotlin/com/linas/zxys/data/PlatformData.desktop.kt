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
actual fun createPlatformHttpClient(): HttpClient = HttpClient(OkHttp)
actual fun hasArmAbi(): Boolean = false
