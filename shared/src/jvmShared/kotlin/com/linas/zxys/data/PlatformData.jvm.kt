package com.linas.zxys.data

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import okio.FileSystem

/* 安卓与桌面共用的 JVM actual（src/jvmShared 同时挂进 androidMain 和 desktopMain）。 */

actual fun platformFileSystem(): FileSystem = FileSystem.SYSTEM

actual val ioDispatcher: CoroutineDispatcher = Dispatchers.IO

actual fun decodeWithCharset(bytes: ByteArray, charset: String): String? = try {
    String(bytes, java.nio.charset.Charset.forName(charset))
} catch (_: Exception) {
    null
}

private val GbkCharset: java.nio.charset.Charset? = try { java.nio.charset.Charset.forName("GBK") } catch (_: Exception) { null }

actual fun gbkBytesOf(ch: Char): ByteArray? {
    val gbk = GbkCharset ?: return null
    return try { ch.toString().toByteArray(gbk) } catch (_: Exception) { null }
}

/** 来源 VodClient.mapNetworkError + certCauseSuffix（证书 / 超时 / 找不到地址）。 */
actual fun describePlatformNetworkError(e: Throwable): String? = when (e) {
    is javax.net.ssl.SSLHandshakeException, is javax.net.ssl.SSLPeerUnverifiedException ->
        "证书不受信任（老设备不认这个站的证书" + certCauseSuffix(e) + "）"
    is java.net.SocketTimeoutException -> "连接超时"
    is java.net.UnknownHostException -> "找不到这个地址"
    else -> null
}

private fun certCauseSuffix(e: Throwable): String {
    var cur: Throwable? = e.cause
    var deepest: Throwable? = null
    var depth = 0
    while (cur != null && depth < 4) {
        if (cur is java.security.cert.CertificateException) {
            val msg = (cur.message ?: "").trim().replace(Regex("\\s+"), " ").take(80)
            return if (msg.isEmpty()) "" else "；$msg"
        }
        deepest = cur
        cur = cur.cause
        depth++
    }
    val last = deepest ?: run {
        var msg = (e.message ?: "").trim().replace(Regex("\\s+"), " ")
        val idx = msg.indexOf(": ")
        if (idx > 0) {
            val head = msg.substring(0, idx)
            if (head.contains('.') && !head.contains(' ')) msg = msg.substring(idx + 2)
        }
        val text = msg.take(80)
        return if (text.isEmpty()) "" else "；$text"
    }
    val name = last.javaClass.simpleName
    val msg = (last.message ?: "").trim().replace(Regex("\\s+"), " ").take(80)
    val text = (if (msg.isEmpty()) name else "$name：$msg").take(80)
    return "；$text"
}

actual fun maybeGunzip(bytes: ByteArray): ByteArray {
    if (bytes.size < 3 || bytes[0] != 0x1f.toByte() || bytes[1] != 0x8b.toByte()) return bytes
    return try {
        java.util.zip.GZIPInputStream(bytes.inputStream()).use { it.readBytes() }
    } catch (_: Exception) {
        bytes
    }
}
