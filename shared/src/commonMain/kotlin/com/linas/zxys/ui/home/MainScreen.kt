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
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.linas.zxys.res.app_logo
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.ui.HomeTab
import com.linas.zxys.ui.LocalApp
import com.linas.zxys.ui.Route
import com.linas.zxys.ui.kit.*
import com.linas.zxys.ui.live.LiveScreen
import com.linas.zxys.ui.settings.SettingsScreen

/**
 * 手机底部悬浮胶囊栏实际占高（含安全区），壳层量好统一下发；
 * 各页底部避让一律读这个值再加自己的间距，不再各写 110/120 互相打架、压内容。
 */
val LocalBottomBarInset = staticCompositionLocalOf<Dp> { 92.dp }

/** 主框架：TV/大屏顶部导航（首页/影视/直播/资源库 + 搜索/投屏/设置）；手机底部玻璃导航。 */
@Composable
fun MainScreen() {
    val app = LocalApp.current
    val tv = LocalZxLayout.current.tv
    LaunchedEffect(Unit) { app.vod.ensureStarted() }
    // 不在首页 tab 时，返回先回首页（再按返回由系统退出）
    ZxBackHandler(enabled = app.tab != HomeTab.Home) { app.tab = HomeTab.Home }
    if (tv) TvShell() else PhoneShell()
}

/** 0.4.8：应用名改「壳」——统一图标 + 「壳」字。 */
@Composable
fun Logo(big: Boolean) {
    val c = ZxTheme.colors
    Row(verticalAlignment = Alignment.CenterVertically) {
        val size = if (big) 34.sp else 30.sp
        androidx.compose.foundation.Image(
            org.jetbrains.compose.resources.painterResource(com.linas.zxys.res.Res.drawable.app_logo), null,
            Modifier.size(if (big) 40.dp else 34.dp)
        )
        Spacer(Modifier.width(if (big) 10.dp else 8.dp))
        Text("壳", color = c.text, fontSize = size, fontWeight = FontWeight.Black)
    }
}

@Composable
private fun TvShell() {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tabs = listOf(HomeTab.Home, HomeTab.Vod, HomeTab.Live, HomeTab.Library)
    // 0.4.33（用户 2026-12-29：光标从「首页」移到「影视」页面不跟过来，要再按 OK）：遥控左右停在哪个标签约 280ms 就切到哪页，
    // 焦点留在标签上（页面不抢焦点），按「下」才进内容；按 OK 照旧也能切。从别处进导航时落在当前选中的标签上。
    val navFollow = rememberFocusFollowRow()
    val tabFocus = remember { tabs.associateWith { androidx.compose.ui.focus.FocusRequester() } }
    DisposableEffect(Unit) { onDispose { TopNavFocus.holding = false } }
    Box(Modifier.fillMaxSize()) {
        when (app.tab) {
            HomeTab.Home -> TvHome()
            HomeTab.Vod -> BrowseTab()
            HomeTab.Live -> LiveScreen()
            HomeTab.Library -> com.linas.zxys.ui.library.LibraryTab()
            HomeTab.Mine -> SettingsScreen(standalone = false)
        }
        // 顶部导航（浮在首页大图上）：胶囊居中，搜索/投屏/设置靠右；左上角「壳」和图标已去掉
        Box(
            Modifier.fillMaxWidth().padding(start = 96.dp, end = 96.dp, top = 44.dp)
        ) {
            // 0.2.8：导航放进一条液态玻璃胶囊（压在大图上也读得清）
            // 0.4.32：玻璃胶囊垫在底下、不裁子项——焦点放大 + 琥珀框会伸出胶囊边，以前被胶囊的圆角裁掉一截
            Box(Modifier.align(Alignment.TopCenter)) {
            Box(Modifier.matchParentSize().liquidGlass(RoundedCornerShape(50), GlassLevel.Clear))
            Row(
                Modifier
                    .focusFollowRow(navFollow) { TopNavFocus.holding = it }
                    .navEnterSelected { tabFocus[app.tab] }
                    .padding(6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                tabs.forEach { t ->
                    val sel = app.tab == t
                    val shape = RoundedCornerShape(50)
                    Text(
                        t.label,
                        color = if (sel) Color.White else c.text2,
                        fontSize = 22.sp,
                        fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                        modifier = Modifier
                            .zxFocusable(
                                shape, { navFollow.cancel(); app.tab = t }, BUTTON_FOCUS_SCALE, focusRequester = tabFocus[t], glow = false,
                                onKeyFocus = { navFollow.onItemFocused(app.tab == t, keyFocus = true) { app.tab = t } },
                            )
                            .then(if (sel) Modifier.glassSelected(shape, c.accent) else Modifier.clip(shape))
                            .padding(horizontal = 26.dp, vertical = 10.dp)
                    )
                }
            }
            }
            Row(
                Modifier.align(Alignment.TopEnd),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Lin 2026-12-18：影视页搜索位换聚合开关（主页等其它页搜索保留）
                if (app.tab == HomeTab.Vod) AggToggle()
                else IconCircle(Icons.Outlined.Search, { app.push(Route.Search()) })
                IconCircle(Icons.Outlined.Cast, { app.openCast() })
                IconCircle(Icons.Outlined.Settings, { app.push(Route.Settings) })
            }
        }
    }
}

@Composable
private fun PhoneShell() {
    val app = LocalApp.current
    var barInset by remember { mutableStateOf(92.dp) }
    Box(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalBottomBarInset provides barInset) {
            Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars)) {
                when (app.tab) {
                    HomeTab.Home -> PhoneHome()
                    HomeTab.Vod -> BrowseTab()
                    HomeTab.Live -> LiveScreen()
                    HomeTab.Library -> com.linas.zxys.ui.library.LibraryTab()
                    HomeTab.Mine -> SettingsScreen(standalone = false)
                }
            }
        }
        PhoneBottomBar(Modifier.align(Alignment.BottomCenter), onMeasured = { barInset = it })
    }
}

