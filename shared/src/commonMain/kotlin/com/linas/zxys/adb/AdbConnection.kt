package com.linas.zxys.adb

import com.linas.zxys.net.Bytes
import com.linas.zxys.net.Net
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readFully
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

open class AdbException(msg: String) : Exception(msg)

/** 0.4.12：工具箱顶部提示和连接报错共用的一句话（用户 09:24：只要一句，不要分步说明）。 */
object AdbHelp {
    const val HINT = "电视需打开「开发者调试」（有的电视叫「ADB 调试」），第一次连接在电视上点「允许」"
}

/** 0.4.8：pm 明确报了 Failure（原文在 message 里）。 */
class AdbInstallFailure(val raw: String) : AdbException(raw)

/** 0.4.8：电视不支持流式安装（cmd package install -S），改走推送 + pm install。 */
class AdbStreamUnsupported(msg: String) : AdbException(msg)

/** 0.4.22：设默认桌面的结果。[via] = 已经是 / cmd / chooser；[detail] 写清每一步电视的原话，失败时原样带给用户看，不吞错。 */
data class HomeSetResult(val done: Boolean, val via: String, val detail: String)

/** 一条 ADB 流（OPEN 出去的 shell: / exec: / sync: …）。 */
class AdbStream internal constructor(private val conn: AdbConnection, val localId: Int) {
    internal var remoteId = 0
    internal val opened = CompletableDeferred<Boolean>()
    internal val incoming = Channel<ByteArray>(Channel.UNLIMITED)
    internal val okays = Channel<Unit>(Channel.UNLIMITED)
    var closed = false
        internal set
    private var pending: ByteArray = ByteArray(0)

    /**
     * 写（按协商的 maxData 切块）。ADB 协议（没协商 delayed-ack 时）：一条流同一时刻只能有一个 WRTE 没回 OKAY，
     * 所以每块等 OKAY 再发下一块——标准 adb 也是这样。0.4.8：块尽量装满 maxData（新盒子 256K、老盒子 4K），
     * 不再额外拷贝；等回执超时给明确原因。
     */
    suspend fun write(data: ByteArray, off: Int = 0, len: Int = data.size - off) {
        var p = off
        val end = off + len
        val chunk = conn.writeChunk
        while (p < end) {
            if (closed) throw AdbException("电视关闭了连接")
            val n = minOf(chunk, end - p)
            conn.sendWrte(localId, remoteId, data, p, n)
            awaitOkay()
            p += n
        }
    }

    internal suspend fun awaitOkay() {
        val r = withTimeoutOrNull(conn.ackTimeoutMs) { okays.receiveCatching() }
            ?: throw AdbException("电视 ${conn.ackTimeoutMs / 1000} 秒没有回应（WiFi 断了或电视休眠了）")
        if (r.isFailure || r.isClosed) throw AdbException(if (conn.isConnected) "电视关闭了这条连接" else "和电视的连接断了")
    }

    /** 读当前已到的一块（不等）。 */
    internal fun pollIncoming(): ByteArray? = incoming.tryReceive().getOrNull()

    /** 读一块；流关了返回 null。 */
    suspend fun read(): ByteArray? {
        if (pending.isNotEmpty()) return pending.also { pending = ByteArray(0) }
        return incoming.receiveCatching().getOrNull()
    }

    suspend fun readExactly(n: Int): ByteArray {
        val out = ByteArray(n)
        var got = 0
        while (got < n) {
            val b = read() ?: throw AdbException("流提前关闭")
            val take = minOf(b.size, n - got)
            b.copyInto(out, got, 0, take)
            got += take
            if (take < b.size) pending = b.copyOfRange(take, b.size)
        }
        return out
    }

    /** 读到流关闭为止（[stopWhen] 看到结束标记也提前返回）。 */
    suspend fun readAll(maxBytes: Int = 64 * 1024 * 1024, stopWhen: ((ByteArray) -> Boolean)? = null): ByteArray {
        val acc = ArrayList<ByteArray>()
        var total = 0
        while (true) {
            val b = read() ?: break
            acc += b
            total += b.size
            if (total > maxBytes) throw AdbException("输出过大")
            if (stopWhen != null && stopWhen(joinChunks(acc, total))) break
        }
        return joinChunks(acc, total)
    }

    private fun joinChunks(acc: List<ByteArray>, total: Int): ByteArray {
        val out = ByteArray(total)
        var p = 0
        for (c in acc) { c.copyInto(out, p); p += c.size }
        return out
    }

    suspend fun close() {
        if (!closed) {
            closed = true
            runCatching { conn.send(AdbMessage(Adb.A_CLSE, localId, remoteId)) }
        }
        conn.removeStream(localId)
        incoming.close()
    }
}

/**
 * 4期：ADB 客户端（纯 Kotlin + ktor-network，四端共用）。WiFi ADB：电视的 5555 端口。
 * 首次连接电视上弹「允许 USB 调试吗？」（勾「始终允许」后下次免确认）。
 */
