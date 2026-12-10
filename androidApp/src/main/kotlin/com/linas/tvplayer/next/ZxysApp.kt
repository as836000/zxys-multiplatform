package com.linas.tvplayer.next

import android.app.Application
import android.util.Log
import com.linas.tvplayer.next.py.PyEngine
import com.linas.zxys.engine.LegacyMigration
import com.linas.zxys.engine.ZxysAndroid
import java.io.File

class ZxysApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // 数据层/引擎初始化（TlsTrust、JarEngine 只存 context）。
        ZxysAndroid.init(this)
        // 0.2.1：全局崩溃捕获（堆栈写 files/crash/last_crash.txt，下次启动弹窗 / 设置里可看）
        com.linas.zxys.data.installCrashHandler()
        // py 引擎：只存 context，首次调用才启动 Python（冷启动 1–3 秒）。
        PyEngine.init(this)
        ZxysAndroid.pyEngine = PyEngine
        // 删配置后清引擎缓存（旧版 ImportScreen：py 删脚本、jar 删 jar 缓存）
        com.linas.zxys.platform.EngineCache.cleaner = { doomed ->
            for (s in doomed) {
                try {
                    when (s.kind) {
                        "spider" -> PyEngine.deleteScript(s.api)
                        "jar" -> if (s.jarUrl.isNotBlank()) com.linas.zxys.engine.JarEngine.deleteJarCache(s.jarUrl)
                    }
                } catch (e: Exception) {
                    Log.w("ZxysApp", "清缓存失败：${e.message}")
                }
            }
        }
        // 首启迁移旧版数据（只跑一次）。现在包名是 .next，读不到旧 app 沙箱：
        // 如果把旧版 filesDir 拷到 Android/data/<包名>/files/legacy-import/ 下，就从那里导入；
        // 包名改回 com.linas.tvplayer 覆盖安装后，filesDir 原地就是旧数据，这里只做规整。
        try {
            val legacyDir = getExternalFilesDir(null)?.let { File(it, "legacy-import") }?.takeIf { it.isDirectory }
            LegacyMigration.migrateIfNeeded(this, legacyDir)?.let { Log.i("ZxysApp", it.toString()) }
        } catch (e: Exception) {
            Log.w("ZxysApp", "旧数据迁移失败：${e.message}")
        }
    }
}
