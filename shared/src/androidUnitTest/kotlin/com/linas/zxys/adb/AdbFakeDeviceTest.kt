package com.linas.zxys.adb

import com.linas.zxys.net.Bytes
import kotlinx.coroutines.runBlocking
import java.io.DataInputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.ServerSocket
import java.security.KeyFactory
import java.security.spec.RSAPublicKeySpec
import javax.crypto.Cipher
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 4期：假 adbd（JVM ServerSocket）对拍 commonMain 的 ADB 客户端：
 * AUTH（签名被拒 → 发公钥 → 再签名，用 java Cipher 验签）→ CNXN → shell → sync 推文件。
 */
class AdbFakeDeviceTest {
    private class Dev(val sock: java.net.Socket) {
        val inp = DataInputStream(sock.getInputStream())
        val out: OutputStream = sock.getOutputStream()
        fun read(): AdbMessage {
            val h = ByteArray(24); inp.readFully(h)
            val p = AdbMessage.parseHeader(h)
            val d = ByteArray(p[3]); inp.readFully(d)
            if (AdbMessage.checksum(d) != Bytes.readLe32(h, 16)) error("checksum")
            return AdbMessage(p[0], p[1], p[2], d)
        }
        fun send(m: AdbMessage) { out.write(m.encode()); out.flush() }
    }

    @Test
    fun handshakeShellAndPush() = runBlocking {
        val key = platformRsaGenerate(2048)!!
        val ss = ServerSocket(0)
        val pushed = java.io.ByteArrayOutputStream()
        var pushedPath = ""
        var verified = false
        var pubName = ""
        val t = thread(isDaemon = true) {
            ss.accept().use { s ->
                val d = Dev(s)
                val cnxn = d.read()
                check(cnxn.command == Adb.A_CNXN)
                fun token() = ByteArray(20).also { Random.nextBytes(it) }
                d.send(AdbMessage(Adb.A_AUTH, Adb.AUTH_TOKEN, 0, token()))
                check(d.read().arg0 == Adb.AUTH_SIGNATURE) // 不认识的钥匙：再要
                d.send(AdbMessage(Adb.A_AUTH, Adb.AUTH_TOKEN, 0, token()))
                val pub = d.read()
                check(pub.arg0 == Adb.AUTH_RSAPUBLICKEY)
                val text = pub.data.decodeToString().trimEnd('\u0000')
                pubName = text.substringAfter(' ')
                val raw = Bytes.unb64(text.substringBefore(' '))
                val words = Bytes.readLe32(raw, 0)
                val nLe = raw.copyOfRange(8, 8 + words * 4)
                val n = BigInteger(1, nLe.reversedArray())
                val e = Bytes.readLe32(raw, raw.size - 4)
                // 「电视上点了允许」后再验一次私钥
                val tk = token()
                d.send(AdbMessage(Adb.A_AUTH, Adb.AUTH_TOKEN, 0, tk))
                val sig = d.read()
                check(sig.arg0 == Adb.AUTH_SIGNATURE)
                val pk = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(n, BigInteger.valueOf(e.toLong())))
                val c = Cipher.getInstance("RSA/ECB/NoPadding").apply { init(Cipher.DECRYPT_MODE, pk) }
                val dec = c.doFinal(sig.data)
                verified = dec.copyOfRange(dec.size - 20, dec.size).contentEquals(tk) && dec[1].toInt() == 1
                d.send(AdbMessage(Adb.A_CNXN, Adb.VERSION, 4096, Adb.cstr("device::ro.product.name=fake;ro.product.model=FakeBox;")))

                // shell
                val open1 = d.read(); check(open1.command == Adb.A_OPEN)
                check(open1.data.decodeToString().startsWith("shell:echo hi"))
                d.send(AdbMessage(Adb.A_OKAY, 100, open1.arg0))
                d.send(AdbMessage(Adb.A_WRTE, 100, open1.arg0, "hi\n".encodeToByteArray()))
                check(d.read().command == Adb.A_OKAY)
                d.send(AdbMessage(Adb.A_CLSE, 100, open1.arg0))

                // sync push
                var m = d.read()
                while (m.command != Adb.A_OPEN) m = d.read() // 跳过 shell 流的 CLSE
                check(m.data.decodeToString().startsWith("sync:"))
                val local = m.arg0
                d.send(AdbMessage(Adb.A_OKAY, 200, local))
                val buf = java.io.ByteArrayOutputStream()
                var done = false
                while (!done) {
                    val w = d.read()
                    if (w.command != Adb.A_WRTE) continue
                    buf.write(w.data)
                    d.send(AdbMessage(Adb.A_OKAY, 200, local))
                    // 解析已收到的 sync 报文
                    val b = buf.toByteArray()
                    var p = 0
                    while (p + 8 <= b.size) {
                        val id = b.copyOfRange(p, p + 4).decodeToString()
                        val len = Bytes.readLe32(b, p + 4)
                        if (id == "DONE") { done = true; break }
                        if (p + 8 + len > b.size) break
                        if (id == "SEND") pushedPath = b.copyOfRange(p + 8, p + 8 + len).decodeToString()
                        if (id == "DATA") pushed.write(b, p + 8, len)
                        p += 8 + len
                    }
                    if (!done) {
                        // 只保留没解析完的尾巴
                        val rest = b.copyOfRange(p, b.size); buf.reset(); buf.write(rest)
                        // 已写入的 DATA 不能重复写：上面按完整报文写入，尾巴留到下次
                    }
                }
                d.send(AdbMessage(Adb.A_WRTE, 200, local, AdbSyncMsg.header("OKAY", 0)))
                runCatching { while (true) { val x = d.read(); if (x.command == Adb.A_WRTE) d.send(AdbMessage(Adb.A_OKAY, 200, local)); if (x.command == Adb.A_CLSE) break } }
            }
        }
        val conn = AdbConnection.connect("127.0.0.1", ss.localPort, key, "zxys@test", timeoutMs = 10_000)
        assertEquals("FakeBox", conn.model)
        assertEquals(4096, conn.maxData)
        assertEquals("hi\n", conn.shell("echo hi"))
        val data = ByteArray(200_000) { (it % 251).toByte() }
        conn.pushBytes("/data/local/tmp/x.apk", data)
        t.join(5000)
        conn.close()
        ss.close()
        assertTrue(verified, "假设备验签失败")
        assertEquals("zxys@test", pubName)
        assertEquals("/data/local/tmp/x.apk,33188", pushedPath)
        assertContentEquals(data, pushed.toByteArray())
    }

    @Test
    fun jvmKeyWorksWithPureSigner() {
        val k = platformRsaGenerate(2048)!!
        assertEquals(2048, k.bits)
        val token = ByteArray(20) { it.toByte() }
        val sig = AdbCrypto.sign(k, token)
        // 和 java 的 NONEwithRSA（DigestInfo 自带）对拍
        val kf = KeyFactory.getInstance("RSA")
        val priv = kf.generatePrivate(java.security.spec.RSAPrivateKeySpec(BigInteger(1, k.n), BigInteger(1, k.d)))
        val js = java.security.Signature.getInstance("NONEwithRSA").apply {
            initSign(priv)
            update(byteArrayOf(0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14) + token)
        }.sign()
        assertContentEquals(js, sig)
    }
}