class AdbConnection private constructor(
    private val socket: Socket?,
    private val input: ByteReadChannel,
    private val output: ByteWriteChannel,
) {
    private val scope = CoroutineScope(SupervisorJob() + com.linas.zxys.data.ioDispatcher)
    private val writeLock = Mutex()
    private val streams = mutableMapOf<Int, AdbStream>()
    private val lock = kotlinx.atomicfu.locks.reentrantLock()
    private var nextId = 1
    private var pump: Job? = null
    var maxData: Int = 4096
        internal set
    var banner: String = ""
        private set
    val model: String get() = AdbText.modelOf(banner)
    var isConnected = false
        private set

    /** 0.4.8：一次 WRTE 最多带多少字节（对方 CNXN 给的 maxData，封顶 256K）。 */
    internal val writeChunk: Int get() = maxData.coerceAtMost(Adb.MAX_DATA).coerceAtLeast(1024)
    /** 0.4.8：等一个 OKAY 回执最多多久。 */
    var ackTimeoutMs: Long = 30_000
    /** 0.4.8：CNXN 横幅里的 features（cmd、shell_v2…）。 */
    val features: Set<String> get() = AdbText.featuresOf(banner)
    /** 0.4.8：发出的 WRTE 个数（测试 / 诊断用：一次推送要多少个来回）。 */
    var wrteCount = 0L
        private set

    internal suspend fun send(m: AdbMessage) {
        writeLock.withLock {
            output.writeFully(m.encode())
            output.flush()
        }
    }

    /** 0.4.8：WRTE 直接写头 + 原数组片段（不拼新数组）。 */
    internal suspend fun sendWrte(local: Int, remote: Int, data: ByteArray, off: Int, len: Int) {
        val h = ByteArray(24)
        var sum = 0
        for (i in off until off + len) sum += data[i].toInt() and 0xFF
        Bytes.putLe32(h, 0, Adb.A_WRTE)
        Bytes.putLe32(h, 4, local)
        Bytes.putLe32(h, 8, remote)
        Bytes.putLe32(h, 12, len)
        Bytes.putLe32(h, 16, sum)
        Bytes.putLe32(h, 20, Adb.A_WRTE xor -1)
        writeLock.withLock {
            output.writeFully(h)
            output.writeFully(data, off, off + len)
            output.flush()
            wrteCount++
        }
    }

    private suspend fun readMessage(): AdbMessage {
        val h = ByteArray(24)
        input.readFully(h)
        val p = AdbMessage.parseHeader(h)
        val len = p[3]
        if (len < 0 || len > 16 * 1024 * 1024) throw AdbException("ADB 报文过大")
        val data = ByteArray(len)
        if (len > 0) input.readFully(data)
        return AdbMessage(p[0], p[1], p[2], data)
    }

    /** 握手：CNXN → (AUTH 挑战：先签名；不认就发公钥，等电视上点允许) → 对方 CNXN。 */
    private suspend fun handshake(key: RsaKey, keyName: String, onAuthPrompt: () -> Unit) {
        send(AdbMessage(Adb.A_CNXN, Adb.VERSION, Adb.MAX_DATA, Adb.cstr("host::")))
        var sentSig = false
        var sentPub = false
        while (true) {
            val m = readMessage()
            when (m.command) {
                Adb.A_CNXN -> {
                    if (m.arg1 != 0) maxData = m.arg1
                    banner = m.data.decodeToString().trimEnd('\u0000')
                    return
                }
                Adb.A_AUTH -> if (m.arg0 == Adb.AUTH_TOKEN) {
                    if (!sentSig) {
                        sentSig = true
                        send(AdbMessage(Adb.A_AUTH, Adb.AUTH_SIGNATURE, 0, AdbCrypto.sign(key, m.data)))
                    } else if (!sentPub) {
                        sentPub = true
                        onAuthPrompt()
                        send(AdbMessage(Adb.A_AUTH, Adb.AUTH_RSAPUBLICKEY, 0, Adb.cstr(AdbCrypto.androidPublicKey(key, keyName))))
                    } else {
                        // 发过公钥后又要 token：电视在验私钥（AtvBox v8 的坑），再签一次
                        send(AdbMessage(Adb.A_AUTH, Adb.AUTH_SIGNATURE, 0, AdbCrypto.sign(key, m.data)))
                    }
                }
                Adb.A_STLS -> throw AdbException("这台电视只开了配对码式「无线调试」，暂不支持。" + AdbHelp.HINT)
                else -> {}
            }
        }
    }

    private fun startPump() {
        pump = scope.launch {
            try {
                while (isActive) {
                    val m = readMessage()
                    dispatch(m)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            } finally {
                isConnected = false
                val all = lock.withLockA { streams.values.toList().also { streams.clear() } }
                all.forEach { s ->
                    s.closed = true
                    s.incoming.close()
                    s.okays.close()
                    s.opened.complete(false)
                }
            }
        }
    }

    private suspend fun dispatch(m: AdbMessage) {
        val s = lock.withLockA { streams[m.arg1] }
        when (m.command) {
            Adb.A_OKAY -> {
                if (s == null) return
                if (!s.opened.isCompleted) { s.remoteId = m.arg0; s.opened.complete(true) } else s.okays.trySend(Unit)
            }
            Adb.A_WRTE -> {
                if (s == null) { runCatching { send(AdbMessage(Adb.A_CLSE, 0, m.arg0)) }; return }
                s.incoming.trySend(m.data)
                send(AdbMessage(Adb.A_OKAY, s.localId, m.arg0))
            }
            Adb.A_CLSE -> {
                if (s == null) return
                s.closed = true
                s.opened.complete(false)
                s.incoming.close()
                s.okays.close()
                removeStream(s.localId)
            }
            else -> {}
        }
    }

    internal fun removeStream(id: Int) { lock.withLockA { streams.remove(id) } }

    suspend fun open(dest: String, timeoutMs: Long = 15_000): AdbStream {
        if (!isConnected) throw AdbException("没有连接")
        val s = lock.withLockA { AdbStream(this, nextId++).also { streams[it.localId] = it } }
        send(AdbMessage(Adb.A_OPEN, s.localId, 0, Adb.cstr(dest)))
        val ok = withTimeoutOrNull(timeoutMs) { s.opened.await() } ?: false
        if (!ok) {
            removeStream(s.localId)
            throw AdbException("打开 ${dest.substringBefore(':')} 失败")
        }
        return s
    }

    /** 跑一条 shell 命令，返回全部输出（文本）。 */
    suspend fun shell(cmd: String, timeoutMs: Long = 30_000, stopWhen: ((String) -> Boolean)? = null): String {
        val s = open("shell:$cmd")
        return try {
            withTimeout(timeoutMs) {
                s.readAll(stopWhen = stopWhen?.let { f -> { b: ByteArray -> f(b.decodeToString()) } }).decodeToString()
            }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw AdbException("命令超时")
        } finally {
            s.close()
        }
    }

    /** exec:（原样二进制输出，不经 pty 改换行）。 */
    suspend fun exec(cmd: String, timeoutMs: Long = 30_000): ByteArray {
        val s = open("exec:$cmd")
        return try {
            withTimeout(timeoutMs) { s.readAll() }
        } finally {
            s.close()
        }
    }

    /**
     * sync 推文件：SEND "路径,33188" → DATA×n（每条 ≤64K）→ DONE(mtime) → 读 OKAY/FAIL。
     * 0.4.8：sync 是字节流，多条 DATA 打包进一个装满 maxData 的 WRTE（以前每条 64K 的 DATA 单独一个 WRTE、各等一次回执，
     * 新盒子 256K 包只用了 1/4）。[read] 往缓冲里读、返回读到的字节数（-1 = 读完）。
     */
    suspend fun push(remotePath: String, size: Long, read: suspend (ByteArray) -> Int, progress: ((Long, Long) -> Unit)? = null) {
        val s = open("sync:")
        try {
            val w = PacketWriter(s, writeChunk)
            val spec = "$remotePath,33188".encodeToByteArray()
            w.put(AdbSyncMsg.make("SEND", spec))
            val buf = ByteArray(Adb.SYNC_DATA_MAX)
            var sent = 0L
            while (true) {
                val n = read(buf)
                if (n <= 0) break
                w.put(AdbSyncMsg.header("DATA", n))
                w.put(buf, 0, n)
                sent += n
                progress?.invoke(sent, size)
            }
            val mtime = (com.linas.zxys.data.nowMs() / 1000).toInt()
            w.put(AdbSyncMsg.header("DONE", mtime))
            w.flush()
            val head = withTimeoutOrNull(120_000) { s.readExactly(8) } ?: throw AdbException("电视没确认收到文件（超时）")
            val id = head.copyOfRange(0, 4).decodeToString()
            val len = Bytes.readLe32(head, 4)
            if (id != "OKAY") {
                val msg = if (len in 1..65536) s.readExactly(len).decodeToString() else ""
                throw AdbException("传文件失败：" + msg.ifBlank { id })
            }
            runCatching { w.put(AdbSyncMsg.header("QUIT", 0)); w.flush() }
        } finally {
            s.close()
        }
    }

    suspend fun pushBytes(remotePath: String, data: ByteArray, progress: ((Long, Long) -> Unit)? = null) {
        var off = 0
        push(remotePath, data.size.toLong(), { buf ->
            if (off >= data.size) -1 else {
                val n = minOf(buf.size, data.size - off)
                data.copyInto(buf, 0, off, off + n)
                off += n
                n
            }
        }, progress)
    }

    /**
     * 0.4.8：老盒子（安卓 6，maxData 只有 4K）每 4K 要等一个来回，WiFi 延迟一高就只剩几百 KB/s。
     * 一条流只能有一个包在路上，但多条流可以并行：切成 [parts] 段各开一条 sync 流同时推，盒子上 cat 拼回去。
     * [openAt] 返回从文件第 offset 字节开始的读取函数。
     */
    suspend fun pushParallel(
        remotePath: String, size: Long, parts: Int,
        openAt: (Long) -> suspend (ByteArray) -> Int,
        progress: ((Long, Long) -> Unit)? = null,
    ) {
        val n = parts.coerceIn(1, 8)
        if (n == 1 || size < 4L * 1024 * 1024) {
            push(remotePath, size, openAt(0), progress)
            return
        }
        val per = (size + n - 1) / n
        val done = LongArray(n)
        val names = (0 until n).map { "$remotePath.part$it" }
        val plock = kotlinx.atomicfu.locks.reentrantLock()
        try {
            coroutineScope {
                (0 until n).map { i ->
                    async {
                        val start = i * per
                        val len = (size - start).coerceAtMost(per).coerceAtLeast(0)
                        val src = openAt(start)
                        var left = len
                        push(names[i], len, { buf ->
                            if (left <= 0) -1 else {
                                val want = minOf(buf.size.toLong(), left).toInt()
                                val tmp = if (want == buf.size) buf else ByteArray(want)
                                val r = src(tmp)
                                if (r > 0) { if (tmp !== buf) tmp.copyInto(buf, 0, 0, r); left -= r }
                                r
                            }
                        }) { s, _ ->
                            val total = plock.withLockA { done[i] = s; done.sum() }
                            progress?.invoke(total, size)
                        }
                    }
                }.awaitAll()
            }
            val marker = "ZXYS_CAT="
            val out = shell("cat ${names.joinToString(" ")} > $remotePath; echo $marker\$?; ls -l $remotePath", 180_000) { it.contains(marker) && it.trimEnd().endsWith(remotePath.substringAfterLast('/')) || it.contains("No such") }
            if (!out.contains("${marker}0")) throw AdbException("电视上拼接文件失败：" + out.lines().firstOrNull { it.isNotBlank() }.orEmpty().take(80))
            val got = Regex("\\s(\\d{5,})\\s").find(out)?.groupValues?.get(1)?.toLongOrNull()
            if (got != null && got != size) throw AdbException("电视上的文件大小不对（$got / $size），可能存储空间不够")
        } finally {
            runCatching { shell("rm -f ${names.joinToString(" ")}", 15_000) }
        }
    }

    /**
     * 装 APK（推送路径，同 AtvBox v8：pm install 输出同时写日志，另起短命令每 3 秒读日志兜底，谁先看到结果算谁）。
     * 盒子上固定文件名，原文件名带空格/中文时 pm 不会拆错。0.4.8：拆成「推送」和「pm install」两步，[pushFn] 由调用方决定单流 / 多流。
     */
    suspend fun installPushed(remote: String, onInstalling: () -> Unit = {}): String {
        val log = "/data/local/tmp/zxys_install.log"
        onInstalling()
        val marker = "ZXYS_EXIT="
        val done: (String) -> Boolean = { it.contains("Success") || it.contains("Failure") || it.contains(marker) }
        val cmd = "rm -f $log; pm install -r $remote > $log 2>&1; echo $marker\$? >> $log; cat $log"
        val out = coroutineScope {
            val main = async { runCatching { shell(cmd, 600_000, done) }.getOrDefault("") }
            val poll = async {
                var r = ""
                val start = com.linas.zxys.data.nowMs()
                while (com.linas.zxys.data.nowMs() - start < 600_000 && isConnected) {
                    delay(3000)
                    val t = runCatching { shell("cat $log 2>/dev/null", 8000) }.getOrDefault("")
                    if (done(t)) { r = t; break }
                }
                r
            }
            val first = select {
                main.onAwait { it }
                poll.onAwait { it }
            }
            val res = if (done(first)) first else (if (main.isCompleted) poll.await() else main.await())
            main.cancel(); poll.cancel()
            res
        }
        scope.launch { runCatching { shell("rm -f $remote $log", 10_000) } }
        val text = out.replace("${marker}0", "").trim()
        return when {
            out.contains("Success") || (out.contains("${marker}0") && !out.contains("Failure")) -> text.ifBlank { "Success" }
            out.contains("Failure") || out.contains(marker) -> throw AdbInstallFailure(text.ifBlank { "未知错误" })
            !isConnected -> throw AdbException("安装时和电视的连接断了，请到电视上看看是否已装好")
            else -> throw AdbException("10 分钟没等到安装结果，请到电视上看看是否已装好")
        }
    }

    /** 旧接口：单流推送 + pm install。 */
    suspend fun install(size: Long, read: suspend (ByteArray) -> Int, progress: ((Long, Long) -> Unit)? = null, onInstalling: () -> Unit = {}): String {
        val remote = "/data/local/tmp/zxys_install.apk"
        push(remote, size, read, progress)
        return installPushed(remote, onInstalling)
    }

    /** 0.4.8：电视支持 `cmd package install -S`（安卓 7.0+，横幅 features 里有 cmd）就流式装，不落临时文件。 */
    val canStreamInstall: Boolean get() = "cmd" in features

    /**
     * 0.4.8：流式安装（同标准 adb install 的默认做法）：exec:cmd package install -r -S <大小>，APK 字节直接写进这条流，
     * pm 边收边写进安装会话；写完读结果。成功返回输出；pm 报 Failure 抛 [AdbInstallFailure]；
     * 命令本身不被支持（老 ROM）抛 [AdbStreamUnsupported]，调用方改走推送路径。
     */
    suspend fun installStreaming(size: Long, read: suspend (ByteArray) -> Int, progress: ((Long, Long) -> Unit)? = null, onInstalling: () -> Unit = {}): String {
        val s = try { open("exec:cmd package install -r -S $size") } catch (e: AdbException) { throw AdbStreamUnsupported(e.message ?: "") }
        try {
            val w = PacketWriter(s, writeChunk)
            val buf = ByteArray(writeChunk) // 0.4.10：一次读满一个 WRTE
            var sent = 0L
            try {
                while (sent < size) {
                    val n = read(buf)
                    if (n <= 0) break
                    w.put(buf, 0, n)
                    sent += n
                    progress?.invoke(sent, size)
                }
                w.flush()
            } catch (e: AdbException) {
                // 写到一半流被关：多半是命令不认（-S 不支持 / 没有 cmd），看看电视说了什么
                if (!s.closed || !isConnected) throw e // 超时 / 断线：不是「命令不认」
                val said = drain(s)
                if (said.contains("Failure")) throw AdbInstallFailure(said.trim())
                throw AdbStreamUnsupported(said.ifBlank { e.message ?: "" })
            }
            if (sent < size) throw AdbException("读本地安装包出错（只读到 $sent / $size 字节）")
            onInstalling()
            val out = try {
                withTimeout(600_000) { s.readAll(1024 * 1024) { it.decodeToString().let { t -> t.contains("Success") || t.contains("Failure") } } }.decodeToString()
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                throw AdbException("10 分钟没等到安装结果，请到电视上看看是否已装好")
            }
            return when {
                out.contains("Success") -> out.trim()
                out.contains("Failure") -> throw AdbInstallFailure(out.trim())
                !isConnected -> throw AdbException("安装时和电视的连接断了，请到电视上看看是否已装好")
                else -> throw AdbStreamUnsupported(out.trim())
            }
        } finally {
            s.close()
        }
    }

    private suspend fun drain(s: AdbStream): String {
        val sb = StringBuilder()
        withTimeoutOrNull(1500) {
            while (true) { val b = s.read() ?: break; sb.append(b.decodeToString()); if (sb.length > 4096) break }
        }
        return sb.toString()
    }

    suspend fun listPackages(thirdParty: Boolean = true): List<String> =
        AdbText.parsePackages(shell("pm list packages" + if (thirdParty) " -3" else ""))

    suspend fun launch(pkg: String) { shell("monkey -p $pkg -c android.intent.category.LAUNCHER 1", 15_000) }
    suspend fun uninstall(pkg: String): String = shell("pm uninstall $pkg", 60_000).trim()

    /**
     * 0.4.24：冻结 / 解冻一个包（pm disable-user / enable，只停用当前用户下，不删包）。
     * 用在原厂桌面上：停用后系统只剩咱们桌面一个 HOME；解冻即恢复，不用重装。
     * 只应在界面上给用户看清全包名、两次点击确认后调用；包名先过 isSafePackage，绝不拼没校验过的串。
     * 返回电视原话，调用方还要回读停用列表确认（见 disabledPackages）。
     */
    suspend fun setPackageEnabled(pkg: String, enabled: Boolean): String {
        require(AdbText.isSafePackage(pkg)) { "包名不安全" }
        val cmd = if (enabled) "pm enable --user 0 $pkg" else "pm disable-user --user 0 $pkg"
        return shell(cmd, 30_000).trim()
    }

    /** 当前被停用（冻结）的包列表（pm list packages -d），冻结/解冻后回读确认用。 */
    suspend fun disabledPackages(): List<String> =
        AdbText.parsePackages(shell("pm list packages -d", 20_000))

    /** 0.4.29：某包在不在这台电视上（pm path 的原话）。系统升级包那类系统包不在工具箱的第三方应用列表里，只能这么回读确认它存不存在。 */
    suspend fun packagePath(pkg: String): String {
        require(AdbText.isSafePackage(pkg)) { "包名不安全" }
        return shell("pm path $pkg", 15_000).trim()
    }

    /**
     * 0.4.29：回读当前设备所有者。先 `dpm get-device-owner`（安卓 7+ 有），认不出再整份 `dumpsys device_policy`，
     * 还认不出走 grep 窄读兜底（老盒子整份 dumpsys 慢）。三种都认不出 → UNKNOWN，调用方必须停手，
     * 不得把「读不到」当「没有所有者」。
     */
    suspend fun deviceOwner(): DeviceOwnerRead {
        var lastRaw = ""
        try {
            val r = AdbText.parseDeviceOwner(shell("dpm get-device-owner", 15_000))
            if (r.raw.isNotBlank()) lastRaw = r.raw
            if (r.kind != DeviceOwnerKind.UNKNOWN) return r
        } catch (e: CancellationException) { throw e } catch (e: Exception) { /* 换 dumpsys */ }
        try {
            val r = AdbText.parseDeviceOwner(shell("dumpsys device_policy", 30_000))
            if (r.raw.isNotBlank()) lastRaw = r.raw
            if (r.kind != DeviceOwnerKind.UNKNOWN) return r
        } catch (e: CancellationException) { throw e } catch (e: Exception) { /* 换 grep 窄读 */ }
        try {
            val r = AdbText.parseDeviceOwner(shell("dumpsys device_policy | grep -i -A 8 -B 2 owner", 15_000))
            if (r.raw.isNotBlank()) lastRaw = r.raw
            if (r.kind != DeviceOwnerKind.UNKNOWN) return r
        } catch (e: CancellationException) { throw e } catch (e: Exception) { /* 下面如实报读不到 */ }
        return DeviceOwnerRead(DeviceOwnerKind.UNKNOWN, raw = lastRaw.ifBlank { "（电视没有回话）" })
    }

    /**
     * 0.4.29：把 [component] 设为设备所有者并回读验证（工具箱「设置设备所有者」按钮，目标是原助手 homeowner）。
     * - 执行前先回读：已经是它 → via=already（不用重复设）；已有别的 → via=exists 拒绝并报出当前所有者；
     *   读不到 → via=unread 直接停手，绝不先发命令再说。
     * - 无所有者才发 `dpm set-device-owner`（全名、短名两种写法都试，沿用设默认桌面的口径）。
     * - 只有执行后回读到它成为所有者才 done=true；电视原话与每次回读都记进 detail 原样带给界面。
     * 硬约束：咱们桌面（com.zxys.tvdesktop）绝不做设备所有者目标，组件不安全直接拒。
     */
    suspend fun setDeviceOwnerHomeowner(
        component: String,
        onWaiting: (String) -> Unit = {},
    ): HomeSetResult {
        require(AdbText.isSafeComponent(component)) { "设备所有者组件名不安全" }
        val targetPkg = AdbText.packageOfComponent(component)
        require(targetPkg != null && targetPkg != TvToolbox.OUR_DESKTOP_COMPONENT.substringBefore('/')) { "不能把咱们桌面设为设备所有者" }
        val notes = mutableListOf<String>()
        fun firstLine(s: String): String = s.lines().firstOrNull { it.isNotBlank() }?.trim()?.take(160).orEmpty()
        fun describe(r: DeviceOwnerRead): String = when (r.kind) {
            DeviceOwnerKind.HOMEOWNER -> "当前所有者是 ${r.component ?: r.pkg ?: TvToolbox.HOMEOWNER_PACKAGE}"
            DeviceOwnerKind.OTHER -> "当前所有者是 ${r.component ?: r.pkg ?: "（认出了所有者但没读全，见原始返回）"}"
            DeviceOwnerKind.NONE -> "当前无设备所有者"
            DeviceOwnerKind.UNKNOWN -> "读不到当前设备所有者"
        }
        fun rawOf(r: DeviceOwnerRead): String = r.raw.ifBlank { "（电视没有回话）" }

        val before = deviceOwner()
        notes += "执行前回读：${describe(before)}\n原始返回：${rawOf(before)}"
        when {
            before.kind == DeviceOwnerKind.HOMEOWNER && before.pkg == targetPkg ->
                return HomeSetResult(true, "already", notes.joinToString("\n"))
            before.kind == DeviceOwnerKind.OTHER ->
                return HomeSetResult(false, "exists", notes.joinToString("\n") + "\n同一时间只能有一个设备所有者，这台电视已有所有者，拒绝重复设置，什么都没发。")
            before.kind == DeviceOwnerKind.UNKNOWN ->
                return HomeSetResult(false, "unread", notes.joinToString("\n") + "\n读不到就不能确定有没有所有者，这次没有发送设置命令，什么都没改。")
            before.kind == DeviceOwnerKind.HOMEOWNER ->
                // pkg 不是目标却认成 HOMEOWNER 只可能解析口径变了，停手不猜
                return HomeSetResult(false, "exists", notes.joinToString("\n") + "\n回读到的所有者不是这次要设的组件包，拒绝重复设置。")
        }

        var lastAfter: DeviceOwnerRead = before
        for (form in listOf(component, AdbText.shortComponent(component)).distinct()) {
            onWaiting("正在设置设备所有者：dpm set-device-owner $form")
            try {
                val out = shell(AdbText.deviceOwnerSetCommand(form), 30_000).trim()
                notes += "dpm set-device-owner $form：${out.ifBlank { "（电视没有回话）" }.take(300)}"
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                notes += "dpm set-device-owner $form 失败：${firstLine(e.message.orEmpty()).ifBlank { "电视拒绝执行" }}"
            }
            onWaiting("正在回读设备所有者确认是否设成…")
            val after = try { deviceOwner() } catch (e: CancellationException) { throw e } catch (e: Exception) {
                DeviceOwnerRead(DeviceOwnerKind.UNKNOWN, raw = firstLine(e.message.orEmpty()))
            }
            lastAfter = after
            notes += "执行后回读：${describe(after)}\n原始返回：${rawOf(after)}"
            if (after.kind == DeviceOwnerKind.HOMEOWNER && after.pkg == targetPkg) {
                return HomeSetResult(true, "dpm", notes.joinToString("\n"))
            }
            if (after.kind == DeviceOwnerKind.OTHER) {
                return HomeSetResult(false, "exists", notes.joinToString("\n") + "\n回读到的所有者不是 $targetPkg，已停手不再试第二种写法。")
            }
        }
        return HomeSetResult(false, "failed", notes.joinToString("\n") + "\n两种写法都试完、回读仍不是目标所有者（最后回读：${describe(lastAfter)}），这次没设成，如上为电视原始返回。")
    }
    suspend fun keyevent(code: Int) { shell("input keyevent $code", 10_000) }
    /** 0.4.20：整理 + 分段注入（AdbText.sendTextCommand）；电视上 input 报错就抛出原因，不再照样提示「已发送」。 */
    suspend fun text(t: String) {
        val cmd = AdbText.sendTextCommand(t)
        if (cmd.isEmpty()) return
        val parts = cmd.split(";input text ").size
        val out = shell(cmd, 10_000L + parts * 4_000L)
        AdbText.inputError(out)?.let { throw AdbException(it) }
    }
    suspend fun reboot() { runCatching { open("reboot:").close() }.onFailure { shell("reboot", 5000) } }

    /** 0.4.8：电视系统版本 / CPU / 已装的壳版本。 */
    suspend fun tvInfo(): TvInfo = try {
        TvAbi.parseInfo(shell(TvAbi.INFO_CMD, 30_000) { it.contains("ZX_END") })
    } catch (e: AdbException) {
        // 0.4.12：读已装版本超时（老盒子 pm/dumpsys 慢）→ 只读系统 / CPU，照样能选包、能装
        if (!isConnected) throw e
        TvAbi.parseInfo(shell(TvAbi.PROPS_CMD, 15_000) { it.contains("ZX_END") })
    }

    suspend fun getprop(name: String): String = shell("getprop $name", 8000).trim()

    /**
     * 0.4.22：读当前「首选」默认桌面（preferred 记录）。安卓 6 没有 cmd 时靠 `dumpsys package preferred`；
     * 三种写法依次试（AOSP 认 preferred / pref，preferred-activities 有的厂商 ROM 认）。
     * [alwaysOnly] = 只认 mAlways=true 的「始终」记录。
     */
    suspend fun preferredHome(alwaysOnly: Boolean = true): String? {
        for (cmd in listOf("dumpsys package preferred", "dumpsys package preferred-activities", "dumpsys package pref")) {
            try {
                AdbText.parsePreferredHome(shell(cmd, 15_000), alwaysOnly)?.let { return it }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { /* 换下一个写法 */ }
        }
        return null
    }

    /** 0.4.23：preferred 原始输出的一小段（限长、压成一行），只在轮询超时时附进失败详情，方便定位云OS 的格式差异，界面不刷屏。 */
    suspend fun preferredHomeRawSnippet(maxChars: Int = 400): String {
        val raw = try {
            shell("dumpsys package preferred", 15_000)
        } catch (e: CancellationException) { throw e } catch (e: Exception) { return "" }
        return raw.replace(Regex("\\s+"), " ").trim().take(maxChars)
    }

    /** 0.4.23：只用 cmd resolve 读当前默认桌面（没有 cmd 的老系统直接 null，不在这里静默退到 preferred）。 */
    suspend fun homeActivityByCmd(): String? {
        if ("cmd" !in features) return null
        return try {
            AdbText.parseHomeResolve(
                shell("cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME", 15_000)
            )
        } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
    }

    /** 当前默认桌面（HOME）组件，如 com.android.tvlauncher/.TvLauncher 展开后的全名；读不到 null。
     *  先试 cmd resolve-activity（安卓 7+），读不到退回 preferred 记录（安卓 6）。 */
    suspend fun homeActivity(): String? {
        homeActivityByCmd()?.let { return it }
        return try { preferredHome(alwaysOnly = false) } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
    }

    /** 试着把某组件设为默认桌面（cmd package set-home-activity，安卓 7+）。只改默认选择，绝不禁用任何桌面。返回电视原话。 */
    suspend fun setHomeActivity(component: String): String {
        require(AdbText.isSafeComponent(component)) { "桌面组件名不安全" }
        return shell("cmd package set-home-activity $component", 20_000).trim()
    }

    /**
     * 0.4.22：在电视上找某包声明的桌面入口组件（dumpsys 的 HOME 段）；找不到 null。
     * 老系统 dumpsys 输出大又慢，先整份读来解析，解析不到再用管道只取 HOME 附近几行兜底。
     */
    suspend fun homeComponentForPackage(pkg: String): String? {
        if (!Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+").matches(pkg)) return null
        // 0.4.23：整份 dumpsys 超时/异常不要直接放弃——老盒子上整份慢是常态，继续走 grep 窄读兜底，两边都读不到才 null
        try {
            AdbText.parseHomeComponent(shell("dumpsys package $pkg", 30_000), pkg)?.let { return it }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { /* 继续走 grep 兜底 */ }
        return try {
            AdbText.parseHomeComponent(
                shell("dumpsys package $pkg | grep -i -A5 -B5 android.intent.category.HOME", 15_000), pkg
            )
        } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
    }

    /**
     * 0.4.22：把 [component] 设为默认桌面并回读验证。绝不禁用任何桌面。
     * - 安卓 7+（或横幅带 cmd）：cmd package set-home-activity + 读回。
     * - 安卓 6.x 及以下（以作者自有 MagicBox_M17 云OS 6.1 为第一验证目标）：cmd 多半不存在，
     *   先试一次（个别厂商回移植了）→ 用 binder 清掉旧桌面的「始终」记录（transaction 73 =
     *   IPackageManager.clearPackagePreferredActivities，service call 自动带接口令牌，只传包名）
     *   → 发 HOME 意图弹系统选择框，请用户在电视上选新桌面并点「始终」
     *   → 轮询 preferred 记录直到读到 mAlways=true 的新桌面（最长约 75 秒）。
     * 每一步电视的原话都记进 detail，失败原样交给界面显示，不静默吞错。
     */
    suspend fun ensureHomeActivity(
        component: String,
        sdk: Int,
        onWaiting: (String) -> Unit = {},
    ): HomeSetResult {
        require(AdbText.isSafeComponent(component)) { "桌面组件名不安全" }
        val notes = mutableListOf<String>()
        fun firstLine(s: String): String = s.lines().firstOrNull { it.isNotBlank() }?.trim()?.take(120).orEmpty()
        fun done(via: String): HomeSetResult =
            HomeSetResult(true, via, (listOf("回读到的默认桌面就是 $component") + notes).joinToString("；"))

        val curAlways = try { preferredHome(alwaysOnly = true) } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
        if (curAlways == component) {
            notes += "preferred 记录里已经是它（始终）"
            return done("already")
        }
        val modern = sdk >= 24 || "cmd" in features
        if (modern) {
            val cur = try { homeActivity() } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
            if (cur == component) {
                notes += "读回到的当前默认桌面已经是它"
                return done("already")
            }
            // 0.4.24：全名、短名两种写法都试（个别厂商 ROM 只认短名），每试完立刻回读；cmd 路走不通不直接判失败，
            // 落到下面「清记录 + 弹选择框」回退链再试一次（以前 cmd 一失败就返回，云OS 上直接断在半路）。
            for (form in listOf(component, AdbText.shortComponent(component)).distinct()) {
                onWaiting("正在直接设默认桌面：cmd package set-home-activity $form")
                try {
                    val out = setHomeActivity(form)
                    notes += "cmd set-home-activity $form：" + (out.ifBlank { "（电视没有回话）" }.take(120))
                } catch (e: CancellationException) { throw e } catch (e: Exception) {
                    notes += "cmd set-home-activity $form 失败：" + firstLine(e.message.orEmpty()).ifBlank { "电视拒绝执行" }
                }
                val now = try { homeActivity() } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
                if (now == component) return done("cmd")
                notes += "cmd 后回读：${now ?: "未知"}"
            }
            notes += "cmd 直接设默认没成，改走「清掉旧默认记录 + 弹选择框」"
        }

        // ---- 安卓 6.x 及以下回退链（系统较新但 cmd 没设成时也落到这里）----
        // 1) 先试 cmd（个别厂商在 6 上回移植了 set-home-activity），全名、短名都试，成不成都立刻回读确认
        for (form in listOf(component, AdbText.shortComponent(component)).distinct()) {
            onWaiting("正在试直接设默认：cmd package set-home-activity $form")
            try {
                val out = shell("cmd package set-home-activity $form", 15_000).trim()
                notes += "cmd 尝试 $form：" + (out.ifBlank { "（电视没有回话）" }.take(120))
                val now = (try { preferredHome(alwaysOnly = true) } catch (e: CancellationException) { throw e } catch (e: Exception) { null })
                    ?: (try { homeActivity() } catch (e: CancellationException) { throw e } catch (e: Exception) { null })
                if (now == component) return done("cmd")
                notes += "cmd 后回读：${now ?: "未知"}"
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                notes += "cmd 尝试 $form 失败：" + firstLine(e.message.orEmpty()).ifBlank { "电视拒绝执行" }
            }
        }

        // 2) 清掉当前持有「始终」/ 当前默认桌面那些包的记录（只清记录，不禁用、不卸载任何桌面）。
        // 0.4.24：持有者不止认 preferred 那一条——把始终记录、可能选过的记录、resolve 回读到的默认桌面都收来，
        // 去重后逐个清（目标包自己绝不清单）；有 cmd 的系统先用 cmd package clear-preferred-activities，老系统再走 binder 73。
        // 以前只认 curAlways 一条，云OS 上那条没读准时旧桌面直接压着不放、选择框根本不弹，这次跳回泰坦就是这类嫌疑。
        val holderPkgs = buildList {
            curAlways?.let { add(it) }
            try { preferredHome(alwaysOnly = false)?.let { add(it) } } catch (e: CancellationException) { throw e } catch (e: Exception) { }
            try { homeActivity()?.let { add(it) } } catch (e: CancellationException) { throw e } catch (e: Exception) { }
        }.mapNotNull { AdbText.packageOfComponent(it) }
            .filter { it != component.substringBefore('/') && AdbText.isSafePackage(it) }
            .distinct()
        for (holderPkg in holderPkgs) {
            onWaiting("正在清掉旧桌面的默认记录：$holderPkg")
            if ("cmd" in features) {
                try {
                    val out = shell("cmd package clear-preferred-activities $holderPkg", 15_000).trim()
                    notes += "cmd 清旧默认 $holderPkg：" + (out.ifBlank { "（电视没有回话）" }.take(120))
                } catch (e: CancellationException) { throw e } catch (e: Exception) {
                    notes += "cmd 清旧默认 $holderPkg 失败：" + firstLine(e.message.orEmpty()).ifBlank { "电视拒绝执行" }
                }
            }
            if ("cmd" !in features && sdk > 23) {
                notes += "旧记录清不掉（这台系统没 cmd、又不是安卓 6 那条 binder 路），靠选择框选「始终」"
            }
            if (sdk in 1..23) {
                try {
                    val out = shell("service call package 73 s16 $holderPkg", 15_000)
                    val fl = firstLine(out)
                    if (out.contains("Exception") || out.contains("Permission Denial") || fl.contains("error", true)) {
                        notes += "清旧默认失败（$holderPkg）：${fl.ifBlank { "电视拒绝执行" }}"
                    } else {
                        notes += "已清掉旧桌面的默认记录（$holderPkg）" + if (fl.isNotBlank()) "：$fl" else ""
                    }
                    delay(500)
                } catch (e: CancellationException) { throw e } catch (e: Exception) {
                    notes += "清旧默认失败（$holderPkg）：" + firstLine(e.message.orEmpty()).ifBlank { "电视拒绝执行" }
                }
            }
        }
        if (holderPkgs.isEmpty()) notes += "没读到当前持有默认桌面的包（清记录这步跳过，靠选择框选「始终」）"

        // 3) 发 HOME 意图弹出系统选择框，请用户在电视上选新桌面 +「始终」；轮询 preferred 记录等用户点完
        suspend fun triggerHome() {
            try {
                val out = shell("am start -a android.intent.action.MAIN -c android.intent.category.HOME", 15_000)
                if (out.contains("Error", true) || out.contains("Exception")) {
                    try { shell("input keyevent 3", 10_000) } catch (e: CancellationException) { throw e } catch (e: Exception) { /* 下面靠轮询如实报 */ }
                }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                try { shell("input keyevent 3", 10_000) } catch (e2: CancellationException) { throw e2 } catch (e2: Exception) { /* 下面靠轮询如实报 */ }
            }
        }
        onWaiting("请看电视：弹出选择桌面时，选新桌面，再点「始终」。工具箱会一直等到它记下为止。")
        triggerHome()
        var last: String? = null
        var lastWrong: String? = null
        for (i in 0 until 25) {
            delay(3_000)
            if (i == 11) {
                onWaiting("还没等到电视记下「始终」。请看电视上的选择框：选新桌面，再点「始终」（别只点一次就退出）。")
                triggerHome()
            }
            val p = try { preferredHome(alwaysOnly = true) } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
            last = p
            if (p == component) return done("chooser")
            // 0.4.23 并联口径：cmd 存在时再用 cmd resolve 确认一次（preferred 认不出云OS 格式时它能兜住）；
            // 只认 cmd 的结果，绝不用 alwaysOnly=false 的「上次选过」记录冒充「始终」。
            if ("cmd" in features) {
                val byCmd = try { homeActivityByCmd() } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
                if (byCmd == component) {
                    notes += "preferred 记录还没认出，但 cmd resolve 已回读到它"
                    return done("chooser")
                }
            }
            // 先别因为还是旧记录就退出：厂商 ROM 可能先弹框后改记录，旧记录在用户点完前一直在；等满再如实报
            if (p != null) lastWrong = p
        }
        notes += "等了约 75 秒电视还没记下新桌面（当前始终记录：${last ?: "无"}）" +
            (lastWrong?.let { " 期间「始终」一直记的是 $it，没有改成这次要设的桌面" } ?: "")
        // 0.4.23：附一小段 preferred 原始输出（限长），下次看云OS 到底是什么格式，免得只剩一句「没记下」
        val snippet = try { preferredHomeRawSnippet() } catch (e: CancellationException) { throw e } catch (e: Exception) { "" }
        if (snippet.isNotBlank()) notes += "preferred 原始片段：$snippet"
        return HomeSetResult(false, "chooser", notes.joinToString("；"))
    }

    fun close() {
        isConnected = false
        runCatching { socket?.close() }
        pump?.cancel()
        scope.cancel()
    }

    companion object {
        /**
         * 连 [host]:[port]。首次连接 [onAuthPrompt] 被调用（界面提示「请在电视上点允许」），最多等 [timeoutMs]。
         */
        suspend fun connect(host: String, port: Int, key: RsaKey, keyName: String, onAuthPrompt: () -> Unit = {}, timeoutMs: Long = 60_000): AdbConnection {
            val s = try { Net.connect(host, port, 5000) } catch (e: CancellationException) {
                if (e is kotlinx.coroutines.TimeoutCancellationException) throw AdbException("连不上 $host:$port（超时）。" + AdbHelp.HINT) else throw e
            } catch (e: Throwable) {
                throw AdbException("连不上 $host:$port。" + AdbHelp.HINT)
            }
            val c = AdbConnection(s, s.openReadChannel(), s.openWriteChannel(autoFlush = false))
            try {
                withTimeout(timeoutMs) { c.handshake(key, keyName, onAuthPrompt) }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                c.close(); throw AdbException("等电视授权超时：请在电视上点「允许」")
            } catch (e: Throwable) {
                c.close()
                throw if (e is AdbException) e else AdbException("握手失败：" + (e.message ?: "连接被断开（电视上点了拒绝？）"))
            }
            c.isConnected = true
            c.startPump()
            return c
        }

        /** 单测：直接在给定的读写通道上跑（假设备）。 */
        internal suspend fun over(input: ByteReadChannel, output: ByteWriteChannel, key: RsaKey, keyName: String): AdbConnection {
            val c = AdbConnection(null, input, output)
            c.handshake(key, keyName) {}
            c.isConnected = true
            c.startPump()
            return c
        }
    }
}

internal inline fun <T> kotlinx.atomicfu.locks.ReentrantLock.withLockA(block: () -> T): T {
    lock()
    try { return block() } finally { unlock() }
}

/** 0.4.8：把要写进一条流的字节攒成装满 maxData 的 WRTE 再发（sync 子协议是字节流，可以跨包）。 */
internal class PacketWriter(private val s: AdbStream, size: Int) {
    private val buf = ByteArray(size)
    private var pos = 0

    suspend fun put(b: ByteArray, off: Int = 0, len: Int = b.size - off) {
        var p = off
        var left = len
        while (left > 0) {
            val n = minOf(left, buf.size - pos)
            b.copyInto(buf, pos, p, p + n)
            pos += n; p += n; left -= n
            if (pos == buf.size) flush()
        }
    }

    suspend fun flush() {
        if (pos > 0) { s.write(buf, 0, pos); pos = 0 }
    }
}
