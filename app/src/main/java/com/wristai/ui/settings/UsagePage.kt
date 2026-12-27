package com.wristai.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.wristai.data.db.UsageEntity
import com.wristai.ui.chat.tokens
import com.wristai.ui.common.ActionButton
import com.wristai.ui.common.Hint
import com.wristai.ui.common.ItemCard
import com.wristai.ui.common.Overlays
import com.wristai.ui.common.Page
import com.wristai.ui.common.Pill
import com.wristai.ui.common.SectionTitle
import com.wristai.ui.common.confirm
import com.wristai.ui.theme.LocalPalette
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import java.time.LocalDate

internal enum class UsageRange(val label: String, val days: Long) { TODAY("今天", 1), WEEK("7 天", 7), MONTH("30 天", 30), ALL("全部", 0) }

internal class UsageTotal(val answers: Int, val requests: Int, val input: Long, val cached: Long, val output: Long) {
    val hit get() = if (input > 0) cached * 100 / input else 0
}

internal fun List<UsageEntity>.within(range: UsageRange, today: LocalDate): List<UsageEntity> {
    if (range == UsageRange.ALL) return this
    val from = today.minusDays(range.days - 1).toString()
    return filter { it.day >= from }
}

internal fun List<UsageEntity>.total() = UsageTotal(sumOf { it.answers }, sumOf { it.requests }, sumOf { it.input }, sumOf { it.cached }, sumOf { it.output })

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UsagePage(overlays: Overlays) {
    val rows by remember { app.db.usage().observeAll().catch { notify("读取用量失败") } }.collectAsState(null)
    val scope = rememberCoroutineScope()
    var range by remember { mutableStateOf(UsageRange.WEEK) }
    val today = remember { LocalDate.now() }
    Page("用量统计") {
        item {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally)) {
                UsageRange.entries.forEach { r -> Pill(r.label, selected = r == range) { range = r } }
            }
        }
        val shown = rows?.within(range, today) ?: return@Page
        if (shown.isEmpty()) {
            item { Hint("这段时间没有用量") }
            return@Page
        }
        val all = shown.total()
        item {
            ItemCard(
                "${all.answers} 次回答",
                "输入 ${tokens(all.input)}（缓存命中 ${all.hit}%）\n输出 ${tokens(all.output)} · ${all.requests} 次请求",
            )
        }
        if (range == UsageRange.WEEK || range == UsageRange.MONTH) item { DayBars(shown, today, range.days.toInt()) }
        item { SectionTitle("按模型") }
        shown.groupBy { it.model }.mapValues { it.value.total() }.toList().sortedByDescending { it.second.input + it.second.output }.forEach { (model, t) ->
            item { ItemCard(model.substringAfterLast('/'), "输入 ${tokens(t.input)}（命中 ${t.hit}%）\n输出 ${tokens(t.output)} · ${t.answers} 次回答") }
        }
        item { Hint("按接口返回的 token 数统计，标题、追问、翻译这些辅助请求也算在内。实际费用以服务商的账单为准") }
        item {
            ActionButton("清空统计", danger = true) {
                overlays.confirm("清空全部用量记录？会话不受影响", yes = "清空", danger = true) {
                    scope.launch { runCatching { app.db.usage().clear() }.onFailure { notify("没有清空：${it.message}") } }
                }
            }
        }
    }
}

/** 每天的总量，今天在最右边 */
@Composable
private fun DayBars(rows: List<UsageEntity>, today: LocalDate, days: Int) {
    val byDay = remember(rows) { rows.groupBy { it.day }.mapValues { (_, v) -> v.sumOf { it.input + it.output } } }
    val values = (days - 1 downTo 0).map { byDay[today.minusDays(it.toLong()).toString()] ?: 0L }
    val max = values.max().coerceAtLeast(1)
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp)) {
        Row(Modifier.fillMaxWidth().height(48.dp), horizontalArrangement = Arrangement.spacedBy(if (days > 7) 1.dp else 5.dp), verticalAlignment = Alignment.Bottom) {
            values.forEach { v ->
                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.BottomCenter) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .fillMaxHeight((v.toFloat() / max).coerceAtLeast(0.03f))
                            .background(LocalPalette.current.accent.copy(alpha = if (v == 0L) 0.25f else 1f), RoundedCornerShape(2.dp)),
                    )
                }
            }
        }
        Hint("最多一天 ${tokens(max)} token")
    }
}
