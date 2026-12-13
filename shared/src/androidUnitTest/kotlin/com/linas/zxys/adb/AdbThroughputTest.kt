package com.linas.zxys.adb

import com.linas.zxys.net.Bytes
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.buffer
import okio.Path.Companion.toOkioPath
import java.io.DataInputStream
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 0.4.8：假 adbd 测装 APK 的吞吐（用户：老盒子装 2 分钟没装完 / 半小时失败）。
 *
 * 假设备模拟一条 WiFi 链路：所有流共用带宽 [Link.bytesPerSec]，每个 WRTE 收完后再过 [Link.rttMs] 才回 OKAY
 *（= 数据到达 + 回执回来的往返）。按协议，一条流同时只能有一个 WRTE 在路上（标准 adb 也这样），所以：
 *   时间 ≈ 大小 / 带宽 + WRTE 个数 × RTT（单流）。
 * 对比：旧推送（每条 64K 的 sync DATA 单独一个 WRTE）/ 新推送（装满 maxData）/ 4K 老盒子单流 vs 4 流并行 / 流式安装。
 * 结果写到 build/zxys-adb-bench.txt。
 */
class AdbThroughputTest {
    class Link(val rttMs: Long, val bytesPerSec: Double)

    /** 假 adbd：sync（存文件）、shell（cat 拼接 / pm install / rm / ls / getprop）、exec:cmd package install -S。 */
    private class FakeAdbd(val maxData: Int, val features: String, val link: Link) : AutoCloseable {
        val ss = ServerSocket(0)
        val files = ConcurrentHashMap<String, ByteArray>()
        val installed = ConcurrentHashMap<String, ByteArray>()
        @Volatile var wrteFromHost = 0L
        @Volatile var maxPayloadSeen = 0
        private val sched = Executors.newScheduledThreadPool(2)
        private var linkFreeAtNs = 0L
        private val t: Thread

        init {
            t = thread(isDaemon = true) { runCatching { ss.accept().use { serve(it) } } }
        }

        override fun close() { runCatching { ss.close() }; sched.shutdownNow() }

