package com.linas.zxys.ui.player

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.ArrowBackIosNew
import androidx.compose.material.icons.outlined.FavoriteBorder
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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.linas.zxys.music.LyricLine
import com.linas.zxys.music.MusicLyrics
import com.linas.zxys.platform.decodeBackdrop
import com.linas.zxys.res.Res
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.ui.LocalApp
import com.linas.zxys.ui.home.requestFocusSafely
import com.linas.zxys.ui.kit.BUTTON_FOCUS_SCALE
import com.linas.zxys.ui.kit.GoldProgress
import com.linas.zxys.ui.kit.IconCircle
import com.linas.zxys.ui.kit.LocalZxLayout
import com.linas.zxys.ui.kit.ZxImage
import com.linas.zxys.ui.kit.formatTime
import com.linas.zxys.ui.kit.zxFocusable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.ExperimentalResourceApi

/**
 * 音乐播放页定版（0.4.38，样机 A2724789）：大封面永远是歌曲自己的封面（美女只在封面外层背景里）、
 * 歌名/歌手、三行歌词（上一行淡、当前行加粗、下一行淡；没歌词整行隐藏，绝不编假词）、
 * 进度条+两端时间、喜欢/上一首/播放暂停/下一首。背景是 composeResources/files/bg/music_woman_*.webp
 * （只含美女花海日落场景，无 UI 无封面），文字落在白色磨砂膜上用深藏青字保证可读。
 * 播放仍走 PlayerController + 现有引擎；歌名/歌手/封面/歌词走 LazyPlay 现取的真实曲目数据。
 * 矮屏时封面自适应缩小，控制区不被挤出屏幕。PlayerSurface 仍挂在底下（引擎行为不变）。
 */
