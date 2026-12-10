package com.linas.zxys.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.linas.zxys.model.FakeData
import com.linas.zxys.model.Vod
import com.linas.zxys.platform.createPlayerEngine
import com.linas.zxys.platform.platformName
import com.linas.zxys.theme.ZxTheme

/* ---------------- 首页：海报墙（假数据） ---------------- */
@Composable
fun HomeScreen(large: Boolean, onOpen: (Vod) -> Unit) {
    val c = ZxTheme.colors
    val cardW = if (large) 196.dp else 116.dp
    val hPad = if (large) 48.dp else 16.dp
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(large) { if (large) runCatching { firstFocus.requestFocus() } }

    LazyColumn(
        Modifier.fillMaxSize().background(
            Brush.radialGradient(
                listOf(c.accent.copy(alpha = 0.14f), Color.Transparent),
                radius = 1400f,
                center = androidx.compose.ui.geometry.Offset(1400f, -200f),
            )
        ),
        contentPadding = PaddingValues(vertical = if (large) 36.dp else 16.dp),
    ) {
        item {
            Column(Modifier.padding(horizontal = hPad)) {
                Text("今日推荐 · 全 24 集", color = c.accent, style = MaterialTheme.typography.labelLarge)
                Spacer(Modifier.height(6.dp))
                Text(
                    "云海问剑",
                    style = if (large) MaterialTheme.typography.displayMedium else MaterialTheme.typography.displaySmall,
                    color = c.text,
                )
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Star, null, tint = c.accent2, modifier = Modifier.size(16.dp))
                    Text("8.9", color = c.accent2, style = MaterialTheme.typography.titleSmall)
                    Text("2026 · 武侠 · 古装", color = c.text2, style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(Modifier.height(if (large) 28.dp else 16.dp))
            }
        }
        itemsIndexed(FakeData.rows) { rowIdx, (name, list) ->
            Column(Modifier.padding(bottom = if (large) 24.dp else 12.dp)) {
                Text(
                    name,
                    Modifier.padding(horizontal = hPad),
                    style = MaterialTheme.typography.headlineSmall,
                    color = c.text,
                )
                LazyRow(
                    // 预留放大空间，避免 1.08 放大后描边被裁
                    contentPadding = PaddingValues(horizontal = hPad, vertical = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(if (large) 28.dp else 12.dp),
                ) {
                    itemsIndexed(list) { i, vod ->
                        PosterCard(
                            vod,
                            cardW,
                            onClick = { onOpen(vod) },
                            modifier = if (rowIdx == 0 && i == 0) Modifier.focusRequester(firstFocus) else Modifier,
                        )
                    }
                }
            }
        }
    }
}

/* ---------------- 详情页占位 ---------------- */
@Composable
fun DetailScreen(vod: Vod, large: Boolean, onPlay: () -> Unit, onBack: () -> Unit) {
    val c = ZxTheme.colors
    val playFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { playFocus.requestFocus() } }
    Box(Modifier.fillMaxSize().background(c.bg)) {
        Box(
            Modifier.fillMaxSize().background(
                Brush.horizontalGradient(listOf(c.bg, c.bg.copy(alpha = 0.85f), vod.tint.copy(alpha = 0.6f)))
            )
        )
        Column(Modifier.padding(if (large) 64.dp else 20.dp)) {
            ZxButton("返回", Icons.AutoMirrored.Filled.ArrowBack, primary = false, onClick = onBack)
            Spacer(Modifier.height(24.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                Box(
                    Modifier.width(if (large) 220.dp else 120.dp).aspectRatio(2f / 3f)
                        .clip(RoundedCornerShape(ZxTheme.shapes.radius))
                        .background(Brush.verticalGradient(listOf(vod.tint, Color(0xFF111217))))
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        vod.title,
                        style = if (large) MaterialTheme.typography.displayMedium else MaterialTheme.typography.displaySmall,
                        color = c.text,
                    )
                    Text("★ ${vod.score}  ·  ${vod.tags}", color = c.text2, style = MaterialTheme.typography.bodyLarge)
                    Spacer(Modifier.height(20.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        ZxButton(
                            "继续 第 3 集 · 12:40",
                            Icons.Filled.PlayArrow,
                            onClick = onPlay,
                            modifier = Modifier.focusRequester(playFocus),
                        )
                        ZxButton("收藏", Icons.Filled.FavoriteBorder, primary = false, onClick = {})
                        ZxButton("投到电视", Icons.Filled.Cast, primary = false, onClick = {})
                    }
                    Spacer(Modifier.height(20.dp))
                    Text("线路 / 选集 —— 第二期接入数据层", color = c.text3, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

/* ---------------- 播放页占位 ---------------- */
@Composable
fun PlayerScreen(vod: Vod, onBack: () -> Unit) {
    val c = ZxTheme.colors
    val engine = remember { createPlayerEngine() }
    DisposableEffect(engine) { onDispose { engine.release() } }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Box(Modifier.fillMaxWidth().height(140.dp).background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = .7f), Color.Transparent))))
        Row(Modifier.padding(24.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            ZxButton("返回", Icons.AutoMirrored.Filled.ArrowBack, primary = false, onClick = onBack)
            Text("${vod.title} · 第 3 集", color = c.text, style = MaterialTheme.typography.titleLarge)
        }
        Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Filled.PlayCircle, null, tint = c.accent, modifier = Modifier.size(72.dp))
            Spacer(Modifier.height(12.dp))
            Text("播放内核占位：${engine.name}", color = c.text2, style = MaterialTheme.typography.bodyMedium)
        }
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = .8f))))
                .padding(24.dp)
        ) {
            GoldProgress(0.32f, Modifier.fillMaxWidth(), buffered = 0.45f)
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                listOf("选集", "线路", "倍速", "画面", "去广告", "投屏").forEach {
                    ZxButton(it, primary = false, onClick = {})
                }
            }
        }
    }
}

@Composable
fun SettingsScreen() {
    PlaceholderScreen("设置", "平台：${platformName()} · ZXYS 统一版第一期骨架", Icons.Filled.Settings)
}
