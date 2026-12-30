package com.linas.zxys.music

import com.ionspin.kotlin.bignum.integer.BigInteger
import com.ionspin.kotlin.bignum.integer.Sign
import okio.ByteString.Companion.toByteString
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.random.Random

/**
 * 洛雪 / MusicFree 宿主的编码与加解密（旧 Windows LX.cs LXCrypto、MF.cs 同款行为；旧 iOS 用 CommonCrypto）。
 * 纯 Kotlin，四端一份：摘要 md5/sha1 走 okio，sha224/256/384/512 自写；AES（CBC/ECB，PKCS7）自写；RSA 用 bignum。
 */
@OptIn(ExperimentalEncodingApi::class)
object MusicCrypto {
    private val secure = Random.Default

    fun randomBytes(n: Int): ByteArray = ByteArray(n.coerceIn(0, 1 shl 20)).also { secure.nextBytes(it) }

    // ---------------- 编码 ----------------

    fun hex(b: ByteArray): String {
        val d = "0123456789abcdef"
        val sb = StringBuilder(b.size * 2)
        for (x in b) { val v = x.toInt() and 0xFF; sb.append(d[v shr 4]); sb.append(d[v and 0xF]) }
        return sb.toString()
    }

    fun fromHex(h0: String?): ByteArray {
        var h = (h0 ?: "").filter { it.isLetterOrDigit() }
        if (h.length % 2 == 1) h = "0$h"
        return ByteArray(h.length / 2) { i -> h.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    /** 宽松 base64：去掉非法字符、url-safe 转回、补 =。坏的返回空。 */
    fun fromB64(s0: String?): ByteArray {
        var s = (s0 ?: "").trim().replace('-', '+').replace('_', '/').filter { it.isLetterOrDigit() || it == '+' || it == '/' || it == '=' }
        s = s.trimEnd('=')
        val pad = (4 - s.length % 4) % 4
        if (pad == 3) return ByteArray(0)
        s += "=".repeat(pad)
        return try { Base64.decode(s) } catch (_: Throwable) { ByteArray(0) }
    }

    fun toB64(b: ByteArray): String = Base64.encode(b)

    fun latin1(b: ByteArray): String = buildString(b.size) { for (x in b) append((x.toInt() and 0xFF).toChar()) }

    /** MF __mf_conv：utf8 / hex / base64 / latin1 互转。 */
    fun conv(v: String, from: String, to: String): String {
        val bytes = when (from) {
            "hex" -> fromHex(v)
            "base64" -> fromB64(v)
            "latin1", "binary" -> ByteArray(v.length) { i -> minOf(255, v[i].code).toByte() }
            else -> v.encodeToByteArray()
        }
        return when (to) {
            "hex" -> hex(bytes)
            "base64" -> toB64(bytes)
            "latin1", "binary" -> latin1(bytes)
            else -> bytes.decodeToString()
        }
    }

    // ---------------- 摘要 ----------------

    fun digest(algo: String, b: ByteArray): ByteArray = when (algo.lowercase()) {
        "md5" -> b.toByteString().md5().toByteArray()
        "sha1" -> b.toByteString().sha1().toByteArray()
        "sha224" -> Sha2.sha256(b, true)
        "sha256" -> Sha2.sha256(b, false)
        "sha384" -> Sha2.sha512(b, true)
        "sha512" -> Sha2.sha512(b, false)
        else -> throw IllegalArgumentException("不支持的摘要算法 $algo")
    }

    private fun blockSize(algo: String) = if (algo.lowercase() in setOf("sha384", "sha512")) 128 else 64

    fun hmac(algo: String, data: ByteArray, key0: ByteArray): ByteArray {
        val block = blockSize(algo)
        var key = key0
        if (key.size > block) key = digest(algo, key)
        val k = key.copyOf(block)
        val ipad = ByteArray(block) { (k[it].toInt() xor 0x36).toByte() }
        val opad = ByteArray(block) { (k[it].toInt() xor 0x5c).toByte() }
        return digest(algo, opad + digest(algo, ipad + data))
    }

    // ---------------- AES ----------------

    fun aesCbc(encrypt: Boolean, data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        require(key.size == 16 || key.size == 24 || key.size == 32) { "AES 密钥长度必须是 16/24/32 字节（当前 ${key.size}）" }
        require(iv.size == 16) { "AES IV 必须是 16 字节（当前 ${iv.size}）" }
        val aes = Aes(key)
        return if (encrypt) {
            val p = pkcs7Pad(data)
            val out = ByteArray(p.size)
            var prev = iv.copyOf()
            for (o in p.indices step 16) {
                val blk = ByteArray(16) { (p[o + it].toInt() xor prev[it].toInt()).toByte() }
                val c = aes.encryptBlock(blk)
                c.copyInto(out, o); prev = c
            }
            out
        } else {
            require(data.size % 16 == 0 && data.isNotEmpty()) { "密文长度不对" }
            val out = ByteArray(data.size)
            var prev = iv.copyOf()
            for (o in data.indices step 16) {
                val blk = data.copyOfRange(o, o + 16)
                val d = aes.decryptBlock(blk)
                for (i in 0 until 16) out[o + i] = (d[i].toInt() xor prev[i].toInt()).toByte()
                prev = blk
            }
            pkcs7Unpad(out)
        }
    }

    fun aesEcbEncrypt(data: ByteArray, key: ByteArray): ByteArray {
        require(key.size == 16 || key.size == 24 || key.size == 32) { "AES 密钥长度必须是 16/24/32 字节" }
        val aes = Aes(key)
        val p = pkcs7Pad(data)
        val out = ByteArray(p.size)
        for (o in p.indices step 16) aes.encryptBlock(p.copyOfRange(o, o + 16)).copyInto(out, o)
        return out
    }

    private fun pkcs7Pad(d: ByteArray): ByteArray {
        val n = 16 - d.size % 16
        return d + ByteArray(n) { n.toByte() }
    }

    private fun pkcs7Unpad(d: ByteArray): ByteArray {
        val n = d.last().toInt() and 0xFF
        require(n in 1..16 && n <= d.size && (d.size - n until d.size).all { (d[it].toInt() and 0xFF) == n }) { "填充不对（密钥或模式不匹配）" }
        return d.copyOf(d.size - n)
    }

    /** OpenSSL EVP_BytesToKey（MD5，无迭代），与 crypto-js 口令模式一致。 */
    fun evp(pass: ByteArray, salt: ByteArray, keyLen: Int = 32, ivLen: Int = 16): Pair<ByteArray, ByteArray> {
        var out = ByteArray(0)
        var block = ByteArray(0)
        while (out.size < keyLen + ivLen) {
            block = digest("md5", block + pass + salt)
            out += block
        }
        return out.copyOf(keyLen) to out.copyOfRange(keyLen, keyLen + ivLen)
    }

    /** MF __mf_aes_enc：返回 JSON 文本 {ok, ct, iv, salt}。 */
    fun mfAesEnc(plainHex: String, key: String, keyIsHex: Boolean, ivHex: String): String = try {
        val plain = fromHex(plainHex)
        if (keyIsHex) {
            val iv = if (ivHex.isEmpty()) randomBytes(16) else fromHex(ivHex)
            val ct = aesCbc(true, plain, fromHex(key), iv)
            """{"ok":true,"ct":"${hex(ct)}","iv":"${hex(iv)}","salt":""}"""
        } else {
            val salt = randomBytes(8)
            val (k, iv) = evp(key.encodeToByteArray(), salt)
            val ct = aesCbc(true, plain, k, iv)
            """{"ok":true,"ct":"${hex(ct)}","iv":"${hex(iv)}","salt":"${hex(salt)}"}"""
        }
    } catch (e: Throwable) {
        """{"ok":false,"error":${kotlinx.serialization.json.JsonPrimitive(e.message ?: "加密失败")}}"""
    }

    /** MF __mf_aes_dec：返回 JSON 文本 {ok, hex}。 */
    fun mfAesDec(ctHex: String, key: String, keyIsHex: Boolean, ivHex: String, saltHex: String): String = try {
        val ct = fromHex(ctHex)
        val (k, iv) = when {
            saltHex.isNotEmpty() -> evp(key.encodeToByteArray(), fromHex(saltHex))
            keyIsHex -> fromHex(key) to (if (ivHex.isEmpty()) ByteArray(16) else fromHex(ivHex))
            else -> evp(key.encodeToByteArray(), ByteArray(8)).let { d -> d.first to (if (ivHex.isEmpty()) d.second else fromHex(ivHex)) }
        }
        """{"ok":true,"hex":"${hex(aesCbc(false, ct, k, iv))}"}"""
    } catch (_: Throwable) {
        """{"ok":false,"error":"密钥或模式不匹配"}"""
    }

    /** 洛雪 utils.crypto.aesEncrypt：ECB（mode 为 AES 或含 ECB）或 CBC，都带 PKCS7（同旧 iOS CCCrypt / Windows）。 */
    fun lxAesEncrypt(dataB64: String, keyB64: String, ivB64: String, mode: String): String {
        val data = fromB64(dataB64)
        val key = fromB64(keyB64)
        val ecb = mode == "AES" || mode.uppercase().contains("ECB")
        if (ecb) return toB64(aesEcbEncrypt(data, key))
        val iv = ByteArray(16)
        if (ivB64.isNotEmpty()) { val raw = fromB64(ivB64); raw.copyInto(iv, 0, 0, minOf(16, raw.size)) }
        return toB64(aesCbc(true, data, key, iv))
    }

    // ---------------- RSA ----------------

    /** 洛雪 utils.crypto.rsaEncrypt：OAEP-SHA1 或 NoPadding（裸 RSA，左补零到模长）。失败返回空串。 */
    fun lxRsaEncrypt(dataB64: String, keyB64: String, padding: String): String = try {
        val data = fromB64(dataB64)
        val (n, e) = Asn1.rsaPublicKey(fromB64(keyB64))
        val k = (n.bitLength() + 7) / 8
        val m = if (padding.contains("OAEP")) oaepSha1(data, k) else data
        val c = modPow(BigInteger.fromByteArray(m, Sign.POSITIVE), e, n)
        toB64(leftPad(c.toByteArray().dropWhile { it == 0.toByte() }.toByteArray(), k))
    } catch (_: Throwable) {
        ""
    }

    /** 平方-乘（e 通常是 65537）。 */
    fun modPow(b0: BigInteger, e: BigInteger, m: BigInteger): BigInteger {
        var result = BigInteger.ONE
        var base = b0.mod(m)
        var exp = e
        val two = BigInteger.TWO
        while (exp > BigInteger.ZERO) {
            if (exp.mod(two) == BigInteger.ONE) result = (result * base).mod(m)
            base = (base * base).mod(m)
            exp /= two
        }
        return result
    }

    private fun leftPad(b: ByteArray, k: Int): ByteArray = if (b.size >= k) b.copyOfRange(b.size - k, b.size) else ByteArray(k - b.size) + b

    private fun mgf1(seed: ByteArray, len: Int): ByteArray {
        var out = ByteArray(0)
        var c = 0
        while (out.size < len) {
            out += digest("sha1", seed + byteArrayOf((c ushr 24).toByte(), (c ushr 16).toByte(), (c ushr 8).toByte(), c.toByte()))
            c++
        }
        return out.copyOf(len)
    }

    fun oaepSha1(msg: ByteArray, k: Int): ByteArray {
        val hLen = 20
        require(msg.size <= k - 2 * hLen - 2) { "数据太长" }
        val lHash = digest("sha1", ByteArray(0))
        val db = lHash + ByteArray(k - msg.size - 2 * hLen - 2) + byteArrayOf(1) + msg
        val seed = randomBytes(hLen)
        val maskedDb = db.mapIndexed { i, b -> (b.toInt() xor mgf1(seed, db.size)[i].toInt()).toByte() }.toByteArray()
        val maskedSeed = seed.mapIndexed { i, b -> (b.toInt() xor mgf1(maskedDb, hLen)[i].toInt()).toByte() }.toByteArray()
        return byteArrayOf(0) + maskedSeed + maskedDb
    }
}

/** 最小 ASN.1 DER：从 SubjectPublicKeyInfo 或 PKCS#1 RSAPublicKey 取 (n, e)。 */
internal object Asn1 {
    private class R(val b: ByteArray, var p: Int = 0) {
        fun tag(): Int = b[p++].toInt() and 0xFF
        fun len(): Int {
            var l = b[p++].toInt() and 0xFF
            if (l and 0x80 != 0) { val n = l and 0x7F; l = 0; repeat(n) { l = (l shl 8) or (b[p++].toInt() and 0xFF) } }
            return l
        }
        fun bytes(n: Int): ByteArray = b.copyOfRange(p, p + n).also { p += n }
    }

    fun rsaPublicKey(der: ByteArray): Pair<BigInteger, BigInteger> {
        val r = R(der)
        require(r.tag() == 0x30); r.len()
        val save = r.p
        val t = r.tag()
        if (t == 0x30) {
            // SubjectPublicKeyInfo：SEQ { SEQ algo, BIT STRING { RSAPublicKey } }
            val l = r.len(); r.p += l
            require(r.tag() == 0x03); r.len(); r.p++ // 未用位数
            return pkcs1(R(der, r.p))
        }
        r.p = save
        return pkcs1(R(der, 0))
    }

    private fun pkcs1(r: R): Pair<BigInteger, BigInteger> {
        require(r.tag() == 0x30); r.len()
        require(r.tag() == 0x02); val n = r.bytes(r.len())
        require(r.tag() == 0x02); val e = r.bytes(r.len())
        return BigInteger.fromByteArray(n, Sign.POSITIVE) to BigInteger.fromByteArray(e, Sign.POSITIVE)
    }
}

/** SHA-224/256、SHA-384/512（FIPS 180-4）。 */
internal object Sha2 {
    private val K256 = intArrayOf(
        0x428a2f98u.toInt(), 0x71374491u.toInt(), 0xb5c0fbcfu.toInt(), 0xe9b5dba5u.toInt(), 0x3956c25bu.toInt(), 0x59f111f1u.toInt(), 0x923f82a4u.toInt(), 0xab1c5ed5u.toInt(), 0xd807aa98u.toInt(), 0x12835b01u.toInt(), 0x243185beu.toInt(), 0x550c7dc3u.toInt(), 0x72be5d74u.toInt(), 0x80deb1feu.toInt(), 0x9bdc06a7u.toInt(), 0xc19bf174u.toInt(), 0xe49b69c1u.toInt(), 0xefbe4786u.toInt(), 0x0fc19dc6u.toInt(), 0x240ca1ccu.toInt(), 0x2de92c6fu.toInt(), 0x4a7484aau.toInt(), 0x5cb0a9dcu.toInt(), 0x76f988dau.toInt(), 0x983e5152u.toInt(), 0xa831c66du.toInt(), 0xb00327c8u.toInt(), 0xbf597fc7u.toInt(), 0xc6e00bf3u.toInt(), 0xd5a79147u.toInt(), 0x06ca6351u.toInt(), 0x14292967u.toInt(), 0x27b70a85u.toInt(), 0x2e1b2138u.toInt(), 0x4d2c6dfcu.toInt(), 0x53380d13u.toInt(), 0x650a7354u.toInt(), 0x766a0abbu.toInt(), 0x81c2c92eu.toInt(), 0x92722c85u.toInt(), 0xa2bfe8a1u.toInt(), 0xa81a664bu.toInt(), 0xc24b8b70u.toInt(), 0xc76c51a3u.toInt(), 0xd192e819u.toInt(), 0xd6990624u.toInt(), 0xf40e3585u.toInt(), 0x106aa070u.toInt(), 0x19a4c116u.toInt(), 0x1e376c08u.toInt(), 0x2748774cu.toInt(), 0x34b0bcb5u.toInt(), 0x391c0cb3u.toInt(), 0x4ed8aa4au.toInt(), 0x5b9cca4fu.toInt(), 0x682e6ff3u.toInt(), 0x748f82eeu.toInt(), 0x78a5636fu.toInt(), 0x84c87814u.toInt(), 0x8cc70208u.toInt(), 0x90befffau.toInt(), 0xa4506cebu.toInt(), 0xbef9a3f7u.toInt(), 0xc67178f2u.toInt(),
    )

    fun sha256(msg: ByteArray, is224: Boolean): ByteArray {
        val h = if (is224) intArrayOf(0xc1059ed8u.toInt(), 0x367cd507u.toInt(), 0x3070dd17u.toInt(), 0xf70e5939u.toInt(), 0xffc00b31u.toInt(), 0x68581511u.toInt(), 0x64f98fa7u.toInt(), 0xbefa4fa4u.toInt())
        else intArrayOf(0x6a09e667u.toInt(), 0xbb67ae85u.toInt(), 0x3c6ef372u.toInt(), 0xa54ff53au.toInt(), 0x510e527fu.toInt(), 0x9b05688cu.toInt(), 0x1f83d9abu.toInt(), 0x5be0cd19u.toInt())
        val padLen = ((msg.size + 9 + 63) / 64) * 64
        val m = msg.copyOf(padLen)
        m[msg.size] = 0x80.toByte()
        val bits = msg.size.toLong() * 8
        for (i in 0 until 8) m[padLen - 1 - i] = (bits ushr (8 * i)).toByte()
        val w = IntArray(64)
        for (c in 0 until padLen step 64) {
            for (i in 0 until 16) w[i] = ((m[c + 4 * i].toInt() and 0xFF) shl 24) or ((m[c + 4 * i + 1].toInt() and 0xFF) shl 16) or
                ((m[c + 4 * i + 2].toInt() and 0xFF) shl 8) or (m[c + 4 * i + 3].toInt() and 0xFF)
            for (i in 16 until 64) {
                val s0 = w[i - 15].rotateRight(7) xor w[i - 15].rotateRight(18) xor (w[i - 15] ushr 3)
                val s1 = w[i - 2].rotateRight(17) xor w[i - 2].rotateRight(19) xor (w[i - 2] ushr 10)
                w[i] = w[i - 16] + s0 + w[i - 7] + s1
            }
            var a = h[0]; var b = h[1]; var cc = h[2]; var d = h[3]; var e = h[4]; var f = h[5]; var g = h[6]; var hh = h[7]
            for (i in 0 until 64) {
                val s1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
                val ch = (e and f) xor (e.inv() and g)
                val t1 = hh + s1 + ch + K256[i] + w[i]
                val s0 = a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)
                val maj = (a and b) xor (a and cc) xor (b and cc)
                val t2 = s0 + maj
                hh = g; g = f; f = e; e = d + t1; d = cc; cc = b; b = a; a = t1 + t2
            }
            h[0] += a; h[1] += b; h[2] += cc; h[3] += d; h[4] += e; h[5] += f; h[6] += g; h[7] += hh
        }
        val n = if (is224) 7 else 8
        return ByteArray(n * 4) { i -> (h[i / 4] ushr (24 - 8 * (i % 4))).toByte() }
    }

    private val K512 = longArrayOf(
        0x428a2f98d728ae22UL.toLong(), 0x7137449123ef65cdUL.toLong(), 0xb5c0fbcfec4d3b2fUL.toLong(), 0xe9b5dba58189dbbcUL.toLong(), 0x3956c25bf348b538UL.toLong(), 0x59f111f1b605d019UL.toLong(), 0x923f82a4af194f9bUL.toLong(), 0xab1c5ed5da6d8118UL.toLong(), 0xd807aa98a3030242UL.toLong(), 0x12835b0145706fbeUL.toLong(), 0x243185be4ee4b28cUL.toLong(), 0x550c7dc3d5ffb4e2UL.toLong(), 0x72be5d74f27b896fUL.toLong(), 0x80deb1fe3b1696b1UL.toLong(), 0x9bdc06a725c71235UL.toLong(), 0xc19bf174cf692694UL.toLong(), 0xe49b69c19ef14ad2UL.toLong(), 0xefbe4786384f25e3UL.toLong(), 0x0fc19dc68b8cd5b5UL.toLong(), 0x240ca1cc77ac9c65UL.toLong(), 0x2de92c6f592b0275UL.toLong(), 0x4a7484aa6ea6e483UL.toLong(), 0x5cb0a9dcbd41fbd4UL.toLong(), 0x76f988da831153b5UL.toLong(), 0x983e5152ee66dfabUL.toLong(), 0xa831c66d2db43210UL.toLong(), 0xb00327c898fb213fUL.toLong(), 0xbf597fc7beef0ee4UL.toLong(), 0xc6e00bf33da88fc2UL.toLong(), 0xd5a79147930aa725UL.toLong(), 0x06ca6351e003826fUL.toLong(), 0x142929670a0e6e70UL.toLong(), 0x27b70a8546d22ffcUL.toLong(), 0x2e1b21385c26c926UL.toLong(), 0x4d2c6dfc5ac42aedUL.toLong(), 0x53380d139d95b3dfUL.toLong(), 0x650a73548baf63deUL.toLong(), 0x766a0abb3c77b2a8UL.toLong(), 0x81c2c92e47edaee6UL.toLong(), 0x92722c851482353bUL.toLong(), 0xa2bfe8a14cf10364UL.toLong(), 0xa81a664bbc423001UL.toLong(), 0xc24b8b70d0f89791UL.toLong(), 0xc76c51a30654be30UL.toLong(), 0xd192e819d6ef5218UL.toLong(), 0xd69906245565a910UL.toLong(), 0xf40e35855771202aUL.toLong(), 0x106aa07032bbd1b8UL.toLong(), 0x19a4c116b8d2d0c8UL.toLong(), 0x1e376c085141ab53UL.toLong(), 0x2748774cdf8eeb99UL.toLong(), 0x34b0bcb5e19b48a8UL.toLong(), 0x391c0cb3c5c95a63UL.toLong(), 0x4ed8aa4ae3418acbUL.toLong(), 0x5b9cca4f7763e373UL.toLong(), 0x682e6ff3d6b2b8a3UL.toLong(), 0x748f82ee5defb2fcUL.toLong(), 0x78a5636f43172f60UL.toLong(), 0x84c87814a1f0ab72UL.toLong(), 0x8cc702081a6439ecUL.toLong(), 0x90befffa23631e28UL.toLong(), 0xa4506cebde82bde9UL.toLong(), 0xbef9a3f7b2c67915UL.toLong(), 0xc67178f2e372532bUL.toLong(), 0xca273eceea26619cUL.toLong(), 0xd186b8c721c0c207UL.toLong(), 0xeada7dd6cde0eb1eUL.toLong(), 0xf57d4f7fee6ed178UL.toLong(), 0x06f067aa72176fbaUL.toLong(), 0x0a637dc5a2c898a6UL.toLong(), 0x113f9804bef90daeUL.toLong(), 0x1b710b35131c471bUL.toLong(), 0x28db77f523047d84UL.toLong(), 0x32caab7b40c72493UL.toLong(), 0x3c9ebe0a15c9bebcUL.toLong(), 0x431d67c49c100d4cUL.toLong(), 0x4cc5d4becb3e42b6UL.toLong(), 0x597f299cfc657e2aUL.toLong(), 0x5fcb6fab3ad6faecUL.toLong(), 0x6c44198c4a475817UL.toLong(),
    )

    fun sha512(msg: ByteArray, is384: Boolean): ByteArray {
        val h = if (is384) longArrayOf(0xcbbb9d5dc1059ed8UL.toLong(), 0x629a292a367cd507UL.toLong(), 0x9159015a3070dd17UL.toLong(), 0x152fecd8f70e5939UL.toLong(), 0x67332667ffc00b31UL.toLong(), 0x8eb44a8768581511UL.toLong(), 0xdb0c2e0d64f98fa7UL.toLong(), 0x47b5481dbefa4fa4UL.toLong())
        else longArrayOf(0x6a09e667f3bcc908UL.toLong(), 0xbb67ae8584caa73bUL.toLong(), 0x3c6ef372fe94f82bUL.toLong(), 0xa54ff53a5f1d36f1UL.toLong(), 0x510e527fade682d1UL.toLong(), 0x9b05688c2b3e6c1fUL.toLong(), 0x1f83d9abfb41bd6bUL.toLong(), 0x5be0cd19137e2179UL.toLong())
        val padLen = ((msg.size + 17 + 127) / 128) * 128
        val m = msg.copyOf(padLen)
        m[msg.size] = 0x80.toByte()
        val bits = msg.size.toLong() * 8
        for (i in 0 until 8) m[padLen - 1 - i] = (bits ushr (8 * i)).toByte()
        val w = LongArray(80)
        for (c in 0 until padLen step 128) {
            for (i in 0 until 16) {
                var v = 0L
                for (j in 0 until 8) v = (v shl 8) or (m[c + 8 * i + j].toLong() and 0xFF)
                w[i] = v
            }
            for (i in 16 until 80) {
                val s0 = w[i - 15].rotateRight(1) xor w[i - 15].rotateRight(8) xor (w[i - 15] ushr 7)
                val s1 = w[i - 2].rotateRight(19) xor w[i - 2].rotateRight(61) xor (w[i - 2] ushr 6)
                w[i] = w[i - 16] + s0 + w[i - 7] + s1
            }
            var a = h[0]; var b = h[1]; var cc = h[2]; var d = h[3]; var e = h[4]; var f = h[5]; var g = h[6]; var hh = h[7]
            for (i in 0 until 80) {
                val s1 = e.rotateRight(14) xor e.rotateRight(18) xor e.rotateRight(41)
                val ch = (e and f) xor (e.inv() and g)
                val t1 = hh + s1 + ch + K512[i] + w[i]
                val s0 = a.rotateRight(28) xor a.rotateRight(34) xor a.rotateRight(39)
                val maj = (a and b) xor (a and cc) xor (b and cc)
                val t2 = s0 + maj
                hh = g; g = f; f = e; e = d + t1; d = cc; cc = b; b = a; a = t1 + t2
            }
            h[0] += a; h[1] += b; h[2] += cc; h[3] += d; h[4] += e; h[5] += f; h[6] += g; h[7] += hh
        }
        val n = if (is384) 6 else 8
        return ByteArray(n * 8) { i -> (h[i / 8] ushr (56 - 8 * (i % 8))).toByte() }
    }
}

/** AES 分组（FIPS-197），128/192/256 位密钥。 */
internal class Aes(key: ByteArray) {
    private val nr = key.size / 4 + 6
    private val w: IntArray

