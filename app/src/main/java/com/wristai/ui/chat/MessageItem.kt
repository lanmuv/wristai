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
import androidx.compose.runtime.produceState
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
import com.wristai.WristApp
import com.wristai.agent.StoredTools
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.wristai.llm.Source
import com.wristai.ui.common.LocalSettings
import com.wristai.ui.common.WIcons
import com.wristai.ui.markdown.Markdown
import com.wristai.ui.theme.LocalPalette
import com.wristai.ui.theme.WColors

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
    val details by produceState<Pair<String, StoredTools>?>(null, msg.id, msg.status, live != null) {
        if (live == null && msg.status != MsgStatus.STREAMING) {
            val row = try {
                WristApp.instance.db.messages().details(msg.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                WristApp.instance.engine.notify("读取消息详情失败")
                return@produceState
            }
            if (row != null) value = withContext(Dispatchers.Default) {
                val tools = StoredTools.decode(row.steps, row.sources)
                // 展示只要预览，不在组合树里保留工具全文和签名。
                row.reasoning to StoredTools(
                    // 停在半路的步骤：没回答完的是中断了；正常结束的只是服务端没有报搜索结果（如 Kimi）
                    tools.steps.map {
                        val detail = if (it.detail != "进行中…") it.detail else if (msg.status == MsgStatus.DONE) "" else "已中断"
                        it.copy(result = "", detail = detail)
                    },
                    tools.sources.map { it.copy(snippet = "", cited = "") },
                )
            }
        }
    }
    val reasoning = live?.reasoning ?: details?.first.orEmpty()
    val steps: List<Step> = live?.steps ?: details?.second?.steps.orEmpty()
    val sources: List<Source> = live?.sources ?: details?.second?.sources.orEmpty()
    val streaming = live != null

    Column(
        Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = {}, onLongClick = onLongClick),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val items = remember(steps, reasoning, live?.reasoningMs, live?.thinking, s.ui.showReasoning) {
            Process.items(steps, reasoning, live?.reasoningMs ?: msg.reasoningMs, streaming, live?.thinking == true, s.ui.showReasoning)
        }
        ProcessView(msg.id, items, streaming, msg.durationMs)
        // 状态提示只在时间线上没有「进行中」的条目时显示，避免和步骤重复（「正在停止…」总是显示）
        val phase = live?.phase.orEmpty()
        val showPhase = streaming && (items.none { it.active } || phase == "正在停止…")
        if (content.isNotBlank()) {
            Markdown(content, cache = !streaming)
            if (showPhase && phase.isNotBlank() && !phase.startsWith("回答")) Text(phase, fontSize = 11.sp, color = WColors.textDim)
        } else if (showPhase) {
            Text(phase.ifBlank { "思考中…" }, fontSize = 12.sp, color = WColors.textDim)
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
            MsgStatus.STOPPED -> if (!streaming) Text(
                msg.error.ifBlank { "（已停止）" }, fontSize = 11.sp, color = WColors.textFaint,
            )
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
                    Text(
                        usageLine(msg), fontSize = 10.sp, color = WColors.textFaint,
                        modifier = Modifier.clickable { WristApp.instance.engine.notify(usageDetail(msg)) },
                    )
                }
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

/**
 * 行内只显示最后一次请求的上下文占用（工具调用多轮时累计值会翻好几倍，看着像「上下文很大」），
 * 以及缓存命中率；点一下显示累计用量。旧消息没有记录这些字段时退回显示累计输入。
 *
 * 搜到、读到的新内容第一次发送不可能命中，和旧内容混在一起算，每次搜索都像是缓存出了问题，
 * 所以分开写：「缓存98% 新增14k」是提问时已有的内容命中 98%，另有 14k 是这次新加的。
 */
internal fun usageLine(m: MessageEntity): String {
    val ctx = if (m.contextTokens > 0) m.contextTokens else m.inputTokens
    val added = addedTokens(m)
    val hit = when {
        added > 0 -> " 缓存${m.headCached * 100L / m.headTokens}% 新增${tokens(added)}"
        m.inputTokens > 0 && m.cachedTokens > 0 -> " 缓存${m.cachedTokens * 100L / m.inputTokens}%"
        else -> ""
    }
    return "↑${tokens(ctx)}$hit ↓${tokens(m.outputTokens)}"
}

/**
 * 提问之后新加的内容里没命中的量，没有就是 0。
 * 没命中的比上下文实际增长的还多，说明旧内容也没命中：同样返回 0，照旧显示总命中率，不能把问题盖住。
 */
internal fun addedTokens(m: MessageEntity): Int {
    if (m.headTokens <= 0 || m.headCached <= 0) return 0
    val missed = (m.inputTokens - m.cachedTokens) - (m.headTokens - m.headCached)
    val grown = m.contextTokens - m.headTokens
    // 缓存按 128 个 token 一块对齐，每次请求末尾都会差一点
    return if (missed > 0 && missed <= grown + 256 * m.requests) missed else 0
}

internal fun usageDetail(m: MessageEntity): String = buildString {
    if (m.requests > 1) append("${m.requests} 次请求 · ")
    append("累计输入 ${tokens(m.inputTokens)}")
    if (m.cachedTokens > 0) append("（缓存命中 ${tokens(m.cachedTokens)}，${m.cachedTokens * 100L / m.inputTokens.coerceAtLeast(1)}%）")
    append(" · 输出 ${tokens(m.outputTokens)}")
    if (m.contextTokens > 0) append(" · 当前上下文 ${tokens(m.contextTokens)}")
    if (m.headTokens > 0) append("\n提问时已有的内容命中 ${(m.headCached * 100L / m.headTokens)}%")
    val added = addedTokens(m)
    if (added > 0) append("，这次新增的 ${tokens(added)} 是第一次发送，不会命中")
}