        private fun serve(s: Socket) {
            s.tcpNoDelay = true
            val inp = DataInputStream(s.getInputStream().buffered(1 shl 20))
            val out = s.getOutputStream()
            val outLock = Any()
            fun send(m: AdbMessage) = synchronized(outLock) { out.write(m.encode()); out.flush() }
            fun read(): AdbMessage {
                val h = ByteArray(24); inp.readFully(h)
                val p = AdbMessage.parseHeader(h)
                val d = ByteArray(p[3]); inp.readFully(d)
                if (AdbMessage.checksum(d) != Bytes.readLe32(h, 16)) error("checksum")
                return AdbMessage(p[0], p[1], p[2], d)
            }
            check(read().command == Adb.A_CNXN)
            send(AdbMessage(Adb.A_CNXN, Adb.VERSION, maxData, Adb.cstr("device::ro.product.name=fake;ro.product.model=FakeBox;ro.product.device=fake;features=$features")))

            class St(val remote: Int, val service: String) {
                val buf = java.io.ByteArrayOutputStream()
                var syncPath = ""; val file = java.io.ByteArrayOutputStream(); var execWant = -1L
            }
            val streams = HashMap<Int, St>()
            var nextId = 1000
            fun reply(st: St, local: Int, text: String, close: Boolean = true) {
                if (text.isNotEmpty()) send(AdbMessage(Adb.A_WRTE, local, st.remote, text.encodeToByteArray()))
                if (close) send(AdbMessage(Adb.A_CLSE, local, st.remote))
            }
            fun shell(cmd: String): String {
                val outText = StringBuilder()
                for (part in cmd.split(';').map { it.trim() }) {
                    when {
                        part.startsWith("cat ") && part.contains(" > ") -> {
                            val srcs = part.removePrefix("cat ").substringBefore(" > ").trim().split(' ')
                            val dst = part.substringAfter(" > ").trim()
                            val bo = java.io.ByteArrayOutputStream(); srcs.forEach { bo.write(files[it] ?: ByteArray(0)) }
                            files[dst] = bo.toByteArray()
                        }
                        part.startsWith("echo ZXYS_CAT=") -> outText.append("ZXYS_CAT=0\n")
                        part.startsWith("ls -l ") -> { val f = part.removePrefix("ls -l ").trim(); outText.append("-rw-rw-rw- 1 shell shell ${files[f]?.size ?: 0} 2026-12-13 12:00 ${f.substringAfterLast('/')}\n") }
                        part.startsWith("rm -f") -> part.removePrefix("rm -f").trim().split(' ').forEach { files.remove(it) }
                        part.startsWith("pm install -r ") -> {
                            val f = part.removePrefix("pm install -r ").substringBefore(" >").trim()
                            files[f]?.let { installed["pm"] = it }
                        }
                        part.startsWith("echo ZXYS_EXIT=") -> {}
                        part.startsWith("cat /data/local/tmp/zxys_install.log") -> outText.append("Success\nZXYS_EXIT=0\n")
                    }
                }
                return outText.toString()
            }

            while (true) {
                val m = try { read() } catch (_: Throwable) { return }
                when (m.command) {
                    Adb.A_OPEN -> {
                        val svc = m.data.decodeToString().trimEnd('\u0000')
                        val local = nextId++
                        val st = St(m.arg0, svc)
                        streams[local] = st
                        send(AdbMessage(Adb.A_OKAY, local, m.arg0))
                        if (svc.startsWith("shell:")) reply(st, local, shell(svc.removePrefix("shell:")))
                        if (svc.startsWith("exec:cmd package install")) st.execWant = svc.substringAfter("-S ").trim().toLong()
                    }
                    Adb.A_WRTE -> {
                        val local = m.arg1
                        val st = streams[local] ?: continue
                        wrteFromHost++
                        maxPayloadSeen = maxOf(maxPayloadSeen, m.data.size)
                        check(m.data.size <= maxData) { "WRTE ${m.data.size} > maxData $maxData（真盒子会断开）" }
                        // 链路：共享带宽 + 往返后回 OKAY
                        val now = System.nanoTime()
                        val done = synchronized(this) {
                            val start = maxOf(now, linkFreeAtNs)
                            val end = start + (m.data.size / link.bytesPerSec * 1e9).toLong()
                            linkFreeAtNs = end; end
                        }
                        val delayNs = (done - now) + link.rttMs * 1_000_000
                        val remote = st.remote
                        var finished: String? = null
                        if (st.service == "sync:") {
                            st.buf.write(m.data)
                            val b = st.buf.toByteArray(); var p = 0
                            while (p + 8 <= b.size) {
                                val id = b.copyOfRange(p, p + 4).decodeToString(); val len = Bytes.readLe32(b, p + 4)
                                if (id == "DONE") { files[st.syncPath] = st.file.toByteArray(); finished = "sync"; p += 8; break }
                                if (id == "QUIT") { p += 8; continue }
                                if (p + 8 + len > b.size) break
                                if (id == "SEND") st.syncPath = b.copyOfRange(p + 8, p + 8 + len).decodeToString().substringBeforeLast(',')
                                if (id == "DATA") st.file.write(b, p + 8, len)
                                p += 8 + len
                            }
                            st.buf.reset(); st.buf.write(b, p, b.size - p)
                        } else if (st.execWant >= 0) {
                            st.file.write(m.data)
                            if (st.file.size().toLong() >= st.execWant) { installed["stream"] = st.file.toByteArray(); finished = "exec" }
                        }
                        val f = finished
                        sched.schedule({
                            runCatching {
                                send(AdbMessage(Adb.A_OKAY, local, remote))
                                if (f == "sync") send(AdbMessage(Adb.A_WRTE, local, remote, AdbSyncMsg.header("OKAY", 0)))
                                if (f == "exec") { send(AdbMessage(Adb.A_WRTE, local, remote, "Success\n".encodeToByteArray())); send(AdbMessage(Adb.A_CLSE, local, remote)) }
                            }
                        }, delayNs, TimeUnit.NANOSECONDS)
                    }
                    Adb.A_OKAY -> {}
                    Adb.A_CLSE -> { streams.remove(m.arg1) }
                }
            }
        }
    }