    init {
        val nk = key.size / 4
        w = IntArray(4 * (nr + 1))
        for (i in 0 until nk) w[i] = ((key[4 * i].toInt() and 0xFF) shl 24) or ((key[4 * i + 1].toInt() and 0xFF) shl 16) or
            ((key[4 * i + 2].toInt() and 0xFF) shl 8) or (key[4 * i + 3].toInt() and 0xFF)
        var rcon = 1
        for (i in nk until w.size) {
            var t = w[i - 1]
            if (i % nk == 0) {
                t = subWord(t.rotateLeft(8)) xor (rcon shl 24)
                rcon = xtime(rcon)
            } else if (nk > 6 && i % nk == 4) t = subWord(t)
            w[i] = w[i - nk] xor t
        }
    }

    private fun subWord(x: Int): Int =
        (SBOX[(x ushr 24) and 0xFF] shl 24) or (SBOX[(x ushr 16) and 0xFF] shl 16) or (SBOX[(x ushr 8) and 0xFF] shl 8) or SBOX[x and 0xFF]

    fun encryptBlock(inp: ByteArray): ByteArray {
        val s = IntArray(16) { inp[it].toInt() and 0xFF }
        addRound(s, 0)
        for (r in 1 until nr) {
            for (i in 0 until 16) s[i] = SBOX[s[i]]
            shiftRows(s); mixColumns(s); addRound(s, r)
        }
        for (i in 0 until 16) s[i] = SBOX[s[i]]
        shiftRows(s); addRound(s, nr)
        return ByteArray(16) { s[it].toByte() }
    }

