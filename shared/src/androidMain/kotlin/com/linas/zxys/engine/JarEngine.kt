package com.linas.zxys.engine

import com.linas.zxys.data.Episode
import com.linas.zxys.data.FetchError
import com.linas.zxys.data.FetchException
import com.linas.zxys.data.JarUnavailableException
import com.linas.zxys.data.NeedsSniffingException
import com.linas.zxys.data.ParseResolver
import com.linas.zxys.data.PlayLine
import com.linas.zxys.data.Stores
import com.linas.zxys.data.SpiderEngineApi
import com.linas.zxys.data.VodClient
import com.linas.zxys.data.VodDetail
import com.linas.zxys.data.VodItem
import com.linas.zxys.data.VodSource

import android.content.Context
import android.os.Build
import android.util.Log
import com.github.catvod.crawler.Spider
import com.github.catvod.crawler.SpiderApi
import dalvik.system.DexClassLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.zip.ZipFile
import kotlin.coroutines.cancellation.CancellationException


/**
 * jar 爬虫引擎（12.2）：DexClassLoader 加载用户接口配置里的 spider jar，
 * 反射调 jar 内 com.github.catvod.spider.Init 拿 Spider 实例，再按 TVBox 方法签名调用。
 * 与 SpiderEngine 实现同一接口（SpiderEngineApi），VodScreens 按 kind 分发。
 *
 * 已知限制（与 py 引擎同款）：withTimeoutOrNull 只能放弃等待、杀不死调用线程；
 * 调用走 20 线程池 dispatcher（12.23：OK 的 largeExecutor 同款数；之前单线程排队，
 * 18 个源串行等一个线程，10 秒超时从发出就开始算，后面的源还没轮到就超时），
 * 卡住只堵爬虫队列、不堵 UI。
 * 样本 jar 是加密包：真实逻辑在 Guard 解密后的 dex 里；若盒子实测 homeContent 返回空，
 * 说明解密 dex 未生效（见 jar-engine-plan Task 8 逃生口），不要硬凑结果。
 * 两个 .so 只有 ARM，没有 x86——jar 爬虫在 BlueStacks x86 上跑不了，只能天猫魔盒 ARM 真机验。
 */
object JarEngine : SpiderEngineApi {
    // 12.23：30 秒（OK 的数；之前 20 秒）。
    private const val TIMEOUT_MS = 30_000L
    private const val MAX_JAR_BYTES = 10 * 1024 * 1024

    @Volatile
    private var appCtx: Context? = null
    // 12.23：OK 的 largeExecutor 同款 20 线程池并行跑各源（之前单线程串行排队，
    // 后面的源还没轮到就超时）；spider 实例按 (jarUrl|api|ext) 每源一个，
    // spiderCache 已是 ConcurrentHashMap，loadSpider/ensureInit 仍由 loadMutex 串行保护。
    private val engineDispatcher =
        Executors.newFixedThreadPool(20).asCoroutineDispatcher()
    // 审查第 3 条：阻塞的爬虫调用放进这个不属于调用方的作用域，调用方只 await 它的 Deferred，
    // 超时才真的生效（之前 withTimeoutOrNull 包 withContext，要等阻塞块自己返回才恢复）。
    private val engineScope = CoroutineScope(SupervisorJob() + engineDispatcher)
    private val loadMutex = Mutex()
    // 审查第 19 条：按 .so 文件路径记加载状态（之前一个全局布尔，第一个 jar 的 .so 加载后别的 jar 就不再加载）。
    private val nativeLoaded: MutableSet<String> =
        java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    // 审查第 8 条：同一个 jar 文件的下载、同一个源的实例创建各自串行（按 key 一把锁），
    // 20 个共用一个 jar 的源并发首搜时只下载一次、只 init 一次。
    private val jarDownloadLocks = ConcurrentHashMap<String, Mutex>()
    private val spiderCreateLocks = ConcurrentHashMap<String, Mutex>()

    /** jar 文件路径 → 已加载的 Init 句柄（每个 jar 的 Init.init 只调一次）。 */
    private data class JarHandle(
        val loader: DexClassLoader,
        val initClass: Class<*>,
        val initObj: Any?
    )

    // 审查第 20 条：锁外也会读，改成并发容器。
    private val handles = ConcurrentHashMap<String, JarHandle>()
    // （ConcurrentHashMap.newKeySet 要 API 24，用 newSetFromMap。）
    private val initializedJars: MutableSet<String> =
        java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    /** (jarUrl|api|ext) → 已 init 好的 Spider 实例。 */
    private val spiderCache = ConcurrentHashMap<String, Spider>()
    /** 0.4.6：加载失败的 (jarUrl|api|ext) → (时间, 错误)。冷却期内直接抛同一个错，不再重新建 ClassLoader / 跑 Init.init。
     * 蓝叠（houdini 转译）上一个 jar 起不来时，首页 / 搜索 / 分类每次调用都会重来一遍（日志里几秒一次「加载 jar 爬虫」），
     * 反复加载 dex + 原生库最终把进程拖死。 */
    private val spiderFailures = ConcurrentHashMap<String, Pair<Long, Throwable>>()
    private const val LOAD_FAIL_COOLDOWN_MS = 10 * 60 * 1000L

    /** 12.9：宿主 API 单例——建出爬虫后调 spider.initApi(spiderApi) 接线（XBPQ 的 I 字段就此接上）。 */
    private val spiderApi = SpiderApi()

    /** 只存 applicationContext，不下载、不加载（首次引擎调用时才动）。 */
    fun init(context: Context) {
        appCtx = context.applicationContext
    }

    // ---- fix11：本地代理（/proxy → jar 的 com.github.catvod.spider.Proxy.proxy(Map)）----

    /** 最近一次用到的 jar 文件路径（FongMi JarLoader 的 recent 同款：/proxy 先交给它）。 */
    @Volatile
    private var recentJarPath: String? = null
    /** jar 文件路径 → 反射拿到的静态 Proxy.proxy(Map) 方法。 */
    private val proxyMethods = ConcurrentHashMap<String, java.lang.reflect.Method>()
    /** 源 id → 爬虫实例（/proxy 带 siteKey 时找 spider.proxyLocal 用）。 */
    private val siteSpiders = ConcurrentHashMap<String, Spider>()

