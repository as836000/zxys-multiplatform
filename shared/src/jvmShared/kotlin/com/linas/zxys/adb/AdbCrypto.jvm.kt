package com.linas.zxys.adb

import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey

private val rng by lazy { SecureRandom() }

/** 安卓 / 桌面：java.security 生成（快）。 */
actual fun platformRsaGenerate(bits: Int): RsaKey? = try {
    val g = KeyPairGenerator.getInstance("RSA")
    g.initialize(bits, rng)
    val kp = g.generateKeyPair()
    val pub = kp.public as RSAPublicKey
    val pri = kp.private as RSAPrivateKey
    fun mag(b: java.math.BigInteger): ByteArray = b.toByteArray().let { if (it.size > 1 && it[0].toInt() == 0) it.copyOfRange(1, it.size) else it }
    RsaKey(mag(pub.modulus), pub.publicExponent.toInt(), mag(pri.privateExponent))
} catch (_: Throwable) {
    null
}

actual fun secureRandomBytes(n: Int): ByteArray = ByteArray(n).also { rng.nextBytes(it) }