    fun decryptBlock(inp: ByteArray): ByteArray {
        val s = IntArray(16) { inp[it].toInt() and 0xFF }
        addRound(s, nr)
        for (r in nr - 1 downTo 1) {
            invShiftRows(s)
            for (i in 0 until 16) s[i] = INV[s[i]]
            addRound(s, r); invMixColumns(s)
        }
        invShiftRows(s)
        for (i in 0 until 16) s[i] = INV[s[i]]
        addRound(s, 0)
        return ByteArray(16) { s[it].toByte() }
    }

    private fun addRound(s: IntArray, r: Int) {
        for (c in 0 until 4) {
            val k = w[r * 4 + c]
            s[4 * c] = s[4 * c] xor ((k ushr 24) and 0xFF)
            s[4 * c + 1] = s[4 * c + 1] xor ((k ushr 16) and 0xFF)
            s[4 * c + 2] = s[4 * c + 2] xor ((k ushr 8) and 0xFF)
            s[4 * c + 3] = s[4 * c + 3] xor (k and 0xFF)
        }
    }

    private fun shiftRows(s: IntArray) {
        val t = s.copyOf()
        for (c in 0 until 4) for (r in 0 until 4) s[4 * c + r] = t[4 * ((c + r) % 4) + r]
    }

    private fun invShiftRows(s: IntArray) {
        val t = s.copyOf()
        for (c in 0 until 4) for (r in 0 until 4) s[4 * ((c + r) % 4) + r] = t[4 * c + r]
    }

