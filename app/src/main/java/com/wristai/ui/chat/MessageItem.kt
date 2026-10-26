package com.wristai.ui.chat

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import com.wristai.agent.LiveState
import com.wristai.agent.Step
import com.wristai.data.db.MessageEntity
import com.wristai.data.db.MsgStatus
import com.wristai.llm.Http
import com.wristai.llm.Source
import com.wristai.ui.common.LocalSettings
import com.wristai.ui.common.WIcons
import com.wristai.ui.markdown.Markdown
import com.wristai.ui.theme.LocalPalette
import com.wristai.ui.theme.WColors
import kotlinx.serialization.builtins.ListSerializer

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun UserMessage(msg: MessageEntity, onLongClick: () -> Unit) {
    val p = LocalPalette.current
    val bubbles = LocalSettings.current.ui.bubbles
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Text(
            msg.content,
            fontSize = 14.sp,
            lineHeight = 20.sp,
            color = if (bubbles) Color.White else p.accent,
            modifier = Modifier
                .widthIn(max = 200.dp)
                .clip(RoundedCornerShape(16.dp, 16.dp, 4.dp, 16.dp))
                .background(if (bubbles) p.userBubble else Color.Transparent)
                .combinedClickable(onClick = {}, onLongClick = onLongClick)
                .padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AssistantMessage(
    msg: MessageEntity,
    live: LiveState?,
    speaking: Boolean,
    onSpeak: () -> Unit,
    onRetry: () -> Unit,
    onLongClick: () -> Unit,
) {
    val s = LocalSettings.current
    val p = LocalPalette.current
    val content = live?.content ?: msg.content
    val reasoning = live?.reasoning ?: msg.reasoning
    val steps: List<Step> = live?.steps ?: remember(msg.steps) { decode(msg.steps, Step.serializer()) }
    val sources: List<Source> = live?.sources ?: remember(msg.sources) { decode(msg.sources, Source.serializer()) }
    val streaming = live != null

    Column(
        Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = {}, onLongClick = onLongClick),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (s.ui.showReasoning && reasoning.isNotBlank()) {
            Reasoning(msg.id, reasoning, live?.reasoningMs ?: msg.reasoningMs, live?.thinking == true)
        }
        if (steps.isNotEmpty()) StepsView(steps)
        val phase = live?.phase.orEmpty()
        if (content.isNotBlank()) {
            Markdown(content, cache = !streaming)
        } else if (streaming) {
            Text(phase.ifBlank { "思考中…" }, fontSize = 12.sp, color = WColors.textDim)
        }
        if (streaming && content.isNotBlank() && phase.isNotBlank() && !phase.startsWith("回答")) {
            Text(phase, fontSize = 11.sp, color = WColors.textDim)
        }
        when (msg.status) {
            MsgStatus.ERROR -> if (!streaming) {
                Text("⚠ ${msg.error}", fontSize = 12.sp, color = WColors.error, maxLines = 6, overflow = TextOverflow.Ellipsis)
                Text(
                    "↻ 重试",
                    fontSize = 13.sp,
                    color = Color.Black,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(p.accent)
                        .clickable(onClick = onRetry)
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                )
            }
            MsgStatus.STOPPED -> if (!streaming) Text("（已停止）", fontSize = 11.sp, color = WColors.textFaint)
        }
        if (sources.isNotEmpty()) SourcesView(msg.id, sources)
        if (!streaming && content.isNotBlank()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    if (speaking) WIcons.Stop else WIcons.Speaker,
                    if (speaking) "停止朗读" else "朗读",
                    Modifier
                        .size(26.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onSpeak)
                        .padding(4.dp),
                    tint = p.accent,
                )
                if (s.ui.showUsage && (msg.inputTokens > 0 || msg.outputTokens > 0)) {
                    Spacer(Modifier.width(6.dp))
                    Text("↑${tokens(msg.inputTokens)} ↓${tokens(msg.outputTokens)}", fontSize = 10.sp, color = WColors.textFaint)
                }
            }
        }
    }
}

@Composable
private fun Reasoning(id: Long, text: String, ms: Long, thinking: Boolean) {
    var open by rememberSaveable(id) { mutableStateOf(false) }
    val p = LocalPalette.current
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF15181C))
            .clickable { open = !open }
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(WIcons.Brain, null, Modifier.size(14.dp), tint = p.accent)
            Spacer(Modifier.width(4.dp))
            Text(
                if (thinking) "思考中 ${ms / 1000}s" else "已思考 ${(ms / 1000).coerceAtLeast(1)} 秒",
                fontSize = 11.sp,
                color = WColors.textDim,
            )
            Spacer(Modifier.weight(1f))
            Text(if (open) "收起" else "展开", fontSize = 10.sp, color = WColors.textFaint)
        }
        if (open) {
            // 思考还在进行时只显示末尾一段：几万字的思考每 0.1 秒整段重排会很卡
            val shown = if (thinking && text.length > 1500) "…" + text.takeLast(1500) else text
            Text(shown.trim(), fontSize = 11.sp, lineHeight = 16.sp, color = WColors.textDim)
        } else if (thinking) {
            Text(text.takeLast(80).replace('\n', ' '), fontSize = 10.sp, color = WColors.textFaint, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun StepsView(steps: List<Step>) {
    val p = LocalPalette.current
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        steps.forEach { st ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    if (st.kind == "search") WIcons.Globe else WIcons.Bolt,
                    null,
                    Modifier.size(12.dp),
                    tint = if (st.isError) WColors.error else p.accent,
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    st.title + if (st.detail.isNotBlank()) " · ${st.detail}" else "",
                    fontSize = 11.sp,
                    color = if (st.isError) WColors.error else WColors.textDim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun SourcesView(id: Long, sources: List<Source>) {
    var open by rememberSaveable(id) { mutableStateOf(false) }
    val p = LocalPalette.current
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF15181C))
            .clickable { open = !open }
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Text("来源 ${sources.size} · ${if (open) "收起" else "展开"}", fontSize = 11.sp, color = p.accent)
        if (open) {
            sources.forEachIndexed { i, src ->
                val host = runCatching { java.net.URI(src.url).host?.removePrefix("www.") }.getOrNull().orEmpty()
                Markdown("${i + 1}. [${src.title.take(40).replace("[", "(").replace("]", ")")}](${src.url}) $host", fontSize = 11)
            }
        }
    }
}

/** 12345 → 12.3k；手表上数字太长看不清 */
internal fun tokens(n: Int): String = when {
    n >= 1_000_000 -> "%.1fM".format(n / 1_000_000.0)
    n >= 10_000 -> "%.0fk".format(n / 1000.0)
    n >= 1_000 -> "%.1fk".format(n / 1000.0)
    else -> n.toString()
}

private fun <T> decode(json: String, ser: kotlinx.serialization.KSerializer<T>): List<T> =
    if (json.isBlank()) emptyList() else runCatching { Http.json.decodeFromString(ListSerializer(ser), json) }.getOrDefault(emptyList())
