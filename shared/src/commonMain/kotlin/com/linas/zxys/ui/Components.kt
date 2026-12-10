package com.linas.zxys.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.linas.zxys.model.Vod
import com.linas.zxys.theme.ZxTheme

/** 2:3 海报卡片，左上角玻璃角标，焦点时片名变金色。 */
@Composable
fun PosterCard(vod: Vod, width: Dp, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val c = ZxTheme.colors
    val shape = RoundedCornerShape(ZxTheme.shapes.radius)
    var lit by rememberHighlight()
    Column(modifier.width(width)) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .zxFocusable(shape, onClick, onHighlight = { lit = it })
                .clip(shape)
                .background(Brush.verticalGradient(listOf(vod.tint.copy(alpha = 1f), Color(0xFF111217)))),
        ) {
            Text(
                vod.title.take(1),
                Modifier.align(Alignment.Center),
                style = MaterialTheme.typography.displaySmall,
                color = c.accent.copy(alpha = 0.35f),
            )
            vod.badge?.let { GlassBadge(it, Modifier.align(Alignment.TopStart).padding(8.dp)) }
        }
        Spacer(Modifier.height(10.dp))
        Text(
            vod.title,
            style = MaterialTheme.typography.titleSmall,
            color = if (lit) c.accent2 else c.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(vod.tags, style = MaterialTheme.typography.bodySmall, color = c.text3, maxLines = 1)
    }
}

@Composable
fun GlassBadge(text: String, modifier: Modifier = Modifier) {
    val c = ZxTheme.colors
    Text(
        text,
        modifier
            .clip(RoundedCornerShape(6.dp))
            .background(Color.Black.copy(alpha = 0.55f))
            .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(6.dp))
            .padding(horizontal = 7.dp, vertical = 2.dp),
        style = MaterialTheme.typography.labelSmall,
        color = c.accent2,
    )
}

/** 主按钮：香槟金渐变胶囊；ghost：玻璃胶囊。 */
@Composable
fun ZxButton(
    text: String,
    icon: ImageVector? = null,
    primary: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = ZxTheme.colors
    val shape = RoundedCornerShape(50)
    Row(
        modifier
            .zxFocusable(shape, onClick, focusScale = 1.10f)
            .clip(shape)
            .then(
                if (primary) Modifier.background(c.accentGradient)
                else Modifier.background(c.surface2).border(1.dp, c.line, shape)
            )
            .padding(horizontal = 24.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val fg = if (primary) c.accentInk else c.text
        icon?.let { Icon(it, null, tint = fg, modifier = Modifier.size(20.dp)) }
        Text(text, color = fg, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun GoldProgress(fraction: Float, modifier: Modifier = Modifier, buffered: Float = 0f) {
    val c = ZxTheme.colors
    Box(modifier.height(4.dp).clip(RoundedCornerShape(4.dp)).background(Color.White.copy(alpha = 0.18f))) {
        if (buffered > 0f) Box(Modifier.fillMaxHeight().fillMaxWidth(buffered).background(Color.White.copy(alpha = 0.3f)))
        Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).background(c.accent))
    }
}

/** 空白占位页 */
@Composable
fun PlaceholderScreen(title: String, subtitle: String, icon: ImageVector) {
    val c = ZxTheme.colors
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, tint = c.accent, modifier = Modifier.size(56.dp))
        Spacer(Modifier.height(16.dp))
        Text(title, style = MaterialTheme.typography.headlineSmall, color = c.text)
        Spacer(Modifier.height(8.dp))
        Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = c.text3)
    }
}