    private fun mixColumns(s: IntArray) {
        for (c in 0 until 4) {
            val a0 = s[4 * c]; val a1 = s[4 * c + 1]; val a2 = s[4 * c + 2]; val a3 = s[4 * c + 3]
            s[4 * c] = mul(a0, 2) xor mul(a1, 3) xor a2 xor a3
            s[4 * c + 1] = a0 xor mul(a1, 2) xor mul(a2, 3) xor a3
            s[4 * c + 2] = a0 xor a1 xor mul(a2, 2) xor mul(a3, 3)
            s[4 * c + 3] = mul(a0, 3) xor a1 xor a2 xor mul(a3, 2)
        }
    }

    private fun invMixColumns(s: IntArray) {
        for (c in 0 until 4) {
            val a0 = s[4 * c]; val a1 = s[4 * c + 1]; val a2 = s[4 * c + 2]; val a3 = s[4 * c + 3]
            s[4 * c] = mul(a0, 14) xor mul(a1, 11) xor mul(a2, 13) xor mul(a3, 9)
            s[4 * c + 1] = mul(a0, 9) xor mul(a1, 14) xor mul(a2, 11) xor mul(a3, 13)
            s[4 * c + 2] = mul(a0, 13) xor mul(a1, 9) xor mul(a2, 14) xor mul(a3, 11)
            s[4 * c + 3] = mul(a0, 11) xor mul(a1, 13) xor mul(a2, 9) xor mul(a3, 14)
        }
    }