@Composable
private fun PhoneBottomBar(modifier: Modifier, onMeasured: (Dp) -> Unit = {}) {
    val density = LocalDensity.current
    val app = LocalApp.current
    val c = ZxTheme.colors
    val items: List<Pair<HomeTab, ImageVector>> = listOf(
        HomeTab.Home to Icons.Outlined.Home,
        HomeTab.Vod to Icons.Outlined.Movie,
        HomeTab.Live to Icons.Outlined.LiveTv,
        HomeTab.Library to Icons.Outlined.Storage,
        HomeTab.Mine to Icons.Outlined.Person,
    )
    Row(
        modifier
            .onSizeChanged { onMeasured(with(density) { it.height.toDp() }) }
            .windowInsetsPadding(WindowInsets.navigationBars)
            .padding(horizontal = 14.dp, vertical = 8.dp)
            .fillMaxWidth()
            .liquidGlass(RoundedCornerShape(32.dp), GlassLevel.Thick, 0.94f)
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceEvenly
    ) {
        items.forEach { (t, icon) ->
            val sel = app.tab == t
            val fg = if (sel) Color.White else c.text2
            // 0.2.8：整格可点（以前只有图标+字那一小块），最小 52dp 高
            Column(
                Modifier.weight(1f).heightIn(min = 52.dp)
                    // 选中态：整格 accent 胶囊底 + 白字，未选只图标字色，一眼看出在哪页
                    .then(if (sel) Modifier.glassSelected(RoundedCornerShape(24.dp), c.accent) else Modifier.clip(RoundedCornerShape(24.dp)))
                    .clickable(remember { MutableInteractionSource() }, null) { app.tab = t },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(icon, null, tint = fg, modifier = Modifier.size(24.dp))
                Text(t.label, color = fg, fontSize = 11.sp, fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal, modifier = Modifier.padding(top = 2.dp))
            }
        }
    }
}

/**
 * 聚合搜索开关（影视页顶栏，替掉搜索位）：开 = 点片聚合搜全源，关 = 只搜当前源。
 * 状态存 agg_search.json（默认开），与设置里的聚合开关同一份；遥控/触控都能切，
 * 开 = 紫蓝底白字带 ✓，关 = 玻璃底，一眼能看清。
 */
@Composable
fun AggToggle() {
    val app = LocalApp.current
    var agg by remember(app.tab) { mutableStateOf(app.stores.loadAggSearch()) }
    ZxChip(
        if (agg) "聚合 开" else "聚合 关", agg,
        { agg = !agg; app.stores.saveAggSearch(agg) },
        check = true
    )
}

/** 手机顶部：标题（主页不显示「壳」和图标）+ 搜索（影视页换聚合开关）+ 投屏。 */
@Composable
fun PhoneHeader(title: String? = null, aggToggle: Boolean = false) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (title != null) Text(title, color = c.text, fontSize = 24.sp, fontWeight = FontWeight.Black)
        Spacer(Modifier.weight(1f))
        if (aggToggle) AggToggle()
        else IconCircle(Icons.Outlined.Search, { app.push(Route.Search()) })
        Spacer(Modifier.width(12.dp))
        Box(Modifier.border(1.dp, c.accent.copy(alpha = 0.0f), RoundedCornerShape(50))) {
            IconCircle(Icons.Outlined.Cast, { app.openCast() })
        }
    }
}
