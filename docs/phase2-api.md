# ZXYS 2a 数据层 API 概要（给 2b 界面用）

仓库：`src/zxys`（as836000/zxys-multiplatform，main）。包：`com.linas.zxys.data`（commonMain）、`com.linas.zxys.platform`（平台接口）、`com.linas.zxys.engine`（androidMain）。
所有逻辑来自安卓 fix16（`atv-final/app/src/main/java/com/linas/tvplayer`），文件头注释写了来源文件与对应的 fix 号。

## 0. 启动
- 安卓：`ZxysApp`（androidApp，已在 manifest 里）`onCreate` 调 `ZxysAndroid.init(this)`、注册 `ZxysAndroid.pyEngine = PyEngine`、跑一次 `LegacyMigration.migrateIfNeeded`。**任何 `Stores()` 都必须在 init 之后**（filesDir 从这里来）。
- 桌面：数据目录 Win `%APPDATA%/ZXYS/files`、mac `~/Library/Application Support/ZXYS/files`、Linux `~/.zxys/files`。iOS：`~/Library/Application Support/zxys`。

## 1. 模型（Models.kt，字段/JSON 键与旧版一致）
`VodSource(id,name,api,kind[api|website|spider|jar],enabled,jarUrl,ext,searchable)` · `.isEngineKind`
`VodItem(id,name,pic,remarks,year,sourceName,typeName,sourceId)` ← **新增 sourceId**（替代旧 ItemSourceTags，聚合/去重/找源都按它）
`VodDetail(id,name,pic,year,area,actor,director,content,lines: List<PlayLine>)` · `PlayLine(name, episodes)` · `Episode(name,url)`
`LiveChannel(name,url,group,source,logo,catchup,catchupDays,ua,referer)` · `MergedChannel(name,group,source,lines)` · `LiveSubscription(id,name,url,ua)`
`WatchProgress` · `FavoriteVod(sourceApi,vodId,title,pic)` · `FavoriteLive(name,url,group,ua,referer)` · `SavedLink` · `RadioStation`
`AggResult(name,pic,items)` · `AltSource` · `AltLine` · `AltSourceEp(lineName, episode)` · `EpgProg(startMs,endMs,title)`
错误：`FetchException(error: FetchError[Network|Http|Empty|Parse|Engine|Unsupported], detail)`、`NeedsSniffingException(pageUrl)`、`JarUnavailableException(message)`。给用户的一句话：`VodClient.describeFailure(e)`。

## 2. 点播：VodRepository（推荐入口，按 kind 分发 CMS / jar / py）
```kotlin
val repo = VodRepository()                 // stores + 平台 SpiderEngine
repo.browsableSources(): List<VodSource>   // 启用的 api/jar/py 源
repo.isRunnable(src): Boolean              // false → 灰显 repo.spider.unavailableReason（桌面/iOS 的 jar/py =「仅安卓可用」）
suspend repo.types(src): List<Pair<id,name>>           // CMS ac=list（过滤成人类）/ 引擎 home()
suspend repo.browse(src, type, page): Result<List<VodItem>>  // 引擎源空分类自动取第一个分类（Task 8）
suspend repo.detail(src, vodId): Result<VodDetail>
suspend repo.searchOne(src, wd)
suspend repo.searchAll(wd, targets) { results: List<AggResult>, errors: List<String> -> }  // 流式，每源 15s 封顶
suspend repo.resolvePlay(src, flag, playId): Result<Pair<url, headers>>  // CMS 原样返回；NeedsSniffingException → 去嗅探
suspend repo.resolveAltSourceLineEpisodes(src, vodId, epName, fallbackIndex): List<AltSourceEp>
repo.spider.resolveLine(src, line, resolvedIndices) { idx, url -> }     // 整线路 120s
```
直接用 `VodClient`：`browse/search/detail/fetchTypes/hotSearchTerms()/suggestTitles(key)/lastSuggest/parseEpisodes/buildApiUrl/isBlockedType`。

## 3. 搜索规则：SearchFilter / MediaUrls
- `SearchFilter.searchTargets(sources, aggOn = stores.loadAggSearch(), currentSourceId = stores.loadLastVod().first)`（12.24 searchable + fix9 聚合开关）
- `aggregate(items)`；`exactMatches(results, q)`（“全部结果”：等于 > 带季/部/集/年份/版本尾巴，同档有图在前）；`resultsOfSource(results, sourceName)`（左列单源）
  - 注：旧版 LOOSE_SOURCE 实际匹配的是**片名**不是源名，已照搬并单测锁住；`exactMatchesBySourceName` 是按源名的备选，2b 可评估。
- TV 字母键盘：`candidatePool(pool, hot, history)` → `localMatches(q, pool)` → 300ms 防抖后 `VodClient.suggestTitles(q)` → `mergeSuggestions`；提交 `resolveSubmit(q, tv, pool)`（null = 停在输入页提示点建议词）。`pinyinInitials`（GBK 一级字表，二级字落 Z，照旧）。
- `findSameEpisode(eps, epName, fallbackIndex)`、`normalizeTitle`、`findSourceFor(item, sources)`。
- `MediaUrls.isPlayableMediaUrl(url)` / `isLocalProxyUrl` / `looksLikeMediaUrl`；`sniffIfPage(url)`（fix16）、`VideoSniffer.sniff(url)`。