    private class Row(val name: String, val maxData: Int, val wrte: Long, val ms: Long, val maxPayload: Int)

    private val size = 43_253_784 // 0.4.7 armeabi-v7a apk 的大小
    private val apk: File by lazy {
        File.createTempFile("bench", ".apk").apply {
            deleteOnExit()
            val r = java.util.Random(7); val b = ByteArray(size); r.nextBytes(b); writeBytes(b)
        }
    }
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun run(name: String, maxData: Int, features: String, link: Link, block: suspend (AdbConnection, ApkSource) -> Unit): Pair<Row, FakeAdbd> = runBlocking {
        val dev = FakeAdbd(maxData, features, link)
        val key = platformRsaGenerate(2048)!!
        val conn = AdbConnection.connect("127.0.0.1", dev.ss.localPort, key, "zxys@bench", timeoutMs = 10_000)
        val src = ApkSource(apk.name, apk.length()) { FileSystem.SYSTEM.source(apk.toOkioPath()) }
        val t0 = System.nanoTime()
        block(conn, src)
        val ms = (System.nanoTime() - t0) / 1_000_000
        val row = Row(name, maxData, conn.wrteCount, ms, dev.maxPayloadSeen)
        conn.close(); dev.close()
        row to dev
    }

    /** 0.4.7 的推送写法：每条 sync DATA 单独一个 WRTE、各等一次 OKAY；okio read 一次最多给 8K（一个 segment），所以实际每 8K 一个来回。 */
    private suspend fun legacyPush(conn: AdbConnection, apk: ApkSource, remote: String) {
        val s = conn.open("sync:")
        s.write(AdbSyncMsg.make("SEND", "$remote,33188".encodeToByteArray()))
        val src = okio.Buffer().apply { apk.open().use { writeAll(it) } }
        val buf = ByteArray(Adb.SYNC_DATA_MAX)
        while (true) {
            val n = src.read(buf, 0, buf.size); if (n <= 0) break
            s.write(AdbSyncMsg.header("DATA", n) + buf.copyOf(n))
        }
        s.write(AdbSyncMsg.header("DONE", 0))
        s.readExactly(8)
        s.close()
    }

