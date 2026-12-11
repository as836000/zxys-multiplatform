package com.linas.zxys.adb

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.posix.arc4random_buf

/** iOS：用纯 Kotlin 生成（AdbCrypto.generatePure）。 */
actual fun platformRsaGenerate(bits: Int): RsaKey? = null

@OptIn(ExperimentalForeignApi::class)
actual fun secureRandomBytes(n: Int): ByteArray {
    val out = ByteArray(n)
    if (n > 0) out.usePinned { arc4random_buf(it.addressOf(0), n.toULong()) }
    return out
}
