package com.linas.zxys.net

import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readByte
import io.ktor.utils.io.readFully
import io.ktor.utils.io.readUTF8Line
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.random.Random

/**
 * 4期：最小 WebSocket（RFC 6455）——ZXYS Cast 的通道。自己实现在 ktor-network 套接字上，
 * 这样电视端（接收）和手机/电脑/iOS（发送）都是同一份代码、能在 JVM 单测里互连。
 * 只用文本帧（JSON）；支持分片、ping/pong、close；客户端发的帧加掩码，服务端不加。
 */
object WsCodec {
    const val OP_CONT = 0
    const val OP_TEXT = 1
    const val OP_BIN = 2
    const val OP_CLOSE = 8
    const val OP_PING = 9
    const val OP_PONG = 10
    private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    const val MAX_FRAME = 8 * 1024 * 1024

    fun acceptKey(key: String): String = Bytes.b64(Sha1.digest((key.trim() + GUID).encodeToByteArray()))

    /** 编一帧（FIN=1）。[mask] 4 字节（客户端）或 null（服务端）。 */
    fun encode(opcode: Int, payload: ByteArray, mask: ByteArray?): ByteArray {
        val len = payload.size
        val headLen = 2 + (if (len < 126) 0 else if (len <= 0xFFFF) 2 else 8) + (if (mask != null) 4 else 0)
        val out = ByteArray(headLen + len)
        out[0] = (0x80 or (opcode and 0x0F)).toByte()
        val maskBit = if (mask != null) 0x80 else 0
        var p = 2
        when {
            len < 126 -> out[1] = (maskBit or len).toByte()
            len <= 0xFFFF -> {
                out[1] = (maskBit or 126).toByte()
                out[2] = (len ushr 8).toByte(); out[3] = len.toByte(); p = 4
            }
            else -> {
                out[1] = (maskBit or 127).toByte()
                for (i in 0 until 8) out[2 + i] = (len.toLong() ushr (56 - 8 * i)).toByte()
                p = 10
            }
        }
        if (mask != null) {
            mask.copyInto(out, p, 0, 4); p += 4
            for (i in 0 until len) out[p + i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
        } else payload.copyInto(out, p)
        return out
    }

    class Frame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

    suspend fun readFrame(ch: ByteReadChannel): Frame {
        val b0 = ch.readByte().toInt() and 0xFF
        val b1 = ch.readByte().toInt() and 0xFF
        val fin = (b0 and 0x80) != 0
        val op = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var len = (b1 and 0x7F).toLong()
        if (len == 126L) {
            val x = ByteArray(2); ch.readFully(x)
            len = (((x[0].toInt() and 0xFF) shl 8) or (x[1].toInt() and 0xFF)).toLong()
        } else if (len == 127L) {
            val x = ByteArray(8); ch.readFully(x)
            len = 0
            for (i in 0 until 8) len = (len shl 8) or (x[i].toLong() and 0xFF)
        }
        if (len < 0 || len > MAX_FRAME) throw IllegalStateException("WebSocket 帧过大：$len")
        val mask = if (masked) ByteArray(4).also { ch.readFully(it) } else null
        val data = ByteArray(len.toInt())
        if (len > 0) ch.readFully(data)
        if (mask != null) for (i in data.indices) data[i] = (data[i].toInt() xor mask[i and 3].toInt()).toByte()
        return Frame(fin, op, data)
    }
}

/** 一条 HTTP 请求头（Cast 服务端：/zxys/info、/zxys/ws 升级、/relay 转发都先读它）。 */
data class HttpHead(val method: String, val path: String, val headers: Map<String, String>, val rawLines: List<String>) {
    fun header(name: String): String = headers[name.lowercase()] ?: ""
}

suspend fun readHttpHead(ch: ByteReadChannel): HttpHead? {
    val first = ch.readUTF8Line(8192) ?: return null
    val parts = first.split(' ')
    if (parts.size < 2) return null
    val lines = mutableListOf<String>()
    val headers = mutableMapOf<String, String>()
    while (true) {
        val l = ch.readUTF8Line(8192) ?: break
        if (l.isEmpty()) break
        lines += l
        val i = l.indexOf(':')
        if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
        if (lines.size > 100) break
    }
    return HttpHead(parts[0], parts[1], headers, lines)
}

/** 一条 WebSocket 连接。[client]=true 时发送帧加掩码。 */
class WsConn(
    private val socket: Socket?,
    private val input: ByteReadChannel,
    private val output: ByteWriteChannel,
    private val client: Boolean,
) {
    private val writeLock = Mutex()
    var closed = false
        private set
    val remoteHost: String = socket?.let { Net.remoteHost(it) } ?: ""
    val localHost: String = socket?.let { Net.localHost(it) } ?: ""

    suspend fun sendText(text: String) = send(WsCodec.OP_TEXT, text.encodeToByteArray())

    suspend fun send(op: Int, payload: ByteArray) {
        if (closed) throw IllegalStateException("连接已断开")
        val frame = WsCodec.encode(op, payload, if (client) Random.Default.nextBytes(4) else null)
        writeLock.withLock {
            output.writeFully(frame)
            output.flush()
        }
    }

    /** 读下一条文本消息；对方关闭 / 断线返回 null。ping 自动回 pong。 */
    suspend fun receiveText(): String? {
        var buf: ByteArray? = null
        while (true) {
            val f = try { WsCodec.readFrame(input) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Throwable) { close(); return null }
            when (f.opcode) {
                WsCodec.OP_PING -> runCatching { send(WsCodec.OP_PONG, f.payload) }
                WsCodec.OP_PONG -> {}
                WsCodec.OP_CLOSE -> { runCatching { send(WsCodec.OP_CLOSE, ByteArray(0)) }; close(); return null }
                WsCodec.OP_TEXT, WsCodec.OP_BIN -> {
                    if (f.fin) return f.payload.decodeToString()
                    buf = f.payload
                }
                WsCodec.OP_CONT -> {
                    buf = (buf ?: ByteArray(0)) + f.payload
                    if (buf.size > WsCodec.MAX_FRAME) { close(); return null }
                    if (f.fin) return buf.decodeToString()
                }
                else -> {}
            }
        }
    }

    fun close() {
        if (closed) return
        closed = true
        runCatching { socket?.close() }
    }

    companion object {
        /** 客户端握手：GET [path] → 101。失败抛异常（文字给界面看）。 */
        suspend fun connect(host: String, port: Int, path: String = "/zxys/ws", timeoutMs: Long = 5000): WsConn {
            val s = Net.connect(host, port, timeoutMs)
            try {
                val r = s.openReadChannel()
                val w = s.openWriteChannel(autoFlush = false)
                val key = Bytes.b64(Random.Default.nextBytes(16))
                val req = "GET $path HTTP/1.1\r\nHost: $host:$port\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\nUser-Agent: ZXYS-Cast\r\n\r\n"
                w.writeFully(req.encodeToByteArray()); w.flush()
                val head = kotlinx.coroutines.withTimeout(timeoutMs) { readHttpHead(r) } ?: throw IllegalStateException("电视没有回应")
                if (head.path != "101") throw IllegalStateException("握手失败（${head.path}）")
                if (head.header("sec-websocket-accept") != WsCodec.acceptKey(key)) throw IllegalStateException("握手校验失败")
                return WsConn(s, r, w, client = true)
            } catch (e: Throwable) {
                runCatching { s.close() }
                throw e
            }
        }

        /** 服务端：读完请求头后调用，回 101。 */
        suspend fun accept(socket: Socket, input: ByteReadChannel, output: ByteWriteChannel, head: HttpHead): WsConn {
            val key = head.header("sec-websocket-key")
            val resp = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: ${WsCodec.acceptKey(key)}\r\n\r\n"
            output.writeFully(resp.encodeToByteArray()); output.flush()
            return WsConn(socket, input, output, client = false)
        }
    }
}
