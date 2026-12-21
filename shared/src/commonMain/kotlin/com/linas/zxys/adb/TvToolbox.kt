package com.linas.zxys.adb

import com.linas.zxys.data.Http
import com.linas.zxys.data.ioDispatcher
import com.linas.zxys.data.nowMs
import com.linas.zxys.data.platformCacheDir
import com.linas.zxys.data.platformFileSystem
import com.linas.zxys.net.LanScan
import io.ktor.client.plugins.timeout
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
private data class ToolboxPrefs(val key: String = "", val devices: List<AdbDevice> = emptyList(), val homeOriginal: Map<String, String> = emptyMap())

/** 要装到电视上的一个文件（本地选的 APK / 下载好的）。 */
class ApkSource(val name: String, val size: Long, val zipFile: Path? = null, val open: () -> okio.Source)

/**
 * 4期：电视工具箱总管（四端共用）——ADB 钥匙（本机 adb.json，不进仓库）、记住的设备、连接缓存、扫局域网 5555、
 * 一键装壳（从 GitHub Release 按电视 CPU 拉对应安卓 zip 解出 apk，0.4.8 起缓存）。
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

    /** 0.4.22：工具箱内置的自有电视桌面（公开仓库 zxys-tv-desktop v0.1.2 universal 包）。
     *  只存直链和校验信息，不把 APK 文件打进壳里；升级桌面时改这三项即可（大小对不上会自动重下，不会拿旧缓存冒充）。 */
    const val DESKTOP_REPO = "as836000/zxys-tv-desktop"
    const val OUR_DESKTOP_NAME = "zxys-tv-desktop-0.1.2-universal.apk"
    const val OUR_DESKTOP_URL = "https://github.com/as836000/zxys-tv-desktop/releases/download/v0.1.2/zxys-tv-desktop-0.1.2-universal.apk"
    const val OUR_DESKTOP_SIZE = 11828173L
    /** 自有桌面的 HOME 入口组件（桌面仓库清单里声明的，和包名对得上时兜底用）。 */
    const val OUR_DESKTOP_COMPONENT = "com.zxys.tvdesktop/com.zxys.tvdesktop.DesktopActivity"

    /** 0.4.29：原助手 homeowner（设备所有者 app）——工具箱「设置设备所有者」的目标组件。
     *  只改代码不内置该 APK；用户在电视上装好它（且管理员接收器已声明）后，工具箱才可把它设为设备所有者。 */
    const val HOMEOWNER_PACKAGE = "com.zxys.homeowner"
    const val HOMEOWNER_COMPONENT = "com.zxys.homeowner/com.zxys.homeowner.AdminReceiver"

    /** 0.4.29：云OS / 天猫魔盒的系统升级（OTA 自动更新）包。
     *  包名经公开教程核实：多篇天猫魔盒 M17 精简教程的 pm block/uninstall 清单都把 com.yunos.osupdate 标为
     *  「系统升级」必删项（如 ZNDS《天猫魔盒无需ROOT精简教程》、M17 阻止自动升级帖），2024 年魔盒帖亦同。
     *  界面不会直接冻：先 pm path 回读确认这台电视上确实有这个包，才出现冻结/解冻按钮（只停用不删）。
     *  本机真机未验，包名对不上的电视会如实显示「没读到」，不乱冻别的包。 */
    const val OTA_UPDATE_PACKAGE = "com.yunos.osupdate"

    /** 0.4.29：电视桌面自定义壁纸目录（桌面端按同样两个路径扫描选用，一字不差）。图片只进 static，mp4 只进 dynamic。 */
    const val WALLPAPER_STATIC_DIR = "/sdcard/ZXYS/wallpapers/static"
    const val WALLPAPER_DYNAMIC_DIR = "/sdcard/ZXYS/wallpapers/dynamic"

    enum class WallpaperKind { STATIC_IMAGE, DYNAMIC_VIDEO }

    /** 壁纸上传路由结论：Ok 带完整目标路径；Reject 带说清原因（类型不符/伪装/不支持，绝不放进错目录）。 */
    sealed interface WallpaperRoute {
        data class Ok(val kind: WallpaperKind, val dir: String, val fileName: String, val remotePath: String) : WallpaperRoute
        data class Reject(val reason: String) : WallpaperRoute
    }

    /** 桌面：某台电视装桌面之前记下的原默认桌面组件（设备 key → 组件），用于「恢复原桌面」。 */
    fun homeOriginal(deviceKey: String): String? =
        prefs().homeOriginal[deviceKey]?.takeIf { AdbText.isSafeComponent(it) }

    fun rememberHomeOriginal(deviceKey: String, component: String) {
        if (!AdbText.isSafeComponent(component)) return
        val p = prefs()
        if (p.homeOriginal[deviceKey] == component) return
        save(p.copy(homeOriginal = p.homeOriginal + (deviceKey to component)))
    }

    /** 桌面 APK 和电视明显不合时拦截（null = 先装上再说）。只看系统版本、CPU 和文件名里写明的架构。 */
    fun desktopIncompatibleReason(info: TvInfo, apkName: String): String? {
        val n = apkName.lowercase()
        if (info.sdk in 1 until MIN_TV_SDK)
            return "装不了：电视系统是安卓 ${tvRelease(info)}，桌面 APK 最低需要安卓 5.0"
        if (info.abis.isNotEmpty() && info.abis.none { it.startsWith("arm") })
            return "装不了：电视 CPU 是 ${info.abis.joinToString("/")}，多数电视桌面只有 ARM 版"
        if (n.contains("arm64-v8a") && info.abis.isNotEmpty() && TvAbi.pick(info.abis) == TvAbi.V7A)
            return "装不了：这是 arm64 桌面包，电视是 32 位（${info.abis.joinToString("/")}）"
        if (n.contains("x86_64") || n.contains("x86-64"))
            return "装不了：这是电脑（x86）包，电视一般是 ARM，请选 ARM 或通用版桌面 APK"
        return null
    }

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

    // ---------------- 一键装壳 / 从链接装 ----------------

    /**
     * Release 里一个能装到电视的安卓包。[abi] = null 表示通用包（老版本两个 ABI 都带）。
     * [versionCode] 从 Release 正文「versionCode 21」读（没有就 null，退回比 versionName）。
     */
    class ReleaseApk(val tag: String, val name: String, val url: String, val size: Long, val abi: String?, val versionCode: Int?) {
        val version: String get() = tag.removePrefix("v")
    }

    private val splitAsset = Regex("android[-_.](arm64-v8a|armeabi-v7a)\\.(zip|apk)$", RegexOption.IGNORE_CASE)
    private val universalAsset = Regex("-android(-universal)?\\.(zip|apk)$", RegexOption.IGNORE_CASE)

    /** 0.4.12：壳最低支持的电视系统（minSdk 21 = 安卓 5.0）。 */
    const val MIN_TV_SDK = 21
    /** 0.4.12：minSdk 降到 21 的第一个版本（versionCode 25 = 0.4.12）。0.4.11 及以前 minSdk 23，安卓 5.x 装不上。 */
    const val FIRST_CODE_FOR_SDK21 = 25
    const val FIRST_NAME_FOR_SDK21 = "0.4.12"

    /** 安卓 SDK → 版本号（只给提示用）。 */
    fun androidRelease(sdk: Int): String = when (sdk) {
        14, 15 -> "4.0"; 16 -> "4.1"; 17 -> "4.2"; 18 -> "4.3"; 19, 20 -> "4.4"; 21 -> "5.0"; 22 -> "5.1"; 23 -> "6.0"
        24 -> "7.0"; 25 -> "7.1"; 26 -> "8.0"; 27 -> "8.1"; 28 -> "9"; else -> if (sdk >= 29) "${sdk - 19}" else "SDK $sdk"
    }

    /** 电视系统名：优先 ro.build.version.release，没有就按 SDK 推。 */
    fun tvRelease(info: TvInfo): String = info.release.ifBlank { if (info.sdk > 0) androidRelease(info.sdk) else "未知版本" }

    /** 0.4.12：电视系统装不了壳时的原因（null = 能装）。 */
    fun unsupportedReason(info: TvInfo): String? =
        if (info.sdk in 1 until MIN_TV_SDK) "装不了：电视系统是安卓 ${tvRelease(info)}，壳最低需要安卓 5.0" else null

    /** 0.4.12：这台电视要求的最低壳版本号（安卓 5.x 只能装 0.4.12+；读不到 SDK 时不限制）。 */
    fun minCodeFor(info: TvInfo): Int? = if (info.sdk in MIN_TV_SDK until 23) FIRST_CODE_FOR_SDK21 else null

    /**
     * 0.4.8：从 Release JSON 里挑：按发布时间从新到旧，取第一个带 [abi] 安卓包（或通用包）的 Release。
     * 0.4.12：[minVersionCode] 不为空时（安卓 5.x 电视）跳过正文 versionCode 更小或没写 versionCode 的老 Release（它们 minSdk 23）。
     */
    fun pickRelease(json: String, abi: String?, minVersionCode: Int? = null): ReleaseApk? {
        val want = abi ?: TvAbi.V7A // 不知道 CPU 时用 v7a（64 位盒子一般也能跑 32 位）
        val arr = Json.parseToJsonElement(json).jsonArray.mapNotNull { it as? JsonObject }
            .filter { it["draft"]?.jsonPrimitive?.content != "true" }
            .sortedByDescending { (it["published_at"] ?: it["created_at"])?.jsonPrimitive?.content.orEmpty() }
        for (o in arr) {
            val tag = o["tag_name"]?.jsonPrimitive?.content ?: continue
            val assets = (o["assets"] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: continue
            val body = (o["body"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
            val code = Regex("versionCode\\s*[:=：]?\\s*(\\d+)").find(body)?.groupValues?.get(1)?.toIntOrNull()
            if (minVersionCode != null && (code ?: 0) < minVersionCode) continue
            fun mk(ao: JsonObject, a: String?): ReleaseApk? {
                val url = ao["browser_download_url"]?.jsonPrimitive?.content ?: return null
                return ReleaseApk(tag, ao["name"]!!.jsonPrimitive.content, url, ao["size"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L, a, code)
            }
            val split = assets.firstOrNull { a -> splitAsset.find(a["name"]?.jsonPrimitive?.content.orEmpty())?.groupValues?.get(1)?.equals(want, true) == true }
            if (split != null) return mk(split, want)
            val uni = assets.firstOrNull { a -> universalAsset.containsMatchIn(a["name"]?.jsonPrimitive?.content.orEmpty()) }
            if (uni != null) return mk(uni, null)
        }
        return null
    }

    /**
     * 本仓库最新（含预发布，按发布时间）Release 里和电视 CPU 对应的安卓包。
     * 0.4.12：[tv] 给了就按电视系统挑（安卓 5.x 只要 0.4.12+）；每种失败都抛带原因的 [AdbException]（界面显示 + 重试），不再有不出声的路径。
     */
    suspend fun latestZxys(abi: String?, tv: TvInfo? = null): ReleaseApk {
        val r = try {
            Http.rawGet("https://api.github.com/repos/$REPO/releases?per_page=20", 20_000, headers = mapOf("Accept" to "application/vnd.github+json"))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw AdbException("网络获取版本失败（连不上 GitHub：${e.message?.take(80) ?: e::class.simpleName ?: "未知错误"}）。检查手机网络后点「重试」")
        }
        return pickFromResponse(r.code, r.bytes.decodeToString(), abi, tv)
    }

    /** 0.4.12：GitHub 返回 → 安装包或带原因的异常（单独拆出来便于测试）。 */
    fun pickFromResponse(code: Int, body: String, abi: String?, tv: TvInfo? = null): ReleaseApk {
        when {
            code == 403 || code == 429 -> throw AdbException("网络获取版本失败：GitHub 暂时限制访问（同一网络每小时约 60 次），过几分钟点「重试」")
            code != 200 -> throw AdbException("网络获取版本失败（GitHub 返回 $code），稍后点「重试」")
        }
        val min = tv?.let { minCodeFor(it) }
        val rel = try { pickRelease(body, abi, min) } catch (e: Throwable) {
            throw AdbException("网络获取版本失败（GitHub 返回的内容读不懂），稍后点「重试」")
        }
        if (rel != null) return rel
        if (min != null && tv != null && pickRelease(body, abi) != null)
            throw AdbException("电视系统是安卓 ${tvRelease(tv)}，需要壳 $FIRST_NAME_FOR_SDK21 以上，GitHub 上还没找到这个版本")
        throw AdbException("GitHub 上没找到 ${abi ?: ""} 安装包")
    }

    /** 0.4.8：比电视上已装的版本。null = 电视没装。 */
    fun isUpToDate(info: TvInfo, rel: ReleaseApk): Boolean? {
        val ic = info.installedCode ?: return null
        val rc = rel.versionCode
        if (rc != null) return rc <= ic
        val iname = info.installedName ?: return false
        return InstallText.compareVersions(rel.version, iname) <= 0
    }

    private fun safeName(name: String) = name.substringAfterLast('/').substringBefore('?').ifBlank { "download.bin" }.replace(Regex("[^A-Za-z0-9._-]"), "_")

    /**
     * 0.4.23：缓存文件名。壳自己的包和内置电视桌面都是本项目发布页直链，保留原名（再点一次能命中完整缓存）。
     * 以前内置桌面走的是另一仓库，名字被加了链接哈希前缀，后面按 OUR_DESKTOP_NAME 核对入口时必然对不上。
     * 抽成纯函数是为了单测锁住「自有桌面 URL 缓存名无哈希前缀」。
     */
    internal fun cacheFileName(url: String, name: String): String {
        val base = safeName(name)
        return if (url.contains("github.com/$REPO/releases/download/") || url.contains("github.com/$DESKTOP_REPO/releases/download/")) base
        else (url.hashCode().toUInt().toString(16) + "_" + base)
    }

    /** 0.4.23：这个 APK 是不是工具箱内置的自有桌面。下载缓存名可能带哈希前缀、本地选文件也可能只是同名 → 后缀匹配，不做精确核对。 */
    fun isOurDesktopApk(name: String): Boolean = name.endsWith(OUR_DESKTOP_NAME)

    /**
     * 下载到缓存目录（0.4.8：留着不删——再点一次 / 装第二台电视直接用；没下完的 .part 下次断点续传）。
     * zip 就解出里面的 .apk。[expectedSize] > 0 时用它判断缓存是否完整。[progress] 回传 (已下, 总数, 是否来自缓存)。
     */
    suspend fun download(url: String, name: String, expectedSize: Long = -1, progress: ((Long, Long) -> Unit)? = null): ApkSource = withContext(ioDispatcher) {
        val fs = platformFileSystem()
        val dir = platformCacheDir() / "toolbox"
        fs.createDirectories(dir)
        // 链接装的随便什么名字：前面加链接的短哈希，免得同名不同文件拿错缓存（本项目发布页直链保留原名，见 cacheFileName）
        val safe = cacheFileName(url, name)
        val file = dir / safe
        val part = dir / "$safe.part"
        val have = fs.metadataOrNull(file)?.size
        if (have != null && have > 0 && (expectedSize <= 0 || have == expectedSize)) {
            progress?.invoke(have, have)
            return@withContext fromFile(file)
        }
        // 清掉别的旧包（只留这一个和它的 .part）
        runCatching { fs.list(dir).filter { it.name != safe && it.name != "$safe.part" && !it.name.startsWith(safe.removeSuffix(".zip")) }.forEach { fs.delete(it) } }
        var start = fs.metadataOrNull(part)?.size ?: 0L
        if (expectedSize > 0 && start >= expectedSize) { fs.delete(part); start = 0 }
        Http.client.prepareGet(url) {
            header("User-Agent", Http.UA)
            if (start > 0) header("Range", "bytes=$start-")
            timeout { connectTimeoutMillis = 20_000; socketTimeoutMillis = 30_000 }
        }.execute { resp ->
            val code = resp.status.value
            if (code == 416) { fs.delete(part); throw AdbException("缓存的半截文件不对，已删掉，请再点一次") }
            if (code !in 200..299) throw AdbException("下载失败（HTTP $code）")
            val resumed = code == 206 && start > 0
            if (!resumed) start = 0
            val total = resp.contentLength()?.let { it + start } ?: expectedSize
            val ch = resp.bodyAsChannel()
            val buf = ByteArray(64 * 1024)
            var got = start
            val sink = if (resumed) fs.appendingSink(part) else fs.sink(part)
            sink.buffer().use { out ->
                while (true) {
                    val n = try { ch.readAvailable(buf, 0, buf.size) } catch (e: Throwable) {
                        if (e is kotlinx.coroutines.CancellationException && e !is kotlinx.coroutines.TimeoutCancellationException) throw e
                        throw AdbException("下载中断了（已下 ${InstallText.mb(got)}，再点一次接着下）")
                    }
                    if (n < 0) break
                    if (n == 0) { if (ch.isClosedForRead) break else continue }
                    out.write(buf, 0, n)
                    got += n
                    progress?.invoke(got, total)
                }
            }
            if (total > 0 && got < total) throw AdbException("下载中断了（已下 ${InstallText.mb(got)}，再点一次接着下）")
        }
        fs.atomicMove(part, file)
        fromFile(file)
    }

    /** 本地文件（.apk 直接用；.zip 解出第一个 .apk 到缓存，解过且大小对就不再解）。 */
    fun fromFile(file: Path): ApkSource {
        val fs = platformFileSystem()
        val name = file.name
        if (!name.endsWith(".zip", true)) {
            val size = fs.metadata(file).size ?: 0L
            return ApkSource(name, size) { fs.source(file) }
        }
        val zip = fs.openZip(file)
        val apk = findApk(zip, "/".toPath()) ?: throw AdbException("压缩包里没有 apk")
        val out = file.parent!! / (safeName(apk.name))
        val want = zip.metadataOrNull(apk)?.size
        val have = fs.metadataOrNull(out)?.size
        if (want == null || have != want) {
            val tmp = file.parent!! / (safeName(apk.name) + ".tmp")
            zip.source(apk).buffer().use { src -> fs.sink(tmp).buffer().use { it.writeAll(src) } }
            fs.atomicMove(tmp, out)
        }
        val size = fs.metadata(out).size ?: 0L
        return ApkSource(apk.name, size, zipFile = file) { fs.source(out) }
    }

    private fun findApk(zip: okio.FileSystem, dir: Path): Path? {
        val list = runCatching { zip.list(dir) }.getOrDefault(emptyList())
        list.firstOrNull { it.name.endsWith(".apk", true) }?.let { return it }
        for (p in list) {
            if (zip.metadataOrNull(p)?.isDirectory == true) findApk(zip, p)?.let { return it }
        }
        return null
    }

    /** 0.4.8：安装进度（给界面拼一行字）。 */
    class Progress(val stage: Stage, val done: Long = 0, val total: Long = 0, val bytesPerSec: Double = 0.0, val note: String = "")
    enum class Stage { Transfer, Installing }

    /**
     * 装（0.4.8）：
     *  - 电视支持 cmd（安卓 7.0+）→ 流式安装（exec:cmd package install -S，不落临时文件），不认再退回推送；
     *  - 推送：maxData 小（老盒子 4K）就 4 条 sync 流并行推，盒子上拼回；否则单流、每个 WRTE 装满 maxData；
     *  - pm 报错翻成一句话 + 下一步；包损坏就删缓存。
     */
    suspend fun install(conn: AdbConnection, apk: ApkSource, onProgress: (Progress) -> Unit = {}): String = withContext(ioDispatcher) {
        installImpl(conn, apk, onProgress)
    }

    /** 0.4.10 测试 / 诊断用：最近一次安装读本地文件的次数、进度回调次数。 */
    var lastReadCalls = 0
        private set
    var lastProgressCalls = 0
        private set

    /**
     * 0.4.10「iPhone 上安装本机 APK 变慢」：0.4.9 每次只从文件读 8 KB（okio BufferedSource.read(ByteArray) 一次最多给一个 8K segment），
     * 每 8 KB 一次线程切换（withContext）+ 一次进度回调（界面重拼一行字、Compose 状态写一次），装 43 MB 是 ~5,300 次；
     * 安装协程本身跑在主线程（工具箱的 act 用界面 scope），所以每 8 KB 主线程 ↔ IO 来回两趟。iOS（Kotlin/Native）上这几样都更贵，
     * 主线程还要画界面 —— 传输被读文件这头拖慢，而不是 WiFi。现在：整个安装在 IO 线程跑；每次把缓冲读满（流式安装一次读满 maxData = 一个 WRTE，
     * 推送一次读满 64K = 一条 sync DATA）；进度最多 10 次 / 秒。
     */
    private suspend fun installImpl(conn: AdbConnection, apk: ApkSource, onProgress: (Progress) -> Unit): String {
        val opened = mutableListOf<okio.BufferedSource>()
        var reads = 0
        var cbs = 0
        val plock = kotlinx.atomicfu.locks.reentrantLock()
        fun readerAt(offset: Long): suspend (ByteArray) -> Int {
            val src = apk.open().buffer().also { opened += it }
            if (offset > 0) src.skip(offset)
            return { buf ->
                plock.withLockA { reads++ }
                var got = 0
                while (got < buf.size) {
                    val r = src.read(buf, got, buf.size - got)
                    if (r < 0) break
                    got += r
                }
                if (got == 0) -1 else got
            }
        }
        val meter = SpeedMeter()
        var lastCb = 0L
        // 安装现在在 IO 线程池跑，4K 老盒子 4 条流并行时进度回调来自不同线程：测速器 / 计数要加锁（plock）
        val transfer: (Long, Long) -> Unit = { s, t ->
            val p = plock.withLockA {
                val now = nowMs()
                val speed = meter.add(now, s)
                if (now - lastCb >= 100 || s >= t) { lastCb = now; cbs++; Progress(Stage.Transfer, s, t, speed) } else null
            }
            if (p != null) onProgress(p)
        }
        val installing = { onProgress(Progress(Stage.Installing)) }
        try {
            if (conn.canStreamInstall) {
                try {
                    return conn.installStreaming(apk.size, readerAt(0), transfer, installing)
                } catch (e: AdbStreamUnsupported) {
                    // 老 ROM 不认 -S：改推送（重新从头读）
                    onProgress(Progress(Stage.Transfer, 0, apk.size, 0.0, "换用兼容方式重新传"))
                }
            }
            val remote = "/data/local/tmp/zxys_install.apk"
            val parts = if (conn.writeChunk < 64 * 1024) 4 else 1
            conn.pushParallel(remote, apk.size, parts, ::readerAt, transfer)
            return conn.installPushed(remote, installing)
        } catch (e: AdbInstallFailure) {
            if (InstallText.isCorruptFailure(e.raw)) apk.zipFile?.let { z -> runCatching { platformFileSystem().delete(z) } }
            throw AdbException(InstallText.explainFailure(e.raw))
        } finally {
            opened.forEach { runCatching { it.close() } }
            lastReadCalls = reads
            lastProgressCalls = cbs
        }
    }

    /** 0.4.29：壁纸文件名防穿越——只取基名，非 [A-Za-z0-9._-] 的字符换下划线；结果为空、"."、".." 时拒绝（null）。 */
    fun safeWallpaperFileName(name: String): String? {
        val base = name.replace('\\', '/').substringAfterLast('/').trim()
        if (base.isBlank() || base == "." || base == "..") return null
        val safe = base.map { ch ->
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '.' || ch == '_' || ch == '-') ch else '_'
        }.joinToString("")
        return safe.takeIf { it.isNotBlank() && it != "." && it != ".." }
    }

    /** 文件头魔数认类型：JPEG/PNG/WEBP/GIF/MP4，认不出返回 null。 */
    private fun wallpaperHeadKind(head: ByteArray): String? {
        fun b(i: Int) = if (i < head.size) head[i].toInt() and 0xFF else -1
        fun txt(at: Int, text: String): Boolean {
            if (at + text.length > head.size) return false
            return text.indices.all { head[at + it] == text[it].code.toByte() }
        }
        return when {
            head.size >= 3 && b(0) == 0xFF && b(1) == 0xD8 && b(2) == 0xFF -> "JPEG"
            head.size >= 8 && b(0) == 0x89 && b(1) == 0x50 && b(2) == 0x4E && b(3) == 0x47 && b(4) == 0x0D && b(5) == 0x0A && b(6) == 0x1A && b(7) == 0x0A -> "PNG"
            head.size >= 12 && txt(0, "RIFF") && txt(8, "WEBP") -> "WEBP"
            head.size >= 4 && txt(0, "GIF8") -> "GIF"
            head.size >= 8 && txt(4, "ftyp") -> "MP4"
            else -> null
        }
    }

    private fun wallpaperExtKind(name: String): String? {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "jpg", "jpeg" -> "JPEG"
            "png" -> "PNG"
            "webp" -> "WEBP"
            "gif" -> "GIF"
            "mp4" -> "MP4"
            else -> null
        }
    }

    /**
     * 0.4.29：壁纸分类路由——扩展名和文件头魔数双路校验，两路必须一致才放行：
     * 图片（jpg/jpeg/png/webp/gif）只进 static，mp4 只进 dynamic；类型不符、伪装扩展名、其它类型一律拒绝并说清。
     */
    fun wallpaperRoute(name: String, head: ByteArray): WallpaperRoute {
        val safe = safeWallpaperFileName(name)
            ?: return WallpaperRoute.Reject("文件名不对（为空或只有目录），拒绝上传：$name")
        val extKind = wallpaperExtKind(safe)
            ?: return WallpaperRoute.Reject("不支持这个文件类型，只支持图片（jpg/png/webp/gif）和动态壁纸 mp4：$safe")
        val headKind = wallpaperHeadKind(head)
            ?: return WallpaperRoute.Reject("读不到有效文件头（文件为空或损坏），无法确认类型，拒绝上传：$safe")
        if (extKind != headKind) return WallpaperRoute.Reject(
            "文件类型对不上：扩展名像是 $extKind，实际内容像是 $headKind，已拒绝，不会放进错误的壁纸目录：$safe"
        )
        val isMp4 = headKind == "MP4"
        val dir = if (isMp4) WALLPAPER_DYNAMIC_DIR else WALLPAPER_STATIC_DIR
        return WallpaperRoute.Ok(
            if (isMp4) WallpaperKind.DYNAMIC_VIDEO else WallpaperKind.STATIC_IMAGE,
            dir, safe, "$dir/$safe",
        )
    }

    /** 读文件头 16 字节后走 [wallpaperRoute]（IO 线程）。 */
    suspend fun wallpaperRouteFor(file: ApkSource): WallpaperRoute = withContext(ioDispatcher) {
        if (file.size <= 0L) return@withContext WallpaperRoute.Reject("文件大小是 0，拒绝上传：${file.name}")
        val head = ByteArray(16)
        var got = 0
        file.open().buffer().use { src ->
            while (got < head.size) {
                val r = src.read(head, got, head.size - got)
                if (r < 0) break
                got += r
            }
        }
        wallpaperRoute(file.name, if (got == head.size) head else head.copyOf(got))
    }

    /** 解析电视回读的大小：stat 的纯数字行优先，其次 ls -l 的大小列，再次 wc -c 的首列。 */
    fun parseWallpaperRemoteSize(raw: String): Long? {
        val lines = raw.lines().map { it.trim() }.filter { it.isNotBlank() }
        lines.firstOrNull { it.matches(Regex("^\\d+$")) }?.toLongOrNull()?.let { return it }
        for (line in lines) {
            val t = line.split(Regex("\\s+"))
            if (t.size >= 5) t[4].toLongOrNull()?.let { return it }
        }
        for (line in lines) {
            val t = line.split(Regex("\\s+"))
            if (t.size == 2) t[0].toLongOrNull()?.let { return it }
        }
        return null
    }

    /**
     * 0.4.29：把壁纸推到电视桌面壁纸目录——先双路校验定目录，mkdir -p 建目录，sync 推文件（老盒子并行分段），
     * 推完在电视上 ls/stat 回读大小核对，对得上才算成功。返回串带完整目标路径和电视回读原话；任何一步失败抛 AdbException，不假装成功。
     */
    suspend fun pushWallpaper(conn: AdbConnection, file: ApkSource, onProgress: (Progress) -> Unit = {}): String =
        withContext(ioDispatcher) {
            val route = when (val r = wallpaperRouteFor(file)) {
                is WallpaperRoute.Reject -> throw AdbException(r.reason)
                is WallpaperRoute.Ok -> r
            }
            val mkdirRaw = conn.shell("mkdir -p '${route.dir}'; echo ZXYS_MK=\$?", 60_000)
            if (!mkdirRaw.contains("ZXYS_MK=0")) throw AdbException(
                "在电视上建壁纸目录失败，什么都没传。\n目标目录：${route.dir}\n电视原话：${mkdirRaw.ifBlank { "（电视没有回话）" }}"
            )
            val opened = mutableListOf<okio.BufferedSource>()
            fun readerAt(offset: Long): suspend (ByteArray) -> Int {
                val src = file.open().buffer().also { opened += it }
                if (offset > 0) src.skip(offset)
                return { buf ->
                    var got = 0
                    while (got < buf.size) {
                        val r = src.read(buf, got, buf.size - got)
                        if (r < 0) break
                        got += r
                    }
                    if (got == 0) -1 else got
                }
            }
            try {
                val parts = if (conn.writeChunk < 64 * 1024) 4 else 1
                conn.pushParallel(route.remotePath, file.size, parts, ::readerAt) { s2, t2 ->
                    onProgress(Progress(Stage.Transfer, s2, t2))
                }
            } finally {
                opened.forEach { runCatching { it.close() } }
            }
            val verify = conn.shell(
                "ls -l '${route.remotePath}'; stat -c %s '${route.remotePath}' 2>/dev/null; wc -c < '${route.remotePath}'",
                60_000,
            )
            val remoteSize = parseWallpaperRemoteSize(verify)
            if (remoteSize == null || remoteSize != file.size) throw AdbException(
                "传完了但回读核对大小对不上，没有假装成功。\n目标：${route.remotePath}\n" +
                    "应是 ${file.size} 字节，电视回读：${remoteSize ?: "没读到"}\n" +
                    "电视原话：${verify.ifBlank { "（电视没有回话）" }}"
            )
            "壁纸已上传到电视 ✓\n目标：${route.remotePath}（${file.size} 字节，已回读核对）\n" +
                "电视回读：${verify.lines().firstOrNull { it.isNotBlank() } ?: ""}"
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
