package com.linas.zxys.adb

import com.ionspin.kotlin.bignum.integer.BigInteger
import com.ionspin.kotlin.bignum.integer.Sign
import com.linas.zxys.net.Bytes

/**
 * 4期：ADB 认证用的 RSA（纯 Kotlin，四端共用）。
 * - 模幂：Montgomery（32 位字、ULong 运算），2048 位签名在手机上几十毫秒。
 * - 生成钥匙：JVM（安卓/桌面）用 java.security；iOS 用这里的纯 Kotlin 版（Miller-Rabin + bignum 求逆）。
 * - 公钥按安卓 adb 的格式编码（RSAPublicKey 结构：len、n0inv、n[]、rr[]、exponent，全小端）。
 */
class RsaKey(val n: ByteArray, val e: Int, val d: ByteArray) {
    val bits: Int get() = Mont.bitLength(Mont.fromBytes(n))

    fun toJson(): String = """{"n":"${Bytes.hex(n)}","e":$e,"d":"${Bytes.hex(d)}"}"""

    companion object {
        fun fromJson(s: String): RsaKey? = try {
            val n = Regex("\"n\"\\s*:\\s*\"([0-9a-f]+)\"").find(s)!!.groupValues[1]
            val d = Regex("\"d\"\\s*:\\s*\"([0-9a-f]+)\"").find(s)!!.groupValues[1]
            val e = Regex("\"e\"\\s*:\\s*(\\d+)").find(s)!!.groupValues[1].toInt()
            RsaKey(Bytes.unhex(n), e, Bytes.unhex(d))
        } catch (_: Throwable) {
            null
        }
    }
}

/** 平台生成 RSA 钥匙（JVM：KeyPairGenerator；iOS：返回 null → 用 [AdbCrypto.generatePure]）。 */
expect fun platformRsaGenerate(bits: Int): RsaKey?

/** 平台安全随机数（JVM SecureRandom；iOS arc4random_buf）。 */
expect fun secureRandomBytes(n: Int): ByteArray

object AdbCrypto {
    /** SHA-1 的 DigestInfo 前缀（adb 把 20 字节 token 当摘要签）。 */
    private val SHA1_PREFIX = byteArrayOf(
        0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14
    )

    fun generate(bits: Int = 2048): RsaKey = platformRsaGenerate(bits) ?: generatePure(bits)

    /** PKCS#1 v1.5 填充：00 01 FF… 00 | DigestInfo | token。 */
    fun pad(token: ByteArray, k: Int): ByteArray {
        val t = SHA1_PREFIX + token
        require(k >= t.size + 11) { "钥匙太短" }
        val out = ByteArray(k) { 0xFF.toByte() }
        out[0] = 0; out[1] = 1
        out[k - t.size - 1] = 0
        t.copyInto(out, k - t.size)
        return out
    }

    fun sign(key: RsaKey, token: ByteArray): ByteArray {
        val k = (key.bits + 7) / 8
        val m = pad(token, k)
        return Mont.modPowBytes(m, key.d, key.n, k)
    }

    /** 校验（单测用）：s^e mod n == pad(token)。 */
    fun verify(n: ByteArray, e: Int, token: ByteArray, sig: ByteArray): Boolean {
        val k = (Mont.bitLength(Mont.fromBytes(n)) + 7) / 8
        val eb = Bytes.unhex(e.toString(16).let { if (it.length % 2 == 1) "0$it" else it })
        return Mont.modPowBytes(sig, eb, n, k).contentEquals(pad(token, k))
    }

    /** 安卓 adb 公钥：base64(RSAPublicKey 结构) + " 名字"，发送时再补 \0。 */
    fun androidPublicKey(key: RsaKey, name: String): String {
        val nLimbs = Mont.fromBytes(key.n)
        val words = (key.bits + 31) / 32
        val n = nLimbs.copyOf(words)
        val n0inv = (-Mont.inv32(n[0])).toInt()
        val rr = Mont.r2(n)
        val buf = ByteArray(4 + 4 + words * 4 * 2 + 4)
        var p = 0
        Bytes.putLe32(buf, p, words); p += 4
        Bytes.putLe32(buf, p, n0inv); p += 4
        for (i in 0 until words) { Bytes.putLe32(buf, p, n[i]); p += 4 }
        for (i in 0 until words) { Bytes.putLe32(buf, p, rr[i]); p += 4 }
        Bytes.putLe32(buf, p, key.e)
        return Bytes.b64(buf) + " " + name
    }

    // ---------------- 纯 Kotlin 生成（iOS） ----------------

    private val SMALL_PRIMES: IntArray by lazy {
        val lim = 20000
        val sieve = BooleanArray(lim + 1)
        val out = ArrayList<Int>()
        for (i in 2..lim) {
            if (!sieve[i]) { out += i; var j = i * i; while (j <= lim) { sieve[j] = true; j += i } }
        }
        out.toIntArray()
    }

