package com.wristai.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material.Icon
import androidx.wear.compose.material.Text
import com.wristai.agent.ProcItem
import com.wristai.WristApp
import com.wristai.agent.Process
import com.wristai.agent.mostlyForeign
import com.wristai.ui.common.WIcons
import com.wristai.ui.theme.LocalPalette
import com.wristai.ui.theme.WColors
import kotlinx.coroutines.flow.catch

/**
 * 回答过程：生成中按时间顺序展开显示每段思考和每次工具调用；
 * 完成后整体折叠成一行摘要，点开后每一项还能单独展开看详情。
 */
@Composable
internal fun ProcessView(msgId: Long, /** 还没读出来时是 null，先占一行的高度 */ items: List<ProcItem>?, streaming: Boolean, totalMs: Long, onGrow: (Int) -> Unit = {}) {
    if (items != null && items.isEmpty()) return
    var open by rememberSaveable(msgId) { mutableStateOf(false) }
    val p = LocalPalette.current
    val expanded = streaming || open
    val pin = remember(msgId, streaming) { Pin() }
    Column(
        Modifier
            .onSizeChanged { pin.sized(it.height, onGrow) }
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF15181C))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        if (!streaming) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable { pin.on = true; open = !open },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(WIcons.Brain, null, Modifier.size(14.dp), tint = p.accent)
                Spacer(Modifier.width(4.dp))
                Text(
                    if (items == null) "" else Process.summary(items, totalMs),
                    fontSize = 11.sp,
                    color = WColors.textDim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(if (open) "收起" else "展开", fontSize = 10.sp, color = WColors.textFaint)
            }
        }
        if (expanded) {
            // 译文只给人看，跟着消息存在库里
            val engine = WristApp.instance.engine
            val saved by remember(msgId) { WristApp.instance.db.translations().observe(msgId).catch { } }.collectAsState(emptyList())
            val running by engine.translating.collectAsState()
            items?.forEachIndexed { i, item ->
                val translated = saved.firstOrNull { it.start == item.start }?.text
                ProcRow(msgId, i, item, translated ?: running[engine.translationKey(msgId, item.start)], translated != null, streaming) { pin.on = true }
            }
        }
    }
}

/** 会话列表从底部排起，展开的内容会把点的那一行往上顶。点过以后，高度每变一次就让列表滚回同样多，点的地方留在原处 */
private class Pin {
    var on = false
    private var height = -1

    fun sized(now: Int, onGrow: (Int) -> Unit) {
        val change = now - height
        if (on && height >= 0 && change != 0) onGrow(change)
        height = now
    }
}

@Composable
private fun ProcRow(msgId: Long, index: Int, item: ProcItem, translation: String?, translated: Boolean, streaming: Boolean, onTouch: () -> Unit) {
    var open by rememberSaveable(msgId, index) { mutableStateOf(false) }
    var original by rememberSaveable(msgId, index) { mutableStateOf(false) }
    val p = LocalPalette.current
    val tint = if (item.isError) WColors.error else p.accent
    val canOpen = item.text.isNotBlank()
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(enabled = canOpen) { onTouch(); open = !open }
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                when (item.kind) {
                    "think" -> WIcons.Brain
                    "search", "web" -> WIcons.Globe
                    else -> WIcons.Bolt
                },
                null,
                Modifier.size(12.dp),
                tint = tint,
            )
            Spacer(Modifier.width(4.dp))
            Text(
                item.title,
                fontSize = 11.sp,
                color = if (item.isError) WColors.error else if (item.active) Color.White else WColors.textDim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (canOpen) Text(if (open) "▾" else "▸", fontSize = 10.sp, color = WColors.textFaint)
        }
        when {
            open -> {
                // 还在思考时只显示末尾一段：几万字的思考每 0.1 秒整段重排会很卡
                val foreign = !streaming && item.kind == "think" && remember(item.text) { mostlyForeign(item.text) }
                if (foreign) {
                    val label = when {
                        translation == null -> "译成中文"
                        !translated -> "正在翻译…"
                        original -> "看译文"
                        else -> "看原文"
                    }
                    Text(
                        label, fontSize = 11.sp, color = p.accent,
                        modifier = Modifier
                            .padding(start = 12.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(enabled = translation == null || translated) {
                                onTouch()
                                if (translation == null) WristApp.instance.engine.translate(msgId, item.start, item.text) else original = !original
                            }
                            .padding(horizontal = 4.dp, vertical = 5.dp),
                    )
                }
                val t = (translation?.takeIf { it.isNotBlank() && !original } ?: item.text).trim()
                val shown = if (item.active && t.length > 1500) "…" + t.takeLast(1500) else t
                Text(
                    shown,
                    fontSize = 10.sp,
                    lineHeight = 15.sp,
                    color = WColors.textDim,
                    modifier = Modifier.padding(start = 16.dp, top = 1.dp, bottom = 3.dp),
                )
            }
            item.active && item.kind == "think" && item.text.isNotBlank() -> Text(
                item.text.takeLast(80).replace('\n', ' '),
                fontSize = 10.sp,
                color = WColors.textFaint,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 16.dp),
            )
        }
    }
}
