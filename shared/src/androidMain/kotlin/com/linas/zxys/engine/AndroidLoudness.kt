package com.linas.zxys.engine

import android.media.audiofx.LoudnessEnhancer

/**
 * 音量均衡（ExoPlayer / ExoPlayer2）：系统 LoudnessEnhancer 挂播放器音频会话，
 * +6dB 目标增益带限幅——小声的拉高、响的被限幅压住。API 19+，魔盒（API 22）能用，硬件音频效果不费 CPU。
 * 会话 id 变了重新挂；开关关或释放时摘掉。挂不上（厂商阉割）静默跳过，不影响播放。
 */
class AndroidLoudness {
    private var fx: LoudnessEnhancer? = null
    private var session: Int = 0

    fun apply(sessionId: Int) {
        if (sessionId <= 0) return
        if (!com.linas.zxys.data.AudioNormalize.enabled) { release(); return }
        if (fx != null && session == sessionId) return
        release()
        try {
            fx = LoudnessEnhancer(sessionId).apply {
                setTargetGain(600)
                enabled = true
            }
            session = sessionId
        } catch (_: Throwable) {
            fx = null
            session = 0
        }
    }

    fun release() {
        try { fx?.enabled = false } catch (_: Throwable) { }
        try { fx?.release() } catch (_: Throwable) { }
        fx = null
        session = 0
    }
}
