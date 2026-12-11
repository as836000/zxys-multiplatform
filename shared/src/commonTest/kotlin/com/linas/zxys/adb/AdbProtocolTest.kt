package com.linas.zxys.adb

import com.linas.zxys.net.Bytes
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AdbProtocolTest {
    @Test
    fun messageEncodeDecode() {
        val m = AdbMessage(Adb.A_OPEN, 1, 0, Adb.cstr("shell:ls"))
        val b = m.encode()
        assertEquals(24 + 9, b.size)
        assertContentEquals("OPEN".encodeToByteArray(), b.copyOfRange(0, 4))
        assertEquals(Adb.A_OPEN xor -1, Bytes.readLe32(b, 20))
        assertEquals("shell:ls".sumOf { it.code }, Bytes.readLe32(b, 16))
        val back = AdbMessage.decode(b)
        assertEquals(Adb.A_OPEN, back.command)
        assertEquals(1, back.arg0)
        assertContentEquals(m.data, back.data)
        // magic 错
        b[20] = 0
        assertFailsWith<IllegalStateException> { AdbMessage.parseHeader(b) }
    }

    @Test
    fun constantsAreAscii() {
        for ((cmd, name) in listOf(Adb.A_CNXN to "CNXN", Adb.A_AUTH to "AUTH", Adb.A_WRTE to "WRTE", Adb.A_OKAY to "OKAY", Adb.A_CLSE to "CLSE", Adb.A_SYNC to "SYNC")) {
            assertEquals(name, Bytes.le32(cmd).decodeToString())
        }
    }

    @Test
    fun syncMessages() {
        val s = AdbSyncMsg.make("SEND", "/data/local/tmp/a.apk,33188".encodeToByteArray())
        assertEquals("SEND", s.copyOfRange(0, 4).decodeToString())
        assertEquals(27, Bytes.readLe32(s, 4))
        assertEquals(8, AdbSyncMsg.header("DONE", 123).size)
    }

    @Test
    fun textAndParsing() {
        assertEquals("input text 'hello%sworld'", AdbText.inputTextCommand("hello world"))
        assertEquals("input text 'it'\\''s'", AdbText.inputTextCommand("it's"))
        assertEquals("MagicBox_M17", AdbText.modelOf("device::ro.product.name=x;ro.product.model=MagicBox_M17;ro.product.device=y;"))
        assertEquals(listOf("a.b", "com.linas.tvplayer.next"), AdbText.parsePackages("package:com.linas.tvplayer.next\r\npackage:a.b\n\nfoo"))
        assertEquals(listOf("x.y"), AdbText.parsePackages("package:/data/app/base.apk=x.y"))
        assertEquals(AdbDevice("192.168.1.9", 5555), TvToolbox.parseAddress(" 192.168.1.9 "))
        assertEquals(AdbDevice("192.168.1.9", 5556), TvToolbox.parseAddress("192.168.1.9:5556"))
    }

    @Test
    fun montgomeryMatchesNaive() {
        // 小模数对拍：Long 直接算
        val mods = listOf(1000003L, 2147483647L, 4294967291L, 97L)
        for (m in mods) for (b in listOf(2L, 3L, 12345L % m, m - 1)) for (e in listOf(1L, 2L, 65537L, 1234567L)) {
            var r = 1L; var x = b % m; var k = e
            while (k > 0) { if (k and 1L == 1L) r = ((r.toULong() * x.toULong()) % m.toULong()).toLong(); x = ((x.toULong() * x.toULong()) % m.toULong()).toLong(); k = k shr 1 }
            val got = Mont.modPowBytes(be(b), be(e), be(m), 8)
            assertEquals(r, Bytes.hex(got).toLong(16), "b=$b e=$e m=$m")
        }
    }

    @Test
    fun pureRsaSignVerifyAndPubKey() {
        val k = AdbCrypto.generatePure(1024)
        assertEquals(1024, k.bits)
        val token = ByteArray(20) { (it * 7).toByte() }
        val sig = AdbCrypto.sign(k, token)
        assertEquals(128, sig.size)
        assertTrue(AdbCrypto.verify(k.n, k.e, token, sig))
        val bad = token.copyOf().also { it[0] = 99 }
        assertTrue(!AdbCrypto.verify(k.n, k.e, bad, sig))
        val pub = AdbCrypto.androidPublicKey(k, "zxys@test")
        val raw = Bytes.unb64(pub.substringBefore(' '))
        assertEquals(4 + 4 + 32 * 4 * 2 + 4, raw.size)
        assertEquals(32, Bytes.readLe32(raw, 0))
        assertEquals(65537, Bytes.readLe32(raw, raw.size - 4))
        assertTrue(pub.endsWith(" zxys@test"))
        // n0inv * n[0] ≡ -1 (mod 2^32)
        val n0 = Bytes.readLe32(raw, 8)
        assertEquals(-1, Bytes.readLe32(raw, 4) * n0)
        assertEquals(k.toJson(), RsaKey.fromJson(k.toJson())!!.toJson())
    }

    private fun be(v: Long): ByteArray = ByteArray(8) { (v ushr (56 - 8 * it)).toByte() }
}
