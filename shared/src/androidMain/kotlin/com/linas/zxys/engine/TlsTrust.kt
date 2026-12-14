package com.linas.zxys.engine

import android.content.Context
import android.content.res.Resources
import com.linas.zxys.shared.R
import java.io.InputStream
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * 老设备证书信任补丁（12.4 候选，不动全局默认，只影响 VodClient 的连接）。
 *
 * 背景：蓝叠（安卓 7.1）上 App 导入 https://9280.kstore.vip/aiwex.json 报“链接打不开”，
 * 同一条链接在蓝叠 Chrome 里能打开，本机 curl 三种 UA 也都通；App 通用网络是好的
 * （同一台模拟器、同一版 App 导 r3 订阅成功过）。服务器证书链是 Google Trust Services
 * （叶证书 ← WR1 ← GTS Root R1 ← GlobalSign Root CA）：Chrome 用自带的根证书库所以能开，
 * App 的 HttpURLConnection 用系统库，老系统库里没有 GTS Root R1，握手就失败。
 * 另一可能（服务器按 TLS 指纹拦非浏览器客户端）无法在本机证实，靠下文的报错文案确诊。
 *
 * 做法：内置 GTS Root R1 与 GlobalSign Root CA 两张根证书（res/raw，公钥指纹已与
 * Mozilla CCADB 公布值核对一致），启动时建一个“系统库优先、失败再试内置库”的
 * TrustManager，包进 SSLContext；VodClient 每次建 HTTPS 连接时给该连接单独设置
 * sslSocketFactory（HttpsURLConnection.setSSLSocketFactory），不改全局默认值，
 * 别的连接、WebView 都不受影响（只改 VodClient 那条连接；播放器走自己的 TLS，不经过这里）。
 * 12.5 又补了四张根（同款核对：SHA-256 指纹与 CCADB 登记值逐字一致，
 * jsdelivr 整条链拿新根当锚验过 OK）：Sectigo Public Server Authentication
 * Root R46、USERTrust RSA Certification Authority（jsdelivr 那条链的锚）、
 * ISRG Root X1、ISRG Root X2（Let's Encrypt 两根，防以后）。
 *
 * 只用 API 21 就有的 API（盒子 API 22、蓝叠 API 25 都能跑），不引新依赖。
 * 初始化任何一步失败都静默退回系统默认（init 绝不抛，连接失败时 VodClient 照常报错）。
 */
object TlsTrust {

    @Volatile
    private var sslContext: SSLContext? = null

    @Volatile
    private var initialized = false

    @Volatile
    private var fallbackTm: X509TrustManager? = null

    /** MainActivity.onCreate 里调一次即可；重复调直接返回（审查第 34 条：加锁，先查后赋值不再竞争）。 */
    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        try {
            val system = defaultTrustManager() ?: return
            val bundled = bundledTrustManager(context.applicationContext.resources) ?: return
            val tm = FallbackTrustManager(system, bundled)
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(null, arrayOf<TrustManager>(tm), null)
            fallbackTm = tm
            sslContext = ctx
        } catch (_: Exception) {
            fallbackTm = null
            // 任何失败都退回系统默认，不拦 App 启动；连接失败时 VodClient 会报真实原因。
            sslContext = null
        } finally {
            initialized = true
        }
    }

    /** 补丁是否生效（开发工具页自检用，调试时看一眼就行）。 */
    fun isReady(): Boolean = sslContext != null

    /** 审查第 33 条：给 jar 用的 OkHttp（catvod Net）接同一套信任库；未初始化时返回 null。 */
    fun socketFactory(): SSLSocketFactory? = if (fallbackTm != null) sslContext?.socketFactory else null

    fun trustManager(): X509TrustManager? = if (sslContext != null) fallbackTm else null

    /** 给一条 HTTPS 连接单独用上“系统库 + 内置根”的 SSLContext；未初始化时什么都不做。 */
    fun applyTo(conn: HttpsURLConnection) {
        sslContext?.let { conn.sslSocketFactory = it.socketFactory }
    }

    private fun defaultTrustManager(): X509TrustManager? {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(null as KeyStore?)
        return tmf.trustManagers.firstOrNull { it is X509TrustManager } as? X509TrustManager
    }

    private fun bundledTrustManager(resources: Resources): X509TrustManager? {
        val cf = CertificateFactory.getInstance("X.509")
        val ks = KeyStore.getInstance(KeyStore.getDefaultType())
        ks.load(null, null)
        val resIds = intArrayOf(
            R.raw.gts_root_r1, R.raw.globalsign_root_ca,
            R.raw.sectigo_root_r46, R.raw.usertrust_rsa_ca,
            R.raw.isrg_root_x1, R.raw.isrg_root_x2,
            // 0.4.12（minSdk 21）：api.github.com 现在是 Sectigo E46 ← USERTrust ECC，安卓 5.x 系统库可能没有 → 自更新 / 工具箱查版本用
            R.raw.sectigo_root_e46, R.raw.usertrust_ecc_ca
        )
        for ((i, resId) in resIds.withIndex()) {
            val cert = resources.openRawResource(resId).use { input: InputStream ->
                cf.generateCertificate(input)
            }
            ks.setCertificateEntry("bundled-$i", cert)
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(ks)
        return tmf.trustManagers.firstOrNull { it is X509TrustManager } as? X509TrustManager
    }

    /**
     * 先走系统库，证书不受信任（CertificateException）时再走内置库；
     * 两个库都不认才抛异常——系统库能认的站行为与原来完全一致，
     * 只有老系统库缺根的新站才会落到内置库。
     */
    private class FallbackTrustManager(
        private val system: X509TrustManager,
        private val bundled: X509TrustManager
    ) : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
            system.checkClientTrusted(chain, authType)
        }

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            try {
                system.checkServerTrusted(chain, authType)
            } catch (e: CertificateException) {
                bundled.checkServerTrusted(chain, authType)
            }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> =
            system.acceptedIssuers + bundled.acceptedIssuers
    }
}
