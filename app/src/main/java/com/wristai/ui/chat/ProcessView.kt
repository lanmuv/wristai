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
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material.Icon
import androidx.wear.compose.material.Text
import com.wristai.agent.Step
import com.wristai.ui.common.WIcons
import com.wristai.ui.theme.LocalPalette
import com.wristai.ui.theme.WColors

/** 过程时间线上的一项：一段思考 / 一次搜索 / 一次工具调用 */
@Immutable
data class ProcItem(
    val kind: String,
    val title: String,
    val text: String,
    val ms: Long,
    val isError: Boolean,
    /** 正在进行（思考中 / 工具运行中） */
    val active: Boolean,
)

object Process {
    /**
     * 把步骤列表还原成时间线：思考段按 len 依次切分 reasoning。
     * 老版本的消息没有思考步骤，只有一整段 reasoning，就放在最前面当一段。
     */
    fun items(
        steps: List<Step>,
        reasoning: String,
        reasoningMs: Long,
        streaming: Boolean,
        thinkingNow: Boolean,
        showReasoning: Boolean,
    ): List<ProcItem> {
        val out = mutableListOf<ProcItem>()
        val hasThink = steps.any { it.kind == "think" }
        if (!hasThink && reasoning.isNotBlank() && showReasoning) {
            out += think(reasoning, reasoningMs, streaming && thinkingNow && steps.isEmpty())
        }
        var offset = 0
        steps.forEachIndexed { i, st ->
            if (st.kind == "think") {
                val start = offset.coerceAtMost(reasoning.length)
                val end = (offset + st.len).coerceIn(start, reasoning.length)
                offset += st.len
                val text = reasoning.substring(start, end)
                val active = streaming && thinkingNow && i == steps.lastIndex
                if (showReasoning && (text.isNotBlank() || active)) out += think(text, st.ms, active)
            } else {
                val running = streaming && st.detail == "进行中…"
                val detail = st.detail.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                val time = if (!running && st.ms >= 1000) " · ${"%.1f".format(st.ms / 1000.0)}s" else ""
                out += ProcItem(st.kind, st.title + detail + time, st.text, st.ms, st.isError, running)
            }
        }
        return out
    }

    private fun think(text: String, ms: Long, active: Boolean) = ProcItem(
        kind = "think",
        title = if (active) "思考中 ${ms / 1000}s" else "已思考 ${(ms / 1000).coerceAtLeast(1)} 秒",
        text = text.trim(),
        ms = ms,
        isError = false,
        active = active,
    )

    /** 折叠后的一行摘要，例如「已思考 8 秒 · 3 次工具」 */
    fun summary(items: List<ProcItem>): String {
        val thinks = items.filter { it.kind == "think" }
        val tools = items.filter { it.kind != "think" }
        val parts = mutableListOf<String>()
        if (thinks.isNotEmpty()) {
            val sec = (thinks.sumOf { it.ms } / 1000).coerceAtLeast(1)
            parts += if (thinks.size > 1) "思考 ${thinks.size} 段 · $sec 秒" else "已思考 $sec 秒"
        }
        if (tools.isNotEmpty()) {
            val failed = tools.count { it.isError }
            parts += "${tools.size} 次工具" + if (failed > 0) "（$failed 次失败）" else ""
        }
        return parts.joinToString(" · ")
    }
}

/**
 * 回答过程：生成中按时间顺序展开显示每段思考和每次工具调用；
 * 完成后整体折叠成一行摘要，点开后每一项还能单独展开看详情。
 */
@Composable
fun ProcessView(msgId: Long, items: List<ProcItem>, streaming: Boolean) {
    if (items.isEmpty()) return
    var open by rememberSaveable(msgId) { mutableStateOf(false) }
    val p = LocalPalette.current
    val expanded = streaming || open
    Column(
        Modifier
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
                    .clickable { open = !open },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(WIcons.Brain, null, Modifier.size(14.dp), tint = p.accent)
                Spacer(Modifier.width(4.dp))
                Text(
                    Process.summary(items),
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
            items.forEachIndexed { i, item -> ProcRow(msgId, i, item) }
        }
    }
}

@Composable
private fun ProcRow(msgId: Long, index: Int, item: ProcItem) {
    var open by rememberSaveable(msgId, index) { mutableStateOf(false) }
    val p = LocalPalette.current
    val tint = if (item.isError) WColors.error else p.accent
    val canOpen = item.text.isNotBlank()
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(enabled = canOpen) { open = !open }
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
                val shown = if (item.active && item.text.length > 1500) "…" + item.text.takeLast(1500) else item.text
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
