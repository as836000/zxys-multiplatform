package com.linas.zxys.ui.kit

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.network.httpHeaders
import com.linas.zxys.theme.ZxTheme

/* ---------------- 图片 ---------------- */

/**
 * 直播台标（m3u tvg-logo）：等比完整显示不裁；没台标/拉不到给深色占位 + 台名首字，绝不白块。
 */
@Composable
fun ChannelLogo(name: String, logo: String, modifier: Modifier = Modifier) {
    val c = ZxTheme.colors
    Box(
        modifier.clip(RoundedCornerShape(8.dp)).background(Color.White.copy(alpha = 0.06f)),
        contentAlignment = Alignment.Center
    ) {
        if (logo.isNotBlank()) {
            ZxImage(logo, Modifier.fillMaxSize().padding(3.dp), contentScale = ContentScale.Fit)
        } else {
            Text(name.take(1), color = c.accent2.copy(alpha = 0.7f), fontSize = 15.sp, fontWeight = FontWeight.Bold)
        }
    }
}

/** 网络图（Coil 3）。地址为空或加载失败时画占位（深色渐变 + 片名首字）。 */
@Composable
fun ZxImage(
    url: String,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    alignment: Alignment = Alignment.Center,
    placeholderText: String = "",
    alpha: Float = 1f,
) {
    val c = ZxTheme.colors
    val override = LocalImageOverride.current
    Box(modifier) {
        val painter = if (url.isNotBlank()) override?.invoke(url) else null
        // 0.4.19：海报兜底链——老盒子 https 证书/TLS 或 webp 解不了时依次试 http、.jpg（魔盒列表海报全是文字占位）
        // 多字段备选（| 分隔）× 协议互换 × webp→jpg，哪条先出来用哪条。
        // 0.4.20：挪到 PosterUrl.candidates——另外整理 //、mac:、空格中文，拆出「地址@Referer=…」里的请求头。
        val candidates = remember(url) { com.linas.zxys.data.PosterUrl.candidates(url) }
        var failed by remember(url) { mutableStateOf(candidates.isEmpty()) }
        var loaded by remember(url) { mutableStateOf(false) }
        var candIdx by remember(url) { mutableStateOf(0) }
        // 加载中也先垫占位（渐变 + 首字）；图到了就撤占位，别让整网格占位层常驻叠在海报下面（12-31 分类闪退排查：降合成层数）
        if (posterPlaceholderVisible(failed, painter != null, loaded)) {
            Box(
                Modifier.fillMaxSize().background(Brush.linearGradient(listOf(Color(0xFF2A2418), Color(0xFF111217)))),
                contentAlignment = Alignment.Center
            ) {
                if (placeholderText.isNotBlank()) Text(
                    placeholderText.take(1), color = c.accent.copy(alpha = 0.45f),
                    fontSize = 34.sp, fontWeight = FontWeight.Black
                )
            }
        }
        if (painter != null) {
            Image(painter, null, Modifier.fillMaxSize(), alignment = alignment, contentScale = contentScale, alpha = alpha)
        } else if (override == null && url.isNotBlank()) {
            val ctx = coil3.compose.LocalPlatformContext.current
            val cand = candidates.getOrNull(candIdx)
            val model = remember(cand) { cand?.let { posterRequest(ctx, it) } }
            if (model != null) AsyncImage(
                model = model,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = contentScale,
                alignment = alignment,
                alpha = alpha,
                // 0.4.4：高质量缩放（桌面 Skia 默认双线性，大图缩小 / 小图放大都发虚）
                filterQuality = PerfFlags.imageQuality,
                onError = { if (candIdx < candidates.lastIndex) candIdx++ else failed = true },
                onSuccess = { failed = false; loaded = true },
            )
        }
    }
}

/** 0.4.20：一条海报候选 → Coil 请求（片源给了 Referer / UA 等就带上；默认 UA 由 Http.imageClient 补）。 */
internal fun posterRequest(ctx: coil3.PlatformContext, c: com.linas.zxys.data.PosterUrl.Candidate, original: Boolean = false): coil3.request.ImageRequest {
    val b = coil3.request.ImageRequest.Builder(ctx).data(c.url)
    // 12-31：背景大图封顶 720×1280 解码，不再 ORIGINAL——原图可能是几千像素，Crossfade 双图同屏内存峰值翻倍，iOS 直接被杀回桌面
    if (original) b.size(HERO_DECODE_MAX_W, HERO_DECODE_MAX_H)
    if (c.headers.isNotEmpty()) {
        val h = coil3.network.NetworkHeaders.Builder()
        c.headers.forEach { (k, v) -> h.set(k, v) }
        b.httpHeaders(h.build())
    }
    return b.build()
}