    @Test
    fun benchAndCorrectness() {
        val want = sha(apk.readBytes())
        val rows = ArrayList<Row>()
        // 新盒子（安卓 7+）：maxData 256K。链路 50 MB/s、RTT 2ms（缩小比例跑得快；真实时间按 WRTE 个数换算，见文末）
        val fast = Link(2, 50e6)
        run("0.4.7 推送（okio 每次只读 8K → 每 8K 一个 WRTE）", 256 * 1024, "shell_v2", fast) { c, a -> legacyPush(c, a, "/data/local/tmp/old.apk") }.let { (r, d) ->
            rows += r; assertEquals(want, sha(d.files["/data/local/tmp/old.apk"]!!))
        }
        run("0.4.8 推送 + pm install（装满 256K）", 256 * 1024, "shell_v2", fast) { c, a -> TvToolbox.install(c, a) }.let { (r, d) ->
            rows += r; assertEquals(want, sha(d.installed["pm"]!!)); assertEquals(256 * 1024, r.maxPayload)
        }
        run("0.4.8 流式 cmd package install -S", 256 * 1024, "shell_v2,cmd", fast) { c, a -> TvToolbox.install(c, a) }.let { (r, d) ->
            rows += r; assertEquals(want, sha(d.installed["stream"]!!))
        }
        // 老盒子（安卓 6）：maxData 4K、没有 cmd。RTT 1ms（真实 WiFi 一般 3～20ms）
        val slow = Link(1, 50e6)
        run("4K 老盒子 单流（= 0.4.7 / 标准 adb）", 4096, "", slow) { c, a ->
            val b = okio.Buffer().apply { a.open().use { writeAll(it) } }
            val rd: suspend (ByteArray) -> Int = { buf -> b.read(buf, 0, buf.size) }
            c.install(a.size, rd)
        }.let { (r, d) ->
            rows += r; assertEquals(want, sha(d.installed["pm"]!!))
        }
        run("4K 老盒子 0.4.8（4 条 sync 流并行 + cat）", 4096, "", slow) { c, a -> TvToolbox.install(c, a) }.let { (r, d) ->
            rows += r; assertEquals(want, sha(d.installed["pm"]!!)); assertTrue(r.maxPayload <= 4096)
        }

        val sb = StringBuilder("ZXYS 0.4.8 fake-adbd bench, APK $size bytes\n")
        rows.forEach { sb.append(String.format("%-40s maxData=%7d  WRTE=%6d  time=%6d ms  maxPayload=%d\n", it.name, it.maxData, it.wrte, it.ms, it.maxPayload)) }
        println(sb)
        File("build").mkdirs(); File("build/zxys-adb-bench.txt").writeText(sb.toString())

        val old = rows[0]; val new = rows[1]; val stream = rows[2]; val k4 = rows[3]; val k4p = rows[4]
        // 256K：WRTE 个数降到约 1/4（43MB/256K ≈ 165 vs 43MB/64K ≈ 660）
        assertTrue(new.wrte * 3 < old.wrte, "新推送 WRTE ${new.wrte} 应远少于旧 ${old.wrte}")
        assertTrue(stream.wrte <= new.wrte + 2)
        // 4K：单流每 4K 一个来回（≈10.6k），并行 4 流后总耗时明显变短
        assertTrue(k4.wrte > 10_000)
        assertTrue(k4p.ms * 2 < k4.ms, "4 流并行 ${k4p.ms}ms 应明显快于单流 ${k4.ms}ms")
    }

    /**
     * 0.4.10：「iPhone 安装本机 APK 变慢」对照。0.4.9 的读法：安装协程在主线程（工具箱 act 的界面 scope，这里用 runBlocking 的单线程模拟），
     * 每次 okio read 只拿 8K、每次 withContext(IO) 来回一趟、每次都回调进度（界面重拼字符串）。0.4.10：整段在 IO 线程、一次读满缓冲、进度 ≤10 次/秒。
     * 两种来源都测：一键装下载到缓存的 zip 解出的 apk（fromFile(zip)）和「本机 APK」（fromFile(apk)）—— 两条路现在走同一个 install。
     */
    private suspend fun install049(conn: AdbConnection, apk: ApkSource, onCb: () -> Unit) {
        val opened = mutableListOf<okio.BufferedSource>()
        fun readerAt(offset: Long): suspend (ByteArray) -> Int {
            val src = apk.open().buffer().also { opened += it }
            if (offset > 0) src.skip(offset)
            return { buf -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { readCalls049++; src.read(buf, 0, buf.size) } }
        }
        val transfer: (Long, Long) -> Unit = { s, t -> onCb(); "正在传输 · ${s * 100 / t}% · ${s / 1e6} MB".length }
        try {
            if (conn.canStreamInstall) { conn.installStreaming(apk.size, readerAt(0), transfer, {}); return }
            val remote = "/data/local/tmp/zxys_install.apk"
            conn.pushParallel(remote, apk.size, if (conn.writeChunk < 64 * 1024) 4 else 1, ::readerAt, transfer)
            conn.installPushed(remote, {})
        } finally { opened.forEach { runCatching { it.close() } } }
    }
    private var readCalls049 = 0

