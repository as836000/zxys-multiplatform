package com.linas.zxys.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSString
import platform.Foundation.create

actual fun platformFileSystem(): FileSystem = FileSystem.SYSTEM
actual val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
actual fun platformFilesDir(): Path = (NSHomeDirectory() + "/Library/Application Support/zxys").toPath()
actual fun platformCacheDir(): Path = (NSHomeDirectory() + "/Library/Caches/zxys").toPath()

/**
 * 0.4.1：GBK / GB2312 / GB18030 / Big5 走 NSString 编码转换（旧 iOS LivePlaylistFetcher.decode：UTF-8 解不出按 GB18030）。
 * CFStringEncoding 直接写数值：GB_18030_2000 = 0x0632，Big5 = 0x0A03。
 */
@OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)
actual fun decodeWithCharset(bytes: ByteArray, charset: String): String? {
    val cs = charset.uppercase().replace("_", "-")
    when (cs) {
        "UTF-8", "UTF8" -> return bytes.decodeToString()
        "ISO-8859-1", "LATIN1" -> return CharArray(bytes.size) { (bytes[it].toInt() and 0xFF).toChar() }.concatToString()
    }
    val cf: UInt = when (cs) {
        "GBK", "GB2312", "GB18030", "CP936", "X-GBK", "EUC-CN" -> 0x0632u
        "BIG5", "BIG-5" -> 0x0A03u
        else -> return null
    }
    if (bytes.isEmpty()) return ""
    return try {
        val enc = platform.CoreFoundation.CFStringConvertEncodingToNSStringEncoding(cf)
        // NSString(bytes:length:encoding:)（create 是 Foundation 分类方法的 Kotlin 写法，import platform.Foundation.create）
        val ns: NSString = bytes.usePinned { pinned: kotlinx.cinterop.Pinned<ByteArray> ->
            NSString.create(bytes = pinned.addressOf(0), length = bytes.size.toULong(), encoding = enc)
        } ?: return null
        ns.toString()
    } catch (_: Throwable) {
        null
    }
}

/** iOS 2a 降级：汉字取不到拼音首字母（字母/数字照常）。 */
actual fun gbkBytesOf(ch: Char): ByteArray? = null

actual fun describePlatformNetworkError(e: Throwable): String? = null
actual fun createPlatformHttpClient(): HttpClient = HttpClient(Darwin)
actual fun hasArmAbi(): Boolean = false

actual fun defaultFlavor(): Flavor = Flavor.Apple
actual fun platformIsIos(): Boolean = true

actual fun maybeGunzip(bytes: ByteArray): ByteArray = bytes