## 4. 导入：ImportStore
```kotlin
suspend ImportStore.importSourceText(stores, raw): ImportOutcome   // Ok / Fail / LiveOk(跳直播页)；.message 直接显示
ImportStore.deleteConfig(stores, historyKey, vodMode): DeleteConfigResult  // 12.44 点播/直播分开删；doomedSources 交给平台清缓存：
    // 安卓：spider → PyEngine.deleteScript(api)；jar → JarEngine.deleteJarCache(jarUrl)（suspend）
ImportStore.normalizeImportText / splitBatch / hostOf / isCmsApiUrl
```
导入历史：`stores.loadImportHistory()`；映射：`stores.importMappingFor(key)`。

## 5. 存储：Stores（同步落盘、原子写、进程级锁；文件名同旧版）
源：`loadVodSources/saveVodSources/addVodSources/deleteVodSources(ids)/setVodSourceEnabled` · 直播：`loadLiveSubs/saveLiveSubs/deleteLiveSubsByUrls/loadLiveCustom/saveLiveCustom` ·
断点：`saveProgress(key,title,url,pos,dur,sourceApi,vodId,epName)`（>15s、剩>30s 才记，20 条）/`progressFor(key)`/`removeProgress` ·
收藏：`loadFavVods/saveFavVods/toggleFavVod/isFavVod/loadFavLives/saveFavLives` · 历史：`recordSearchHistory/loadSearchHistory/saveSearchHistory` ·
设置：`loadPlaySpeed/savePlaySpeed`、`loadAggSearch/saveAggSearch`、`loadTvPreview/saveTvPreview`、`loadLastVod/saveLastVod`、`loadLastLiveSub/saveLastLiveSub`、`loadWallpaper` · `transaction { }`。

## 6. 直播 / EPG
`LiveRepository().loadAll(): LoadResult(channels, failed, error)` → `initialSource(channels)`、`sourceNames(channels)` →
`PlaylistParser.mergeForSource(channels, currentSource)` → `groupMerged(merged)`（空分组 =“全部”）。
`EpgStore.load()`（6h 缓存）→ `progsFor(map, channelName)` → `nowAndNext(progs)`。

## 7. 播放：PlayerEngine（platform）
```kotlin
val engine = createPlayerEngine()            // 安卓 VlcPlayerEngine（libVLC 3.6）；桌面/iOS 第三期
PlayerSurface(engine, Modifier.fillMaxSize()) // Compose；安卓 AndroidView(VLCVideoLayout) 自动 attachSurface
engine.play(PlayRequest(url, headers, ua, referer, startMs, speed, vod = true, adFilter = true, newEpisode = true))
engine.events: SharedFlow<PlayerEvent>       // Playing / Paused / Error(detail) / Ended / Guard(action, message)
engine.state / positionMs / durationMs / isBuffering / userPaused / togglePause() / seekBy / seekTo / setSpeed / stop / release
```
- 点播自动：起播前 AdFilter 去插播广告（`AdFilter.lastRemoved` 给“已去除 N 段插播广告”小胶囊）；起播后 `VodWatchdog` 每 500ms：
  起播判死 35s/空闲 20s/硬顶 75s → `Guard("START_FAILED")`；卡 7s（缓冲 12s）→ 自动 nudge + `Guard("SOFT")`；再 8s → 自动原地重开 + `Guard("REOPEN")`；额度 3 次用完 → `Guard("GIVE_UP")`。
- 2b 播放页要做的兜底链（旧 PlayerActivity 的逻辑，未搬，因为是界面状态机）：`Error` 且未出首帧 → `PlaybackGuard.shouldRetrySameUrl(url)` 先同址重试一次，再换**同源**其他线路（fix16 `PlayerConfig.autoSwitchOtherSource = false`）；`START_FAILED`/`GIVE_UP` 且 `!PlaybackGuard.startedOk` → 换线；`Ended` 判是否真播完（首帧有、距片尾 ≤5s 或进度 ≥97%）再下一集，否则 `takeReopen` 原地重开。换线期间设 `(engine as VlcPlayerEngine).switching = true`。直播的 5s 死流 / mid-stall / dead-zone 判定也在播放页。
- `PlayerConfig` 全部数字（fix16 版本）。

## 8. 爬虫引擎：SpiderEngine（platform，实现 SpiderEngineApi）
安卓 `AndroidSpiderEngine`：jar → `JarEngine`（DexClassLoader、Guard .so、`LocalProxyServer` 127.0.0.1:9978–9999、宿主库 gson/okhttp/re2j/slf4j/smbj/Sardine、catvod 宿主类 `com.github.catvod.*` 包名不变）；py → `PyEngine`（Chaquopy 3.10，androidApp 里）。
`JarEngine.selfCheck()` / `PyEngine.selfCheck()` 给开发工具页。桌面/iOS：`UnsupportedSpiderEngine("仅安卓可用")`。

## 9. 一键测试：SourceTester
`SourceTester().testVodSources(sources) { id, state -> }` / `testLiveSubs(subs) { url, state -> }`；`state.statusText()`（✓ 可用 / ✗ 不可用：原因 / 无法测试：原因）。

## 10. 安全存储 / 迁移
`createSecureStore()`：安卓 = 旧 SecretStore（EncryptedSharedPreferences "zxys_secrets"）。
`LegacyMigration`（androidMain）：`migrateIfNeeded(ctx, legacyDir)`（一次性）、`importFromDirectory(dir, filesDir)`、`convertStoreFile(name, text)`、`normalizeInPlace(stores)`、`convertLegacyPrefs`（zxys_prefs 音乐偏好 → settings `legacy.*`）。
现在包名 .next 读不到旧沙箱：把旧 filesDir 拷到 `Android/data/com.linas.tvplayer.next/files/legacy-import/` 首启即导入；改回 com.linas.tvplayer 覆盖安装后文件原地可读。

## 11. 调试入口
设置页现在是 `DataDebugScreen`（导入配置 + 聚合搜索），2b 做正式设置页时删掉。
