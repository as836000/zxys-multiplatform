package com.linas.zxys.adb

import com.linas.zxys.data.Http
import com.linas.zxys.data.ioDispatcher
import com.linas.zxys.data.nowMs
import com.linas.zxys.data.platformCacheDir
import com.linas.zxys.data.platformFileSystem
import com.linas.zxys.net.LanScan
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.contentLength
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer
import okio.openZip
import okio.use

@Serializable
data class AdbDevice(val host: String, val port: Int = 5555, val name: String = "", val model: String = "", val at: Long = 0) {
    val key: String get() = "$host:$port"
    val label: String get() = name.ifBlank { model.ifBlank { host } }
}

@Serializable
private data class ToolboxPrefs(val key: String = "", val devices: List<AdbDevice> = emptyList())

/** 要装到电视上的一个文件（本地选的 APK / 下载好的）。 */
class ApkSource(val name: String, val size: Long, val open: () -> okio.Source)

/**
 * 4期：电视工具箱总管（四端共用）——ADB 钥匙（本机 adb.json，不进仓库）、记住的设备、连接缓存、扫局域网 5555、
 * 一键装 ZXYS（从 GitHub Release 拉安卓 zip 解出 apk）。
 */
object TvToolbox {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private var read: () -> String? = { null }
    private var write: (String) -> Unit = {}
    var keyName: String = "zxys@device"
        private set
    private val _devices = MutableStateFlow<List<AdbDevice>>(emptyList())
    val devices: StateFlow<List<AdbDevice>> = _devices
    private val conns = mutableMapOf<String, AdbConnection>()
    private val keyLock = Mutex()
    private var cachedKey: RsaKey? = null

    const val REPO = "as836000/zxys-multiplatform"
    const val ZXYS_PACKAGE = "com.linas.tvplayer.next"

    fun init(read: () -> String?, write: (String) -> Unit, keyName: String) {
        this.read = read
        this.write = write
        this.keyName = keyName.replace(' ', '_')
        _devices.value = prefs().devices.sortedByDescending { it.at }
    }

    private fun prefs(): ToolboxPrefs = read()?.let { runCatching { json.decodeFromString(ToolboxPrefs.serializer(), it) }.getOrNull() } ?: ToolboxPrefs()
    private fun save(p: ToolboxPrefs) { runCatching { write(json.encodeToString(ToolboxPrefs.serializer(), p)) } }

    val hasKey: Boolean get() = cachedKey != null || prefs().key.isNotBlank()

    /** 本机 ADB 钥匙（第一次生成：桌面/安卓 1 秒内，iOS 纯 Kotlin 可能要十几秒）。 */
    suspend fun key(): RsaKey = keyLock.withLock {
        cachedKey?.let { return@withLock it }
        RsaKey.fromJson(prefs().key)?.let { cachedKey = it; return@withLock it }
        val k = withContext(ioDispatcher) { AdbCrypto.generate(2048) }
        save(prefs().copy(key = k.toJson()))
        cachedKey = k
        k
    }

    fun remember(d: AdbDevice) {
        val p = prefs()
        val list = (p.devices.filter { it.key != d.key } + d.copy(at = nowMs())).sortedByDescending { it.at }.take(20)
        save(p.copy(devices = list))
        _devices.value = list
    }

    fun rename(d: AdbDevice, name: String) = remember(d.copy(name = name.trim()))

    fun forget(d: AdbDevice) {
        disconnect(d)
        val p = prefs()
        val list = p.devices.filter { it.key != d.key }
        save(p.copy(devices = list))
        _devices.value = list
    }

    fun connection(d: AdbDevice): AdbConnection? = conns[d.key]?.takeIf { it.isConnected }

    suspend fun connect(d: AdbDevice, onAuthPrompt: () -> Unit = {}): AdbConnection {
        connection(d)?.let { return it }
        val c = AdbConnection.connect(d.host, d.port, key(), keyName, onAuthPrompt)
        conns[d.key] = c
        remember(d.copy(model = c.model.ifBlank { d.model }))
        return c
    }

    fun disconnect(d: AdbDevice) { conns.remove(d.key)?.close() }

    /** 扫本机 /24 网段开着 5555 的设备。 */
    suspend fun scan(port: Int = 5555, onProgress: ((Int, Int) -> Unit)? = null): List<AdbDevice> =
        LanScan.scan(port, timeoutMs = 450, onProgress = onProgress) { h -> AdbDevice(h, port) }

    /** 解析「IP」「IP:端口」或 zxys:// 深链里的 adb 地址。 */
    fun parseAddress(text: String): AdbDevice? {
        val t = text.trim().removePrefix("adb://").removePrefix("tcp:").trimEnd('/')
        val host = t.substringBefore(':')
        val port = t.substringAfter(':', "").toIntOrNull() ?: 5555
        return if (LanScan.isIpv4(host) || (host.isNotBlank() && host.contains('.'))) AdbDevice(host, port) else null
    }