@Composable
internal fun MusicPlayerUi(ctl: PlayerController, fallbackCover: String, onBack: () -> Unit) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val ink = Color(0xFF1E2A4A)
    val inkSoft = ink.copy(alpha = 0.62f)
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

    // 喜欢（定版）：按曲目 url 存 music_likes.json，播中点红心即切换
    var likes by remember { mutableStateOf(app.stores.loadMusicLikes()) }
    val liked = ep?.url?.let { it in likes } ?: false
    fun toggleLike() {
        val u = ep?.url ?: return
        likes = if (u in likes) likes - u else likes + u
        app.stores.saveMusicLikes(likes)
    }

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
    Box(Modifier.fillMaxSize().background(Color(0xFFF6DEEA))) {
        // 定版背景：美女花海日落只铺封面外层（资产只含场景，无 UI 无封面）；曲目自己的封面仍是大封面
        MusicWomanBackdrop()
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
                    color = inkSoft, fontSize = if (tv) 18.sp else 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.45f))
                        .border(1.dp, Color.White.copy(alpha = 0.55f), RoundedCornerShape(50))
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                )
                if (ctl.buffering && !ctl.userPaused) {
                    CircularProgressIndicator(color = ink, strokeWidth = 3.dp, modifier = Modifier.size(if (tv) 30.dp else 22.dp))
                    Spacer(Modifier.width(10.dp))
                    Text("加载中…", color = inkSoft, fontSize = if (tv) 17.sp else 13.sp)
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
                            Column(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp))
                                    .background(Color.White.copy(alpha = 0.42f))
                                    .border(1.dp, Color.White.copy(alpha = 0.55f), RoundedCornerShape(20.dp))
                                    .padding(horizontal = 20.dp, vertical = 16.dp),
                            ) {
                                Text(
                                    title, color = ink, fontSize = if (compact) 30.sp else 38.sp,
                                    fontWeight = FontWeight.Black, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                )
                                if (artist.isNotBlank()) Text(
                                    artist + (track?.album?.takeIf { it.isNotBlank() }?.let { "  ·  $it" } ?: ""),
                                    color = inkSoft, fontSize = if (compact) 18.sp else 21.sp, maxLines = 1,
                                    overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 10.dp),
                                )
                            }
                        }
                        Spacer(Modifier.width(if (compact) 40.dp else 64.dp))
                        Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                            MusicThreeLyrics(lines, current, tv = true)
                        }
                    }
                } else {
                    val coverSize = when {
                        maxHeight < 420.dp -> 150.dp
                        compact -> 190.dp
                        else -> 238.dp
                    }
                    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                        MusicCover(cover, title, Modifier.size(coverSize))
                        Spacer(Modifier.height(if (compact) 10.dp else 16.dp))
                        Column(
                            Modifier.clip(RoundedCornerShape(18.dp)).background(Color.White.copy(alpha = 0.42f))
                                .border(1.dp, Color.White.copy(alpha = 0.55f), RoundedCornerShape(18.dp))
                                .padding(horizontal = 18.dp, vertical = 10.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(
                                title, color = ink, fontSize = if (compact) 19.sp else 22.sp,
                                fontWeight = FontWeight.Black, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center,
                            )
                            if (artist.isNotBlank()) Text(
                                artist, color = inkSoft, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center, modifier = Modifier.padding(top = 6.dp),
                            )
                        }
                        Spacer(Modifier.height(if (compact) 6.dp else 10.dp))
                        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            MusicThreeLyrics(lines, current, tv = false)
                        }
                    }
                }
            }
            ctl.hint?.let { hint ->
                Text(hint, color = inkSoft, fontSize = if (tv) 18.sp else 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(10.dp))
            }
            Spacer(Modifier.height(if (tv) 26.dp else 14.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(formatTime(ctl.positionMs), color = ink, fontSize = if (tv) 20.sp else 13.sp)
                MusicSeekBar(ctl, tv, Modifier.weight(1f).padding(horizontal = if (tv) 24.dp else 12.dp))
                Text(formatTime(durMs), color = inkSoft, fontSize = if (tv) 20.sp else 13.sp)
            }
            Spacer(Modifier.height(if (tv) 24.dp else 14.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 喜欢（定版）：红心即曲目状态，播中可点；没曲目时灰掉
                MusicRoundButton(
                    if (liked) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder, tv, big = false,
                    enabled = ep?.url != null, tint = if (liked) Color(0xFFE5486C) else null,
                ) { toggleLike() }
                Spacer(Modifier.width(if (tv) 36.dp else 24.dp))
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
    Box(modifier.clip(shape).background(Color.White.copy(alpha = 0.25f)).border(2.dp, Color.White.copy(alpha = 0.85f), shape), contentAlignment = Alignment.Center) {
        if (cover.isNotBlank()) {
            ZxImage(cover, Modifier.fillMaxSize(), placeholderText = title)
        } else {
            Icon(Icons.Outlined.MusicNote, null, tint = c.accent2.copy(alpha = 0.7f), modifier = Modifier.size(96.dp))
        }
    }
}

/**
 * 定版背景（只场景）：竖/横窗口各一张 webp（美女在左、花海日落，右侧天空留白），
 * 按 256px 取整解码铺满，再盖一层柔白渐变；图没解出来时留外层粉底色。
 * 资产只含场景本身：没有 UI、没有歌曲封面（封面永远是曲目自己的图）。
 */
@OptIn(ExperimentalResourceApi::class)
@Composable
private fun MusicWomanBackdrop() {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val file = if (maxWidth >= maxHeight) "files/bg/music_woman_landscape.webp" else "files/bg/music_woman_portrait.webp"
        val wPx = ((constraints.maxWidth + 255) / 256) * 256
        val hPx = ((constraints.maxHeight + 255) / 256) * 256
        val bmp by produceState<ImageBitmap?>(null, file, wPx, hPx) {
            value = withContext(Dispatchers.Default) {
                try { decodeBackdrop(Res.readBytes(file), wPx, hPx) } catch (_: Throwable) { null }
            }
        }
        bmp?.let { img ->
            Image(BitmapPainter(img), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(
                    listOf(
                        Color.White.copy(alpha = 0.34f),
                        Color.White.copy(alpha = 0.16f),
                        Color(0xFFFCE7F3).copy(alpha = 0.30f),
                        Color.White.copy(alpha = 0.46f),
                    )
                )
            )
        )
    }
}

/**
 * 三行歌词（定版）：上一行淡、当前行加粗大字、下一行淡；还没到第一行时第一行按下一行淡显。
 * lines 为空直接不画（中段留白）；翻译只挂在当前行下小字。不编词、不放词曲元数据。
 */
@Composable
private fun MusicThreeLyrics(lines: List<LyricLine>, current: Int, tv: Boolean) {
    if (lines.isEmpty()) return
    val ink = Color(0xFF1E2A4A)
    val started = current >= 0
    val cur = (if (started) current else 0).coerceIn(0, lines.lastIndex)
    val dim = ink.copy(alpha = 0.5f)
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        lines.getOrNull(cur - 1)?.let { prev ->
            Text(prev.text, color = dim, fontSize = if (tv) 24.sp else 16.sp, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(if (tv) 14.dp else 10.dp))
        }
        Text(
            lines[cur].text,
            color = ink,
            fontSize = if (tv) (if (started) 34.sp else 24.sp) else (if (started) 21.sp else 16.sp),
            fontWeight = if (started) FontWeight.Black else FontWeight.Normal,
            textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
        if (started && lines[cur].translation.isNotBlank()) Text(
            lines[cur].translation, color = ink.copy(alpha = 0.62f), fontSize = if (tv) 18.sp else 13.sp,
            textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp),
        )
        lines.getOrNull(cur + 1)?.let { next ->
            Spacer(Modifier.height(if (tv) 14.dp else 10.dp))
            Text(next.text, color = dim, fontSize = if (tv) 24.sp else 16.sp, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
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
    tint: Color? = null,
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
                else Modifier.clip(CircleShape).background(Color.White.copy(alpha = 0.55f)).border(1.5.dp, Color.White.copy(alpha = 0.75f), CircleShape)
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon, null,
            tint = (tint ?: if (big) c.accentInk else Color(0xFF1E2A4A)).copy(alpha = if (enabled) 1f else 0.35f),
            modifier = Modifier.size(size * 0.45f),
        )
    }
}
