package com.linas.zxys.data

import okio.ByteString.Companion.encodeUtf8

/**
 * 粘贴的 py 脚本原文存本地：filesDir/spider/pasted-<sha12>.py，返回 api "pasted:<sha12>"。
 * 来源 android data/SpiderEngine.kt savePastedScript / scriptFileFor 的 pasted 分支（路径与命名一致，
 * 安卓 PyEngine 按同一路径读）。超 5MB 抛 IllegalArgumentException。
 */
object PastedScripts {
    const val MAX_SCRIPT_BYTES = 5 * 1024 * 1024

    fun save(text: String): String {
        if (text.encodeToByteArray().size > MAX_SCRIPT_BYTES) throw IllegalArgumentException("脚本太大了，超过 5MB")
        val sha = text.encodeUtf8().sha256().hex().take(12)
        val fs = platformFileSystem()
        val dir = platformFilesDir() / "spider"
        fs.createDirectories(dir)
        fs.write(dir / "pasted-$sha.py") { writeUtf8(text) }
        return "pasted:$sha"
    }
}
