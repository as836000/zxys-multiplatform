package com.linas.zxys.data

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** URL 百分号解码（+ 当空格；非法序列原样保留）。 */
fun urlDecode(s: String): String {
    if (!s.contains('%') && !s.contains('+')) return s
    val out = ArrayList<Byte>(s.length)
    var i = 0
    while (i < s.length) {
        val c = s[i]
        when {
            c == '+' -> { out.add(' '.code.toByte()); i++ }
            c == '%' && i + 2 < s.length && s.substring(i + 1, i + 3).toIntOrNull(16) != null -> {
                out.add(s.substring(i + 1, i + 3).toInt(16).toByte()); i += 3
            }
            else -> { for (b in c.toString().encodeToByteArray()) out.add(b); i++ }
        }
    }
    return out.toByteArray().decodeToString()
}

/**
 * 0.4.1：配置文本预处理（旧 WPF ConfigImporter.Unwrap 同款）：去 BOM；“xxx**Base64”或整段 Base64 包装的配置解包；
 * 前面混了别的字符（比如 HTML 包着）截到第一个 {。
 */
object ConfigText {
    // OK Decoder 同款标记：8 位字母数字 + **，后面跟 Base64 配置（常拼在 JPEG 尾巴里，前面是图片二进制）
    private val STAR_MARK = Regex("[A-Za-z0-9]{8}\\*\\*")

    fun unwrap(text: String): String {
        val t = text.trim().removePrefix("\uFEFF").trim()
        if (t.startsWith("{") || t.startsWith("[")) return t
        // 2423 开头 = AES-CBC 加密配置（OK Decoder.cbc 同款格式）
        if (t.startsWith("2423")) tryCbc(t)?.let { return it.trim() }
        // 图片藏配置 / xxx**Base64：标记可能埋在二进制中间，找第一个标记，尾巴只取 Base64 字符集
        STAR_MARK.find(t)?.let { m ->
            val tail = t.substring(m.range.last + 1).takeWhile { it.isLetterOrDigit() || it in "+/= \t\r\n-_" }
            tryBase64(tail)?.let { return unwrap(it.trim()) }
        }
        val star = t.lastIndexOf("**")
        if (star >= 0) tryBase64(t.substring(star + 2))?.let { return unwrap(it.trim()) }
        tryBase64(t)?.let { return unwrap(it.trim()) }
        val i = t.indexOf('{')
        if (i <= 0) return t
        // 0.4.5：只有截出来的确像配置才截（台单头里 catchup-source 的 {(b)yyyyMMdd…} 之类不是 JSON）
        val cut = t.substring(i)
        return if (parseJsonOrNull(cut) != null || Regex("\"(sites|lives|spider)\"\\s*:").containsMatchIn(cut)) cut else t
    }