    fun generatePure(bits: Int = 2048, e: Int = 65537): RsaKey {
        val half = bits / 2
        while (true) {
            val p = randomPrime(half, e)
            val q = randomPrime(half, e)
            if (p.contentEquals(q)) continue
            val bp = BigInteger.fromByteArray(p, Sign.POSITIVE)
            val bq = BigInteger.fromByteArray(q, Sign.POSITIVE)
            val n = bp * bq
            if (n.bitLength() != bits) continue
            val phi = (bp - BigInteger.ONE) * (bq - BigInteger.ONE)
            val be = BigInteger.fromInt(e)
            if (phi.gcd(be) != BigInteger.ONE) continue
            val d = be.modInverse(phi)
            return RsaKey(unsigned(n.toByteArray()), e, unsigned(d.toByteArray()))
        }
    }

    private fun unsigned(b: ByteArray): ByteArray {
        var i = 0
        while (i < b.size - 1 && b[i].toInt() == 0) i++
        return b.copyOfRange(i, b.size)
    }

    private fun randomPrime(bits: Int, e: Int): ByteArray {
        val bytes = bits / 8
        while (true) {
            val c = secureRandomBytes(bytes)
            c[0] = (c[0].toInt() or 0xC0).toByte()
            c[bytes - 1] = (c[bytes - 1].toInt() or 1).toByte()
            val limbs = Mont.fromBytes(c)
            var bad = false
            for (sp in SMALL_PRIMES) {
                if (Mont.modSmall(limbs, sp) == 0) { bad = true; break }
            }
            if (bad) continue
            if (Mont.modSmall(limbs, e) == 1) continue // p-1 与 e 不互素
            if (millerRabin(c, 6)) return c
        }
    }

    fun millerRabin(nBytes: ByteArray, rounds: Int): Boolean {
        val n = Mont.fromBytes(nBytes)
        val nm1 = Mont.subSmall(n, 1)
        var s = 0
        var d = nm1.copyOf()
        while (Mont.isEven(d)) { d = Mont.shr1(d); s++ }
        val k = nBytes.size
        val dBytes = Mont.toBytes(d, k)
        val nm1Bytes = Mont.toBytes(nm1, k)
        repeat(rounds) {
            val a = secureRandomBytes(k)
            a[0] = (a[0].toInt() and 0x3F).toByte()
            if (a.all { it.toInt() == 0 }) a[k - 1] = 2
            var x = Mont.modPowBytes(a, dBytes, nBytes, k)
            if (Mont.isOneBytes(x) || x.contentEquals(nm1Bytes)) return@repeat
            var witness = true
            for (r in 1 until s) {
                x = Mont.modPowBytes(x, byteArrayOf(2), nBytes, k)
                if (x.contentEquals(nm1Bytes)) { witness = false; break }
                if (Mont.isOneBytes(x)) return false
            }
            if (witness) return false
        }
        return true
    }
}

/** Montgomery 模幂（小端 32 位字存在 IntArray 里，模数必须是奇数）。 */
object Mont {
    private const val MASK = 0xFFFFFFFFL

    fun fromBytes(be: ByteArray, minWords: Int = 0): IntArray {
        val words = maxOf((be.size + 3) / 4, minWords, 1)
        val out = IntArray(words)
        for (i in be.indices) {
            val bytePos = be.size - 1 - i // 从低位数第几个字节
            out[bytePos / 4] = out[bytePos / 4] or ((be[i].toInt() and 0xFF) shl (8 * (bytePos % 4)))
        }
        return out
    }

    fun toBytes(a: IntArray, len: Int): ByteArray {
        val out = ByteArray(len)
        for (i in 0 until len) {
            val bytePos = len - 1 - i
            val w = bytePos / 4
            out[i] = if (w < a.size) (a[w] ushr (8 * (bytePos % 4))).toByte() else 0
        }
        return out
    }

    fun bitLength(a: IntArray): Int {
        for (i in a.indices.reversed()) if (a[i] != 0) return i * 32 + (32 - a[i].countLeadingZeroBits())
        return 0
    }

    fun isEven(a: IntArray) = (a[0] and 1) == 0
    fun isOneBytes(b: ByteArray): Boolean = b.last().toInt() == 1 && (0 until b.size - 1).all { b[it].toInt() == 0 }

    fun shr1(a: IntArray): IntArray {
        val out = IntArray(a.size)
        for (i in a.indices) {
            val hi = if (i + 1 < a.size) (a[i + 1] and 1) shl 31 else 0
            out[i] = (a[i] ushr 1) or hi
        }
        return out
    }

