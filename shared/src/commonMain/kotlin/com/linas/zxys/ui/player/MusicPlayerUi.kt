package com.linas.zxys.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.ArrowBackIosNew
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.SkipNext
import androidx.compose.material.icons.outlined.SkipPrevious
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.linas.zxys.music.LyricLine
import com.linas.zxys.music.MusicLyrics
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.ui.LocalApp
import com.linas.zxys.ui.home.requestFocusSafely
import com.linas.zxys.ui.kit.BUTTON_FOCUS_SCALE
import com.linas.zxys.ui.kit.GlassLevel
import com.linas.zxys.ui.kit.GoldProgress
import com.linas.zxys.ui.kit.IconCircle
import com.linas.zxys.ui.kit.LocalZxLayout
import com.linas.zxys.ui.kit.ZxImage
import com.linas.zxys.ui.kit.formatTime
import com.linas.zxys.ui.kit.gentleWheel
import com.linas.zxys.ui.kit.liquidGlass
import com.linas.zxys.ui.kit.zxFocusable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * 音乐播放页（点歌不再进视频页黑屏）：大封面为主、封面铺底只留一层淡氛围、歌名歌手、
 * 歌词同步滚动（可手动滚，停手几秒后恢复跟唱）、可拖进度条、上一首 / 播放暂停 / 下一首、返回。
 * 矮屏时封面自适应缩小，控制区不被挤出屏幕。播放本身仍走 PlayerController + 现有引擎，
 * 这里只换界面；PlayerSurface 仍挂在底下（引擎行为不变），本层不透明盖住。
 */
