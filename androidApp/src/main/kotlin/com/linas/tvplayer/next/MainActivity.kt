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

class MainActivity : ComponentActivity() {
    private var isTv = false
    /** 4期：电视工具箱选 APK（系统文件选择器）。 */
    private var pickWaiter: kotlinx.coroutines.CompletableDeferred<android.net.Uri?>? = null
    private val pickLauncher = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        pickWaiter?.complete(uri)
        pickWaiter = null
    }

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

    private fun installFilePicker() {
        com.linas.zxys.platform.FilePicker.pickApk = pick@{
            val waiter = kotlinx.coroutines.CompletableDeferred<android.net.Uri?>()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                pickWaiter?.complete(null)
                pickWaiter = waiter
                try {
                    pickLauncher.launch(arrayOf("application/vnd.android.package-archive", "application/zip", "application/octet-stream", "*/*"))
                } catch (_: Throwable) {
                    waiter.complete(null)
                }
            }
            val uri = waiter.await() ?: return@pick null
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                var name = "picked.apk"
                runCatching {
                    contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0)?.let { name = it }
                    }
                }
                val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_").let { if (it.endsWith(".apk", true) || it.endsWith(".zip", true)) it else "$it.apk" }
                val dir = java.io.File(cacheDir, "toolbox").apply { mkdirs() }
                val f = java.io.File(dir, safe)
                contentResolver.openInputStream(uri)?.use { input -> f.outputStream().use { input.copyTo(it) } } ?: return@withContext null
                com.linas.zxys.adb.TvToolbox.fromFile(okio.Path.Companion.run { f.absolutePath.toPath() })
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

    /** 手机播放页手势：上下滑亮度（本窗口）/ 音量（媒体音量）；播放时常亮。 */
    private fun installDeviceControls() {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        DeviceControls.getBrightness = {
            val b = window.attributes.screenBrightness
            if (b in 0f..1f) b else try {
                android.provider.Settings.System.getInt(contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS) / 255f
            } catch (_: Exception) { 0.5f }
        }
        DeviceControls.setBrightness = { v ->
            val lp = window.attributes
            lp.screenBrightness = v.coerceIn(0.02f, 1f)
            window.attributes = lp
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
                am.setStreamVolume(AudioManager.STREAM_MUSIC, (v.coerceIn(0f, 1f) * max).toInt(), 0)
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

    private fun isTelevision(): Boolean {
        val ui = getSystemService(UI_MODE_SERVICE) as? UiModeManager
        return ui?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
            packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }
}
