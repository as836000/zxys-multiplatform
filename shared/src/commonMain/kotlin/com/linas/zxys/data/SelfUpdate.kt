package com.linas.zxys.data

import com.linas.zxys.adb.InstallText
import com.linas.zxys.adb.TvToolbox
import com.linas.zxys.platform.AppInfo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

/**
 * 0.4.11 本机自更新（照 fix16「检查更新」：启动时查一次（一天最多一次）+ 设置 → 关于「检查更新」手动查）。
 * 版本来源：本仓库 GitHub Release（含预发布，按发布时间取最新），版本号读正文里的「versionCode N」（没有就比 versionName），
 * 安卓包按本机 ABI 挑（[TvToolbox.pickRelease]，与电视工具箱「一键装壳」同一套解析）。
 * - 安卓（手机 + 电视）：下载对应 ABI 的 zip（与工具箱共用缓存 / 断点续传）→ 解出 apk → 平台层核对包名与签名证书和本机一致 → 系统安装器覆盖安装。
 * - iOS：不能自装，只提示有新版 + 打开下载页。
 * - 桌面：提示 + 打开下载页。
 * 播放中不弹（App 根部在播放页时把提示压着，退出播放页再弹）。
 */
object SelfUpdate {
    /** 安卓注入：本机该用哪个 ABI 的包（跟当前装的一致）。null = 本平台不能自装。 */
    var abi: (() -> String?)? = null
    /** 安卓注入：核对并调系统安装器装 [apkPath]，返回给用户看的一句话（失败抛异常，消息给用户看）。 */
    var install: (suspend (apkPath: String) -> String)? = null

    const val RELEASES_PAGE = "https://github.com/${TvToolbox.REPO}/releases"

    val canSelfInstall: Boolean get() = abi != null && install != null

    /** 查到的最新版。[apk] = 本机可直接装的安卓包（仅安卓）。 */
    data class Found(val tag: String, val version: String, val versionCode: Int?, val pageUrl: String, val apk: TvToolbox.ReleaseApk?)

    /** Release 列表 JSON → 最新（非草稿，按发布时间）的一个 Release 的版本信息。 */
    fun newestRelease(json: String): Found? {
        val arr = Json.parseToJsonElement(json).jsonArray.mapNotNull { it as? JsonObject }
            .filter { it["draft"]?.jsonPrimitive?.content != "true" }
            .sortedByDescending { (it["published_at"] ?: it["created_at"])?.jsonPrimitive?.content.orEmpty() }
        val o = arr.firstOrNull() ?: return null
        val tag = o["tag_name"]?.jsonPrimitive?.content ?: return null
        val body = (o["body"] as? JsonPrimitive)?.content.orEmpty()
        val code = Regex("versionCode\\s*[:=：]?\\s*(\\d+)").find(body)?.groupValues?.get(1)?.toIntOrNull()
        val page = (o["html_url"] as? JsonPrimitive)?.content ?: "$RELEASES_PAGE/tag/$tag"
        return Found(tag, tag.removePrefix("v"), code, page, null)
    }

    /** 比本机新：有 versionCode 比 versionCode，没有比 versionName。 */
    fun isNewer(f: Found, myCode: Int = AppInfo.VERSION_CODE, myName: String = AppInfo.VERSION_NAME): Boolean {
        val c = f.apk?.versionCode ?: f.versionCode
        return if (c != null) c > myCode else InstallText.compareVersions(f.version, myName) > 0
    }

    /** 解析出最新版（安卓：带本机 ABI 的包）。 */
    fun parse(json: String, abi: String?): Found? {
        val newest = newestRelease(json) ?: return null
        if (abi == null) return newest
        val apk = TvToolbox.pickRelease(json, abi) ?: return newest
        // 最新那个 Release 没带安卓包（比如只发了桌面）时，用带包的那个
        return if (apk.tag == newest.tag) newest.copy(apk = apk)
        else Found(apk.tag, apk.version, apk.versionCode, "$RELEASES_PAGE/tag/${apk.tag}", apk)
    }

    suspend fun check(): Found? {
        val r = Http.rawGet("https://api.github.com/repos/${TvToolbox.REPO}/releases?per_page=20", 20_000, headers = mapOf("Accept" to "application/vnd.github+json"))
        if (r.code != 200) throw IllegalStateException("查新版本失败（GitHub 返回 ${r.code}），稍后再试")
        return parse(r.bytes.decodeToString(), abi?.invoke())
    }

    /** 下载（与工具箱共用缓存 / 断点续传）并解出 apk，返回 apk 路径。 */
    suspend fun download(apk: TvToolbox.ReleaseApk, progress: (Long, Long) -> Unit): String {
        val src = TvToolbox.download(apk.url, apk.name, apk.size, progress)
        val dir = platformCacheDir() / "toolbox"
        val file = if (src.zipFile != null) dir / safeName(src.name.substringAfterLast('/')) else dir / safeName(apk.name)
        return file.toString()
    }

    private fun safeName(name: String) = name.substringAfterLast('/').substringBefore('?').ifBlank { "download.bin" }.replace(Regex("[^A-Za-z0-9._-]"), "_")

    /** 自动检查节流：距上次 ≥20 小时。 */
    fun shouldAutoCheck(lastCheckMs: Long, now: Long = nowMs()): Boolean = now - lastCheckMs >= 20 * 3600_000L || now < lastCheckMs
}
