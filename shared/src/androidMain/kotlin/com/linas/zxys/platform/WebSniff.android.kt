package com.linas.zxys.platform

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import com.linas.zxys.data.SniffBlackBox
import com.linas.zxys.data.SniffMatch
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 0.4.16：fix16 ui/WebSniffScreen.kt 的 WebView 部分照搬（界面、超时、结算在 commonMain 的 DetailScreen 嗅探弹窗里）。
 *
 * - 12.40（对着 OK 改）：WebView 从不挂到任何界面上——new 出来只按屏幕尺寸 measure/layout 一下就 loadUrl，
 *   解析页在后台跑 JS、视频没有画面可画、不会起媒体管线（蓝叠 x86 老 Chromium 放视频会原生崩）。
 * - 拦到媒体地址就回空 response 挡住流（地址已拿到，不让 WebView 真去加载/播放），回主线程报地址。
 * - 12.39：退场先停干净（停载、断回调、清页面），destroy 延后 300ms、先从父容器摘掉再调，全程 try/catch；
 *   不存 cookie：销毁后清掉。
 * - 只做直链嗅探：不做登录、不加请求头、不存 cookie（同 fix16）。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun AndroidWebSniffer(pageUrl: String, onUrl: (String) -> Unit, onError: (String) -> Unit) {
    val context = LocalContext.current
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val urlCb by rememberUpdatedState(onUrl)
    val errCb by rememberUpdatedState(onError)
    DisposableEffect(pageUrl) {
        // 拦到第一条之后的重复触发都不再报（fix16 finished 标志的 WebView 一侧）
        val reported = AtomicBoolean(false)
        val tornDown = AtomicBoolean(false)
        var webView: WebView? = null

        fun hit(url: String): WebResourceResponse? {
            // 去广告名单制：ads 域名表的请求直接回空挡住，不让广告脚本/流加载
            if (com.linas.zxys.data.AdRules.isAdUrl(url))
                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
            if (!SniffMatch.isSniffMediaUrl(url)) return null
            if (!reported.getAndSet(true)) {
                SniffBlackBox.log("拦到媒体地址 " + SniffMatch.desensitizeUrl(url))
                mainHandler.post { urlCb(url) }
            }
            return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
        }

        try {
            webView = WebView(context).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                        super.onPageStarted(view, url, favicon)
                        SniffBlackBox.log("页面开始加载")
                    }

                    // 渲染进程崩了别带崩整个 App（老 WebView 加载重页面常见），报嗅探失败走兜底
                    override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail?): Boolean {
                        SniffBlackBox.log("WebView渲染进程没了，已拦")
                        if (!reported.getAndSet(true)) mainHandler.post { errCb("内置浏览器崩了，嗅探失败") }
                        return true
                    }

                    override fun onPageFinished(view: WebView, url: String) {
                        super.onPageFinished(view, url)
                        SniffBlackBox.log("页面加载完成")
                    }

                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                        hit(request.url.toString()) ?: super.shouldInterceptRequest(view, request)

                    @Suppress("DEPRECATION")
                    @Deprecated("Deprecated in Java")
                    override fun shouldInterceptRequest(view: WebView, url: String): WebResourceResponse? =
                        hit(url) ?: super.shouldInterceptRequest(view, url)
                }
                // 不挂到界面上：按屏幕尺寸量一下、排一下版，JS 照常跑，只是不画出来。
                val dm = context.resources.displayMetrics
                measure(
                    View.MeasureSpec.makeMeasureSpec(dm.widthPixels, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(dm.heightPixels, View.MeasureSpec.EXACTLY)
                )
                layout(0, 0, dm.widthPixels, dm.heightPixels)
                SniffBlackBox.log("开始加载解析页")
                loadUrl(pageUrl)
            }
        } catch (t: Throwable) {
            // 设备没有可用的系统 WebView：显示原因、不要闪退（超时后照常走兜底链）。
            SniffBlackBox.log("WebView创建失败")
            errCb("这个设备打不开内置浏览器，嗅探用不了：${t.message ?: t.javaClass.simpleName}")
        }

        onDispose {
            reported.set(true)
            val wv = webView
            webView = null
            if (wv != null) {
                SniffBlackBox.log("teardown开始")
                try { wv.stopLoading() } catch (_: Throwable) { }
                try { wv.webViewClient = WebViewClient() } catch (_: Throwable) { }
                try { wv.loadUrl("about:blank") } catch (_: Throwable) { }
                if (!tornDown.getAndSet(true)) {
                    mainHandler.postDelayed({
                        try { (wv.parent as? android.view.ViewGroup)?.removeView(wv) } catch (_: Throwable) { }
                        try { wv.stopLoading() } catch (_: Throwable) { }
                        SniffBlackBox.log("destroy执行")
                        try { wv.destroy() } catch (_: Throwable) { }
                        SniffBlackBox.log("destroy完成")
                        try { CookieManager.getInstance().removeAllCookies(null) } catch (_: Throwable) { }
                    }, 300)
                }
                SniffBlackBox.log("teardown完成")
            }
        }
    }
}
