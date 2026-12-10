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
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        isTv = isTelevision()
        installDeviceControls()
        setContent { App(isTv = isTv) }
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