    @Test
    fun localApkVsDownloadReadPath() {
        val want = sha(apk.readBytes())
        val dir = java.nio.file.Files.createTempDirectory("tb").toFile()
        val local = File(dir, "picked.apk").apply { writeBytes(apk.readBytes()) }
        val zip = File(dir, "ZXYS-Next-0.4.10-android-armeabi-v7a.zip").apply {
            java.util.zip.ZipOutputStream(outputStream()).use { z -> z.putNextEntry(java.util.zip.ZipEntry("ZXYS-Next-0.4.10.apk")); z.write(apk.readBytes()); z.closeEntry() }
        }
        val sources = listOf("本机 APK" to { TvToolbox.fromFile(local.toOkioPath()) }, "一键装缓存" to { TvToolbox.fromFile(zip.toOkioPath()) })
        val fast = Link(2, 50e6)
        val slow = Link(1, 50e6)
        val sb = StringBuilder("ZXYS 0.4.10 local-APK read path bench, APK $size bytes\n")
        for ((srcName, mk) in sources) {
            for ((boxName, md, feat, link) in listOf(
                listOf("256K 新盒子 流式", 256 * 1024, "shell_v2,cmd", fast),
                listOf("4K 老盒子 4 流", 4096, "", slow),
            ).map { Quad(it[0] as String, it[1] as Int, it[2] as String, it[3] as Link) }) {
                var cbOld = 0
                readCalls049 = 0
                val dev1 = FakeAdbd(md, feat, link)
                val key = platformRsaGenerate(2048)!!
                val (msOld, okOld) = runBlocking {
                    val c = AdbConnection.connect("127.0.0.1", dev1.ss.localPort, key, "zxys@bench", timeoutMs = 10_000)
                    val a = mk()
                    val t0 = System.nanoTime(); install049(c, a) { cbOld++ }; val ms = (System.nanoTime() - t0) / 1_000_000
                    c.close(); ms to sha((dev1.installed["stream"] ?: dev1.installed["pm"])!!)
                }
                dev1.close()
                val readsOld = readCalls049
                val dev2 = FakeAdbd(md, feat, link)
                var cbNew = 0
                val (msNew, okNew) = runBlocking {
                    val c = AdbConnection.connect("127.0.0.1", dev2.ss.localPort, key, "zxys@bench", timeoutMs = 10_000)
                    val a = mk()
                    val t0 = System.nanoTime(); TvToolbox.install(c, a) { cbNew++ }; val ms = (System.nanoTime() - t0) / 1_000_000
                    c.close(); ms to sha((dev2.installed["stream"] ?: dev2.installed["pm"])!!)
                }
                dev2.close()
                assertEquals(want, okOld); assertEquals(want, okNew)
                assertTrue(TvToolbox.lastReadCalls * 3 < readsOld, "$srcName/$boxName reads ${TvToolbox.lastReadCalls} vs $readsOld")
                assertTrue(cbNew * 5 < cbOld, "$srcName/$boxName callbacks $cbNew vs $cbOld")
                sb.append(String.format("%-8s %-14s 0.4.9: reads=%6d progress=%6d time=%6d ms | 0.4.10: reads=%5d progress=%4d time=%6d ms\n",
                    srcName, boxName, readsOld, cbOld, msOld, TvToolbox.lastReadCalls, cbNew, msNew))
            }
        }
        println(sb)
        File("build").mkdirs(); File("build/zxys-adb-bench-0410.txt").writeText(sb.toString())
    }
    private data class Quad(val a: String, val b: Int, val c: String, val d: Link)

