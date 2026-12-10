package com.linas.zxys

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.linas.zxys.model.Vod
import com.linas.zxys.platform.PlatformBackHandler
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.theme.ZxysTheme
import com.linas.zxys.ui.*

enum class Tab(val label: String, val icon: ImageVector) {
    Vod("影视", Icons.Filled.Movie),
    Live("直播", Icons.Filled.LiveTv),
    Cast("投屏", Icons.Filled.Cast),
    Toolbox("工具箱", Icons.Filled.Build),
    Settings("设置", Icons.Filled.Settings),
}

sealed interface Route {
    data class Detail(val vod: Vod) : Route
    data class Player(val vod: Vod) : Route
}

/**
 * 四端共用入口。
 * @param isTv 安卓 TV（leanback）传 true：强制侧边导航 + 大尺寸 + 首个海报自动获得焦点。
 */
@Composable
fun App(isTv: Boolean = false) {
    ZxysTheme {
        var tab by remember { mutableStateOf(Tab.Vod) }
        val stack = remember { mutableStateListOf<Route>() }
        val back: () -> Unit = { if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex) }
        PlatformBackHandler(enabled = stack.isNotEmpty(), onBack = back)

        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .background(ZxTheme.colors.bg)
                .onPreviewKeyEvent {
                    // 桌面 Esc 返回（安卓返回键交给 PlatformBackHandler）
                    if (it.type == KeyEventType.KeyUp && it.key == Key.Escape && stack.isNotEmpty()) {
                        back(); true
                    } else false
                }
        ) {
            val wide = isTv || maxWidth >= 840.dp
            when (val top = stack.lastOrNull()) {
                is Route.Detail -> DetailScreen(top.vod, wide, onPlay = { stack.add(Route.Player(top.vod)) }, onBack = back)
                is Route.Player -> PlayerScreen(top.vod, onBack = back)
                null -> Shell(tab, wide, onTab = { tab = it }) {
                    TabContent(tab, wide) { stack.add(Route.Detail(it)) }
                }
            }
        }
    }
}

@Composable
private fun TabContent(tab: Tab, wide: Boolean, onOpen: (Vod) -> Unit) = when (tab) {
    Tab.Vod -> HomeScreen(wide, onOpen)
    Tab.Live -> PlaceholderScreen("直播", "m3u / txt 直播源 + EPG —— 第二期", Icons.Filled.LiveTv)
    Tab.Cast -> PlaceholderScreen("投屏", "ZXYS Cast（mDNS _zxys._tcp · 端口 9958）—— 第四期", Icons.Filled.Cast)
    Tab.Toolbox -> PlaceholderScreen("电视工具箱", "ADB 装软件 / 遥控 / 截图 —— 第四期", Icons.Filled.Build)
    Tab.Settings -> SettingsScreen()
}

/** 窄屏（手机）底部导航；宽屏（平板/电脑/TV）左侧导航。 */
@Composable
private fun Shell(tab: Tab, wide: Boolean, onTab: (Tab) -> Unit, content: @Composable () -> Unit) {
    if (wide) {
        Row(Modifier.fillMaxSize()) {
            SideNav(tab, onTab)
            Box(Modifier.weight(1f).fillMaxHeight()) { content() }
        }
    } else {
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxWidth().windowInsetsPadding(WindowInsets.statusBars)) { content() }
            BottomNav(tab, onTab)
        }
    }
}

@Composable
private fun Logo() {
    val c = ZxTheme.colors
    Row {
        Text("ZX", color = c.text, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.ExtraBold)
        Text("YS", color = c.accent, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.ExtraBold)
    }
}

@Composable
private fun SideNav(tab: Tab, onTab: (Tab) -> Unit) {
    val c = ZxTheme.colors
    Column(
        Modifier.fillMaxHeight().width(168.dp).background(c.bg2).padding(vertical = 32.dp, horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.padding(start = 12.dp, bottom = 24.dp)) { Logo() }
        Tab.entries.forEach { t -> NavItem(t, t == tab, horizontal = true) { onTab(t) } }
    }
}

@Composable
private fun BottomNav(tab: Tab, onTab: (Tab) -> Unit) {
    val c = ZxTheme.colors
    Row(
        Modifier.fillMaxWidth().background(c.bg2).windowInsetsPadding(WindowInsets.navigationBars).padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        Tab.entries.forEach { t -> NavItem(t, t == tab, horizontal = false, modifier = Modifier.weight(1f)) { onTab(t) } }
    }
}

@Composable
private fun NavItem(t: Tab, selected: Boolean, horizontal: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val c = ZxTheme.colors
    val shape = RoundedCornerShape(50)
    val fg = if (selected) c.accent else c.text2
    val inner = Modifier
        .zxFocusable(shape, onClick, focusScale = 1.06f)
        .clip(shape)
        .background(if (selected && horizontal) c.surface2 else androidx.compose.ui.graphics.Color.Transparent)
    if (horizontal) {
        Row(
            modifier.fillMaxWidth().then(inner).padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(t.icon, null, tint = fg, modifier = Modifier.size(22.dp))
            Text(t.label, color = if (selected) c.text else c.text2, style = MaterialTheme.typography.titleMedium)
        }
    } else {
        Column(
            modifier.then(inner).padding(vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(t.icon, null, tint = fg, modifier = Modifier.size(22.dp))
            Text(t.label, color = fg, style = MaterialTheme.typography.bodySmall)
        }
    }
}