    companion object {
        private fun xtime(x: Int): Int = ((x shl 1) xor (if (x and 0x80 != 0) 0x1B else 0)) and 0xFF

        private fun mul(a0: Int, b0: Int): Int {
            var a = a0; var b = b0; var p = 0
            while (b > 0) { if (b and 1 != 0) p = p xor a; a = xtime(a); b = b shr 1 }
            return p
        }

        val SBOX: IntArray = IntArray(256).also { sb ->
            // 由 GF(2^8) 求逆 + 仿射变换生成
            var p = 1; var q = 1
            do {
                p = p xor ((p shl 1) and 0xFF) xor (if (p and 0x80 != 0) 0x1B else 0)
                q = q xor (q shl 1); q = q xor (q shl 2); q = q xor (q shl 4); q = q and 0xFF
                if (q and 0x80 != 0) q = q xor 0x09
                val x = q xor (q.rotl8(1)) xor (q.rotl8(2)) xor (q.rotl8(3)) xor (q.rotl8(4))
                sb[p] = (x xor 0x63) and 0xFF
            } while (p != 1)
            sb[0] = 0x63
        }

        val INV: IntArray = IntArray(256).also { inv -> for (i in 0 until 256) inv[SBOX[i]] = i }

        private fun Int.rotl8(n: Int): Int = ((this shl n) or (this ushr (8 - n))) and 0xFF
    }
}
