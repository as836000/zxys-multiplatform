package com.linas.zxys.adb

import com.linas.zxys.net.Bytes

/**
 * 4期：ADB 传输协议（AOSP system/core/adb/protocol.txt），参考 AtvBox 的 Swift ADBProtocol/ADBConnection。
 * 消息头 24 字节全小端：command, arg0, arg1, data_length, data_checksum, magic(= command ^ 0xffffffff)；
 * checksum = 载荷各字节之和（新版 adb 不校验，但老盒子要）。
 */
object Adb {
    const val VERSION = 0x01000000
    const val MAX_DATA = 256 * 1024
    const val SYNC_DATA_MAX = 64 * 1024

    const val A_SYNC = 0x434e5953
    const val A_CNXN = 0x4e584e43
    const val A_AUTH = 0x48545541
    const val A_OPEN = 0x4e45504f
    const val A_OKAY = 0x59414b4f
    const val A_CLSE = 0x45534c43
    const val A_WRTE = 0x45545257
    const val A_STLS = 0x534c5453

    const val AUTH_TOKEN = 1
    const val AUTH_SIGNATURE = 2
    const val AUTH_RSAPUBLICKEY = 3

    fun name(cmd: Int): String = when (cmd) {
        A_SYNC -> "SYNC"; A_CNXN -> "CNXN"; A_AUTH -> "AUTH"; A_OPEN -> "OPEN"
        A_OKAY -> "OKAY"; A_CLSE -> "CLSE"; A_WRTE -> "WRTE"; A_STLS -> "STLS"
        else -> cmd.toString(16)
    }

    fun cstr(s: String): ByteArray = s.encodeToByteArray() + 0
}

class AdbMessage(val command: Int, val arg0: Int, val arg1: Int, val data: ByteArray = ByteArray(0)) {
    fun encode(): ByteArray {
        val out = ByteArray(24 + data.size)
        Bytes.putLe32(out, 0, command)
        Bytes.putLe32(out, 4, arg0)
        Bytes.putLe32(out, 8, arg1)
        Bytes.putLe32(out, 12, data.size)
        Bytes.putLe32(out, 16, checksum(data))
        Bytes.putLe32(out, 20, command xor -1)
        data.copyInto(out, 24)
        return out
    }

    override fun toString(): String = "${Adb.name(command)}($arg0,$arg1,${data.size}B)"

    companion object {
        fun checksum(d: ByteArray): Int {
            var s = 0
            for (b in d) s += b.toInt() and 0xFF
            return s
        }

        /** 解 24 字节头：返回 (command, arg0, arg1, 载荷长度)；magic 不对抛异常。 */
        fun parseHeader(h: ByteArray): IntArray {
            require(h.size >= 24)
            val cmd = Bytes.readLe32(h, 0)
            val magic = Bytes.readLe32(h, 20)
            if (magic != (cmd xor -1)) throw IllegalStateException("ADB 报文头校验失败")
            return intArrayOf(cmd, Bytes.readLe32(h, 4), Bytes.readLe32(h, 8), Bytes.readLe32(h, 12))
        }

        fun decode(all: ByteArray): AdbMessage {
            val h = parseHeader(all)
            return AdbMessage(h[0], h[1], h[2], all.copyOfRange(24, 24 + h[3]))
        }
    }
}

/** sync 子协议的一条：id(4 字符) + 长度 LE + 内容。 */
object AdbSyncMsg {
    fun make(id: String, payload: ByteArray): ByteArray = id.encodeToByteArray() + Bytes.le32(payload.size) + payload
    fun header(id: String, len: Int): ByteArray = id.encodeToByteArray() + Bytes.le32(len)
}

/** adb 的 input text：空格 → %s，并单引号包起来（单引号本身转义）。 */
object AdbText {
    fun inputTextCommand(text: String): String {
        val esc = text.replace(" ", "%s").replace("'", "'\\''")
        return "input text '$esc'"
    }

    /** CNXN 横幅里的型号：device::ro.product.name=x;ro.product.model=y;… */
    fun modelOf(banner: String): String =
        banner.split(';').firstOrNull { it.contains("ro.product.model=") }?.substringAfter("ro.product.model=")?.trim() ?: ""

    /** pm list packages 输出 → 包名列表（排序）。 */
    fun parsePackages(out: String): List<String> =
        out.lines().map { it.trim() }.filter { it.startsWith("package:") }.map { it.removePrefix("package:").substringAfterLast('=').trim() }
            .filter { it.isNotBlank() }.distinct().sorted()
}
