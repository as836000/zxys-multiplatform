package com.linas.tvplayer.next

import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.AudioManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.linas.zxys.App
import com.linas.zxys.platform.AppLifecycle
import com.linas.zxys.platform.DeviceControls
import okio.source

class MainActivity : ComponentActivity() {
    private var isTv = false
    /** 4期：电视工具箱选 APK（系统文件选择器）。 */
    private var pickWaiter: kotlinx.coroutines.CompletableDeferred<android.net.Uri?>? = null
    private val pickLauncher = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        pickWaiter?.complete(uri)
        pickWaiter = null
    }
    // 外挂字幕选择（系统选择器）
    private var subWaiter: kotlinx.coroutines.CompletableDeferred<android.net.Uri?>? = null
    private val subLauncher = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        subWaiter?.complete(uri); subWaiter = null
    }
    // 0.4.29：工具箱上传壁纸选文件（图片 / mp4，系统选择器）
    private var wallpaperWaiter: kotlinx.coroutines.CompletableDeferred<android.net.Uri?>? = null
    private val wallpaperLauncher = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        wallpaperWaiter?.complete(uri); wallpaperWaiter = null
    }
    // 本地文件导入音源脚本（.js / .json 多选，系统选择器；取消回空列表）
    private var scriptWaiter: kotlinx.coroutines.CompletableDeferred<List<android.net.Uri>>? = null
    private val scriptLauncher = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        scriptWaiter?.complete(uris); scriptWaiter = null
    }
    private fun displayName(uri: android.net.Uri): String = runCatching {
        contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull().orEmpty()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        // 0.4.6：刘海 / 打孔屏横屏全屏播放时画面铺进刘海一侧（同 fix16 Immersive：SHORT_EDGES；安卓 11+ 用 ALWAYS），
        // 不然系统把刘海那条让出来 → 横屏左边一块黑、画面不居中
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            try {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode = if (android.os.Build.VERSION.SDK_INT >= 30)
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            } catch (_: Throwable) { }
        }
        super.onCreate(savedInstanceState)
        isTv = isTelevision()
        installDeviceControls()
        installFilePicker()
        installWallpaperPicker()
        installSubtitlePicker()
        installScriptPicker()
        installSelfUpdate()
        handleIntent(intent)
        setContent { App(isTv = isTv) }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    /** zxys://connect?... （手机相机扫电视上的二维码）。 */
    private fun handleIntent(i: android.content.Intent?) {
        val d = i?.data ?: return
        if (d.scheme == "zxys") com.linas.zxys.platform.DeepLinks.handle(d.toString())
    }

    /**
     * 4期 / 0.4.9：工具箱「安装本机 APK」——系统文件选择器（ACTION_OPEN_DOCUMENT），按 ContentResolver 流直接推给电视
     * （.apk 不先拷一份；.zip 才拷到缓存解出 apk）。电视盒子常没有文件选择器 → 提示到手机 / 电脑上装。
     */
    private fun installFilePicker() {
        com.linas.zxys.platform.FilePicker.pickApk = pick@{
            val waiter = kotlinx.coroutines.CompletableDeferred<android.net.Uri?>()
            var noPicker = false
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                pickWaiter?.complete(null)
                pickWaiter = waiter
                try {
                    pickLauncher.launch(arrayOf("application/vnd.android.package-archive", "application/zip", "application/octet-stream", "*/*"))
                } catch (_: android.content.ActivityNotFoundException) {
                    noPicker = true
                    waiter.complete(null)
                } catch (_: Throwable) {
                    waiter.complete(null)
                }
            }
            if (noPicker) throw com.linas.zxys.adb.AdbException("这台设备没有系统文件选择器（电视盒子常见），请用手机或电脑上的壳工具箱装")
            val uri = waiter.await() ?: return@pick null
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                var name = "picked.apk"
                var size = -1L
                runCatching {
                    contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE), null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            c.getString(0)?.let { name = it }
                            if (!c.isNull(1)) size = c.getLong(1)
                        }
                    }
                }
                if (name.endsWith(".apk", true) && size > 0) {
                    // 直接按流读（安装时按需要重新打开、跳到断点）
                    return@withContext com.linas.zxys.adb.ApkSource(name, size) {
                        val input = contentResolver.openInputStream(uri) ?: throw com.linas.zxys.adb.AdbException("读不了这个文件（权限已失效，请重新选择）")
                        input.source()
                    }
                }
                val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_").let { if (it.endsWith(".apk", true) || it.endsWith(".zip", true)) it else "$it.apk" }
                val dir = java.io.File(cacheDir, "toolbox/local").apply { mkdirs() }
                val f = java.io.File(dir, safe)
                contentResolver.openInputStream(uri)?.use { input -> f.outputStream().use { input.copyTo(it) } } ?: return@withContext null
                com.linas.zxys.adb.TvToolbox.fromFile(okio.Path.Companion.run { f.absolutePath.toPath() })
            }
        }
    }

    /** 0.4.29：工具箱「上传壁纸到电视」——系统文件选择器选图片 / mp4，类型在工具箱里按扩展名+文件头双校验。 */
    private fun installWallpaperPicker() {
        com.linas.zxys.platform.FilePicker.pickWallpaperFile = pickWall@{
            val waiter = kotlinx.coroutines.CompletableDeferred<android.net.Uri?>()
            var noPicker = false
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                wallpaperWaiter?.complete(null)
                wallpaperWaiter = waiter
                try {
                    wallpaperLauncher.launch(arrayOf("image/jpeg", "image/png", "image/webp", "image/gif", "video/mp4", "*/*"))
                } catch (_: android.content.ActivityNotFoundException) {
                    noPicker = true
                    waiter.complete(null)
                } catch (_: Throwable) {
                    waiter.complete(null)
                }
            }
            if (noPicker) throw com.linas.zxys.adb.AdbException("这台设备没有系统文件选择器（电视盒子常见），请用手机或电脑上的壳工具箱上传")
            val uri = waiter.await() ?: return@pickWall null
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val name = displayName(uri)
                var size = -1L
                runCatching {
                    contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use { c ->
                        if (c.moveToFirst() && !c.isNull(0)) size = c.getLong(0)
                    }
                }
                if (name.isNotBlank() && size > 0) {
                    // 直接按流读（上传时按需要重新打开、跳到断点）
                    return@withContext com.linas.zxys.adb.ApkSource(name, size) {
                        val input = contentResolver.openInputStream(uri) ?: throw com.linas.zxys.adb.AdbException("读不了这个文件（权限已失效，请重新选择）")
                        input.source()
                    }
                }
                // 拿不到显示名 / 大小：先拷到缓存再走本地文件路
                val safe = com.linas.zxys.adb.TvToolbox.safeWallpaperFileName(name) ?: "wallpaper"
                val dir = java.io.File(cacheDir, "toolbox/wallpaper").apply { mkdirs() }
                val f = java.io.File(dir, safe)
                contentResolver.openInputStream(uri)?.use { input -> f.outputStream().use { input.copyTo(it) } } ?: return@withContext null
                com.linas.zxys.adb.TvToolbox.fromFile(okio.Path.Companion.run { f.absolutePath.toPath() })
            }
        }
    }

    /** 外挂字幕（系统选择器，content uri 直接交 ExoPlayer）。0.4.18：配置备份导出/导入去掉。 */
    private fun installSubtitlePicker() {
        com.linas.zxys.platform.FilePicker.pickSubtitleFile = pickSub@{
            val waiter = kotlinx.coroutines.CompletableDeferred<android.net.Uri?>()
            var ok = true
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                subWaiter?.complete(null); subWaiter = waiter
                try {
                    subLauncher.launch(arrayOf("text/*", "application/x-subrip", "application/x-ass", "*/*"))
                } catch (_: Throwable) { ok = false; waiter.complete(null) }
            }
            if (!ok) return@pickSub null
            val uri = waiter.await() ?: return@pickSub null
            com.linas.zxys.platform.PickedFile(uri.toString(), displayName(uri))
        }
    }

    /**
     * 本地文件导入音源脚本：系统选择器多选（MIME 放行全部、扩展名在代码里验，
     * .js 的 MIME 各家文件管理器报得五花八门、按 MIME 过滤会把脚本藏掉）。
     * 逐个读成文本，读不出来 / 太大 / 扩展名不对只记那一个的 error、不中断其余；
     * 取消回 null；盒子没有系统选择器抛带文案的异常，管理弹窗直接显示。
     */
    private fun installScriptPicker() {
        com.linas.zxys.platform.FilePicker.pickScriptFiles = pickScript@{
            val waiter = kotlinx.coroutines.CompletableDeferred<List<android.net.Uri>>()
            var noPicker = false
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                scriptWaiter?.complete(emptyList())
                scriptWaiter = waiter
                try {
                    scriptLauncher.launch(arrayOf("*/*"))
                } catch (_: android.content.ActivityNotFoundException) {
                    noPicker = true
                    waiter.complete(emptyList())
                } catch (_: Throwable) {
                    noPicker = true
                    waiter.complete(emptyList())
                }
            }
            if (noPicker) throw IllegalStateException("这台设备没有系统文件选择器（电视盒子常见），请在手机或电脑上从文件导入，或粘贴链接 / 脚本")
            val uris = waiter.await()
            if (uris.isEmpty()) return@pickScript null
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                uris.map { uri ->
                    val name = displayName(uri).ifBlank { uri.lastPathSegment?.substringAfterLast('/') ?: "未命名文件" }
                    val ext = name.substringAfterLast('.', "").lowercase()
                    if (ext != "js" && ext != "json") {
                        return@map com.linas.zxys.platform.PickedScriptFile(name, error = "跳过，不是 .js / .json 文件")
                    }
                    try {
                        val bytes = contentResolver.openInputStream(uri)?.use { input ->
                            val out = java.io.ByteArrayOutputStream()
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                if (out.size() > 10 * 1024 * 1024) break
                            }
                            out.toByteArray()
                        } ?: throw IllegalStateException("读不了这个文件（权限已失效，请重新选择）")
                        if (bytes.size > 10 * 1024 * 1024) {
                            com.linas.zxys.platform.PickedScriptFile(name, error = "文件太大（超过 10MB），不像音源脚本")
                        } else {
                            com.linas.zxys.platform.PickedScriptFile(name, com.linas.zxys.data.decodeText(bytes))
                        }
                    } catch (e: Throwable) {
                        com.linas.zxys.platform.PickedScriptFile(name, error = "读不出来：${(e.message ?: "").take(60)}")
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        AppLifecycle.foreground.value = true
    }

    override fun onStop() {
        AppLifecycle.foreground.value = false
        super.onStop()
    }

    /**
     * 手机播放页手势（0.4.27 修）：亮度优先写系统亮度（Settings.System，需要「修改系统设置」权限，
     * 没给时才落本窗口亮度并发起一次申请）；音量走系统媒体音量。进播放页第一次改亮度前
     * 保存系统亮度模式 + 数值与窗口亮度，离开播放页由 restoreBrightness 恢复，不把整机亮度永久改掉。
     */
    private fun installDeviceControls() {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        var savedMode: Int? = null
        var savedBright: Int? = null
        var savedWindow: Float? = null
        var askedWriteSettings = false
        fun sysBright(): Int? = try {
            android.provider.Settings.System.getInt(contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS)
        } catch (_: Exception) { null }
        fun sysMode(): Int? = try {
            android.provider.Settings.System.getInt(contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE)
        } catch (_: Exception) { null }
        fun canWriteBright(): Boolean {
            // canWrite 是 API 23+；API 21/22 上没有修改系统设置这一页，直接按没权限走窗口亮度
            if (android.os.Build.VERSION.SDK_INT < 23) return false
            return try {
                android.provider.Settings.System.canWrite(this@MainActivity)
            } catch (_: Throwable) { false }
        }
        DeviceControls.getBrightness = {
            val b = window.attributes.screenBrightness
            if (b in 0f..1f) b else (sysBright()?.toFloat()?.div(255f)) ?: 0.5f
        }
        DeviceControls.setBrightness = { v ->
            val vv = v.coerceIn(0.02f, 1f)
            if (savedMode == null && savedBright == null && savedWindow == null) {
                savedMode = sysMode(); savedBright = sysBright(); savedWindow = window.attributes.screenBrightness
            }
            if (canWriteBright()) {
                try {
                    android.provider.Settings.System.putInt(contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE, android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                    android.provider.Settings.System.putInt(contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS, (vv * 255f).toInt().coerceIn(1, 255))
                } catch (_: Throwable) { }
                // 系统亮度生效的前提是本窗口不压着覆盖值
                val lp = window.attributes
                if (lp.screenBrightness >= 0f) { lp.screenBrightness = -1f; window.attributes = lp }
            } else {
                val lp = window.attributes
                lp.screenBrightness = vv
                window.attributes = lp
            }
        }
        DeviceControls.onBrightnessDragEnd = {
            if (!askedWriteSettings && !canWriteBright()) {
                askedWriteSettings = true
                try {
                    startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS, android.net.Uri.parse("package:$packageName")))
                } catch (_: Throwable) { }
            }
        }
        DeviceControls.restoreBrightness = {
            if (savedMode != null || savedBright != null || savedWindow != null) {
                if (canWriteBright()) {
                    try {
                        savedBright?.let { android.provider.Settings.System.putInt(contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS, it) }
                        savedMode?.let { android.provider.Settings.System.putInt(contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE, it) }
                    } catch (_: Throwable) { }
                }
                val lp = window.attributes
                lp.screenBrightness = savedWindow ?: -1f
                window.attributes = lp
                savedMode = null; savedBright = null; savedWindow = null
            }
        }
        DeviceControls.getVolume = {
            if (am == null) 0.5f else {
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                am.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max
            }
        }
        DeviceControls.setVolume = { v ->
            if (am != null) {
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val idx = ((v.coerceIn(0f, 1f) * max) + 0.5f).toInt().coerceIn(0, max)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, idx, 0)
            }
        }
        DeviceControls.fullscreen = { on ->
            val ctl = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
            if (on) {
                ctl.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                ctl.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                if (!isTv) requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ctl.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                if (!isTv) requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
        DeviceControls.keepScreenOn = { on ->
            if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    /**
     * 0.4.11 本机自更新：用哪个 ABI 的包（跟当前装的一致：看本应用原生库目录），以及核对 + 调系统安装器。
     * 核对：apk 包名必须是本应用，签名证书 SHA-256 必须和已装的一致（读不出证书时交给系统——系统本来就拒绝不同签名的覆盖安装）。
     */
    private fun installSelfUpdate() {
        com.linas.zxys.data.SelfUpdate.abi = {
            val dir = applicationInfo.nativeLibraryDir.orEmpty()
            when {
                dir.endsWith("arm64") -> com.linas.zxys.adb.TvAbi.V8A
                dir.endsWith("/arm") -> com.linas.zxys.adb.TvAbi.V7A
                android.os.Build.SUPPORTED_ABIS.contains("arm64-v8a") -> com.linas.zxys.adb.TvAbi.V8A
                else -> com.linas.zxys.adb.TvAbi.V7A
            }
        }
        com.linas.zxys.data.SelfUpdate.install = { path ->
            val f = java.io.File(path)
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                if (!f.isFile) throw IllegalStateException("安装包没找到，请再点一次")
                @Suppress("DEPRECATION")
                val flags = if (android.os.Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
                val info = packageManager.getPackageArchiveInfo(f.path, flags) ?: throw IllegalStateException("安装包解析不了（可能没下完整），已删除，请再点一次").also { f.delete() }
                if (info.packageName != packageName) { f.delete(); throw IllegalStateException("安装包不是本应用（${info.packageName}），已拒绝") }
                val mine = certHashes(packageManager.getPackageInfo(packageName, flags))
                val theirs = certHashes(info)
                if (mine.isNotEmpty() && theirs.isNotEmpty() && mine.intersect(theirs).isEmpty()) {
                    f.delete(); throw IllegalStateException("安装包签名和本机这个不一样，已拒绝（不能覆盖安装）")
                }
                @Suppress("DEPRECATION")
                val newCode = if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
                if (newCode <= com.linas.zxys.platform.AppInfo.VERSION_CODE) throw IllegalStateException("下载到的版本（$newCode）不比本机新")
            }
            if (android.os.Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
                try {
                    startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, android.net.Uri.parse("package:$packageName")))
                    "请在打开的页面允许「壳」安装应用，回来再点「立即更新」"
                } catch (_: android.content.ActivityNotFoundException) {
                    openInstaller(f)
                }
            } else openInstaller(f)
        }
    }

    private fun openInstaller(f: java.io.File): String {
        // 0.4.12（minSdk 21）：安卓 5.x / 6.0 的系统安装器只认 file://（content:// 是 7.0 起才支持），
        // 且安装器是别的进程，读不了本应用私有 cache → 复制到外部缓存目录（安装器有读外部存储权限）；没有外部存储时把私有文件设成全局可读。
        if (android.os.Build.VERSION.SDK_INT < 24) {
            val shared = legacyInstallCopy(f)
            val i = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                setDataAndType(android.net.Uri.fromFile(shared), "application/vnd.android.package-archive")
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(i)
            return "已打开系统安装器，按「安装」即可（提示禁止安装未知来源时，到 设置 → 安全 里打开「未知来源」）"
        }
        val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
        val i = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(i)
        return "已打开系统安装器，按「更新 / 安装」即可"
    }

    /** 0.4.12：API < 24 给系统安装器一个它读得到的 apk 副本（外部缓存优先，否则私有目录全局可读）。 */
    @Suppress("SetWorldReadable")
    private fun legacyInstallCopy(f: java.io.File): java.io.File {
        val ext = runCatching {
            externalCacheDir?.takeIf { android.os.Environment.getExternalStorageState() == android.os.Environment.MEDIA_MOUNTED }
        }.getOrNull()
        val dir = java.io.File(ext ?: filesDir, "update").apply { mkdirs() }
        dir.listFiles()?.forEach { if (it.name != f.name) it.delete() }
        val out = java.io.File(dir, f.name)
        if (out.length() != f.length()) f.copyTo(out, overwrite = true)
        if (ext == null) {
            filesDir.setExecutable(true, false)
            dir.setExecutable(true, false)
            dir.setReadable(true, false)
            out.setReadable(true, false)
        }
        return out
    }

    @Suppress("DEPRECATION")
    private fun certHashes(p: android.content.pm.PackageInfo): Set<String> {
        val sigs = if (android.os.Build.VERSION.SDK_INT >= 28) {
            val si = p.signingInfo
            when {
                si == null -> p.signatures
                si.hasMultipleSigners() -> si.apkContentsSigners
                else -> si.signingCertificateHistory
            }
        } else p.signatures
        val md = java.security.MessageDigest.getInstance("SHA-256")
        return sigs?.map { s -> md.digest(s.toByteArray()).joinToString("") { "%02x".format(it) } }?.toSet() ?: emptySet()
    }

    private fun isTelevision(): Boolean {
        val ui = getSystemService(UI_MODE_SERVICE) as? UiModeManager
        return ui?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
            packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }
}
