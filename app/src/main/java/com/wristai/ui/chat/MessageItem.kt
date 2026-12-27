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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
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
import com.wristai.agent.Process
import com.wristai.data.Attachments
import com.wristai.data.db.MessageEntity
import com.wristai.data.db.MsgStatus
import com.wristai.WristApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.wristai.ui.common.ActionButton
import com.wristai.ui.common.LocalSettings
import com.wristai.ui.common.WIcons
import com.wristai.ui.markdown.Markdown
import com.wristai.ui.markdown.MarkdownBlock
import com.wristai.ui.theme.LocalPalette
import com.wristai.ui.theme.WColors

/** 一行聊天内容 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ChatRowView(row: ChatRow, speaking: Boolean, actions: ChatActions) {
    val top = if (row.first) 8.dp else 0.dp
    if (row is ChatRow.User) {
        Box(Modifier.fillMaxWidth().padding(top = top), contentAlignment = Alignment.CenterEnd) { UserMessage(row.msg, actions) }
        return
    }
    Box(
        Modifier
            .fillMaxWidth()
            .combinedClickable(interactionSource = null, indication = null, onClick = {}, onLongClick = { actions.assistantMenu(row.id) })
            .padding(top = top),
    ) {
        when (row) {
            is ChatRow.Proc -> ProcessRow(row, actions::grew)
            is ChatRow.Block -> MarkdownBlock(row.block, cache = row.settled)
            is ChatRow.Phase -> Text(row.text, fontSize = 12.sp, color = WColors.textDim)
            is ChatRow.Status -> StatusRow(row) { actions.retry(row.id) }
            is ChatRow.Pages -> PagesRow(row, actions)
            is ChatRow.Sources -> SourcesRow(row)
            is ChatRow.Footer -> FooterRow(row.msg, speaking) { actions.speak(row.msg) }
            is ChatRow.User -> Unit
        }
    }
}

@Stable
internal interface ChatActions {
    fun userMenu(m: MessageEntity)
    fun assistantMenu(id: Long)
    fun retry(id: Long)
    fun speak(m: MessageEntity)
    fun openPage(id: String)

    /** 点开的内容高了多少像素：列表跟着滚，让点的那一行不动 */
    fun grew(px: Int)
}

private const val LONG_MESSAGE = 400

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun UserMessage(msg: MessageEntity, actions: ChatActions) {
    val p = LocalPalette.current
    val bubbles = LocalSettings.current.ui.bubbles
    var open by rememberSaveable(msg.id) { mutableStateOf(false) }
    // 粘贴来的长文整段排版很慢，也没人会在这里看，默认只显示开头
    val long = msg.content.length > LONG_MESSAGE
    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (msg.attachments.isNotEmpty()) AttachmentList(remember(msg.attachments) { Attachments.decode(msg.attachments) })
        Text(
            if (long && !open) msg.content.take(LONG_MESSAGE).trimEnd() + "… 展开" else msg.content,
            fontSize = 14.sp,
            lineHeight = 20.sp,
            color = if (bubbles) Color.White else p.accent,
            modifier = Modifier
                .widthIn(max = 200.dp)
                .clip(RoundedCornerShape(16.dp, 16.dp, 4.dp, 16.dp))
                .background(if (bubbles) p.userBubble else Color.Transparent)
                .combinedClickable(onClick = { if (long) open = !open }, onLongClick = { actions.userMenu(msg) })
                .padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}

/** 从库里读这条回答的步骤和来源；读过的留在内存里，滑回来不用再读 */
@Composable
private fun rememberDetails(id: Long, status: Int): Details? = produceState(MessageDetailsStore.cached(id), id) {
    if (value != null) return@produceState
    value = withContext(Dispatchers.Default) {
        try {
            MessageDetailsStore.load(id, status)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            WristApp.instance.engine.notify("读取消息详情失败")
            null
        }
    }
}.value

@Composable
private fun ProcessRow(row: ChatRow.Proc, onGrow: (Int) -> Unit) {
    if (row.live != null) return ProcessView(row.id, row.live, streaming = true, totalMs = 0)
    val show = LocalSettings.current.ui.showReasoning
    val details = rememberDetails(row.id, row.status)
    val items = remember(details, show) {
        details?.let { Process.items(it.tools.steps, it.reasoning, row.reasoningMs, streaming = false, thinkingNow = false, showReasoning = show) }
    }
    ProcessView(row.id, items, streaming = false, totalMs = row.totalMs, onGrow = onGrow)
}

@Composable
private fun StatusRow(row: ChatRow.Status, onRetry: () -> Unit) {
    if (row.status == MsgStatus.STOPPED) {
        Text(row.error.ifBlank { "（已停止）" }, fontSize = 11.sp, color = WColors.textFaint)
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("⚠ ${row.error}", fontSize = 12.sp, color = WColors.error, maxLines = 8, overflow = TextOverflow.Ellipsis)
        Text(
            "↻ 重试",
            fontSize = 13.sp,
            color = Color.Black,
            modifier = Modifier
                .clip(CircleShape)
                .background(LocalPalette.current.accent)
                .clickable(onClick = onRetry)
                .padding(horizontal = 14.dp, vertical = 6.dp),
        )
    }
}

@Composable
private fun PagesRow(row: ChatRow.Pages, actions: ChatActions) {
    val pages = rememberDetails(row.id, row.status)?.tools?.steps?.filter { it.page.isNotEmpty() }?.distinctBy { it.page }.orEmpty()
    Column(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        pages.forEach { step ->
            ActionButton("打开 " + step.title.substringAfter('：').ifBlank { "网页" }) { actions.openPage(step.page) }
        }
    }
}

@Composable
private fun FooterRow(msg: MessageEntity, speaking: Boolean, onSpeak: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            if (speaking) WIcons.Stop else WIcons.Speaker,
            if (speaking) "停止朗读" else "朗读",
            Modifier
                .size(26.dp)
                .clip(CircleShape)
                .clickable(onClick = onSpeak)
                .padding(4.dp),
            tint = LocalPalette.current.accent,
        )
        if (LocalSettings.current.ui.showUsage && (msg.inputTokens > 0 || msg.outputTokens > 0)) {
            Spacer(Modifier.width(6.dp))
            Text(
                usageLine(msg), fontSize = 10.sp, color = WColors.textFaint,
                modifier = Modifier.clickable { WristApp.instance.engine.notify(usageDetail(msg)) },
            )
        }
    }
}

@Composable
private fun SourcesRow(row: ChatRow.Sources) {
    val sources = rememberDetails(row.id, row.status)?.tools?.sources
    var open by rememberSaveable(row.id) { mutableStateOf(false) }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF15181C))
            .clickable { open = !open }
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Text("来源 ${sources?.size ?: ""} · ${if (open) "收起" else "展开"}", fontSize = 11.sp, color = LocalPalette.current.accent)
        if (open) {
            sources.orEmpty().forEachIndexed { i, src ->
                val host = runCatching { java.net.URI(src.url).host?.removePrefix("www.") }.getOrNull().orEmpty()
                Markdown("${i + 1}. [${src.title.take(40).replace("[", "(").replace("]", ")")}](${src.url}) $host", fontSize = 11)
            }
        }
    }
}

/** 12345 → 12.3k；手表上数字太长看不清 */
internal fun tokens(n: Int): String = tokens(n.toLong())

internal fun tokens(n: Long): String = when {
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
