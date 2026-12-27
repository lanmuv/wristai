package com.wristai.ui.chat

import android.util.LruCache
import androidx.compose.runtime.Immutable
import com.wristai.WristApp
import com.wristai.agent.LiveState
import com.wristai.agent.ProcItem
import com.wristai.agent.Process
import com.wristai.agent.StoredTools
import com.wristai.data.db.MessageEntity
import com.wristai.data.db.MessageFlags
import com.wristai.data.db.MsgStatus
import com.wristai.ui.markdown.MdBlock
import com.wristai.ui.markdown.MdParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 聊天列表的一行。一条回答拆成很多行（每段文字、每个表格各一行），滑动时一帧只需要排版刚露出来的那一两行；
 * 整条回答当一行的话，长回答一露头就要把全文排版完，那一帧就卡住了。
 */
@Immutable
sealed interface ChatRow {
    val id: Long
    val key: String

    /** 一条消息最上面的一行，和前一条隔开一点 */
    val first: Boolean

    data class User(val msg: MessageEntity) : ChatRow {
        override val id get() = msg.id
        override val key get() = "m${msg.id}"
        override val first get() = true
    }

    /** 思考和工具步骤。[live] 是生成中的内容，为 null 时显示到了再从库里读 */
    data class Proc(override val id: Long, val live: List<ProcItem>?, val reasoningMs: Long, val totalMs: Long, val status: Int) : ChatRow {
        override val key get() = "m$id:p"
        override val first get() = true
    }

    data class Block(override val id: Long, val index: Int, val block: MdBlock, override val first: Boolean, val settled: Boolean) : ChatRow {
        override val key get() = "m$id:b$index"
    }

    data class Phase(override val id: Long, val text: String, override val first: Boolean) : ChatRow {
        override val key get() = "m$id:h"
    }

    /** 出错或停止的说明 */
    data class Status(override val id: Long, val status: Int, val error: String, override val first: Boolean) : ChatRow {
        override val key get() = "m$id:s"
    }

    data class Pages(override val id: Long, val status: Int) : ChatRow {
        override val key get() = "m$id:w"
        override val first get() = false
    }

    data class Sources(override val id: Long, val status: Int) : ChatRow {
        override val key get() = "m$id:r"
        override val first get() = false
    }

    data class Footer(val msg: MessageEntity) : ChatRow {
        override val id get() = msg.id
        override val key get() = "m$id:f"
        override val first get() = false
    }
}

@Immutable
class ChatPage(val messages: List<MessageEntity>, /** 从新到旧，列表是倒着排的 */ val rows: List<ChatRow>)

/** 把消息变成一行一行的，在后台线程里做。只重新算变了的那一条，没变的沿用上次的 */
internal class ChatRows(private val flagsOf: suspend (List<Long>) -> List<MessageFlags>) {
    private class Built(val msg: MessageEntity, val flags: MessageFlags?, val rows: List<ChatRow>)

    private val flags = HashMap<Long, MessageFlags>()
    private val built = HashMap<Long, Built>()
    private var last: LiveState? = null

    fun flow(messages: Flow<List<MessageEntity>>, live: Flow<LiveState?>, showReasoning: Flow<Boolean>): Flow<ChatPage> =
        combine(messages, live, showReasoning) { m, l, r -> Triple(m, l, r) }.conflate().transform { (m, l, r) ->
            val missing = m.filter { it.role == "assistant" && it.status != MsgStatus.STREAMING && it.id !in flags }.map { it.id }.asReversed()
            // 先把最近几条显示出来，更早的随后补在上面，不影响正在看的位置
            load(missing.take(RECENT))
            if (missing.size > RECENT) {
                emit(ChatPage(m, build(m.takeLast(RECENT * 2), l, r)))
                missing.drop(RECENT).chunked(100).forEach { load(it) }
            }
            emit(ChatPage(m, build(m, l, r)))
        }.flowOn(Dispatchers.Default)

    private suspend fun load(ids: List<Long>) {
        if (ids.isNotEmpty()) flagsOf(ids).forEach { flags[it.id] = it }
    }