/** 背景大图解码封顶（12-31 分类闪退排查：ORIGINAL 双大图 Crossfade 内存峰值杀 iOS 进程）。 */
const val HERO_DECODE_MAX_W = 720
const val HERO_DECODE_MAX_H = 1280

/** 海报占位只在没图时垫：加载成功后撤掉，失败/空地址保留。 */
fun posterPlaceholderVisible(failed: Boolean, hasPainter: Boolean, loaded: Boolean): Boolean =
    failed || (!hasPainter && !loaded)

/**
 * 0.4.4：大剧照（首页焦点大图 / 详情页背景剧照）。片源给的 vod_pic 多是 300×420 上下的小图，以前 Crop 铺满窗口右侧
 * 66%（桌面 1080p 上放大 3～4 倍）→ 很糊（用户：Windows 海报 / 详情大图太模糊）。旧 WPF 版详情页只画 200×282 小海报（按 400px 解码），从不放大。
 * 现在：按原图像素解码（不按控件下采样），铺满时放大倍数不超过 [maxUpscale]（按屏幕物理像素算）就照常 Crop 铺满；
 * 超过就按原图 × maxUpscale 的大小贴在 [alignment] 一侧，四周淡出到页面底色（不再糊成一片）。
 * 真电视（遥控、10 英尺）保持原来的铺满效果。
 */
@Composable
fun HeroImage(
    url: String,
    modifier: Modifier = Modifier,
    alignment: Alignment = Alignment.TopEnd,
    alpha: Float = 1f,
    fadeEnabled: Boolean = true,
    fadeLeft: Float = 0.35f,
    fadeBottom: Float = 0.3f,
    maxUpscale: Float = 1.5f,
) {
    val override = LocalImageOverride.current
    val cands = remember(url) { com.linas.zxys.data.PosterUrl.candidates(url) }
    if (LocalZxLayout.current.isTvDevice || cands.isEmpty() || (override != null && override(url) != null)) {
        ZxImage(url, modifier.fadeEdges(fadeEnabled, left = fadeLeft, bottom = fadeBottom), alignment = alignment, alpha = alpha)
        return
    }
    val ctx = coil3.compose.LocalPlatformContext.current
    // 0.4.20：| 连的多条地址以前整串交给 Coil（必然失败，大图空白）；现在和 ZxImage 一样逐条试
    var idx by remember(url) { mutableStateOf(0) }
    val cand = cands[idx.coerceIn(0, cands.lastIndex)]
    val req = remember(cand) { posterRequest(ctx, cand, original = true) }
    val painter = coil3.compose.rememberAsyncImagePainter(req, filterQuality = PerfFlags.imageQuality)
    val st by painter.state.collectAsState()
    if (st is coil3.compose.AsyncImagePainter.State.Error && idx < cands.lastIndex) androidx.compose.runtime.LaunchedEffect(st) { idx++ }
    BoxWithConstraints(modifier) {
        val ok = st as? coil3.compose.AsyncImagePainter.State.Success ?: return@BoxWithConstraints
        val iw = ok.painter.intrinsicSize.width
        val ih = ok.painter.intrinsicSize.height
        val bw = constraints.maxWidth.toFloat()
        val bh = constraints.maxHeight.toFloat()
        if (!(iw > 0f && ih > 0f && bw > 0f && bh > 0f) || kotlin.math.max(bw / iw, bh / ih) <= maxUpscale) {
            Image(painter, null, Modifier.fillMaxSize().fadeEdges(fadeEnabled, left = fadeLeft, bottom = fadeBottom), alignment = alignment, contentScale = ContentScale.Crop, alpha = alpha)
            return@BoxWithConstraints
        }
        val d = LocalDensity.current
        val w = kotlin.math.min(iw * maxUpscale, bw)
        val h = kotlin.math.min(ih * maxUpscale, bh)
        val centered = alignment == Alignment.TopCenter || alignment == Alignment.Center
        Image(
            painter, null,
            Modifier.align(alignment).size(with(d) { w.toDp() }, with(d) { h.toDp() })
                .fadeEdges(true, left = if (w < bw || centered) 0.3f else fadeLeft, bottom = if (h < bh) 0.3f else fadeBottom, right = if (centered && w < bw) 0.3f else 0f),
            alignment = Alignment.TopCenter, contentScale = ContentScale.Crop, alpha = alpha
        )
    }
}

