package com.linas.zxys.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.ui.HomeTab
import com.linas.zxys.ui.LocalApp
import com.linas.zxys.ui.Route
import com.linas.zxys.ui.kit.*
import com.linas.zxys.ui.live.LiveScreen
import com.linas.zxys.ui.settings.SettingsScreen

/** 主框架：TV/大屏顶部导航（Logo + 首页/影视/直播/收藏 + 搜索/投屏/设置）；手机底部玻璃导航。 */
@Composable
fun MainScreen() {
    val app = LocalApp.current
    val tv = LocalZxLayout.current.tv
    LaunchedEffect(Unit) { app.vod.ensureStarted() }
    // 不在首页 tab 时，返回先回首页（再按返回由系统退出）
    ZxBackHandler(enabled = app.tab != HomeTab.Home) { app.tab = HomeTab.Home }
    if (tv) TvShell() else PhoneShell()
}

@Composable
fun Logo(big: Boolean) {
    val c = ZxTheme.colors
    Row {
        val size = if (big) 34.sp else 30.sp
        Text("ZX", color = c.text, fontSize = size, fontWeight = FontWeight.Black, letterSpacing = 1.sp)
        Text("YS", color = c.accent, fontSize = size, fontWeight = FontWeight.Black, letterSpacing = 1.sp)
    }
}

@Composable
private fun TvShell() {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tabs = listOf(HomeTab.Home, HomeTab.Vod, HomeTab.Live, HomeTab.Fav)
    Box(Modifier.fillMaxSize()) {
        when (app.tab) {
            HomeTab.Home -> TvHome()
            HomeTab.Vod -> BrowseTab()
            HomeTab.Live -> LiveScreen()
            HomeTab.Fav -> FavoritesTab()
            HomeTab.Mine -> SettingsScreen(standalone = false)
        }
        // 顶部导航（浮在首页大图上）
        Row(
            Modifier.fillMaxWidth().padding(start = 96.dp, end = 96.dp, top = 44.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Logo(big = true)
            Spacer(Modifier.width(52.dp))
            tabs.forEach { t ->
                val sel = app.tab == t
                val shape = RoundedCornerShape(50)
                Text(
                    t.label,
                    color = if (sel) c.text else c.text2,
                    fontSize = 22.sp,
                    fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                    modifier = Modifier
                        .padding(end = 14.dp)
                        .zxFocusable(shape, { app.tab = t }, BUTTON_FOCUS_SCALE, glow = false)
                        .clip(shape)
                        .background(if (sel) c.surface2 else Color.Transparent)
                        .padding(horizontal = 24.dp, vertical = 10.dp)
                )
            }
            Spacer(Modifier.weight(1f))
            IconCircle(Icons.Outlined.Search, { app.push(Route.Search()) })
            Spacer(Modifier.width(16.dp))
            IconCircle(Icons.Outlined.Cast, { app.toast("投屏（ZXYS Cast）在第四期上线") })
            Spacer(Modifier.width(16.dp))
            IconCircle(Icons.Outlined.Settings, { app.push(Route.Settings) })
        }
    }
}

@Composable
private fun PhoneShell() {
    val app = LocalApp.current
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars)) {
            when (app.tab) {
                HomeTab.Home -> PhoneHome()
                HomeTab.Vod -> BrowseTab()
                HomeTab.Live -> LiveScreen()
                HomeTab.Fav -> FavoritesTab()
                HomeTab.Mine -> SettingsScreen(standalone = false)
            }
        }
        PhoneBottomBar(Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
private fun PhoneBottomBar(modifier: Modifier) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val items: List<Pair<HomeTab, ImageVector>> = listOf(
        HomeTab.Home to Icons.Outlined.Home,
        HomeTab.Vod to Icons.Outlined.Movie,
        HomeTab.Live to Icons.Outlined.LiveTv,
        HomeTab.Fav to Icons.Outlined.FavoriteBorder,
        HomeTab.Mine to Icons.Outlined.Person,
    )
    Row(
        modifier
            .windowInsetsPadding(WindowInsets.navigationBars)
            .padding(horizontal = 14.dp, vertical = 8.dp)
            .fillMaxWidth()
            .glass(RoundedCornerShape(32.dp), 0.86f)
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceEvenly
    ) {
        items.forEach { (t, icon) ->
            val sel = app.tab == t
            val fg = if (sel) c.accent else c.text2
            Column(
                Modifier.weight(1f).clickable(remember { MutableInteractionSource() }, null) { app.tab = t },
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(icon, null, tint = fg, modifier = Modifier.size(24.dp))
                Text(t.label, color = fg, fontSize = 11.sp, modifier = Modifier.padding(top = 2.dp))
            }
        }
    }
}

/** 手机顶部：Logo + 搜索 + 投屏。 */
@Composable
fun PhoneHeader(title: String? = null) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (title == null) Logo(big = false) else Text(title, color = c.text, fontSize = 24.sp, fontWeight = FontWeight.Black)
        Spacer(Modifier.weight(1f))
        IconCircle(Icons.Outlined.Search, { app.push(Route.Search()) })
        Spacer(Modifier.width(12.dp))
        Box(Modifier.border(1.dp, c.accent.copy(alpha = 0.0f), RoundedCornerShape(50))) {
            IconCircle(Icons.Outlined.Cast, { app.toast("投屏（ZXYS Cast）在第四期上线") })
        }
    }
}