    fun build(messages: List<MessageEntity>, live: LiveState?, showReasoning: Boolean): List<ChatRow> {
        if (live != null) last = live
        val out = ArrayList<ChatRow>()
        for (m in messages) {
            if (m.role == "user") {
                out += ChatRow.User(m)
                continue
            }
            if (m.status == MsgStatus.STREAMING) {
                // 刚结束时界面上的内容先撤掉、库里的随后才到，中间沿用最后一次的，不然会闪一下
                val now = last?.takeIf { it.messageId == m.id }
                out += if (now != null) streaming(now, showReasoning) else streaming(LiveState(m.sessionId, m.id, content = m.content), showReasoning)
                continue
            }
            val f = flags[m.id]
            val old = built[m.id]
            out += if (old != null && old.flags === f && old.msg == m) old.rows else finished(m, f).also { built[m.id] = Built(m, f, it) }
        }
        out.reverse()
        return out
    }

    private fun finished(m: MessageEntity, f: MessageFlags?): List<ChatRow> = buildList {
        if (f?.process == true) add(ChatRow.Proc(m.id, null, m.reasoningMs, m.durationMs, m.status))
        MdParser.parseCached(m.content).forEachIndexed { i, b -> add(ChatRow.Block(m.id, i, b, isEmpty(), settled = true)) }
        if (m.status == MsgStatus.ERROR || m.status == MsgStatus.STOPPED) add(ChatRow.Status(m.id, m.status, m.error, isEmpty()))
        if (f?.page == true) add(ChatRow.Pages(m.id, m.status))
        if (f?.sources == true) add(ChatRow.Sources(m.id, m.status))
        if (m.content.isNotBlank()) add(ChatRow.Footer(m))
    }

    private fun streaming(l: LiveState, showReasoning: Boolean): List<ChatRow> = buildList {
        val items = Process.items(l.steps, l.reasoning, l.reasoningMs, streaming = true, thinkingNow = l.thinking, showReasoning = showReasoning)
        if (items.isNotEmpty()) add(ChatRow.Proc(l.messageId, items, l.reasoningMs, 0, MsgStatus.STREAMING))
        val blocks = if (l.content.isBlank()) emptyList() else MdParser.parse(l.content)
        blocks.forEachIndexed { i, b -> add(ChatRow.Block(l.messageId, i, b, isEmpty(), settled = i < blocks.lastIndex)) }
        // 时间线上已经有「进行中」的条目时就不重复提示（「正在停止…」总是显示）
        val phase = l.phase.ifBlank { if (blocks.isEmpty()) "思考中…" else "" }
        val shown = items.none { it.active } || phase == STOPPING
        if (shown && phase.isNotBlank() && !(blocks.isNotEmpty() && phase.startsWith("回答"))) add(ChatRow.Phase(l.messageId, phase, isEmpty()))
    }

    private companion object {
        const val RECENT = 16
        const val STOPPING = "正在停止…"
    }
}

/** 显示用的步骤和来源，滑到时才从库里读。只留预览要用的部分 */
internal class Details(val reasoning: String, val tools: StoredTools)

internal object MessageDetailsStore {
    private val cache = LruCache<Long, Details>(40)
    private val lock = Mutex()

    fun cached(id: Long): Details? = cache.get(id)

    suspend fun load(id: Long, status: Int): Details? = lock.withLock {
        cache.get(id) ?: WristApp.instance.db.messages().details(id)?.let { row ->
            val tools = StoredTools.decode(row.steps, row.sources)
            Details(
                row.reasoning,
                StoredTools(
                    // 停在半路的步骤：没回答完的是中断了；正常结束的只是服务端没有报搜索结果（如 Kimi）
                    tools.steps.map {
                        val detail = if (it.detail != "进行中…") it.detail else if (status == MsgStatus.DONE) "" else "已中断"
                        it.copy(result = "", detail = detail)
                    },
                    tools.sources.map { it.copy(snippet = "", cited = "") },
                ),
            ).also { cache.put(id, it) }
        }
    }
}