    fun subSmall(a: IntArray, v: Int): IntArray {
        val out = a.copyOf()
        var borrow = v.toLong()
        var i = 0
        while (borrow != 0L && i < out.size) {
            val x = (out[i].toLong() and MASK) - borrow
            out[i] = x.toInt()
            borrow = if (x < 0) 1 else 0
            i++
        }
        return out
    }

    fun modSmall(a: IntArray, m: Int): Int {
        var r = 0L
        for (i in a.indices.reversed()) r = ((r shl 32) or (a[i].toLong() and MASK)) % m
        return r.toInt()
    }

    /** x^-1 mod 2^32（x 奇数），牛顿迭代。 */
    fun inv32(x: Int): Int {
        var y = x
        repeat(5) { y *= 2 - x * y }
        return y
    }

    private fun geq(a: IntArray, b: IntArray, k: Int): Boolean {
        for (i in k - 1 downTo 0) {
            val x = a[i].toLong() and MASK
            val y = b[i].toLong() and MASK
            if (x != y) return x > y
        }
        return true
    }

    private fun subInPlace(a: IntArray, b: IntArray, k: Int) {
        var borrow = 0L
        for (i in 0 until k) {
            val x = (a[i].toLong() and MASK) - (b[i].toLong() and MASK) - borrow
            a[i] = x.toInt()
            borrow = if (x < 0) 1 else 0
        }
    }

    /** R^2 mod n，R = 2^(32k)：从 1 起左移 2·32k 次，每次超了就减 n。 */
    fun r2(n: IntArray): IntArray {
        val k = n.size
        val r = IntArray(k + 1)
        r[0] = 1
        val nn = n.copyOf(k + 1)
        repeat(64 * k) {
            var carry = 0
            for (i in 0..k) {
                val v = r[i]
                r[i] = (v shl 1) or carry
                carry = v ushr 31
            }
            if (geq(r, nn, k + 1)) subInPlace(r, nn, k + 1)
        }
        return r.copyOf(k)
    }

    /** Montgomery 乘：a·b·R^-1 mod n（CIOS）。 */
    fun mul(a: IntArray, b: IntArray, n: IntArray, nInv: Long): IntArray {
        val k = n.size
        val t = LongArray(k + 2)
        for (i in 0 until k) {
            var c = 0L
            val bi = b[i].toLong() and MASK
            for (j in 0 until k) {
                val s = t[j].toULong() + (a[j].toLong() and MASK).toULong() * bi.toULong() + c.toULong()
                t[j] = (s and 0xFFFFFFFFuL).toLong()
                c = (s shr 32).toLong()
            }
            var s = t[k].toULong() + c.toULong()
            t[k] = (s and 0xFFFFFFFFuL).toLong()
            t[k + 1] = (s shr 32).toLong()
            val m = ((t[0] * nInv) and MASK)
            s = t[0].toULong() + m.toULong() * (n[0].toLong() and MASK).toULong()
            c = (s shr 32).toLong()
            for (j in 1 until k) {
                s = t[j].toULong() + m.toULong() * (n[j].toLong() and MASK).toULong() + c.toULong()
                t[j - 1] = (s and 0xFFFFFFFFuL).toLong()
                c = (s shr 32).toLong()
            }
            s = t[k].toULong() + c.toULong()
            t[k - 1] = (s and 0xFFFFFFFFuL).toLong()
            t[k] = t[k + 1] + (s shr 32).toLong()
        }
        val out = IntArray(k + 1) { t[it].toInt() }
        val nn = n.copyOf(k + 1)
        if (geq(out, nn, k + 1)) subInPlace(out, nn, k + 1)
        return out.copyOf(k)
    }

    /** base^exp mod n（大端字节进出，输出 [outLen] 字节）。base 须小于 n。 */
    fun modPowBytes(base: ByteArray, exp: ByteArray, mod: ByteArray, outLen: Int): ByteArray {
        val n = fromBytes(mod)
        val k = n.size
        val nInv = (-inv32(n[0])).toLong() and MASK
        val rr = r2(n)
        var b = fromBytes(base, k).copyOf(k)
        if (geq(b, n, k)) b = reduceSlow(b, n)
        val bm = mul(b, rr, n, nInv)
        val one = IntArray(k).also { it[0] = 1 }
        var acc = mul(one, rr, n, nInv) // = R mod n
        val e = fromBytes(exp)
        val eb = bitLength(e)
        for (i in eb - 1 downTo 0) {
            acc = mul(acc, acc, n, nInv)
            if ((e[i / 32] ushr (i % 32)) and 1 == 1) acc = mul(acc, bm, n, nInv)
        }
        return toBytes(mul(acc, one, n, nInv), outLen)
    }

    private fun reduceSlow(b: IntArray, n: IntArray): IntArray {
        val x = b.copyOf()
        while (geq(x, n, n.size)) subInPlace(x, n, n.size)
        return x
    }
}