    // ---------------- 一键装 ZXYS / 从链接装 ----------------

    class ReleaseApk(val tag: String, val name: String, val url: String, val size: Long)

    /** 本仓库最新（含预发布）Release 里的安卓 zip。 */
    suspend fun latestZxys(): ReleaseApk {
        val r = Http.rawGet("https://api.github.com/repos/$REPO/releases?per_page=10", 20_000, headers = mapOf("Accept" to "application/vnd.github+json"))
        if (r.code != 200) throw AdbException("读 Release 列表失败（HTTP ${r.code}）")
        val arr = Json.parseToJsonElement(r.bytes.decodeToString()).jsonArray
        for (rel in arr) {
            val o = rel.jsonObject
            if (o["draft"]?.jsonPrimitive?.content == "true") continue
            val tag = o["tag_name"]?.jsonPrimitive?.content ?: continue
            val assets = (o["assets"] as? JsonArray) ?: continue
            for (a in assets) {
                val ao = a as? JsonObject ?: continue
                val name = ao["name"]?.jsonPrimitive?.content ?: continue
                if ((name.endsWith("-android.zip") || name.endsWith(".apk"))) {
                    val url = ao["browser_download_url"]?.jsonPrimitive?.content ?: continue
                    val size = ao["size"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
                    return ReleaseApk(tag, name, url, size)
                }
            }
        }
        throw AdbException("Release 里没找到安卓包")
    }

    /** 下载到缓存目录；zip 就解出里面的 .apk。返回能装的 [ApkSource]。 */
    suspend fun download(url: String, name: String, progress: ((Long, Long) -> Unit)? = null): ApkSource = withContext(ioDispatcher) {
        val fs = platformFileSystem()
        val dir = platformCacheDir() / "toolbox"
        fs.createDirectories(dir)
        val safe = name.substringAfterLast('/').substringBefore('?').ifBlank { "download.bin" }.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val file = dir / safe
        Http.client.prepareGet(url) { header("User-Agent", Http.UA) }.execute { resp ->
            if (resp.status.value !in 200..299) throw AdbException("下载失败（HTTP ${resp.status.value}）")
            val total = resp.contentLength() ?: -1L
            val ch = resp.bodyAsChannel()
            val buf = ByteArray(64 * 1024)
            var got = 0L
            fs.sink(file).buffer().use { out ->
                while (true) {
                    val n = ch.readAvailable(buf, 0, buf.size)
                    if (n < 0) break
                    if (n == 0) { if (ch.isClosedForRead) break else continue }
                    out.write(buf, 0, n)
                    got += n
                    progress?.invoke(got, total)
                }
            }
        }
        fromFile(file)
    }

    /** 本地文件（.apk 直接用；.zip 解出第一个 .apk 到缓存）。 */
    fun fromFile(file: Path): ApkSource {
        val fs = platformFileSystem()
        val name = file.name
        if (!name.endsWith(".zip", true)) {
            val size = fs.metadata(file).size ?: 0L
            return ApkSource(name, size) { fs.source(file) }
        }
        val zip = fs.openZip(file)
        val apk = findApk(zip, "/".toPath()) ?: throw AdbException("压缩包里没有 apk")
        val out = file.parent!! / apk.name
        zip.source(apk).buffer().use { src -> fs.sink(out).buffer().use { it.writeAll(src) } }
        val size = fs.metadata(out).size ?: 0L
        return ApkSource(apk.name, size) { fs.source(out) }
    }

    private fun findApk(zip: okio.FileSystem, dir: Path): Path? {
        val list = runCatching { zip.list(dir) }.getOrDefault(emptyList())
        list.firstOrNull { it.name.endsWith(".apk", true) }?.let { return it }
        for (p in list) {
            if (zip.metadataOrNull(p)?.isDirectory == true) findApk(zip, p)?.let { return it }
        }
        return null
    }

    /** 装（读文件流推给电视再 pm install）。 */
    suspend fun install(conn: AdbConnection, apk: ApkSource, progress: ((Long, Long) -> Unit)? = null, onInstalling: () -> Unit = {}): String {
        val src = apk.open().buffer()
        try {
            return conn.install(apk.size, { buf -> withContext(ioDispatcher) { src.read(buf, 0, buf.size) } }, progress, onInstalling)
        } finally {
            runCatching { src.close() }
        }
    }

    fun cleanupDownloads() {
        runCatching { platformFileSystem().deleteRecursively(platformCacheDir() / "toolbox") }
    }

    /** 常用遥控键码。 */
    object Keys {
        const val UP = 19; const val DOWN = 20; const val LEFT = 21; const val RIGHT = 22; const val OK = 23
        const val BACK = 4; const val HOME = 3; const val MENU = 82; const val VOL_UP = 24; const val VOL_DOWN = 25
        const val MUTE = 164; const val POWER = 26; const val PLAY_PAUSE = 85; const val SETTINGS = 176; const val RECENTS = 187
    }
}