/* ---------------- 卡片 ---------------- */

/** 2:3 海报卡：14 圆角、左上玻璃角标（更新至 N / 4K），焦点时片名变金色。 */
@Composable
fun PosterCard(
    title: String,
    subtitle: String,
    pic: String,
    badge: String,
    width: Dp,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null,
    dimmed: Boolean = false,
    onLongClick: (() -> Unit)? = null,
    onFocus: (() -> Unit)? = null,
) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val shape = RoundedCornerShape(if (tv) 14.dp else 12.dp)
    var lit by remember { mutableStateOf(false) }
    Column(modifier.then(if (width != Dp.Unspecified) Modifier.width(width) else Modifier)) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .zxFocusable(shape, onClick, CARD_FOCUS_SCALE, focusRequester, onLongClick = onLongClick, onHighlight = {
                    lit = it
                    if (it) onFocus?.invoke()
                })
                .clip(shape)
                .background(Color(0xFF1A1C22)),
        ) {
            ZxImage(pic, Modifier.fillMaxSize(), placeholderText = title, alpha = if (dimmed) 0.45f else 1f)
            // 海报底部渐变收口：角标/片名区可读，图和卡片底色衔接不生硬
            Box(Modifier.fillMaxWidth().fillMaxHeight(0.34f).align(Alignment.BottomCenter)
                .background(Brush.verticalGradient(0f to Color.Transparent, 1f to Color.Black.copy(alpha = 0.38f))))
            // 0.2.8：卡片统一玻璃边（只画边，不盖图）
            Box(Modifier.matchParentSize().glassRim(shape))
            if (badge.isNotBlank()) GlassBadge(badge, Modifier.align(Alignment.TopStart).padding(if (tv) 9.dp else 7.dp))
        }
        Spacer(Modifier.height(if (tv) 14.dp else 8.dp))
        Text(
            title,
            fontSize = if (tv) 20.sp else 14.sp,
            fontWeight = FontWeight.Bold,
            color = if (lit) ZxFocusAmber else if (dimmed) c.text3 else c.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        // 副标题占位：没副标题也留一行高，同一行卡片片名/底边对齐不参差
        Text(
            subtitle.ifBlank { " " }, fontSize = if (tv) 14.sp else 12.sp, color = c.text3, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 3.dp)
        )
    }
}

/** 继续观看：16:9 + 金色进度条。 */
@Composable
fun WideCard(
    title: String,
    subtitle: String,
    pic: String,
    progress: Float,
    width: Dp,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null,
    onLongClick: (() -> Unit)? = null,
    onFocus: (() -> Unit)? = null,
) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val shape = RoundedCornerShape(if (tv) 14.dp else 12.dp)
    var lit by remember { mutableStateOf(false) }
    Column(modifier.then(if (width != Dp.Unspecified) Modifier.width(width) else Modifier)) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .zxFocusable(shape, onClick, CARD_FOCUS_SCALE, focusRequester, onLongClick = onLongClick, onHighlight = {
                    lit = it
                    if (it) onFocus?.invoke()
                })
                .clip(shape)
                .background(Color(0xFF1A1C22)),
        ) {
            ZxImage(pic, Modifier.fillMaxSize(), placeholderText = title)
            Box(Modifier.matchParentSize().glassRim(shape))
            // 0.2.8：进度条压在图底部（以前在片名下面单独一行，卡片偏高、TV 下一行容易被挤出可视区）
            GoldProgress(progress, Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(horizontal = if (tv) 12.dp else 8.dp, vertical = if (tv) 10.dp else 7.dp), height = if (tv) 5.dp else 3.dp)
        }
        Spacer(Modifier.height(if (tv) 14.dp else 8.dp))
        Text(
            title, fontSize = if (tv) 19.sp else 15.sp, fontWeight = FontWeight.Bold,
            color = if (lit) ZxFocusAmber else c.text, maxLines = 1, overflow = TextOverflow.Ellipsis
        )
        Text(subtitle.ifBlank { " " }, fontSize = if (tv) 14.sp else 12.sp, color = c.text2, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
    }
}

