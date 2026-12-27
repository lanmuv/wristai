package com.wristai.ui.sessions

import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.PositionIndicator
import com.wristai.WristApp
import com.wristai.data.db.SessionEntity
import com.wristai.ui.common.Hint
import com.wristai.ui.common.ItemCard
import com.wristai.ui.common.LocalOverlays
import com.wristai.ui.common.MenuItem
import com.wristai.ui.common.PageTitle
import com.wristai.ui.common.Pill
import com.wristai.ui.common.WIcons
import com.wristai.ui.common.confirm
import com.wristai.ui.common.crownScroll
import com.wristai.ui.common.menu
import com.wristai.ui.input.TextRequest
import com.wristai.ui.input.input
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** 会话列表（聊天页右滑进入）：收藏置顶，长按改名 / 收藏 / 删除 */
@Composable
fun SessionsScreen(active: () -> Boolean, onOpened: () -> Unit) {
    val app = WristApp.instance
    val engine = app.engine
    val overlays = LocalOverlays.current
    val sessions by remember { app.db.sessions().observeAll().distinctUntilChanged().catch { engine.notify("读取会话列表失败") } }.collectAsState(emptyList())
    val current by engine.sessionId.collectAsState()
    var query by remember { mutableStateOf("") }
    val shown = if (query.isBlank()) sessions else sessions.filter { it.title.contains(query, ignoreCase = true) }
    val state = rememberScalingLazyListState(initialCenterItemIndex = 0)

    fun actions(s: SessionEntity) = overlays.menu(
        s.title,
        listOf(
            MenuItem(if (s.starred) "取消收藏" else "收藏") { engine.setStarred(s.id, !s.starred) },
            MenuItem("重命名") {
                overlays.input(TextRequest("会话名称", initial = s.title) { t -> engine.rename(s.id, t) })
            },
            MenuItem("删除", danger = true) {
                overlays.confirm("删除「${s.title}」？\n删除后无法恢复", yes = "删除", danger = true) { engine.deleteSession(s.id) }
            },
        ),
    )

    Box(Modifier.fillMaxSize()) {
        ScalingLazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .crownScroll(state) { active() && overlays.isEmpty },
            state = state,
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 30.dp, bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            autoCentering = null,
            rotaryScrollableBehavior = null,
        ) {
            item { PageTitle("会话") }
            item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp, androidx.compose.ui.Alignment.CenterHorizontally)) {
                    Pill("新对话", icon = WIcons.Plus) {
                        engine.newSession()
                        onOpened()
                    }
                    Pill(if (query.isBlank()) "搜索" else "“${query.take(4)}”", icon = WIcons.Search, selected = query.isNotBlank()) {
                        if (query.isNotBlank()) query = ""
                        else overlays.input(TextRequest("搜索会话") { t -> query = t.trim() })
                    }
                }
            }
            if (shown.isEmpty()) {
                item { Hint(if (query.isBlank()) "还没有会话\n回到聊天页开始提问吧" else "没有匹配的会话") }
            }
            items(shown, key = { it.id }) { s ->
                ItemCard(
                    title = (if (s.starred) "★ " else "") + s.title,
                    subtitle = remember(s.updatedAt) { timeLabel(s.updatedAt) },
                    selected = s.id == current,
                    onLongClick = { actions(s) },
                ) {
                    engine.openSession(s.id)
                    onOpened()
                }
            }
            if (sessions.any { !it.starred }) {
                item {
                    Pill("清理未收藏的会话", modifier = Modifier.fillMaxWidth()) {
                        overlays.confirm("删除所有未收藏的会话？", yes = "全部删除", danger = true) { engine.deleteUnstarred() }
                    }
                }
            }
            item { Hint("长按会话可收藏、改名、删除") }
        }
        PositionIndicator(scalingLazyListState = state)
    }
}

fun timeLabel(t: Long): String {
    val now = Calendar.getInstance()
    val c = Calendar.getInstance().apply { timeInMillis = t }
    val sameDay = now.get(Calendar.YEAR) == c.get(Calendar.YEAR) && now.get(Calendar.DAY_OF_YEAR) == c.get(Calendar.DAY_OF_YEAR)
    val yesterday = now.clone() as Calendar
    yesterday.add(Calendar.DAY_OF_YEAR, -1)
    val isYesterday = yesterday.get(Calendar.YEAR) == c.get(Calendar.YEAR) && yesterday.get(Calendar.DAY_OF_YEAR) == c.get(Calendar.DAY_OF_YEAR)
    return when {
        sameDay -> SimpleDateFormat("HH:mm", Locale.CHINA).format(Date(t))
        isYesterday -> "昨天 " + SimpleDateFormat("HH:mm", Locale.CHINA).format(Date(t))
        now.get(Calendar.YEAR) == c.get(Calendar.YEAR) -> SimpleDateFormat("M月d日", Locale.CHINA).format(Date(t))
        else -> SimpleDateFormat("yyyy/M/d", Locale.CHINA).format(Date(t))
    }
}
