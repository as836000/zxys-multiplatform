package com.linas.zxys.data

/**
 * 播放器全局设置（12.42）：缓冲、超时、重试一次配好，各路共用。
 * 来源 android data/PlayerConfig.kt（fix16），数字一个不改；注释精简，完整来历见旧文件。
 */
object PlayerConfig {
    /** 死流判定：起播后这么久还在缓冲就当播不了（直播用；点播看 vodStart*）。 */
    const val bufferTimeoutMs = 5000L
    /** 直播首帧判定（2026-12-27 提速换台）：起播这么久没首帧就换线/换台，死台更快跳过。
     *  点播 25 秒首帧判定（vodSwitchStartTimeoutMs）不动，别误杀魔盒慢起播。 */
    const val liveStartTimeoutMs = 4000L
    /** 播中卡死判定：出过首帧后，缓冲且这么久进度不动。 */
    const val midStallMs = 3000L

    /** 起播复核（12.39 surface 回调兜底）：第一次复核在起播后这么久。 */
    const val playRecheckFirstMs = 1500L
    const val playRecheckIntervalMs = 2000L
    const val playRecheckMaxShots = 2

    /** 引擎解析超时（fix16：15→30 秒）。 */
    const val resolveTimeoutMs = 30_000L
    /** 单源搜索等待封顶（12.48 仍 15 秒）。 */
    const val searchTimeoutMs = 15_000L
    /** 嗅探超时（12.45：15 秒）。 */
    const val sniffTimeoutMs = 15_000L
    /** 点播自动换源：同一集最多试这么多个候选。 */
    const val maxAltTries = 15
    /** 点播自动换源：整场累计失败到这个数就停。 */
    const val sessionAltFailMax = 30

    const val musicStallSeconds = 15
    const val musicStallProgressMs = 500L

    // ---- fix13–16：点播起播判死 / 播中卡死看门狗（见 PlaybackGuard）----
    /** 引擎真正 play() 之后这么久还没 Playing……（fix16：20→35 秒） */
    const val vodStartTimeoutMs = 35_000L
    /** ……并且引擎这么久没有任何动静，才算起播失败（fix16：10→20 秒）。 */
    const val vodStartIdleMs = 20_000L
    /** 点播起播硬顶（含去广告预取，fix16：45→75 秒）。 */
    const val vodStartHardMs = 75_000L
    /** 0.4.30：一次起播尝试只等这么久还没首帧就换下一个候选。0.4.31 后修正：10 秒太短，魔盒+清洗线路起播常超 10 秒，
     *  每条线还没起播就被切、一直换源。放宽到 25 秒，计时在引擎真正 play() 与换内核时重置（解析/嗅探不算）。 */
    const val vodSwitchStartTimeoutMs = 25_000L
    /** 播中卡死：进度/画面不动这么久（不在缓冲）→ 软恢复（暂停→继续）。 */
    const val stallSoftMs = 7_000L
    /** 播中卡死：缓冲中进度不动这么久 → 软恢复。 */
    const val stallSoftBufferingMs = 12_000L
    /** 软恢复后再过这么久还不动 → 同地址从当前进度重开。 */
    const val stallReopenMs = 8_000L
    /** 每集原地重开额度（稳播 60 秒回满）。 */
    const val stallMaxReopens = 3

    // ---- 0.4.17：parses 解析接口（旧版 12.52 同款数字）----
    /** type 1 JSON 解析接口单个超时。 */
    const val parseApiTimeoutMs = 8000L
    /** type 1 最多轮询几个接口。 */
    const val parseApiMaxTries = 3
    /** type 0 网页解析嗅探队列最多试几条（原页面兜底不算）。 */
    const val parseWebMaxTries = 5
    /** 嗅探/静态解析队列里每条等多久没拿到直链就换下一条（单条 WebView 队列仍用 sniffTimeoutMs）。
     *  2026-12-23 放宽 6s→12s：解析站 JS 取流（iframe + api 请求）常超 6 秒，太紧会误杀活线。 */
    const val sniffQueueTimeoutMs = 12000L
    /** 平台线直取（爱奇艺 dash / 优酷 ups）单请求超时与整段上限：直取失败要尽快落回 789 解析后备，别拖起播。 */
    const val directReqTimeoutMs = 6000L
    const val directTotalTimeoutMs = 10000L

    /** 0.4.30：起播失败先试同源其他线路，同源试完自动换下一个源（用户 2026-12-21 要求；fix16 曾只同源）。 */
    const val autoSwitchOtherSource = true
}
