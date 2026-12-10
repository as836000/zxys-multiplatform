package com.linas.zxys.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.linas.zxys.data.AggResult
import com.linas.zxys.data.ImportStore
import com.linas.zxys.data.SearchFilter
import com.linas.zxys.data.VodRepository
import com.linas.zxys.platform.platformName
import com.linas.zxys.theme.ZxTheme
import kotlinx.coroutines.launch

/**
 * 2a 临时调试入口（设置页里）：导入配置 + 聚合搜索，验证数据层。2b 换成正式界面后删掉。
 */
@Composable
fun DataDebugScreen() {
    val c = ZxTheme.colors
    val scope = rememberCoroutineScope()
    val repo = remember { VodRepository() }
    var input by remember { mutableStateOf("https://qist.wyfc.qzz.io/fty.json") }
    var log by remember { mutableStateOf(listOf<String>()) }
    var busy by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<List<AggResult>>(emptyList()) }
    var query by remember { mutableStateOf("") }

    fun say(s: String) { log = (listOf(s) + log).take(40) }

    fun refreshCounts() {
        val src = repo.stores.loadVodSources()
        val runnable = src.count { repo.isRunnable(it) }
        say("点播源 ${src.size} 个（本平台可用 $runnable）· 直播订阅 ${repo.stores.loadLiveSubs().size} 个")
    }

    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("数据层调试（2a 临时入口）", color = c.accent, style = MaterialTheme.typography.titleLarge)
        Text("平台：${platformName()}", color = c.text3, style = MaterialTheme.typography.bodySmall)
        Field(input, { input = it }, "配置链接 / JSON / 采集接口")
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ZxButton(if (busy) "导入中…" else "导入配置", onClick = {
                if (busy) return@ZxButton
                busy = true
                scope.launch {
                    val r = try { ImportStore.importSourceText(repo.stores, input) } catch (e: Exception) { null }
                    say(r?.message ?: "导入出错")
                    refreshCounts()
                    busy = false
                }
            })
            ZxButton("源统计", primary = false, onClick = { refreshCounts() })
        }
        Field(query, { query = it }, "搜索词（如 哪吒）")
        ZxButton(if (busy) "搜索中…" else "聚合搜索", onClick = {
            if (busy || query.isBlank()) return@ZxButton
            busy = true
            results = emptyList()
            scope.launch {
                val all = repo.browsableSources().filter { repo.isRunnable(it) }
                val targets = SearchFilter.searchTargets(all, repo.stores.loadAggSearch(), repo.stores.loadLastVod().first)
                say("搜索 “$query”：${targets.size} 个源")
                var lastErr = 0
                repo.searchAll(query, targets) { res, errs ->
                    results = res
                    if (errs.size > lastErr) { errs.drop(lastErr).forEach { say(it) }; lastErr = errs.size }
                }
                val exact = SearchFilter.exactMatches(results, query)
                say("完成：聚合 ${results.size} 部，精准命中 ${exact.size} 条")
                busy = false
            }
        })
        LazyColumn(Modifier.weight(1f).fillMaxWidth().background(c.surface, RoundedCornerShape(12.dp)).padding(12.dp)) {
            items(SearchFilter.exactMatches(results, query)) { (_, item) ->
                Text("★ ${item.name} · ${item.sourceName} · ${item.remarks}", color = c.text, fontSize = 14.sp)
            }
            items(log) { Text(it, color = c.text2, fontSize = 13.sp) }
        }
    }
}

@Composable
private fun Field(value: String, onChange: (String) -> Unit, hint: String) {
    val c = ZxTheme.colors
    Box(Modifier.fillMaxWidth().background(c.surface2, RoundedCornerShape(10.dp)).padding(12.dp)) {
        if (value.isEmpty()) Text(hint, color = c.text3, fontSize = 15.sp)
        BasicTextField(
            value, onChange,
            textStyle = TextStyle(color = c.text, fontSize = 15.sp),
            cursorBrush = SolidColor(c.accent),
            modifier = Modifier.fillMaxWidth()
        )
    }
}