@Composable
internal fun MusicPlayerUi(ctl: PlayerController, fallbackCover: String, onBack: () -> Unit) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val ep = ctl.playList.getOrNull(ctl.curIdx)
    val track = remember(ep?.url) { ep?.let { com.linas.zxys.ui.library.LazyPlay.parseMusic(it.url) } }
    val title = track?.title?.takeIf { it.isNotBlank() } ?: ep?.name ?: ctl.title
    val artist = track?.artist.orEmpty()
    // 兜底补到的封面（酷我搜索顺带）：随当前曲目走，切歌就清掉，不串到下一首
    var extraCover by remember(ep?.url) { mutableStateOf("") }
    val cover = track?.cover?.takeIf { it.isNotBlank() }
        ?: extraCover.takeIf { it.isNotBlank() }
        ?: fallbackCover
    val durMs = if (ctl.durationMs > 0) ctl.durationMs else (track?.durationSec ?: 0) * 1000L

    var lines by remember { mutableStateOf<List<LyricLine>>(emptyList()) }
    var lyricLoading by remember { mutableStateOf(false) }
    LaunchedEffect(ep?.url) {
        lines = emptyList()
        val url = ep?.url ?: return@LaunchedEffect
        lyricLoading = true
        try {
            val (lyric, fetchedCover) = com.linas.zxys.ui.library.LazyPlay.lyricAndCover(app, url)
            lines = MusicLyrics.parse(lyric)
            if (fetchedCover.isNotBlank()) extraCover = fetchedCover
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            lines = emptyList()
        } finally {
            lyricLoading = false
        }
    }
    val current = MusicLyrics.currentIndex(lines, ctl.positionMs)

    val playFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (tv) { delay(200); requestFocusSafely(playFocus) } }

    val padH = if (tv) 96.dp else 20.dp
    Box(Modifier.fillMaxSize().background(c.bg)) {
        // 背景封面只留淡氛围，大封面是主角，两处不重复抢眼
        if (cover.isNotBlank()) ZxImage(cover, Modifier.fillMaxSize(), alpha = 0.12f, placeholderText = title)
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.55f), Color.Black.copy(alpha = 0.88f)))
            )
        )
        Column(
            Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(start = padH, end = padH, top = if (tv) 48.dp else 14.dp, bottom = if (tv) 48.dp else 18.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconCircle(Icons.Outlined.ArrowBackIosNew, onBack, size = if (tv) 60.dp else 44.dp)
                Spacer(Modifier.width(16.dp))
                Text(
                    listOfNotNull(track?.sourceName?.takeIf { it.isNotBlank() }, "第 ${ctl.curIdx + 1} / ${ctl.playList.size} 首")
                        .joinToString("  ·  "),
                    color = c.text2, fontSize = if (tv) 18.sp else 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (ctl.buffering && !ctl.userPaused) {
                    CircularProgressIndicator(color = c.accent, strokeWidth = 3.dp, modifier = Modifier.size(if (tv) 30.dp else 22.dp))
                    Spacer(Modifier.width(10.dp))
                    Text("加载中…", color = c.text2, fontSize = if (tv) 17.sp else 13.sp)
                }
            }
            Spacer(Modifier.height(if (tv) 28.dp else 14.dp))
            // 矮屏（横屏手机 / 小窗口）封面自适应缩小，歌词区保底、控制区不被挤出屏幕
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val compact = maxHeight < if (tv) 560.dp else 540.dp
                if (tv) {
                    Row(Modifier.fillMaxSize()) {
                        Column(Modifier.width(if (compact) 300.dp else 460.dp)) {
                            MusicCover(cover, title, Modifier.fillMaxWidth().aspectRatio(1f))
                            Spacer(Modifier.height(if (compact) 16.dp else 26.dp))
                            Text(
                                title, color = c.text, fontSize = if (compact) 30.sp else 38.sp,
                                fontWeight = FontWeight.Black, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            )
                            if (artist.isNotBlank()) Text(
                                artist + (track?.album?.takeIf { it.isNotBlank() }?.let { "  ·  $it" } ?: ""),
                                color = c.text2, fontSize = if (compact) 18.sp else 21.sp, maxLines = 1,
                                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 10.dp),
                            )
                        }
                        Spacer(Modifier.width(if (compact) 40.dp else 64.dp))
                        MusicLyricsPane(lines, current, lyricLoading, tv, Modifier.weight(1f).fillMaxHeight())
                    }
                } else {
                    val coverSize = when {
                        maxHeight < 420.dp -> 104.dp
                        compact -> 148.dp
                        else -> 210.dp
                    }
                    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                        MusicCover(cover, title, Modifier.size(coverSize))
                        Spacer(Modifier.height(if (compact) 10.dp else 16.dp))
                        Text(
                            title, color = c.text, fontSize = if (compact) 19.sp else 22.sp,
                            fontWeight = FontWeight.Black, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                        )
                        if (artist.isNotBlank()) Text(
                            artist, color = c.text2, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center, modifier = Modifier.padding(top = 6.dp),
                        )
                        Spacer(Modifier.height(if (compact) 6.dp else 10.dp))
                        MusicLyricsPane(lines, current, lyricLoading, tv, Modifier.weight(1f).fillMaxWidth())
                    }
                }
            }
            ctl.hint?.let { hint ->
                Text(hint, color = c.accent2, fontSize = if (tv) 18.sp else 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(10.dp))
            }
            Spacer(Modifier.height(if (tv) 26.dp else 14.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(formatTime(ctl.positionMs), color = c.text, fontSize = if (tv) 20.sp else 13.sp)
                MusicSeekBar(ctl, tv, Modifier.weight(1f).padding(horizontal = if (tv) 24.dp else 12.dp))
                Text(formatTime(durMs), color = c.text2, fontSize = if (tv) 20.sp else 13.sp)
            }
            Spacer(Modifier.height(if (tv) 24.dp else 14.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 上一首永远可按：播过 3 秒先回本首开头，第一首也回开头，其余去上一首（与图标一致，不灰着装死）
                MusicRoundButton(
                    Icons.Outlined.SkipPrevious, tv, big = false,
                    enabled = ctl.playList.isNotEmpty(),
                ) {
                    when {
                        ctl.positionMs > 3000 -> ctl.seekTo(0)
                        ctl.curIdx > 0 -> ctl.playAt(ctl.curIdx - 1, 0, force = true)
                        else -> ctl.seekTo(0)
                    }
                }
                Spacer(Modifier.width(if (tv) 36.dp else 24.dp))
                MusicRoundButton(
                    if (ctl.userPaused) Icons.Filled.PlayArrow else Icons.Filled.Pause, tv, big = true,
                    focusRequester = playFocus,
                ) { ctl.togglePause() }
                Spacer(Modifier.width(if (tv) 36.dp else 24.dp))
                MusicRoundButton(
                    Icons.Outlined.SkipNext, tv, big = false,
                    enabled = ctl.curIdx < ctl.playList.lastIndex,
                ) {
                    if (ctl.curIdx < ctl.playList.lastIndex) ctl.playAt(ctl.curIdx + 1, 0, force = true)
                }
            }
        }
    }
}