    /** 起本地代理并接上 handler；爬虫 init 前调（爬虫探端口时服务已在）。 */
    private fun ensureProxyServer() {
        if (LocalProxyServer.handler == null) LocalProxyServer.handler = { proxyInvoke(it) }
        LocalProxyServer.ensureStarted()
    }

    private fun proxyMethodFor(path: String, handle: JarHandle): java.lang.reflect.Method? {
        proxyMethods[path]?.let { return it }
        return try {
            val cls = handle.loader.loadClass("com.github.catvod.spider.Proxy")
            val m = cls.getMethod("proxy", Map::class.java)
            if (!Modifier.isStatic(m.modifiers)) return null
            proxyMethods[path] = m
            m
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * jar 自己若有 static port 字段（老版 spider 的 Proxy.port），顺手写成真端口；
     * 外层与 Init.loader()（Guard 解密后的内层 loader）都试，失败忽略（新版靠 do=ck 探测）。
     */
    private fun pushPortToJar(handle: JarHandle, port: Int) {
        if (port <= 0) return
        val loaders = mutableListOf<ClassLoader>(handle.loader)
        try {
            val inner = handle.initClass.getMethod("loader").invoke(null) as? ClassLoader
            if (inner != null && inner !== handle.loader) loaders.add(inner)
        } catch (_: Throwable) {
        }
        for (l in loaders) {
            try {
                val cls = l.loadClass("com.github.catvod.spider.Proxy")
                for (f in cls.declaredFields) {
                    if (!Modifier.isStatic(f.modifiers)) continue
                    if (f.name != "port" && f.name != "PORT") continue
                    f.isAccessible = true
                    when (f.type) {
                        Int::class.javaPrimitiveType -> f.setInt(null, port)
                        String::class.java -> f.set(null, port.toString())
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    /** /proxy 请求：先 siteKey 对应爬虫的 proxyLocal，再最近的 jar 的 Proxy.proxy，再其它已 init 的 jar。 */
    private fun proxyInvoke(params: MutableMap<String, String>): Array<Any?>? {
        val siteKey = params["siteKey"] ?: params["sitekey"]
        if (!siteKey.isNullOrBlank()) {
            val sp = siteSpiders[siteKey]
            if (sp != null) {
                val r = unwrapInvoke { sp.proxyLocal(params) }
                if (r != null) return r
            }
        }
        val order = LinkedHashSet<String>()
        recentJarPath?.let { order.add(it) }
        order.addAll(handles.keys)
        for (path in order) {
            if (!initializedJars.contains(path)) continue
            val handle = handles[path] ?: continue
            val m = proxyMethodFor(path, handle) ?: continue
            val r = unwrapInvoke {
                @Suppress("UNCHECKED_CAST")
                m.invoke(null, params) as? Array<Any?>
            }
            if (r != null) return r
        }
        return null
    }

    private inline fun unwrapInvoke(block: () -> Array<Any?>?): Array<Any?>? {
        return try {
            block()
        } catch (e: InvocationTargetException) {
            throw (e.cause ?: e)
        }
    }

    private fun requireContext(): Context =
        appCtx ?: throw FetchException(FetchError.Engine)

    /**
     * 真实原因一句话：异常简单类名 + message（空白折叠、截到 120 字；没 message 就只露类名）。
     * InvocationTargetException 先拆到 cause（反射包的那层壳不是原因）。
     */
    private fun shortCause(t: Throwable?): String {
        // 反射壳（InvocationTargetException）与类初始化壳（ExceptionInInitializerError）
        // 都不是原因：拆到里层才是那句 System.load 报错（12.12：DexNative 静态块失败时，
        // cause 是 ExceptionInInitializerError，不拆就只剩壳的类名、看不到 dlopen 报错）。
        var e: Throwable? = t
        if (e is InvocationTargetException) e = e.cause
        if (e is ExceptionInInitializerError && e.cause != null) e = e.cause
        e ?: return "未知原因"
        val name = e.javaClass.simpleName
        val msg = (e.message ?: "").trim().replace(Regex("\\s+"), " ").take(120)
        return if (msg.isEmpty()) name else "$name：$msg"
    }

    private fun ByteArray.toHex(): String {
        val hexChars = "0123456789abcdef"
        val sb = StringBuilder(size * 2)
        for (b in this) {
            val v = b.toInt() and 0xFF
            sb.append(hexChars[v ushr 4]).append(hexChars[v and 0x0F])
        }
        return sb.toString()
    }

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8)).toHex()

    private fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).toHex()

    /** jarUrl 可带 `;md5;` 后缀（同 spider 字段的规则）：拆出 jar URL 与期望 md5。 */
    private fun splitMd5(rawSpec: String): Pair<String, String?> {
        val idx = rawSpec.lowercase().indexOf(";md5;")
        if (idx <= 0) return rawSpec.trim() to null
        val url = rawSpec.substring(0, idx).trim()
        val md5Part = rawSpec.substring(idx + 5).trim()
        return url to md5Part.ifEmpty { null }
    }

    private fun jarFileFor(jarUrl: String): File {
        val dir = File(requireContext().filesDir, "jar").apply { mkdirs() }
        val (url, expectedMd5) = splitMd5(jarUrl)
        val cacheKey = sha256Hex("$url|${expectedMd5?.lowercase() ?: ""}")
        return File(dir, "$cacheKey.jar")
    }

    /**
     * 审查第 2 条：targetSdk 34 起，Android 14+ 的 DexClassLoader 只肯加载只读文件
     * （否则 SecurityException: Writable dex file ... is not allowed）。
     * 新下载的、命中缓存的 jar 都在加载前设成只读；设置失败不拦（老系统上本来就不要求）。
     */
    private fun markReadOnly(file: File) {
        try {
            if (file.canWrite()) file.setReadOnly()
        } catch (_: Exception) {
        }
    }

    /** 按 URL 下载并缓存 spider jar（缓存键同 SpiderEngine：sha256(url|md5)）。 */
    private suspend fun ensureJar(jarUrl: String): Result<File> {
        if (jarUrl.isBlank()) return Result.failure(FetchException(FetchError.Engine, "没有 spider 地址"))
        val file = jarFileFor(jarUrl)
        // 审查第 8 条：同一个 jar 文件同一时刻只下一次；后来的等前一个下完直接命中缓存。
        val lock = jarDownloadLocks.getOrPut(file.absolutePath) { Mutex() }
        return lock.withLock { ensureJarLocked(jarUrl, file) }
    }

    private suspend fun ensureJarLocked(jarUrl: String, file: File): Result<File> {
        val (url, expectedMd5) = splitMd5(jarUrl)
        try {
            if (file.exists() && file.length() > 0) {
                if (expectedMd5 == null || expectedMd5.equals(md5Hex(file.readBytes()), ignoreCase = true)) {
                    markReadOnly(file)
                    return Result.success(file)
                }
                file.delete()
            }
        } catch (_: Exception) {
            return Result.failure(FetchException(FetchError.Network))
        }
        // 审查第 4 条：jar 是在 App 进程内执行的代码。明文 http 下载会被中间人替换，
        // 不拦（TVBox 生态大量 http 源，拦了就全坏），只记一条警告；配置写了 md5 的照常校验。
        if (url.startsWith("http://", ignoreCase = true)) {
            Log.w("JarEngine", "spider jar 走明文 http 下载，存在被篡改风险" +
                (if (expectedMd5 == null) "（且配置未给 md5）" else "") + "：$url")
        }
        // 审查第 9 条：下载时就按上限截断（之前先整包读进内存再判大小）。
        return VodClient.fetchBytesResult(url, maxBytes = MAX_JAR_BYTES).fold(
            onSuccess = { bytes ->
                if (bytes.size > MAX_JAR_BYTES) {
                    return Result.failure(FetchException(FetchError.Parse, "jar 文件过大"))
                }
                if (expectedMd5 != null && !expectedMd5.equals(md5Hex(bytes), ignoreCase = true)) {
                    return Result.failure(FetchException(FetchError.Parse, "jar 的 md5 和配置里写的对不上"))
                }
                val tmp = File(file.parentFile, "${file.name}.tmp")
                try {
                    tmp.delete()
                    tmp.writeBytes(bytes)
                    if (!tmp.renameTo(file)) {
                        tmp.delete()
                        return Result.failure(FetchException(FetchError.Network))
                    }
                    markReadOnly(file)
                    Result.success(file)
                } catch (_: Exception) {
                    tmp.delete()
                    Result.failure(FetchException(FetchError.Network))
                }
            },
            onFailure = { Result.failure(it) }
        )
    }

    /** api 以 Guard 结尾的是 Guard 爬虫（csp_*Guard）；drpy（api 是 ./FTY/drpy2.min.js）等非 Guard 源不贴这个标签。 */
    private fun isGuardApi(api: String): Boolean =
        api.removePrefix("csp_").endsWith("Guard")

    /**
     * jar 级启动失败的统一文案（12.12：别赖到单个源头上）。
     * Guard 源：失败就是 Guard 加密的 native 关没过去，文案说清 x86 跑不了、要 ARM 设备；
     * drpy 等非 Guard 源：走同一个 jar、同一关，文案只说 jar 启动失败 + 真实原因，不贴 Guard 标签。
     * rawCause 是原始报错（System.load 那句，诊断用；没有就只留统一文案）。
     */
    private fun jarStartFailureReason(rawCause: String?, isGuard: Boolean): String {
        val raw = rawCause?.trim().orEmpty()
        val rawSuffix = if (raw.isEmpty()) "" else "（原始报错：$raw）"
        return if (isGuard) {
            "这个配置的 jar 启动失败：Guard 加密源，x86 跑不了，要 ARM 设备$rawSuffix"
        } else {
            "这个配置的 jar 启动失败" + if (raw.isEmpty()) "" else "：$raw"
        }
    }

    /** jar 里按当前 ABI 找 Guard 的 .so 条目名（assets/ 下的 *guard_v7.so / *guard_v8.so，任意前缀），没有返回 null。 */
    private fun findGuardSoEntry(jarFile: File): String? {
        val abis = Build.SUPPORTED_ABIS.toList()
        val suffix = when {
            "arm64-v8a" in abis -> "guard_v8.so"
            "armeabi-v7a" in abis -> "guard_v7.so"
            else -> return null
        }
        return try {
            ZipFile(jarFile).use { zip ->
                var found: String? = null
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val name = entries.nextElement().name
                    if (name.startsWith("assets/") && name.endsWith(suffix)) {
                        found = name
                        break
                    }
                }
                found
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 从 jar 的 zip 里按 ABI 取 Guard 的 .so，解到 filesDir/jar/lib/ 后 System.load。
     * 12.12：按前缀扫（assets/ 下的 *guard_v7.so / *guard_v8.so），不硬编码 wexguard_——
     * fan.txt 里叫 ftyguard_v7/v8.so，硬编码时 jar 明明有 .so 却报缺少 native 库（假 SKIPPED）。
     * 注意：DexNative 静态块自己会解压并 System.load，我们的 ensureNative 只是兜底/报错路径，
     * 别指望它替 DexNative 加载。
     */
    private fun ensureNative(jarFile: File): Result<Unit> {
        val abis = Build.SUPPORTED_ABIS.toList()
        if ("arm64-v8a" !in abis && "armeabi-v7a" !in abis) {
            return Result.failure(
                JarUnavailableException("当前设备没有 ARM ABI，加载不了 jar 的 native 库")
            )
        }
        val entry = findGuardSoEntry(jarFile)
            ?: return Result.failure(
                JarUnavailableException("jar 里没有可用的 native 库")
            )
        return try {
            val libDir = File(requireContext().filesDir, "jar/lib").apply { mkdirs() }
            // 审查第 19 条：.so 文件名带上 jar 的缓存键（jar 更新后同名新 .so 不会被旧文件顶替）。
            val libFile = File(libDir, jarFile.nameWithoutExtension.take(16) + "_" + entry.substringAfterLast("/"))
            if (libFile.absolutePath in nativeLoaded) return Result.success(Unit)
            if (!libFile.exists() || libFile.length() == 0L) {
                ZipFile(jarFile).use { zip ->
                    val zipEntry = zip.getEntry(entry)
                        ?: return Result.failure(
                            JarUnavailableException("jar 里没有可用的 native 库")
                        )
                    val tmp = File(libDir, libFile.name + ".tmp")
                    tmp.delete()
                    zip.getInputStream(zipEntry).use { input ->
                        tmp.outputStream().use { output -> input.copyTo(output) }
                    }
                    if (!tmp.renameTo(libFile)) {
                        tmp.delete()
                        return Result.failure(FetchException(FetchError.Engine, "native 库写盘失败"))
                    }
                }
            }
            // 审查第 2 条：解出来的 .so 同样设只读。
            markReadOnly(libFile)
            System.load(libFile.absolutePath)
            nativeLoaded.add(libFile.absolutePath)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: UnsatisfiedLinkError) {
            // 12.12：System.load 失败（x86 设备加载 ARM .so）——原始报错带回去，
            // ensureInit 会把它拼进 jar 级统一文案里，别在这里就吞成通用文案。
            Result.failure(FetchException(FetchError.Engine, shortCause(e)))
        } catch (e: Exception) {
            Result.failure(FetchException(FetchError.Engine, shortCause(e)))
        }
    }

    /** 反射调方法：static 的传 null 接收者，实例的先 new 一个实例再调（dex 没标明 static 与否，两种都接）。 */
    private fun callReflected(clazz: Class<*>, instance: Any?, name: String, vararg args: Any?): Any? {
        val argTypes = args.map { it?.javaClass ?: Any::class.java }.toTypedArray()
        val method = try {
            clazz.getMethod(name, *argTypes)
        } catch (_: NoSuchMethodException) {
            // 参数有 null 或子类型时按名字 + 参数个数 + 可赋值关系再找一次。
            // 审查第 1 条：Method.parameterCount 要 API 26（minSdk 21），改用 parameterTypes.size；
            // 这条兜底是主路（init 的实参是 Application，getMethod 精确匹配不到 init(Context)）。
            clazz.methods.firstOrNull { m ->
                if (m.name != name) return@firstOrNull false
                val types = m.parameterTypes
                types.size == args.size && types.indices.all { i ->
                    val a = args[i]
                    a == null || types[i].isPrimitive || types[i].isInstance(a)
                }
            } ?: clazz.methods.firstOrNull { it.name == name && it.parameterTypes.size == args.size }
                ?: throw NoSuchMethodException("$name(${args.size})")
        }
        val receiver = if (Modifier.isStatic(method.modifiers)) null
        else instance ?: clazz.getDeclaredConstructor().newInstance()
        return method.invoke(receiver, *args)
    }

    /** 调一次 Init.init(Context)：缺依赖类时直接报缺失的类名；失败是 native 问题时先解 .so 再重试一次。 */
    private suspend fun ensureInit(handle: JarHandle, jarFile: File, source: VodSource) {
        val key = jarFile.absolutePath
        if (initializedJars.contains(key)) return
        loadMutex.withLock {
            if (initializedJars.contains(key)) return
            val ctx = requireContext()
            // 12.12：api 以 Guard 结尾的才是 Guard 爬虫；drpy 等非 Guard 源走同一个 jar、同一关，
            // 报错只说 jar 启动失败，不贴 Guard 标签。
            val isGuard = isGuardApi(source.api)
            try {
                callReflected(handle.initClass, handle.initObj, "init", ctx)
            } catch (e: InvocationTargetException) {
                val cause = e.cause
                if (cause is NoClassDefFoundError) {
                    // 12.9：缺依赖类不是 native 问题（OK 的 jar 用 Gson/okhttp3，jar 自身不带），
                    // 别走 ensureNative 误报“缺少 native 库”，直接报缺失的类名。
                    // 12.12：DexNative 缺失是 Guard jar 的 native 关没过去（类已被 JVM 毒死），
                    // 不再写“缺少依赖类”，走 jar 级统一文案（JarUnavailableException，测试页标 SKIPPED）。
                    val missing = (cause.message ?: "").trim()
                    if (missing.contains("DexNative")) {
                        throw JarUnavailableException(jarStartFailureReason(null, isGuard))
                    }
                    throw FetchException(FetchError.Engine, "缺少依赖类：${missing.ifEmpty { "未知" }}")
                }
                if (cause is UnsatisfiedLinkError ||
                    cause is ExceptionInInitializerError
                ) {
                    // 12.12：ensureNative 也失败时，把原始原因（System.load 那句报错）拼进失败原因里，
                    // 别只留通用文案——下版蓝叠重测要读第一个 Guard 源的真实报错，才能定 x86 是死路还是有下一步。
                    val nativeError = ensureNative(jarFile).exceptionOrNull()
                    if (nativeError != null) {
                        // nativeError 是 JarUnavailableException（jar 里没 .so / 设备没 ARM ABI）时才追加说明；
                        // 是 FetchException（System.load 原始报错）时和原始 cause 是同一句，不重复。
                        val extra = if (nativeError is JarUnavailableException) {
                            "；native 加载失败：" + (nativeError.message ?: "native 库加载失败")
                        } else ""
                        throw JarUnavailableException(
                            jarStartFailureReason(shortCause(cause), isGuard) + extra
                        )
                    }
                    callReflected(handle.initClass, handle.initObj, "init", ctx)
                } else {
                    // init 里抛出来的其他异常（Error 或 RuntimeException）：别原样扔 InvocationTargetException，
                    // loadSpider 那边会把它误归成 Parse；包一层 Engine + 真实原因。
                    throw FetchException(FetchError.Engine, shortCause(cause ?: e))
                }
            }
            initializedJars.add(key)
        }
    }

    /** 建一个 jar 的加载句柄（DexClassLoader + Init 类；不调 init、不拿实例）。 */
    private fun createHandle(jarFile: File, ctx: Context): JarHandle {
        val odexDir = File(ctx.filesDir, "jar/odex").apply { mkdirs() }
        markReadOnly(jarFile)
        val loader = DexClassLoader(
            jarFile.absolutePath,
            odexDir.absolutePath,
            null,
            ctx.classLoader
        )
        val initClass = try {
            loader.loadClass("com.github.catvod.spider.Init")
        } catch (e: Exception) {
            throw FetchException(FetchError.Engine, "找不到 Init 类：" + shortCause(e))
        }
        return JarHandle(loader, initClass, null)
    }

    /**
     * 相对路径 ext 拼成绝对 URL（TVBox 同款语义）：接口 JSON 里 spider 字段的 jar 地址所在目录是基准，
     * "./jar/fan.txt" → "<jar 目录>/jar/fan.txt"；绝对 ext（http/https 开头）/ 对象 ext（JSON）/
     * 空 ext / 带 scheme 的其他形式原样不动。拼不上（jarUrl 为空或非法）就原样返回，宁可让爬虫自己报错。
     */
    private fun resolveExt(source: VodSource): String {
        val ext = source.ext.trim()
        if (ext.isEmpty()) return source.ext
        if (ext.startsWith("{")) return source.ext
        if (ext.startsWith("http://") || ext.startsWith("https://")) return source.ext
        if (ext.startsWith("/")) return source.ext
        if (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:").containsMatchIn(ext)) return source.ext
        // fix8：只有 ./ 或 ../ 开头的才是相对路径。之前别的字符串一律当相对路径拼，
        // 奶酪/光影/热播等源的加密 ext（rfOIz…、uqGL1…）被拼成 https://…/jar/rfOIz…，
        // 爬虫解不开 ext，homeContent 返回空串 → 界面报 JSONException。
        if (!ext.startsWith("./") && !ext.startsWith("../")) return source.ext
        val (jarUrl, _) = splitMd5(source.jarUrl)
        if (jarUrl.isBlank()) return source.ext
        return try {
            java.net.URI(jarUrl).resolve(ext).toString()
        } catch (_: Exception) {
            source.ext
        }
    }

    /** 建出实例后调 init + 接 initApi；init 抛的异常带上真实原因（不再扔空 detail 的 Engine 错）。 */
    private fun initSpider(spider: Spider, source: VodSource, ctx: Context): Spider {
        try {
            // 相对路径 ext 先拼到 jar 地址上再传（不然爬虫拿 "./jar/fan.txt" 当网址就炸，见 12.4 实测）。
            spider.init(ctx, resolveExt(source))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw FetchException(FetchError.Engine, "爬虫 init 失败：" + shortCause(e))
        }
        // 12.9：接宿主 API（XBPQ.initApi 里把 api 存进自己的 I 字段、再调 getPort()）。
        // 接不上也不拦——XBPQ 对 I==null 有兜底（走搜索模式 0 / C0.h.b.h 解析），只丢多线程并发与 JS 求值。
        try {
            spider.initApi(spiderApi)
        } catch (_: Exception) {
        }
        return spider
    }

    /**
     * 按 api 拿 Spider 实例（12.11 修正：这个 jar 的 Init 里根本没有 getSpider——
     * 全树 grep + Dex 方法表扫描都没有，只在另一份加密 jar（王二小那个）的 dex-out 里有；
     * OK 自己的加载器（cm1.java:54）就是直接 loadClass + 无参构造，根本不走 Init.getSpider。
     * 12.10 之前调一个不存在的方法，三个候选名全抛 NoSuchMethodException，
     * 最后扔出空 detail 的 Engine 错，114 个源全报同一句通用文案）。
     * 主路直接建爬虫类实例，Init.getSpider 只当备用（有的 jar 的 Init 带这个方法）。
     * 拿不到就报真实原因。
     */
    private fun getSpiderInstance(handle: JarHandle, source: VodSource, ctx: Context): Spider {
        val className = "com.github.catvod.spider." + source.api.removePrefix("csp_")
        var directError: Throwable? = null
        var lastError: Throwable? = null
        // 主路：直接建类实例（OK 的做法）。
        try {
            val clazz = handle.loader.loadClass(className)
            val obj = clazz.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            if (obj is Spider) return initSpider(obj, source, ctx)
            directError = ClassCastException("$className 不是 Spider 子类")
        } catch (e: CancellationException) {
            throw e
        } catch (e: NoClassDefFoundError) {
            throw e
        } catch (e: UnsatisfiedLinkError) {
            throw e
        } catch (e: ClassNotFoundException) {
            // 类名可能不对（api 与类名不完全对应）：留给备用路再试。
            directError = e
        } catch (e: Throwable) {
            // 类找到了但建不出来：备用路也救不了，直接报真实原因。
            throw FetchException(FetchError.Engine, "建爬虫实例失败：" + shortCause(e))
        }
        // 备用：Init.getSpider（有的 jar 的 Init 带这个方法；OK 这个 jar 没有）。
        val initObj = try {
            callReflected(handle.initClass, null, "get")
        } catch (_: Exception) {
            null
        }
        for (name in listOf(source.api.removePrefix("csp_"), source.api, className)) {
            if (name.isBlank()) continue
            try {
                val obj = callReflected(handle.initClass, initObj, "getSpider", name)
                if (obj is Spider) return initSpider(obj, source, ctx)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // 备用路本身不存在（NoSuchMethodException）时别盖掉主路的报错，主路的更说明问题。
                if (!(e is NoSuchMethodException && directError != null)) lastError = e
            }
        }
        throw FetchException(
            FetchError.Engine,
            "拿不到爬虫实例：" + shortCause(lastError ?: directError)
        )
    }

    /**
     * 12.51：drpy 源的 api 是 .js 文件（如 ./FTY/drpy2.min.js）——JS 爬虫引擎没接，
     * getSpiderInstance 拼出的类名是垃圾，建不出实例；直接标暂不支持，别走到
     * 下载 jar / 建实例那步，详情与搜索都显示同一句。只认 .js 后缀这个实证过的
     * 标记，不按名字含 drpy 认（有的 jar 里可能真有同名爬虫类）。
     */
    private fun isDrpyApi(api: String): Boolean {
        val a = api.substringBefore("?").trim().lowercase()
        return a.endsWith(".js") || a.contains(".js;")
    }

    /** 12.51：删掉这个 jarUrl 的缓存 jar（坏缓存重下的口）：删文件 + 清内存里的
     * 句柄与实例缓存，下次调用按原 jarUrl 重新下载。多个源共用同一个 jar 时一起
     * 清掉也无妨，用时重下；loadSpider 正在加载时等它做完再清（loadMutex 串行）。
     * 清理失败静默返回（删缓存是善后，不堵删源本身）。 */
    suspend fun deleteJarCache(jarUrl: String) {
        if (jarUrl.isBlank()) return
        try {
            val file = jarFileFor(jarUrl)
            loadMutex.withLock {
                handles.remove(file.absolutePath)
                proxyMethods.remove(file.absolutePath)
                initializedJars.remove(file.absolutePath)
                // 审查第 21 条：removeIf 要 API 24（minSdk 21，API 21–23 上 NoSuchMethodError 闪退）。
                spiderCache.keys.filter { it.startsWith("$jarUrl|") }.forEach { spiderCache.remove(it) }
                spiderFailures.keys.filter { it.startsWith("$jarUrl|") }.forEach { spiderFailures.remove(it) }
            }
            file.delete()
        } catch (_: Exception) {
        }
    }

    /** 加载 jar → 拿 Spider 实例（按 (jarUrl, api, ext) 缓存）；任何一步失败抛 FetchException/JarUnavailableException。 */
    private suspend fun loadSpider(source: VodSource): Spider {
        if (isDrpyApi(source.api)) {
            throw FetchException(FetchError.Unsupported, "这个源暂不支持：JS 爬虫（drpy）还没接")
        }
        // 0.2.1：这个 jar 上次加载时进程直接没了（原生崩溃，Java 抓不到）→ 先停用，免得一打开点播就闪退。
        if (com.linas.zxys.data.CrashLog.isBlocked("jar:" + source.jarUrl)) {
            throw JarUnavailableException("这个 jar 上次在本机加载时闪退，已暂停使用（设置 → 上次崩溃日志 → 解除停用）")
        }
        // fix11：爬虫 init / playerContent 前本地代理必须已在跑（jar 按 9978.. 探端口）。
        ensureProxyServer()
        try {
            recentJarPath = jarFileFor(source.jarUrl).absolutePath
        } catch (_: Exception) {
        }
        val cacheKey = "${source.jarUrl}|${source.api}|${source.ext}"
        spiderCache[cacheKey]?.let {
            siteSpiders[source.id] = it
            return it
        }
        recentFailure(cacheKey)?.let { throw it }
        // 审查第 8 条：同一个源并发首调时只建一个实例、只 init 一次（之前先查后放，会重复 init）。
        val createLock = spiderCreateLocks.getOrPut(cacheKey) { Mutex() }
        return createLock.withLock {
            spiderCache[cacheKey] ?: run {
                // 0.4.6：排队等锁的调用在前一个失败后不再重来
                recentFailure(cacheKey)?.let { throw it }
                // 0.2.1：原生崩溃哨兵——加载 jar（DexClassLoader + Guard .so + Init.init）期间进程死掉，下次启动能认出来
                com.linas.zxys.data.CrashLog.beginRisky("jar:" + source.jarUrl, "加载 jar 爬虫「${source.name}」")
                try {
                    loadSpiderLocked(source, cacheKey)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    // 网络（jar 没下下来）不进冷却，下次照常重试
                    if (!(e is FetchException && e.error == FetchError.Network)) {
                        spiderFailures[cacheKey] = System.currentTimeMillis() to e
                        com.linas.zxys.data.CrashLog.trail("jar 爬虫「${source.name}」加载失败，${LOAD_FAIL_COOLDOWN_MS / 60000} 分钟内不再重试：${e.javaClass.simpleName} ${e.message ?: ""}".take(200))
                    }
                    throw e
                } finally { com.linas.zxys.data.CrashLog.endRisky("jar:" + source.jarUrl) }
            }
        }
    }

    private fun recentFailure(cacheKey: String): Throwable? {
        val f = spiderFailures[cacheKey] ?: return null
        if (System.currentTimeMillis() - f.first > LOAD_FAIL_COOLDOWN_MS) { spiderFailures.remove(cacheKey); return null }
        return f.second
    }

    private suspend fun loadSpiderLocked(source: VodSource, cacheKey: String): Spider {
        val jarFile = ensureJar(source.jarUrl).getOrThrow()
        // 0.3.1：加载前先把 jar 里带的已知弹幕库路径占住；初始化窗口内出现的库视为必需（Guard 等），之后新出现的按规则挡
        try { NativeLibGuard.beforeJarLoad(jarFile) } catch (_: Throwable) { }
        NativeLibGuard.beginJarInit()
        try {
            return loadSpiderInit(source, cacheKey, jarFile)
        } finally {
            NativeLibGuard.endJarInit()
            try { NativeLibGuard.sweep(force = true) } catch (_: Throwable) { }
        }
    }

    private suspend fun loadSpiderInit(source: VodSource, cacheKey: String, jarFile: File): Spider {
        val ctx = requireContext()
        // native 失败重试时用全新 ClassLoader：类初始化失败后旧类会被 JVM 标记，不可复用。
        var lastError: Throwable? = null
        repeat(2) { attempt ->
            try {
                val handle = loadMutex.withLock {
                    if (attempt > 0) {
                        handles.remove(jarFile.absolutePath)
                        proxyMethods.remove(jarFile.absolutePath)
                        initializedJars.remove(jarFile.absolutePath)
                    }
                    handles.getOrPut(jarFile.absolutePath) { createHandle(jarFile, ctx) }
                }
                // 先调 Init.init（失败是 native 问题时里面先解 .so 再重试一次），
                // 再拿 getSpider——get() 提前调可能先触发类初始化，失败后旧类就没法用了。
                ensureInit(handle, jarFile, source)
                pushPortToJar(handle, LocalProxyServer.port)
                val spider = getSpiderInstance(handle, source, ctx)
                spiderCache[cacheKey] = spider
                siteSpiders[source.id] = spider
                return spider
            } catch (e: CancellationException) {
                throw e
            } catch (e: JarUnavailableException) {
                throw e
            } catch (e: FetchException) {
                lastError = e
            } catch (e: NoClassDefFoundError) {
                // 12.12：之前 raw Error 直接穿出 loadSpider，下面的 nativeCause 判定永远看不到它，重试是死的。
                lastError = e
            } catch (e: UnsatisfiedLinkError) {
                lastError = e
            } catch (e: Exception) {
                lastError = e
            }
            // 12.12：ensureInit 把 NoClassDefFoundError 包成了 FetchException("缺少依赖类：…")，
            // 不认这一层的话，换全新 ClassLoader 的重试永远走不到（之前就是死的）。
            // 注意：这救不了这次的失败——新 loader 里同一句 System.load 还会失败；
            // 它只对"毒死后 .so 又好了"（ensureNative 后来把 .so 加载上来了）的场景有意义。
            val nativeCause = lastError is NoClassDefFoundError ||
                lastError is UnsatisfiedLinkError ||
                (lastError as? InvocationTargetException)?.cause is NoClassDefFoundError ||
                (lastError is FetchException && lastError.error == FetchError.Engine &&
                    lastError.detail.startsWith("缺少依赖类："))
            if (attempt == 0 && nativeLoaded.isNotEmpty() && nativeCause) {
                // 换全新 ClassLoader 再试一次；第二次不管成败都按结果返回。
            } else {
                throw lastError ?: FetchException(FetchError.Engine)
            }
        }
        throw lastError ?: FetchException(FetchError.Engine)
    }

    /** 调一次 Spider 方法：30 秒超时、后台 20 线程池、异常收敛为 FetchException（绝不崩）。 */
    private suspend fun <T> callSpider(source: VodSource, block: (Spider) -> T): Result<T> {
        // 审查第 3 条：阻塞调用跑在 engineScope 里，调用方只等 Deferred；超时就放弃等待
        // （线程仍会被占住直到爬虫自己返回，结果丢弃），界面不再跟着卡。
        val deferred = engineScope.async {
            // 0.3.1：Throwable 全收（runCatching 本就收 Throwable）；调用后扫一遍 jar 新释放的原生库
            runCatching { block(loadSpider(source)) }.also { try { NativeLibGuard.sweep() } catch (_: Throwable) { } }
        }
        val raw: Result<T> = try {
            withTimeoutOrNull(TIMEOUT_MS) { deferred.await() }
        } catch (e: CancellationException) {
            deferred.cancel()
            throw e
        } ?: run {
            deferred.cancel()
            // 审查第 38 条：超时写明是爬虫没响应，别显示成“网络请求失败”。
            return Result.failure(FetchException(FetchError.Network, "爬虫 ${TIMEOUT_MS / 1000} 秒没响应"))
        }
        return raw.fold(
            onSuccess = { Result.success(it) },
            onFailure = { e ->
                if (e is CancellationException) throw e
                if (e is FetchException || e is JarUnavailableException) Result.failure(e)
                // 12.9：链接类 Error 也把真名带出来，别一律折成“解析失败”——
                // 没补的宿主类/字段/方法就报它自己的名字（类名/字段名/方法签名），按名补就行。
                else if (e is NoClassDefFoundError) {
                    // 12.12：DexNative 缺失是 Guard jar 的 native 关没过去，不再写"缺少依赖类"，
                    // 走 jar 级统一文案（JarUnavailableException，测试页标 SKIPPED，和 ensureInit 那条一致）。
                    val missing = e.message ?: "未知"
                    if (missing.contains("DexNative")) Result.failure(
                        JarUnavailableException(jarStartFailureReason(null, isGuardApi(source.api)))
                    )
                    else Result.failure(
                        FetchException(FetchError.Engine, "缺少依赖类：$missing")
                    )
                }
                else if (e is NoSuchFieldError) Result.failure(
                    FetchException(FetchError.Engine, "缺少字段：${e.message ?: "未知"}")
                )
                else if (e is NoSuchMethodError) Result.failure(
                    FetchException(FetchError.Engine, "缺少方法：${e.message ?: "未知"}")
                )
                // 12.11：其他 Error（比如 loadSpider 里漏出来的 UnsatisfiedLinkError）也带真名，
                // 别掉进下面那个无 detail 的 Parse，界面又只剩一句通用文案。
                else if (e is Error) Result.failure(
                    FetchException(FetchError.Engine, shortCause(e))
                )
                // 12.23：未知异常也带上真实原因当 detail，别再折成无 detail 的 Parse
                // 让界面只剩一句“解析失败”没法确诊。
                else Result.failure(FetchException(FetchError.Parse, shortCause(e)))
            }
        )
    }

    /** 爬虫回包的 list 数组 → VodItem（字段与 SpiderEngine.mapVodItems 同款）。 */
    private fun mapVodItems(arr: JSONArray?, sourceName: String): List<VodItem> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            VodItem(
                id = o.optString("vod_id"),
                name = o.optString("vod_name"),
                pic = o.optString("vod_pic"),
                remarks = o.optString("vod_remarks"),
                year = o.optString("vod_year"),
                sourceName = sourceName,
                typeName = ""
            )
        }
    }

    /** pagecount 接受数字或数字字符串，缺省 1。 */
    private fun parsePageCount(obj: JSONObject): Int {
        val v = obj.opt("pagecount") ?: return 1
        val n = when (v) {
            is Number -> v.toInt()
            is String -> v.trim().toIntOrNull()
            else -> null
        } ?: return 1
        return if (n < 1) 1 else n
    }

    /** fix8：爬虫回包转 JSON；空串/非 JSON 给人话，不再把 JSONException 原样甩到界面上。 */
    private fun parseSpiderJson(raw: String?, what: String): JSONObject {
        if (raw.isNullOrBlank()) throw FetchException(FetchError.Parse, "${what}返回空内容（这个源可能暂时失效）")
        return try {
            JSONObject(raw)
        } catch (_: Exception) {
            throw FetchException(FetchError.Parse, "${what}返回内容不是 JSON：" + raw.take(80))
        }
    }

    override suspend fun home(source: VodSource): Result<List<Pair<String, String>>> {
        return callSpider(source) { spider ->
            parseSpiderJson(spider.homeContent(true), "首页")
        }.map { obj ->
            val arr = obj.optJSONArray("class") ?: return@map emptyList()
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("type_id").trim()
                val name = o.optString("type_name").trim()
                if (id.isBlank() || name.isBlank()) null else id to name
            }
        }
    }

    override suspend fun browse(source: VodSource, tid: String, pg: Int): Result<Pair<List<VodItem>, Int>> {
        return callSpider(source) { spider ->
            parseSpiderJson(spider.categoryContent(tid, pg.toString(), false, HashMap()), "分类")
        }.map { obj ->
            mapVodItems(obj.optJSONArray("list"), source.name) to parsePageCount(obj)
        }
    }

    override suspend fun search(source: VodSource, wd: String): Result<List<VodItem>> {
        return callSpider(source) { spider ->
            // 12.23：搜索的 JSON 解析单独包起来，失败时把原始串前 80 字带回去确诊
            // （空串写“搜索返回空内容”）；浏览/详情的解析一行不动。
            val raw = spider.searchContent(wd, false)
            if (raw.isBlank()) throw FetchException(FetchError.Parse, "搜索返回空内容")
            try {
                JSONObject(raw)
            } catch (_: Exception) {
                throw FetchException(FetchError.Parse, "返回内容不是 JSON：" + raw.take(80))
            }
        }.map { obj ->
            mapVodItems(obj.optJSONArray("list"), source.name)
        }
    }

    override suspend fun detail(source: VodSource, vodId: String): Result<VodDetail> {
        return callSpider(source) { spider ->
            parseSpiderJson(spider.detailContent(listOf(vodId)), "详情")
        }.fold(
            onSuccess = { obj ->
                val first = obj.optJSONArray("list")?.optJSONObject(0)
                    ?: return Result.failure(FetchException(FetchError.Empty))
                VodClient.parseDetailJson(first.toString())
            },
            onFailure = { Result.failure(it) }
        )
    }

    /** parse 字段三种形态都按 SpiderEngine.isParseRequired 判：数字 1、字符串 "1"/"true"、布尔 true。 */
    private fun isParseRequired(value: Any?): Boolean = when (value) {
        is Boolean -> value
        is Number -> value.toInt() == 1
        is String -> value.trim().lowercase() in setOf("1", "true")
        else -> false
    }

    /** header 三种形态（与 SpiderEngine.parseHeaders 同款）：JSON 对象、JSON 字符串、"Key: Value" 换行文本。 */
    private fun parseHeaders(value: Any?): Map<String, String> {
        if (value == null || value == JSONObject.NULL) return emptyMap()
        if (value is JSONObject) {
            val out = mutableMapOf<String, String>()
            val keys = value.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = value.optString(k, "").trim()
                if (k.isNotBlank() && v.isNotBlank()) out[k.trim()] = v
            }
            return out
        }
        if (value is String) {
            val trimmed = value.trim()
            if (trimmed.isEmpty()) return emptyMap()
            if (trimmed.startsWith("{")) {
                try {
                    return parseHeaders(JSONObject(trimmed))
                } catch (_: Exception) {
                }
            }
            val out = mutableMapOf<String, String>()
            for (line in trimmed.lines()) {
                val clean = line.trim()
                if (clean.isEmpty()) continue
                val colon = clean.indexOf(':')
                if (colon < 0) continue
                val k = clean.substring(0, colon).trim()
                val v = clean.substring(colon + 1).trim()
                if (k.isNotEmpty() && v.isNotEmpty()) out[k] = v
            }
            return out
        }
        return emptyMap()
    }

    override suspend fun resolvePlay(source: VodSource, flag: String, playId: String): Result<Pair<String, Map<String, String>>> {
        // 0.4.17：vipFlags 传全部解析 flag 并集（之前传空表，Guard 认不出哪些线路要解析；OK 同款）。
        val vipFlags = try { ParseResolver.allFlags(Stores()) } catch (_: Exception) { emptyList() }
        val r = callSpider(source) { spider ->
            parseSpiderJson(spider.playerContent(flag, playId, vipFlags), "播放地址")
        }
        val obj = r.getOrElse { return Result.failure(it) }
        if (isParseRequired(obj.opt("parse"))) {
            // 12.51：嗅探页面地址也可能是数组（同款拆法，别 toString 糊住）。
            val pageUrl = extractPlayUrl(obj.opt("url"))
            // 0.4.17：会员站页面链接先过 type 1 解析接口，解出直链直接播；解不出来才抛嗅探走 type 0 队列。
            val hit = try { ParseResolver.tryType1(Stores(), flag, pageUrl) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            if (hit != null) return Result.success(hit)
            return Result.failure(NeedsSniffingException(pageUrl, flag))
        }
        // fix11：服务起来前算出的 127.0.0.1:-1 地址兜底改成真端口。
        val url = LocalProxyServer.fixUrl(extractPlayUrl(obj.opt("url")))
        if (url.isEmpty()) return Result.failure(FetchException(FetchError.Empty))
        return Result.success(url to parseHeaders(obj.opt("header")))
    }

    /**
     * 多行自检报告：jar 缓存、首选 ABI、native 库、Init 可用性；失败时返回原因文本，不抛异常。
     * Init 可用性只做轻量类加载探测（不调 init、不解密）。
     */
    fun selfCheck(): String {
        return try {
            val ctx = requireContext()
            val dir = File(ctx.filesDir, "jar")
            val jars = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".jar") } ?: emptyList()
            val totalBytes = jars.sumOf { it.length() }
            val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "未知"
            val nativeLine = when {
                nativeLoaded.isNotEmpty() -> "native 库：已加载"
                jars.any { hasMatchingNative(it) } -> "native 库：未加载（jar 里有匹配的 .so，首次调用时加载）"
                else -> "native 库：缺失（x86 设备跑不了 jar 爬虫）"
            }
            val initLine = run {
                val newest = jars.maxByOrNull { it.lastModified() }
                if (newest == null) {
                    "Init：无 jar 缓存（未导入 jar 源）"
                } else {
                    try {
                        // 审查第 37 条：已有句柄就复用，不再每次 new 一个 DexClassLoader；
                        // 新建前同样设只读（第 2 条，Android 14+）。
                        val existing = handles[newest.absolutePath]
                        if (existing == null) {
                            val odexDir = File(ctx.filesDir, "jar/odex").apply { mkdirs() }
                            markReadOnly(newest)
                            val loader = DexClassLoader(
                                newest.absolutePath,
                                odexDir.absolutePath,
                                null,
                                ctx.classLoader
                            )
                            loader.loadClass("com.github.catvod.spider.Init")
                        }
                        "Init：可用"
                    } catch (e: Exception) {
                        "Init：失败：${e.message ?: e.toString()}"
                    }
                }
            }
            buildString {
                appendLine("jar 缓存：${jars.size} 个文件，共 $totalBytes 字节")
                appendLine("ABI：$abi")
                appendLine(nativeLine)
                appendLine(initLine)
            }.trimEnd()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            "自检失败：${e.message ?: e.toString()}"
        }
    }

    /** jar 里有没有当前 ABI 能用的 Guard .so（只看 zip 条目名，不解压；12.12：走 findGuardSoEntry，不硬编码 wexguard_）。 */
    private fun hasMatchingNative(jarFile: File): Boolean = findGuardSoEntry(jarFile) != null
}