    @Test
    fun tvInfoAndAbiPick() {
        val out = "ZX_SDK=25\nZX_REL=7.1.2\nZX_ABILIST=armeabi-v7a,armeabi\nZX_ABI=armeabi-v7a\nZX_ABI2=armeabi\n" +
            "Packages:\n  Package [com.linas.tvplayer.next] (abc):\n    versionCode=20 minSdk=23 targetSdk=34\n    versionName=0.4.7\nZX_END\n"
        val i = TvAbi.parseInfo(out)
        assertEquals(25, i.sdk); assertEquals(20, i.installedCode); assertEquals("0.4.7", i.installedName)
        assertEquals(TvAbi.V7A, TvAbi.pick(i.abis)) // 64 位内核 + 32 位系统：abilist 只有 32 位 → v7a
        assertEquals(TvAbi.V8A, TvAbi.pick(listOf("arm64-v8a", "armeabi-v7a", "armeabi")))
        assertEquals(TvAbi.V7A, TvAbi.pick(listOf("x86", "armeabi-v7a")))
        val none = TvAbi.parseInfo("ZX_SDK=23\nZX_REL=6.0\nZX_ABILIST=\nZX_ABI=armeabi-v7a\nZX_ABI2=armeabi\nZX_END")
        assertEquals(null, none.installedCode); assertEquals(TvAbi.V7A, TvAbi.pick(none.abis))
    }

    @Test
    fun pickReleaseByAbiAndDate() {
        // GitHub 列表顺序不一定按日期；0.4.2 只有通用包（旧逻辑匹配 -android.zip 会一直选到它）
        val json = """[
          {"tag_name":"v0.4.2","draft":false,"published_at":"2026-12-11T11:53:00Z","body":"","assets":[{"name":"ZXYS-Next-0.4.2-android.zip","size":85044375,"browser_download_url":"https://github.com/as836000/zxys-multiplatform/releases/download/v0.4.2/ZXYS-Next-0.4.2-android.zip"}]},
          {"tag_name":"v0.4.8","draft":false,"published_at":"2026-12-13T08:00:00Z","body":"versionCode 21 ...","assets":[
            {"name":"ZXYS-Next-0.4.8-android-arm64-v8a.zip","size":42900000,"browser_download_url":"https://x/v8a.zip"},
            {"name":"ZXYS-Next-0.4.8-android-armeabi-v7a.zip","size":42500000,"browser_download_url":"https://x/v7a.zip"},
            {"name":"ZXYS-Next-0.4.8-windows.zip","size":1,"browser_download_url":"https://x/w.zip"}]},
          {"tag_name":"v0.4.9","draft":true,"published_at":"2026-12-14T08:00:00Z","body":"","assets":[{"name":"ZXYS-Next-0.4.9-android-armeabi-v7a.zip","size":1,"browser_download_url":"https://x/d.zip"}]},
          {"tag_name":"v0.4.7","draft":false,"published_at":"2026-12-12T11:46:00Z","body":"","assets":[{"name":"ZXYS-Next-0.4.7-android-armeabi-v7a.zip","size":2,"browser_download_url":"https://x/7.zip"}]}
        ]"""
        val v7 = TvToolbox.pickRelease(json, TvAbi.V7A)!!
        assertEquals("v0.4.8", v7.tag); assertEquals("https://x/v7a.zip", v7.url); assertEquals(21, v7.versionCode); assertEquals(TvAbi.V7A, v7.abi)
        val v8 = TvToolbox.pickRelease(json, TvAbi.V8A)!!
        assertEquals("https://x/v8a.zip", v8.url)
        val tvOld = TvInfo(25, "7.1", listOf("armeabi-v7a"), 20, "0.4.7")
        assertEquals(false, TvToolbox.isUpToDate(tvOld, v7))
        assertEquals(true, TvToolbox.isUpToDate(tvOld.copy(installedCode = 21, installedName = "0.4.8"), v7))
        assertEquals(null, TvToolbox.isUpToDate(tvOld.copy(installedCode = null, installedName = null), v7))
        assertTrue(InstallText.compareVersions("0.4.10", "0.4.9") > 0)
        assertTrue(InstallText.explainFailure("Failure [INSTALL_FAILED_VERSION_DOWNGRADE]").contains("卸载"))
        assertTrue(InstallText.explainFailure("Failure [INSTALL_FAILED_NO_MATCHING_ABIS: x]").contains("CPU"))
    }
}