    /** Base64（含 URL 安全字母表、缺填充）解出来像 JSON 或链接才算数，否则 null。 */
    @OptIn(ExperimentalEncodingApi::class)
    fun tryBase64(s0: String): String? {
        var s = s0.filterNot { it.isWhitespace() }
        if (s.length < 8) return null
        s = s.replace('-', '+').replace('_', '/')
        when (s.length % 4) { 2 -> s += "=="; 3 -> s += "="; 1 -> return null }
        return try {
            val text = Base64.decode(s).decodeToString().trim()
            if (text.startsWith("{") || text.startsWith("[") || text.startsWith("http") || text.startsWith("2423")) text else null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 拉回来的原始字节先认图片藏配置 / 加密配置：按单字节保 ASCII 地看一遍（图片二进制不弄坏尾巴的 Base64），
     * 认出配置才返回解包文本；普通 JSON/台单返回 null，调用方按 charset 正常解码（中文不走这条）。
     */
    fun unwrapBytes(bytes: ByteArray): String? {
        if (bytes.isEmpty()) return null
        val first = bytes.firstOrNull { it > 0x20 }?.toInt()?.and(0xFF) ?: return null
        if (first == '{'.code || first == '['.code) return null
        val ascii = buildString(bytes.size) { for (b in bytes) append((b.toInt() and 0xFF).toChar()) }
        val t = ascii.trim()
        if (!t.startsWith("2423") && !STAR_MARK.containsMatchIn(t)) return null
        val u = unwrap(t)
        return if (u.startsWith("{") || u.startsWith("[") || u.startsWith("http")) u else null
    }

    /** 2423 加密配置（OK Decoder.cbc 格式）：hex 外壳里藏 $#key#$ 与尾巴 iv，中间是 AES-CBC 密文 hex。 */
    fun tryCbc(data0: String): String? = try {
        val data = data0.filterNot { it.isWhitespace() }
        // 密文字节不是合法 UTF-8，按单字节映射看外壳（$#key#$ 和尾巴 iv 都是 ASCII）
        val head = buildString { for (b in hexToBytes(data)) append((b.toInt() and 0xFF).toChar()) }.lowercase()
        val k0 = head.indexOf("$#"); val k1 = head.indexOf("#$")
        if (k0 < 0 || k1 <= k0) null else {
            fun padEnd(s: String) = if (s.length >= 16) s.substring(0, 16) else s + "0000000000000000".substring(s.length)
            val key = padEnd(head.substring(k0 + 2, k1))
            val iv = padEnd(head.substring(head.length - 13))
            val c0 = data.indexOf("2324") + 4
            val cipher = hexToBytes(data.substring(c0, data.length - 26))
            val plain = AesCbc.decrypt(cipher, key.encodeToByteArray(), iv.encodeToByteArray())
            plain?.decodeToString()?.trim()?.takeIf { it.startsWith("{") || it.startsWith("[") }
        }
    } catch (_: Exception) {
        null
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = if (hex.length % 2 == 0) hex else hex.dropLast(1)
        return ByteArray(clean.length / 2) { i ->
            ((clean[i * 2].digitToInt(16) shl 4) or clean[i * 2 + 1].digitToInt(16)).toByte()
        }
    }
}

/** AES-CBC 解密（纯 Kotlin，四端同一份；只解密配置，PKCS7 去填充）。 */
internal object AesCbc {
    private val sbox = IntArray(256)
    private val invSbox = IntArray(256)
    init {
        for (i in 0..255) {
            val inv = if (i == 0) 0 else gfPow(i, 254)
            var s = inv
            var x = inv
            repeat(4) { x = ((x shl 1) or (x ushr 7)) and 0xFF; s = s xor x }
            s = (s xor 0x63) and 0xFF
            sbox[i] = s; invSbox[s] = i
        }
    }
    private fun gfMul(a0: Int, b0: Int): Int {
        var a = a0; var b = b0; var r = 0
        while (b != 0) { if (b and 1 != 0) r = r xor a; a = if (a and 0x80 != 0) ((a shl 1) xor 0x1B) and 0xFF else (a shl 1) and 0xFF; b = b ushr 1 }
        return r
    }
    private fun gfPow(a: Int, e0: Int): Int { var r = 1; var base = a; var e = e0; while (e != 0) { if (e and 1 != 0) r = gfMul(r, base); base = gfMul(base, base); e = e ushr 1 }; return r }

    fun decrypt(cipher: ByteArray, key: ByteArray, iv: ByteArray): ByteArray? {
        if (cipher.isEmpty() || cipher.size % 16 != 0 || key.size !in intArrayOf(16, 24, 32) || iv.size != 16) return null
        val nk = key.size / 4; val nr = nk + 6
        val w = IntArray(4 * (nr + 1))
        for (i in 0 until nk) w[i] = (key[i * 4].toInt() and 0xFF shl 24) or (key[i * 4 + 1].toInt() and 0xFF shl 16) or (key[i * 4 + 2].toInt() and 0xFF shl 8) or (key[i * 4 + 3].toInt() and 0xFF)
        var rcon = 1
        for (i in nk until w.size) {
            var t = w[i - 1]
            if (i % nk == 0) {
                t = ((sbox[(t ushr 16) and 0xFF] shl 24) or (sbox[(t ushr 8) and 0xFF] shl 16) or (sbox[t and 0xFF] shl 8) or sbox[(t ushr 24) and 0xFF]) xor (rcon shl 24)
                rcon = gfMul(rcon, 2)
            } else if (nk > 6 && i % nk == 4) {
                t = (sbox[(t ushr 24) and 0xFF] shl 24) or (sbox[(t ushr 16) and 0xFF] shl 16) or (sbox[(t ushr 8) and 0xFF] shl 8) or sbox[t and 0xFF]
            }
            w[i] = w[i - nk] xor t
        }
        val out = ByteArray(cipher.size)
        var prev = iv.copyOf()
        for (off in cipher.indices step 16) {
            val block = ByteArray(16) { cipher[off + it] }
            val dec = decryptBlock(block, w, nr)
            for (i in 0..15) out[off + i] = (dec[i].toInt() xor prev[i].toInt()).toByte()
            prev = block
        }
        val pad = out[out.size - 1].toInt() and 0xFF
        if (pad !in 1..16 || pad > out.size) return null
        for (i in out.size - pad until out.size) if ((out[i].toInt() and 0xFF) != pad) return null
        return out.copyOf(out.size - pad)
    }

    private fun decryptBlock(block: ByteArray, w: IntArray, nr: Int): ByteArray {
        val s = IntArray(16) { block[it].toInt() and 0xFF } // 列优先：s[col*4+row]
        fun addRoundKey(round: Int) {
            for (c in 0..3) { val word = w[round * 4 + c]; for (r in 0..3) s[c * 4 + r] = s[c * 4 + r] xor ((word ushr (24 - r * 8)) and 0xFF) }
        }
        addRoundKey(nr)
        for (round in nr - 1 downTo 1) {
            // InvShiftRows：行 r 右移 r
            val t = s.copyOf()
            for (r in 0..3) for (c in 0..3) s[c * 4 + r] = t[((c - r + 4) % 4) * 4 + r]
            for (i in 0..15) s[i] = invSbox[s[i]]
            addRoundKey(round)
            // InvMixColumns
            for (c in 0..3) {
                val a0 = s[c * 4]; val a1 = s[c * 4 + 1]; val a2 = s[c * 4 + 2]; val a3 = s[c * 4 + 3]
                s[c * 4] = gfMul(a0, 14) xor gfMul(a1, 11) xor gfMul(a2, 13) xor gfMul(a3, 9)
                s[c * 4 + 1] = gfMul(a0, 9) xor gfMul(a1, 14) xor gfMul(a2, 11) xor gfMul(a3, 13)
                s[c * 4 + 2] = gfMul(a0, 13) xor gfMul(a1, 9) xor gfMul(a2, 14) xor gfMul(a3, 11)
                s[c * 4 + 3] = gfMul(a0, 11) xor gfMul(a1, 13) xor gfMul(a2, 9) xor gfMul(a3, 14)
            }
        }
        val t = s.copyOf()
        for (r in 0..3) for (c in 0..3) s[c * 4 + r] = t[((c - r + 4) % 4) * 4 + r]
        for (i in 0..15) s[i] = invSbox[s[i]]
        addRoundKey(0)
        return ByteArray(16) { s[it].toByte() }
    }
}