@Composable
private fun MusicCover(cover: String, title: String, modifier: Modifier) {
    val c = ZxTheme.colors
    val shape = RoundedCornerShape(24.dp)
    Box(modifier.clip(shape).background(Color.White.copy(alpha = 0.06f)), contentAlignment = Alignment.Center) {
        if (cover.isNotBlank()) {
            ZxImage(cover, Modifier.fillMaxSize(), placeholderText = title)
        } else {
            Icon(Icons.Outlined.MusicNote, null, tint = c.accent2.copy(alpha = 0.7f), modifier = Modifier.size(96.dp))
        }
    }
}

/**
 * 歌词区：有时间轴时当前行高亮并自动滚到中间附近；没歌词显示暂无歌词。
 * 手动滚动随时可用（触摸 / 鼠标滚轮）：手动滚后自动跟唱暂停，停手 4 秒再恢复并滚回当前行。
 */
@Composable
private fun MusicLyricsPane(lines: List<LyricLine>, current: Int, loading: Boolean, tv: Boolean, modifier: Modifier) {
    val c = ZxTheme.colors
    if (lines.isEmpty()) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Text(
                if (loading) "歌词加载中…" else "暂无歌词",
                color = c.text3, fontSize = if (tv) 22.sp else 15.sp, textAlign = TextAlign.Center,
            )
        }
        return
    }
    val synced = lines.any { it.timeMs >= 0 }
    val state = rememberLazyListState()
    var manualHold by remember { mutableStateOf(false) }
    var programmatic by remember { mutableStateOf(false) }
    val dragged by state.interactionSource.collectIsDraggedAsState()
    // 自动滚期间用户抓取拖拽也算手动，立刻暂停跟唱
    LaunchedEffect(dragged) { if (dragged) manualHold = true }
    // 区分手动滚与自动滚：自动滚期间不算手动；手动停下 4 秒解除暂停（再滚会取消这次计时）
    LaunchedEffect(state.isScrollInProgress) {
        if (state.isScrollInProgress) {
            if (!programmatic) manualHold = true
        } else if (manualHold) {
            delay(4_000)
            manualHold = false
        }
    }
    LaunchedEffect(current, manualHold) {
        if (synced && current >= 0 && !manualHold) {
            programmatic = true
            try {
                state.animateScrollToItem((current - 2).coerceAtLeast(0))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // 列表还没量好时滚不动，下次当前行变化再滚
            } finally {
                programmatic = false
            }
        }
    }
    LazyColumn(
        modifier.gentleWheel(state), state = state, userScrollEnabled = true,
        contentPadding = PaddingValues(vertical = if (tv) 24.dp else 16.dp),
        verticalArrangement = Arrangement.spacedBy(if (tv) 18.dp else 12.dp),
    ) {
        itemsIndexed(lines, key = { i, l -> "$i:${l.timeMs}" }) { i, line ->
            val isCur = synced && i == current
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    line.text,
                    color = if (isCur) c.accent2 else c.text2.copy(alpha = if (synced) 0.75f else 1f),
                    fontSize = if (tv) (if (isCur) 30.sp else 24.sp) else (if (isCur) 19.sp else 16.sp),
                    fontWeight = if (isCur) FontWeight.Black else FontWeight.Normal,
                    textAlign = TextAlign.Center,
                )
                if (line.translation.isNotBlank()) Text(
                    line.translation,
                    color = if (isCur) c.text2 else c.text3,
                    fontSize = if (tv) 19.sp else 13.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}

/** 进度条：点按 / 拖动定位；遥控聚焦时左右键 ±10 秒，确认键暂停 / 继续。 */
@Composable
private fun MusicSeekBar(ctl: PlayerController, tv: Boolean, modifier: Modifier) {
    val dur = ctl.durationMs
    var w by remember { mutableStateOf(IntSize.Zero) }
    var dragFrac by remember { mutableStateOf<Float?>(null) }
    val frac = dragFrac ?: if (dur > 0) (ctl.positionMs.toFloat() / dur).coerceIn(0f, 1f) else 0f
    Box(
        modifier
            .height(if (tv) 44.dp else 40.dp)
            .onSizeChanged { w = it }
            .onPreviewKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) false
                else when (e.key) {
                    Key.DirectionLeft -> { ctl.seekBy(-10_000); true }
                    Key.DirectionRight -> { ctl.seekBy(10_000); true }
                    else -> false
                }
            }
            .zxFocusable(RoundedCornerShape(50), { ctl.togglePause() }, 1.02f, null, glow = false)
            .pointerInput(dur) {
                detectTapGestures { o -> if (dur > 0 && w.width > 0) ctl.seekTo((o.x / w.width * dur).toLong()) }
            }
            .pointerInput(dur) {
                detectDragGestures(
                    onDragStart = { o -> if (w.width > 0) dragFrac = (o.x / w.width).coerceIn(0f, 1f) },
                    onDragEnd = { dragFrac?.let { f -> if (dur > 0) ctl.seekTo((f * dur).toLong()) }; dragFrac = null },
                    onDragCancel = { dragFrac = null },
                ) { ch, _ -> if (w.width > 0) dragFrac = (ch.position.x / w.width).coerceIn(0f, 1f) }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        GoldProgress(frac, Modifier.fillMaxWidth(), height = if (dragFrac != null) 8.dp else if (tv) 7.dp else 5.dp)
        val knob = if (tv) 26.dp else 18.dp
        androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
            Box(
                Modifier.offset(x = (maxWidth - knob) * frac).size(knob).clip(CircleShape).background(Color.White)
                    .border(2.dp, ZxTheme.colors.accent, CircleShape)
            )
        }
    }
}

@Composable
private fun MusicRoundButton(
    icon: ImageVector,
    tv: Boolean,
    big: Boolean,
    enabled: Boolean = true,
    focusRequester: FocusRequester? = null,
    onClick: () -> Unit,
) {
    val c = ZxTheme.colors
    val size = if (big) (if (tv) 104.dp else 68.dp) else (if (tv) 76.dp else 52.dp)
    Box(
        Modifier.size(size)
            .zxFocusable(CircleShape, { if (enabled) onClick() }, BUTTON_FOCUS_SCALE, focusRequester, enabled = enabled)
            .then(
                if (big) Modifier.clip(CircleShape).background(c.accentGradient)
                    .border(2.dp, Color.White.copy(alpha = 0.6f), CircleShape)
                else Modifier.liquidGlass(CircleShape, GlassLevel.Regular)
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon, null,
            tint = (if (big) c.accentInk else c.text).copy(alpha = if (enabled) 1f else 0.35f),
            modifier = Modifier.size(size * 0.45f),
        )
    }
}
