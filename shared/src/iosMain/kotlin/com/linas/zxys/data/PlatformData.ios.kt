package com.linas.zxys.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import platform.Foundation.NSHomeDirectory

actual fun platformFileSystem(): FileSystem = FileSystem.SYSTEM
actual val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
actual fun platformFilesDir(): Path = (NSHomeDirectory() + "/Library/Application Support/zxys").toPath()
actual fun platformCacheDir(): Path = (NSHomeDirectory() + "/Library/Caches/zxys").toPath()

/** iOS 2a 降级：只认 UTF-8 / ISO-8859-1；GBK 订阅退回宽松 UTF-8（第三期用 NSString 编码转换补上）。 */
actual fun decodeWithCharset(bytes: ByteArray, charset: String): String? = when (charset.uppercase()) {
    "UTF-8", "UTF8" -> bytes.decodeToString()
    "ISO-8859-1", "LATIN1" -> CharArray(bytes.size) { (bytes[it].toInt() and 0xFF).toChar() }.concatToString()
    else -> null
}

/** iOS 2a 降级：汉字取不到拼音首字母（字母/数字照常）。 */
actual fun gbkBytesOf(ch: Char): ByteArray? = null

actual fun describePlatformNetworkError(e: Throwable): String? = null
actual fun createPlatformHttpClient(): HttpClient = HttpClient(Darwin)
actual fun hasArmAbi(): Boolean = false