/**
 * 角标日期展示层收短：「更新至20261231」/「更新至2026-12-31」→「更新至12-31」。
 * 只动展示文案，原始 remarks 不改（选集「新」角标等判断照旧读原文）。
 */
fun prettyBadge(text: String): String =
    Regex("(更新至|更新到|更新)\\s*20\\d{2}[-/.]?(\\d{2})[-/.]?(\\d{2})")
        .replace(text) { m -> m.groupValues[1] + m.groupValues[2] + "-" + m.groupValues[3] }

@Composable
fun GlassBadge(text: String, modifier: Modifier = Modifier) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    Text(
        prettyBadge(text),
        modifier
            .widthIn(max = if (tv) 190.dp else 128.dp)
            .liquidGlass(RoundedCornerShape(6.dp), GlassLevel.Thick, 0.78f)
            .padding(horizontal = 7.dp, vertical = 2.dp),
        fontSize = if (tv) 12.sp else 10.sp,
        fontWeight = FontWeight.Bold,
        color = c.accent2,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/* ---------------- 按钮 / 胶囊 ---------------- */

/** 主按钮：香槟金渐变胶囊；ghost：玻璃胶囊。 */
@Composable
fun ZxButton(
    text: String,
    icon: ImageVector? = null,
    primary: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null,
    big: Boolean = LocalZxLayout.current.tv,
    onFocus: ((Boolean) -> Unit)? = null,
) {
    val c = ZxTheme.colors
    val shape = RoundedCornerShape(50)
    Row(
        modifier
            .zxFocusable(shape, onClick, BUTTON_FOCUS_SCALE, focusRequester, onHighlight = onFocus)
            .clip(shape)
            .then(
                if (primary) Modifier.background(c.accentGradient)
                else Modifier.liquidGlass(shape, GlassLevel.Regular)
            )
            .then(if (big) Modifier else Modifier.heightIn(min = 44.dp))
            .padding(horizontal = if (big) 36.dp else 20.dp, vertical = if (big) 17.dp else 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (big) 12.dp else 8.dp, Alignment.CenterHorizontally),
    ) {
        val fg = if (primary) c.accentInk else c.text
        icon?.let { Icon(it, null, tint = fg, modifier = Modifier.size(if (big) 24.dp else 18.dp)) }
        Text(text, color = fg, fontSize = if (big) 22.sp else 15.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
    }
}

/** 选择胶囊：选中 = 紫蓝底白字；未选 = 玻璃。[tail] 小号金色尾标（如 1080P）。 */
@Composable
fun ZxChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tail: String = "",
    check: Boolean = false,
    dimmed: Boolean = false,
    focusRequester: FocusRequester? = null,
    onFocus: ((Boolean) -> Unit)? = null,
    focusFollow: FocusFollowRow? = null,
    followAction: (() -> Unit)? = onClick,
) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val shape = RoundedCornerShape(50)
    // 0.4.33：在「焦点到哪切到哪」的标签行里（[focusFollow]，只电视传）：遥控左右停住即切 [followAction]；按 OK 照旧立即切并取消待切
    val click: () -> Unit = if (focusFollow == null) onClick else ({ focusFollow.cancel(); onClick() })
    Row(
        modifier
            .zxFocusable(
                shape, click, BUTTON_FOCUS_SCALE, focusRequester, onHighlight = onFocus,
                onKeyFocus = focusFollow?.let { r -> { r.onItemFocused(selected, keyFocus = true, action = followAction) } },
            )
            .clip(shape)
            .then(
                if (selected) Modifier.glassSelected(shape, c.accent)
                else Modifier.liquidGlass(shape, GlassLevel.Clear)
            )
            // 手机胶囊统一 44dp 高（触控区）；限宽，长源名/分类名省略不撑破行
            .widthIn(max = if (tv) 380.dp else 224.dp)
            .then(if (tv) Modifier.heightIn(min = 48.dp) else Modifier.heightIn(min = 44.dp))
            .padding(horizontal = if (tv) 24.dp else 14.dp, vertical = if (tv) 11.dp else 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val fg = when {
            selected -> Color.White
            dimmed -> c.text3
            else -> c.text2
        }
        if (check && selected) Text("✓", color = fg, fontSize = if (tv) 17.sp else 13.sp, fontWeight = FontWeight.Bold)
        Text(
            text, color = fg, fontSize = if (tv) 19.sp else 14.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal, maxLines = 1,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false)
        )
        if (tail.isNotBlank()) Text(
            tail, color = if (selected) Color.White.copy(alpha = 0.85f) else c.accent2, fontSize = if (tv) 13.sp else 10.sp,
            fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis
        )
    }
}

