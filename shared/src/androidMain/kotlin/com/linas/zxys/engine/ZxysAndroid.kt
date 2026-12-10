package com.linas.zxys.engine

import android.annotation.SuppressLint
import android.content.Context
import com.linas.zxys.data.SpiderEngineApi

/**
 * 安卓端初始化入口：Application.onCreate 里调 [init] 一次（androidApp 的 ZxysApp）。
 * 对应旧版 MainActivity.onCreate 里的 TlsTrust.init / JarEngine.init / SpiderEngine.init。
 */
@SuppressLint("StaticFieldLeak")
object ZxysAndroid {
    @Volatile
    private var ctx: Context? = null

    /**
     * py 爬虫引擎（Chaquopy）。Chaquopy 插件只能挂在 application 模块，所以 PyEngine 在 androidApp 里，
     * 启动时注册到这里；没注册时 py 源报“py 引擎未接入”。
     */
    @Volatile
    var pyEngine: SpiderEngineApi? = null

    val appContext: Context
        get() = ctx ?: throw IllegalStateException("ZxysAndroid.init(context) 还没调用（应在 Application.onCreate 里调）")

    val isInitialized: Boolean get() = ctx != null

    fun init(context: Context) {
        if (ctx != null) return
        val app = context.applicationContext
        ctx = app
        // 老设备系统库缺新根证书时用内置根补（旧版 TlsTrust，审查第 33/34 条）。
        TlsTrust.init(app)
        // jar 引擎只存 context，首次调用时才下载/加载。
        JarEngine.init(app)
        // 2b：直播用 LIVE 档 VLC；扫码推送导入的局域网小服务。
        com.linas.zxys.platform.PlayerEngines.factory = { live -> VlcPlayerEngine(if (live) VlcProfile.LIVE else VlcProfile.VOD) }
        com.linas.zxys.platform.ScanPush.start = { onText -> com.linas.zxys.platform.startScanPushServer(onText) }
    }
}