/** 圆形图标按钮（搜索 / 投屏 / 设置）。 */
@Composable
fun IconCircle(
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = if (LocalZxLayout.current.tv) 56.dp else 44.dp,
    focusRequester: FocusRequester? = null,
) {
    val c = ZxTheme.colors
    Box(
        modifier
            .size(size)
            .zxFocusable(CircleShape, onClick, BUTTON_FOCUS_SCALE, focusRequester)
            .liquidGlass(CircleShape, GlassLevel.Regular),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, null, tint = c.text, modifier = Modifier.size(size * 0.42f))
    }
}

@Composable
fun GoldProgress(fraction: Float, modifier: Modifier = Modifier, buffered: Float = 0f, height: Dp = 4.dp) {
    val c = ZxTheme.colors
    Box(modifier.height(height).clip(RoundedCornerShape(height)).background(Color.White.copy(alpha = 0.18f))) {
        if (buffered > 0f) Box(Modifier.fillMaxHeight().fillMaxWidth(buffered.coerceIn(0f, 1f)).background(Color.White.copy(alpha = 0.32f)))
        if (fraction > 0f) Box(
            Modifier.fillMaxHeight().fillMaxWidth(fraction.coerceIn(0f, 1f)).clip(RoundedCornerShape(height)).background(c.accent)
        )
    }
}

/** 区块标题：「热门剧集  奶酪 · 光影」。 */
@Composable
fun SectionTitle(title: String, sub: String = "", modifier: Modifier = Modifier, trailing: (@Composable () -> Unit)? = null) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Text(title, fontSize = if (tv) 24.sp else 18.sp, fontWeight = FontWeight.Black, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (sub.isNotBlank()) Text(
            sub, fontSize = if (tv) 16.sp else 12.sp, color = c.text3, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = if (tv) 14.dp else 8.dp).weight(1f, fill = false)
        )
        if (trailing != null) {
            Spacer(Modifier.weight(1f))
            trailing()
        }
    }
}


@Composable
fun Loading(modifier: Modifier = Modifier, text: String = "") {
    val c = ZxTheme.colors
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        CircularProgressIndicator(color = c.accent, strokeWidth = 3.dp, modifier = Modifier.size(36.dp))
        if (text.isNotBlank()) Text(text, color = c.text3, fontSize = 14.sp, modifier = Modifier.padding(top = 12.dp))
    }
}

@Composable
fun EmptyHint(text: String, modifier: Modifier = Modifier, detail: String = "") {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    Column(modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Text(text, color = c.text2, fontSize = if (tv) 22.sp else 16.sp, fontWeight = FontWeight.Bold)
        if (detail.isNotBlank()) Text(detail, color = c.text3, fontSize = if (tv) 15.sp else 12.sp, modifier = Modifier.padding(top = 10.dp))
    }
}

/** 顶部居中的小胶囊提示（toast / 播放页“已去除 N 段插播广告”）。 */
@Composable
fun TopPill(text: String?, modifier: Modifier = Modifier, icon: ImageVector? = null) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    AnimatedVisibility(text != null, modifier, enter = fadeIn(), exit = fadeOut()) {
        Row(
            Modifier.liquidGlass(RoundedCornerShape(50), GlassLevel.Thick).padding(horizontal = if (tv) 24.dp else 16.dp, vertical = if (tv) 12.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (icon != null) Icon(icon, null, tint = c.text, modifier = Modifier.size(if (tv) 20.dp else 16.dp))
            Text(text ?: "", color = c.text, fontSize = if (tv) 18.sp else 13.sp, maxLines = 2)
        }
    }
}

@Composable
fun KeyHint(key: String, label: String) {
    val c = ZxTheme.colors
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            key, color = c.text, fontSize = 15.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.liquidGlass(RoundedCornerShape(6.dp), GlassLevel.Clear)
                .padding(horizontal = 9.dp, vertical = 3.dp)
        )
        Text(label, color = c.text3, fontSize = 15.sp)
    }
}

@Suppress("unused")
val ZeroSp: TextUnit = 0.sp
