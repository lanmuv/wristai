package com.wristai.agent

import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.room.withTransaction
import com.wristai.agent.tools.MakePageTool
import com.wristai.data.Attachment
import com.wristai.data.Attachments
import com.wristai.WristApp
import com.wristai.data.db.MemoryExtraction
import com.wristai.data.db.MessageEntity
import com.wristai.data.db.MsgStatus
import com.wristai.data.db.ReplayEntity
import com.wristai.data.db.SessionEntity
import com.wristai.data.db.TranslationEntity
import com.wristai.data.db.UsageEntity
import com.wristai.data.settings.AppSettings
import com.wristai.data.settings.Effort
import com.wristai.data.settings.Protocol
import com.wristai.data.settings.ProviderConfig
import com.wristai.data.settings.Vendor
import com.wristai.data.settings.visionTarget
import com.wristai.llm.AnthropicAdapter
import com.wristai.llm.Caps
import com.wristai.llm.HistMsg
import com.wristai.llm.Http
import com.wristai.llm.ImagePart
import com.wristai.llm.LlmClient
import com.wristai.llm.LlmEvent
import com.wristai.llm.LlmException
import com.wristai.llm.LlmRequest
import com.wristai.llm.Source
import com.wristai.llm.ToolResult
import com.wristai.llm.TurnItem
import com.wristai.llm.parseArgs
import com.wristai.search.SearchClient
import com.wristai.service.WorkService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import java.io.File
import java.io.InputStream
import java.time.LocalDate

/** 正在生成中的回答（只在内存里，完成后落库） */
@Immutable
data class LiveState(
    val sessionId: Long,
    val messageId: Long,
    val content: String = "",
    val reasoning: String = "",
    val reasoningMs: Long = 0,
    val thinking: Boolean = false,
    val steps: List<Step> = emptyList(),
    val sources: List<Source> = emptyList(),
    /** 状态提示：思考中 / 搜索中 / 调用工具… */
    val phase: String = "",
)

/** ask_user 工具发起的提问 */
class AskRequest(
    val sessionId: Long,
    internal val generation: Long,
    val question: String,
    val options: List<String>,
    internal val answer: CompletableDeferred<String>,
)

class ChatEngine(private val app: WristApp) {
    private val db = app.db
    private val settings get() = app.settings
    /** 改名、删除、分支等操作直接 launch：数据库异常（存储已满、文件损坏）只提示，不能让整个应用崩溃 */
    val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, e ->
            Log.e(TAG, "操作失败", e)
            notify("操作失败：${e.message ?: e.javaClass.simpleName}")
        },
    )

    /** 当前打开的会话；0 表示还没发过消息的新对话 */
    private val _sessionId = MutableStateFlow(0L)
    val sessionId: StateFlow<Long> = _sessionId.asStateFlow()

    private val _live = MutableStateFlow<LiveState?>(null)
    val live: StateFlow<LiveState?> = _live.asStateFlow()

    private val _ask = MutableStateFlow<AskRequest?>(null)
    val ask: StateFlow<AskRequest?> = _ask.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /** 短提示（Toast 风格） */
    private val _notice = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val notice = _notice.asSharedFlow()

    /** 回答完成（用于自动朗读 / 震动） */
    private val _finished = MutableSharedFlow<MessageEntity>(extraBufferCapacity = 2)
    val finished = _finished.asSharedFlow()

    /** 一次回答结束了：答完、出错、被截断都算，用户自己点停止的不算（用于通知） */
    private val _ended = MutableSharedFlow<MessageEntity>(extraBufferCapacity = 2)
    val ended = _ended.asSharedFlow()

    /** 选好了还没发送的图片和文件 */
    private val _pending = MutableStateFlow<List<Attachment>>(emptyList())
    val pending: StateFlow<List<Attachment>> = _pending.asStateFlow()

    /** 正在处理几个附件 */
    private val _importing = MutableStateFlow(0)
    val importing: StateFlow<Int> = _importing.asStateFlow()

    /** 正在翻译的思考段（[translationKey]）和已经译好的部分 */
    private val _translating = MutableStateFlow<Map<String, String>>(emptyMap())
    val translating: StateFlow<Map<String, String>> = _translating.asStateFlow()

    private val tasks = TurnTasks(
        scope,
        onBusy = { _busy.value = it },
        onStopping = {
            _ask.value = null
            _live.value = _live.value?.copy(phase = "正在停止…")
        },
        onClear = {
            _ask.value = null
            _live.value = null
        },
    )

    init {
        scope.launch {
            db.messages().markInterrupted()
            db.replays().deleteBefore(System.currentTimeMillis() - REPLAY_KEEP_MS)
            // 每次打开默认是新对话；历史会话在右滑的会话列表里
            withContext(Dispatchers.IO) {
                Attachments.sweep(app, db.messages().allAttachments().flatMap { Attachments.decode(it) }.mapTo(HashSet()) { it.file })
            }
        }
    }

    fun notify(msg: String) {
        _notice.tryEmit(msg)
    }

    // ---------------------------------------------------------------- 会话

    fun openSession(id: Long) {
        _sessionId.value = id
    }

    fun newSession() {
        if (_busy.value) stop()
        _sessionId.value = 0
    }

    fun rename(id: Long, title: String) = scope.launch {
        db.sessions().rename(id, title.trim().ifBlank { "新对话" }.take(40), locked = true)
    }

    fun setStarred(id: Long, starred: Boolean) = scope.launch { db.sessions().setStarred(id, starred) }

    fun deleteSession(id: Long) = scope.launch {
        if (_live.value?.sessionId == id) stop()
        postJobs.remove(id)?.cancel()
        db.sessions().delete(id)
        if (_sessionId.value == id) openSession(0)
    }

    fun deleteUnstarred() = scope.launch {
        db.sessions().deleteUnstarred()
        val active = _live.value?.sessionId
        if (active != null && db.sessions().get(active) == null && _live.value?.sessionId == active) stop()
        for (sid in postJobs.keys.toList()) {
            if (db.sessions().get(sid) == null) postJobs.remove(sid)?.cancel()
        }
        val current = _sessionId.value
        if (current != 0L && db.sessions().get(current) == null && _sessionId.value == current) openSession(0)
    }

    // ---------------------------------------------------------------- 对话

    fun attach(load: suspend () -> List<Attachment>) {
        scope.launch {
            _importing.update { it + 1 }
            try {
                addPending(load())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                notify(e.message ?: "文件读不了")
            } finally {
                _importing.update { it - 1 }
            }
        }
    }

    /** 手机传来的：在它自己的线程里处理完再放进来 */
    fun attachFromPhone(name: String, body: InputStream) {
        if (_pending.value.size >= Attachments.MAX_COUNT) throw LlmException("一次最多 ${Attachments.MAX_COUNT} 个")
        val items = runBlocking { Attachments.import(app, name, body) }
        scope.launch { addPending(items) }
    }

    private suspend fun addPending(items: List<Attachment>) {
        val room = Attachments.MAX_COUNT - _pending.value.size
        _pending.value += items.take(room)
        val extra = items.drop(room)
        if (extra.isEmpty()) return
        notify("一次最多 ${Attachments.MAX_COUNT} 个，多的没有加上")
        withContext(Dispatchers.IO) { Attachments.delete(app, extra) }
    }

    fun removePending(item: Attachment) {
        _pending.value -= item
        scope.launch(Dispatchers.IO) { Attachments.delete(app, listOf(item)) }
    }

    /** 从别的应用选中文字、分享过来的：另开一个对话 */
    fun askInNewSession(text: String) {
        if (_busy.value) return notify("正在回答，先点停止再发送")
        _sessionId.value = 0
        send(text)
    }

    fun send(text: String) {
        val files = _pending.value
        val t = text.trim().ifEmpty {
            when {
                files.isEmpty() -> return
                files.all { it.image } -> if (files.size == 1) "看看这张图片" else "看看这些图片"
                else -> "看看这个文件，说说要点"
            }
        }
        if (_busy.value) {
            notify("正在回答，先点停止再发送")
            return
        }
        if (_importing.value > 0) {
            notify("文件还在处理，稍等一下再发送")
            return
        }
        _pending.value = emptyList()
        val original = _sessionId.value
        start {
            val sid = db.withTransaction {
                val id = if (original == 0L || db.sessions().get(original) == null) {
                    db.sessions().insert(SessionEntity(title = t.take(16)))
                } else original
                db.messages().insert(
                    MessageEntity(
                        sessionId = id, role = "user", content = t,
                        attachments = Attachments.encode(files), extraChars = Attachments.weight(files),
                    ),
                )
                db.sessions().setSuggestions(id, "")
                db.sessions().touch(id)
                id
            }
            if (sid != original) withContext(Dispatchers.Main.immediate) {
                if (_sessionId.value == original) openSession(sid)
            }
            sid
        }
    }

    fun regenerate(assistantMsgId: Long) = restart(assistantMsgId, keepMessage = false)

    fun retryFrom(userMsgId: Long) = restart(userMsgId, keepMessage = true)

    fun editAndResend(userMsgId: Long, newText: String) {
        if (newText.isNotBlank()) restart(userMsgId, keepMessage = false, replacement = newText.trim())
    }

    private fun restart(id: Long, keepMessage: Boolean, replacement: String? = null) {
        if (_busy.value) {
            notify("正在回答，先点停止再重试")
            return
        }
        start {
            db.withTransaction {
                val m = db.messages().get(id) ?: return@withTransaction null
                // 原样重试也必须使包含这个问题的摘要失效，否则问题会被历史过滤掉。
                db.sessions().invalidateSummary(m.sessionId, id)
                db.messages().deleteFrom(m.sessionId, if (keepMessage) id + 1 else id)
                if (replacement != null) {
                    db.messages().insert(
                        MessageEntity(
                            sessionId = m.sessionId, role = "user", content = replacement,
                            attachments = m.attachments, extraChars = m.extraChars,
                        ),
                    )
                }
                db.sessions().setSuggestions(m.sessionId, "")
                m.sessionId
            }
        }
    }

    fun deleteMessage(id: Long) = scope.launch {
        if (_busy.value && db.messages().get(id)?.sessionId == _live.value?.sessionId) {
            notify("正在回答，先点停止再删除")
            return@launch
        }
        db.withTransaction {
            val m = db.messages().get(id) ?: return@withTransaction
            db.sessions().invalidateSummary(m.sessionId, id)
            db.sessions().setSuggestions(m.sessionId, "")
            db.messages().delete(id)
        }
    }

    /** 从某条消息处复制出一个新会话 */
    fun branchFrom(msgId: Long) = scope.launch {
        val m = db.messages().get(msgId) ?: return@launch
        val src = db.sessions().get(m.sessionId) ?: return@launch
        val newId = db.withTransaction {
            val id = db.sessions().insert(SessionEntity(title = "${src.title}（分支）".take(40)))
            // 在数据库内部复制：整个会话的工具记录可能有几十 MB，不能全部读进内存
            db.messages().copyTo(m.sessionId, id, msgId)
            for (old in db.replays().idsUpTo(m.sessionId, msgId)) {
                db.messages().nthId(id, db.messages().countUpTo(m.sessionId, old) - 1)?.let { db.replays().copy(old, it) }
            }
            // 摘要一起带过去，否则新会话第一次提问就得把整段历史重新压缩一遍
            if (src.summary.isNotBlank() && src.summarizedUpTo <= msgId) {
                val covered = db.messages().countUpTo(m.sessionId, src.summarizedUpTo)
                if (covered > 0) db.messages().nthId(id, covered - 1)?.let { db.sessions().setSummary(id, src.summary, it) }
            }
            id
        }
        openSession(newId)
        notify("已创建分支会话")
    }

    fun stop() = tasks.stop()

    fun answerAsk(request: AskRequest, text: String) {
        tasks.publish(request.generation) {
            if (_ask.value === request && _sessionId.value == request.sessionId) {
                _ask.value = null
                request.answer.complete(text)
            }
        }
    }

    fun compressNow() {
        val sid = _sessionId.value
        if (sid == 0L) return
        val s = settings.current
        tasks.start { id ->
            try {
                val ok = compress(sid, s, id, force = true)
                tasks.publish(id) { notify(if (ok) "上下文已压缩" else "消息太少或已变化，无需压缩") }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                tasks.publish(id) { notify("压缩失败：${e.message}") }
            }
        }
    }

    /** 整轮使用发送时的配置，准备和占位消息写入也受同一任务保护。 */
    private fun start(prepare: suspend () -> Long?) {
        val s = settings.current
        tasks.start task@{ id ->
            try {
                val sid = prepare() ?: return@task
                generate(sid, id, s)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "对话任务失败", e)
                tasks.publish(id) { notify("对话失败：${e.message}") }
            }
        }
    }

    // ---------------------------------------------------------------- 生成

    private suspend fun generate(sid: Long, myGen: Long, s: AppSettings) {
        val provider = s.provider
        val memoryRevision = MemoryExtraction.current()
        currentCoroutineContext().ensureActive()
        // 插入已提交但恢复协程前收到取消时，也要拿到 id，才能写回 STOPPED。
        val asstId = withContext(NonCancellable) {
            db.messages().insert(
                MessageEntity(sessionId = sid, role = "assistant", content = "", status = MsgStatus.STREAMING, model = s.model),
            )
        }
        val acc = Accumulator(sid, asstId, myGen, s.model)
        var held = false
        var finalMsg: MessageEntity? = null
        var replay: ReplayEntity? = null
        var sawImages = false
        try {
            currentCoroutineContext().ensureActive()
            tasks.publish(myGen) { _live.value = LiveState(sid, asstId, phase = "连接中…") }
            if (s.ui.backgroundWork) held = WorkService.start(app)
            if (provider == null) throw LlmException("请先在 设置 → 模型服务 里添加并选择一个已启用的服务商")
            if (s.agent.compress) {
                try {
                    compress(sid, s, myGen, force = false)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "压缩失败", e)
                }
            }
            val session = db.sessions().get(sid) ?: throw LlmException("会话已被删除")
            val history = buildHistory(sid, session, s, provider, acc)
            sawImages = history.any { it.images.isNotEmpty() }
            val search = SearchSession(s, provider, history)
            val turn = mutableListOf<TurnItem>()
            val rounds = ToolRounds(s.agent.maxToolRounds)
            // 只附一句提示，模型还是要用工具：去掉工具再问一次
            var strip = false
            // Claude 的思考块和 system、tools、之前的消息绑定，改了就返回 400：最后一轮保持原样，用 tool_choice 禁用工具
            val frozenPrefix = provider.vendor == Vendor.ANTHROPIC && provider.protocol == Protocol.ANTHROPIC
            while (true) {
                currentCoroutineContext().ensureActive()
                val last = rounds.finalRequest
                // 工具定义排在最前面，去掉就整段缓存作废，所以先保留工具、只在最后的结果后面附一句提示
                if (last && !frozenPrefix && !strip) strip = !noteFinalRound(turn)
                val rollback = acc.checkpoint()
                val calls = mutableListOf<LlmEvent.ToolCall>()
                val result = search.request(
                    make = {
                        val tools = if (strip) emptyList() else search.tools()
                        val name = if (strip) null else search.label(tools)
                        val system = Prompts.system(s, session.summary, tools, name) +
                            if (strip) "\n" + Prompts.FINAL_ROUND else search.instruction()
                        LlmRequest(
                            provider = provider, model = s.model, system = system, history = history,
                            turn = turn.toList(), tools = tools.map { it.spec() }, effort = s.effort,
                            nativeSearch = search.native && !strip, maxTokens = s.agent.maxOutputTokens,
                            finalNote = if (last && frozenPrefix) Prompts.FINAL_ROUND else "",
                        )
                    },
                    retry = { note ->
                        rollback()
                        acc.addStep(Step("search", "fallback", note))
                    },
                    send = { req ->
                        calls.clear()
                        streamWithRetry(req, acc, calls)
                    },
                )
                if (last && !frozenPrefix && !strip && (calls.isNotEmpty() || result.stopReason == "pause_turn")) {
                    rollback()
                    strip = true
                    continue
                }
                if (!rounds.continueTurn(calls.isNotEmpty(), result.stopReason)) {
                    val scope = replayScope(provider, s.model)
                    if (scope != null && !search.failedOver) replay = acc.replayOf(turn, result.raw, scope)
                    break
                }
                turn += TurnItem.Assistant(result.raw)
                if (calls.isEmpty()) continue // pause_turn 也消耗一轮，原样续上
                val ctx = ToolContext(app, s, db.memories(), search.client) { q, opts -> askUser(sid, myGen, q, opts) }
                val kimiSearch = search.native && provider.vendor == Vendor.KIMI && provider.protocol == Protocol.OPENAI_CHAT
                val tools = search.tools()
                val outputs = calls.map { call ->
                    currentCoroutineContext().ensureActive()
                    runTool(call, tools, ctx, acc, kimiSearch)
                }
                turn += TurnItem.ToolResults(outputs)
                acc.phase = "思考中…"
                acc.publish(force = true)
            }
            // 回答已经拿到了，清理失败不能让它变成出错
            if (search.replayRejected) replayScope(provider, s.model)?.let { scope ->
                try {
                    db.replays().deleteScope(sid, scope)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "失效的原始消息没有删掉", e)
                }
            }
            if (acc.content.isBlank()) throw LlmException("模型没有返回内容")
            finalMsg = acc.toEntity(MsgStatus.DONE)
        } catch (e: CancellationException) {
            finalMsg = acc.toEntity(MsgStatus.STOPPED)
        } catch (e: Exception) {
            // 截断正文仍可供下一轮“继续”使用，不进入自动朗读、标题或记忆提取。
            if (e is LlmException && e.truncated && acc.content.isNotBlank()) {
                finalMsg = acc.toEntity(MsgStatus.STOPPED, error = e.message.orEmpty())
            } else {
                Log.e(TAG, "生成失败", e)
                val hint = if (sawImages && e is LlmException && e.httpCode in 400..499 && e.httpCode !in setOf(401, 402, 403, 429)) {
                    "\n这个对话里有图片。如果当前模型看不了图，可以在 设置 → Agent 功能 → 看图模型 里选一个"
                } else ""
                finalMsg = acc.toEntity(MsgStatus.ERROR, error = (e.message ?: e.javaClass.simpleName) + hint)
            }
        } finally {
            try {
                withContext(NonCancellable) {
                    finalMsg?.let { m ->
                        db.messages().update(m)
                        // 只有完整结束的回答才能原样回传；存不下也不影响回答本身，下次改用明文记录
                        if (m.status == MsgStatus.DONE) replay?.let { r -> runCatching { db.replays().put(r) }.onFailure { Log.w(TAG, "原始消息没有保存", it) } }
                    }
                    db.sessions().touch(sid)
                }
            } catch (e: Exception) {
                Log.e(TAG, "回答保存失败", e)
                finalMsg = null
                tasks.publish(myGen) { notify("回答保存失败，请检查存储空间") }
            } finally {
                if (held) WorkService.stop(app)
            }
        }
        val done = finalMsg ?: return
        // 用户自己停止的没有 error，这个协程也已经取消了
        if (done.status != MsgStatus.DONE && done.error.isEmpty()) return
        withContext(Dispatchers.Main.immediate) {
            tasks.publish(myGen) {
                _ended.tryEmit(done)
                if (done.status != MsgStatus.DONE) return@publish
                recordUsage(s.model, answers = 1, requests = 0)
                _finished.tryEmit(done)
                launchPostTasks(sid, done, s, memoryRevision)
                if (s.agent.translateThinking) translateAll(done)
            }
        }
    }

    /** 看不了图的模型：先让能看图的写成文字。写一次就存着，以后每轮发出去的都一样 */
    private suspend fun describeImages(messages: List<MessageEntity>, target: Pair<ProviderConfig, String>, acc: Accumulator): List<MessageEntity> =
        messages.map { m ->
            val items = Attachments.decode(m.attachments)
            if (items.none { it.image && it.note.isEmpty() }) return@map m
            acc.phase = "正在看图片…"
            acc.publish(force = true)
            val described = items.map { a ->
                if (!a.image || a.note.isNotEmpty()) return@map a
                val part = imagePart(a) ?: return@map a
                a.copy(note = aux(target.first, target.second, Prompts.DESCRIBE, "用户的问题：${m.content.take(500)}", 3000, allowTruncated = true, images = listOf(part)))
            }
            val json = Attachments.encode(described)
            db.messages().setAttachments(m.id, json)
            m.copy(attachments = json)
        }

    private fun imagePart(a: Attachment): ImagePart? =
        File(Attachments.dir(app), a.file).takeIf { it.isFile }?.let { f -> ImagePart("image/jpeg") { f.readBytes() } }

    /** 附件在消息里的样子。同一条消息每轮都一样，缓存才能命中 */
    private fun attachmentText(items: List<Attachment>, native: Boolean): String = items.joinToString("") { a ->
        val name = a.name
        when {
            a.image && native -> ""
            a.image -> "<image name=\"$name\">\n${a.note.ifEmpty { "（图片已经不在了）" }.replace("</image>", "")}\n</image>\n\n"
            else -> {
                val text = File(Attachments.dir(app), a.file).takeIf { it.isFile }?.readText() ?: "（文件已经不在了）"
                "<file name=\"$name\">\n${text.replace("</file>", "")}\n</file>\n\n"
            }
        }
    }

    private suspend fun buildHistory(
        sid: Long, session: SessionEntity, s: AppSettings, provider: ProviderConfig, acc: Accumulator,
    ): List<HistMsg> {
        val reasoning = when (provider.protocol) {
            Protocol.OPENAI_CHAT -> provider.vendor == Vendor.DEEPSEEK || provider.vendor == Vendor.KIMI
            Protocol.OPENAI_RESPONSES -> provider.vendor == Vendor.DEEPSEEK
            else -> false
        }
        // 上下文缓存是按前缀匹配的：历史里任何一处和上一轮不同，之后的部分就全部重新计费。
        // 所以历史窗口按整块滑动（不是每轮丢一条），每条回答的工具记录也固定上限、不随后面的消息变化。
        val ids = db.messages().historyIds(sid, session.summarizedUpTo)
        val limit = s.agent.historyLimit.coerceAtLeast(2)
        val keep = ids.size - historyDrop(ids.size, limit)
        val msgs = db.messages().recent(sid, session.summarizedUpTo, keep.coerceAtLeast(2), reasoning)
            .asReversed().filter { it.content.isNotBlank() }.dropWhile { it.role != "user" }
        val answers = msgs.filter { it.role == "assistant" }
        // 滑出窗口的不会再发送，原始消息不用留着占空间
        msgs.firstOrNull()?.let { db.replays().deleteUpTo(sid, it.id - 1) }
        val history = HashMap<Long, HistMsg>()
        // 当时的原始消息逐字回传，和服务端缓存的前缀完全一致；放不下的改用下面的明文记录
        replayScope(provider, s.model)?.let { scope ->
            val ids = answers.mapTo(HashSet()) { it.id }
            val saved = db.replays().sizes(sid, scope).filter { it.messageId in ids }
            val drop = replayDrop(saved.map { it.bytes }, replayBudget(s.agent.compressAt))
            // 真的删掉，下一轮才不会又放回来、让前缀来回变
            saved.take(drop).map { it.messageId }.chunked(500).forEach { db.replays().delete(it) }
            val text = answers.associateBy { it.id }
            for (r in saved.drop(drop)) {
                val data = db.replays().data(r.messageId)?.let { runCatching { Http.json.parseToJsonElement(it) as JsonArray }.getOrNull() } ?: continue
                val m = text.getValue(r.messageId)
                history[m.id] = HistMsg("assistant", m.content, m.reasoning, data)
            }
        }
        val replayed = history.keys.toSet()
        for (batch in answers.chunked(8)) {
            val rows = db.messages().tools(batch.map { it.id }).associateBy { it.id }
            for (m in batch) {
                val row = rows[m.id] ?: continue
                history[m.id] = StoredTools.decode(row.steps, row.sources).history(
                    m.content, m.reasoning, TOOL_LOG_PER_ANSWER,
                ).copy(replay = history[m.id]?.replay)
            }
        }
        // 关掉自动压缩时的兜底：工具记录总量过大就从最早的回答起成批去掉（成批，避免每轮都改动前缀）
        val cap = s.agent.compressAt.coerceAtLeast(TOOL_LOG_MIN_BUDGET * 4)
        val contentLen = msgs.associate { it.id to it.content.length }
        fun extra(id: Long) = if (id in replayed) 0 else history[id]?.let { h -> h.text.length - (contentLen[id] ?: 0) } ?: 0
        var total = answers.sumOf { extra(it.id) }
        for (batch in answers.chunked(8)) {
            if (total <= cap) break
            batch.filter { it.id !in replayed }.forEach { total -= extra(it.id); history.remove(it.id) }
        }
        // 发送时间和长期记忆跟着各自的用户消息走，内容和位置都固定
        val asked = msgs.filter { it.role == "user" }
        val hasImages = asked.any { m -> m.attachments.isNotEmpty() && Attachments.decode(m.attachments).any { it.image } }
        val viewer = if (hasImages) s.visionTarget() else null
        val users = if (viewer == null) asked else describeImages(asked, viewer, acc)
        val filesOf = users.associate { it.id to Attachments.decode(it.attachments) }
        // 图片每次都要整张重新上传，太多了就从最早的开始成批省掉
        val images = filesOf.values.flatten().filter { it.image }
        val kept = images.drop(historyDrop(images.size, MAX_IMAGES)).mapTo(HashSet()) { it.file }
        val notes = Prompts.memoryNotes(users.map { it.createdAt }, if (s.agent.memory) db.memories().all() else emptyList())
        val noteOf = users.indices.associate { users[it].id to notes[it] }
        return msgs.map { m ->
            if (m.role != "user") return@map history[m.id] ?: HistMsg(m.role, m.content, m.reasoning)
            val files = filesOf[m.id].orEmpty()
            val parts = if (viewer != null) emptyList() else files.filter { it.image && it.file in kept }.mapNotNull(::imagePart)
            val lost = if (viewer != null) 0 else files.count { it.image } - parts.size
            HistMsg(
                "user",
                noteOf[m.id].orEmpty() + attachmentText(files, native = viewer == null) + (if (lost > 0) "（这里原来有 $lost 张图片，已经省略）\n" else "") +
                    m.content + Prompts.sentAt(m.createdAt),
                images = parts,
            )
        }
    }

    /** 一次模型请求；在还没收到任何内容前遇到可重试错误时自动重试两次 */
    private suspend fun streamWithRetry(req: LlmRequest, acc: Accumulator, calls: MutableList<LlmEvent.ToolCall>): LlmEvent.Completed {
        var attempt = 0
        while (true) {
            val before = acc.mark()
            try {
                calls.clear()
                return streamOnce(req, acc, calls)
            } catch (e: LlmException) {
                if (!e.retryable || attempt >= 2 || acc.mark() != before) throw e
                attempt++
                // 重试走新连接，不再复用可能已失效的旧连接
                Http.resetConnections()
                acc.phase = "网络不稳定，重试第 $attempt 次…"
                acc.publish(force = true)
                delay(1500L * attempt)
            }
        }
    }

    private suspend fun streamOnce(req: LlmRequest, acc: Accumulator, calls: MutableList<LlmEvent.ToolCall>): LlmEvent.Completed {
        var result: LlmEvent.Completed? = null
        // 用量按「这次请求」取最大值：有的服务每个分片都带累计用量，直接相加会重复计算
        var usageIn = 0
        var usageOut = 0
        var usageCached = 0
        var usage = LlmEvent.Usage(0, 0)
        acc.phase = if (req.effort == Effort.OFF) "生成中…" else "思考中…"
        acc.publish(force = true)
        val record = {
            acc.addUsage(usage.copy(input = usageIn, output = usageOut, cached = usageCached))
            recordUsage(req.model, usageIn, usageCached, usageOut)
            acc.publish(force = true)
        }
        try {
            LlmClient.stream(req).collect { ev ->
                when (ev) {
                    is LlmEvent.Reasoning -> acc.onReasoning(ev.text)
                    is LlmEvent.Text -> acc.onText(ev.text)
                    is LlmEvent.SearchStarted -> acc.onSearch(ev.query)
                    is LlmEvent.SearchQuery -> acc.onSearchQuery(ev.query)
                    is LlmEvent.Sources -> acc.addSources(ev.sources)
                    is LlmEvent.ServerStep -> acc.onServerStep(ev.id, ev.kind, ev.title)
                    is LlmEvent.ServerStepDone -> acc.onServerStepDone(ev.id, ev.detail, ev.isError, ev.text, ev.result)
                    is LlmEvent.ToolProgress -> acc.onToolProgress(ev.name, ev.chars)
                    is LlmEvent.ToolCall -> calls += ev
                    is LlmEvent.Usage -> {
                        usageIn = maxOf(usageIn, ev.input)
                        usageOut = maxOf(usageOut, ev.output)
                        usageCached = maxOf(usageCached, ev.cached)
                        if (ev.input >= usage.input) usage = ev
                    }
                    is LlmEvent.Completed -> result = ev
                }
            }
        } catch (e: Exception) {
            // 截断、断开的请求一样计费
            if (usageIn > 0 || usageOut > 0) record()
            throw e
        }
        record()
        return result ?: throw LlmException("回答未正常结束")
    }

    private suspend fun runTool(
        call: LlmEvent.ToolCall,
        tools: List<AgentTool>,
        ctx: ToolContext,
        acc: Accumulator,
        kimiSearch: Boolean,
    ): ToolResult {
        // Kimi 内置联网：把参数原样回传即可，由服务端执行搜索
        if (kimiSearch && call.name == "\$web_search") return ToolResult(call.id, call.name, call.args)
        val tool = tools.firstOrNull { it.name == call.name }
        val args = parseArgs(call.args)
        if (tool == null) {
            acc.addStep(Step("tool", call.name, call.name, "未知工具", isError = true))
            return ToolResult(call.id, call.name, "错误：没有名为 ${call.name} 的工具", isError = true)
        }
        val kind = if (tool.name == "web_search") "search" else "tool"
        val title = runCatching { tool.title(args) }.getOrDefault(tool.label)
        acc.phase = "$title…"
        val started = SystemClock.elapsedRealtime()
        val stepIndex = acc.addStep(Step(kind, tool.name, title, "进行中…", text = argsPreview(call.args)))
        // 工具（尤其是等用户回答）可能要很久，这期间没有新内容触发落库，进程被杀就丢了
        acc.save()
        val out = try {
            withTimeoutOrNull(tool.timeoutMs) { tool.run(args, ctx) }
                ?: ToolOutput(
                    "超时：${tool.timeoutMs / 1000} 秒没有完成。如果是访问网站，可能该网站在国内无法访问，请换一个国内可访问的来源。",
                    isError = true,
                    summary = "超时",
                )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolOutput("工具出错：${e.message ?: e.javaClass.simpleName}", isError = true, summary = e.message.orEmpty().take(40))
        }
        acc.updateStep(
            stepIndex,
            Step(
                kind, tool.name, title,
                detail = out.summary.ifBlank { if (out.isError) "失败" else "完成" },
                isError = out.isError,
                text = argsPreview(call.args) + out.content.take(600) + if (out.content.length > 600) "…" else "",
                ms = SystemClock.elapsedRealtime() - started,
                result = argsPreview(call.args) + out.content.take(TOOL_RESULT_KEEP),
                page = out.page,
            ),
        )
        if (out.sources.isNotEmpty() && kind == "search") acc.addSources(out.sources)
        return ToolResult(call.id, call.name, out.content, out.isError)
    }

    /** 展开工具步骤时显示的参数（太长截断；没有参数就不显示） */
    private fun argsPreview(args: String): String {
        val a = args.trim()
        if (a.isEmpty() || a == "{}") return ""
        return "参数：" + a.take(300) + (if (a.length > 300) "…" else "") + "\n\n"
    }

    private suspend fun askUser(sid: Long, id: Long, question: String, options: List<String>): String {
        val d = CompletableDeferred<String>()
        val request = AskRequest(sid, id, question, options, d)
        val published = tasks.publish(id) {
            _ask.value = request
            _live.value = _live.value?.copy(phase = "等你回答…")
        }
        if (!published) throw CancellationException()
        return try {
            d.await()
        } finally {
            tasks.publish(id) { if (_ask.value === request) _ask.value = null }
        }
    }

    // ---------------------------------------------------------------- 翻译和用量

    fun translationKey(messageId: Long, start: Int) = "$messageId:$start"

    fun translate(messageId: Long, start: Int, text: String) {
        val key = translationKey(messageId, start)
        if (key in _translating.value) return
        val (p, model) = settings.current.auxTarget() ?: return notify("还没有可用的模型")
        _translating.update { it + (key to "") }
        scope.launch(Dispatchers.Default) {
            try {
                val out = StringBuilder()
                for (part in translationParts(text)) {
                    if (out.isNotEmpty()) out.append("\n\n")
                    out.append(aux(p, model, Prompts.TRANSLATE, part, 4096, allowTruncated = true))
                    _translating.update { it + (key to out.toString()) }
                }
                db.translations().put(TranslationEntity(messageId, start, out.toString()))
                // 等界面从库里读到译文再撤掉进度，不然会闪一下
                delay(300)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "翻译失败", e)
                if (db.messages().exists(messageId)) notify("翻译失败：${e.message}")
            } finally {
                _translating.update { it - key }
            }
        }
    }

    private fun translateAll(m: MessageEntity) {
        val steps = StoredTools.decode(m.steps, "").steps
        Process.items(steps, m.reasoning, m.reasoningMs, streaming = false, thinkingNow = false, showReasoning = true)
            .filter { it.kind == "think" && mostlyForeign(it.text) }
            .forEach { translate(m.id, it.start, it.text) }
    }

    private fun recordUsage(model: String, input: Int = 0, cached: Int = 0, output: Int = 0, answers: Int = 0, requests: Int = 1) {
        val row = UsageEntity(LocalDate.now().toString(), model, answers, requests, input.toLong(), cached.toLong(), output.toLong())
        scope.launch(Dispatchers.IO) {
            runCatching { db.usage().add(row) }.onFailure { Log.w(TAG, "用量没有记上", it) }
        }
    }

    // ---------------------------------------------------------------- 辅助任务

    // 主线程管理，每个会话只保留最新回答的辅助任务。SQL 写入还会再次核实回答身份。
    private val postJobs = mutableMapOf<Long, Job>()

    private fun launchPostTasks(sid: Long, answer: MessageEntity, s: AppSettings, memoryRevision: Long) {
        postJobs.remove(sid)?.cancel()
        val (p, model) = s.auxTarget() ?: return
        val task = scope.launch(Dispatchers.Default) {
            try {
                runPostTasks(sid, answer, s, p, model, memoryRevision)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "辅助任务失败", e)
            }
        }
        postJobs[sid] = task
        task.invokeOnCompletion {
            scope.launch { if (postJobs[sid] === task) postJobs.remove(sid) }
        }
    }

    private suspend fun runPostTasks(sid: Long, answer: MessageEntity, s: AppSettings, p: ProviderConfig, model: String, memoryRevision: Long) {
        if (!db.messages().exists(answer.id)) return
        val user = db.messages().previousUser(sid, answer.id) ?: return
        val lastUser = user.content
        val exchange = "用户：${lastUser.take(6000)}\n\n助手：${answer.content.take(12_000)}"
        val session = db.sessions().get(sid)
        if (s.agent.autoTitle && session != null && !session.titleLocked && db.messages().answerCount(sid) == 1) {
            runCatching {
                val title = aux(p, model, Prompts.TITLE, exchange, 40, allowTruncated = true)
                    .lineSequence().firstOrNull().orEmpty().trim().trim('"', '“', '”', '《', '》', '。').take(20)
                if (title.isNotBlank()) db.sessions().autoTitle(sid, answer.id, title)
            }.onFailure {
                if (it is CancellationException) throw it
                Log.w(TAG, "标题生成失败", it)
            }
        }
        if (s.agent.followUps) {
            runCatching {
                val lines = aux(p, model, Prompts.FOLLOW_UPS, exchange, 120).lines()
                    .map { it.trim().trimStart('-', '•', '*', ' ').replace(Regex("^\\d+[.、)]\\s*"), "") }
                    .filter { it.length in 2..30 }
                    .take(3)
                if (lines.isNotEmpty()) {
                    db.sessions().latestSuggestions(sid, answer.id, Http.json.encodeToString(ListSerializer(String.serializer()), lines))
                }
            }.onFailure {
                if (it is CancellationException) throw it
                Log.w(TAG, "追问建议失败", it)
            }
        }
        fun canExtract() = memoryRevision == MemoryExtraction.current() &&
            settings.current.agent.let { it.memory && it.autoMemory }
        if (s.agent.memory && s.agent.autoMemory && canExtract()) {
            runCatching {
                val existing = db.memories().all().joinToString("\n") { "- ${it.text}" }.ifBlank { "（暂无）" }
                val out = aux(p, model, Prompts.MEMORY_EXTRACT, "已有记忆：\n$existing\n\n本轮对话：\n$exchange", 200)
                db.withTransaction {
                    if (!db.messages().exists(answer.id) || !db.messages().exists(user.id)) return@withTransaction
                    if (!canExtract()) return@withTransaction
                    val known = db.memories().all().map { it.text }
                    out.lines().map { it.trim().trimStart('-', '•', '*', ' ') }
                        .filter { it.isNotBlank() && it != "无" && it.length <= 60 }
                        .filter { t -> known.none { k -> k.contains(t) || t.contains(k) } }
                        .take(3)
                        .forEach { db.memories().insert(com.wristai.data.db.MemoryEntity(text = it)) }
                    db.memories().trim(MemoryExtraction.LIMIT)
                    if (!canExtract()) throw CancellationException()
                }
            }.onFailure {
                if (it is CancellationException) throw it
                Log.w(TAG, "记忆提取失败", it)
            }
        }
    }

    /** 辅助调用：关闭思考、不带工具、不联网 */
    private suspend fun aux(
        p: ProviderConfig, model: String, instruction: String, content: String, maxTokens: Int, allowTruncated: Boolean = false,
        images: List<ImagePart> = emptyList(),
    ): String {
        val record = { u: LlmEvent.Usage -> recordUsage(model, u.input, u.cached, u.output) }
        fun request(effort: Effort, tokens: Int) = LlmRequest(
            provider = p, model = model, system = instruction, history = listOf(HistMsg("user", content, images = images)),
            effort = effort, maxTokens = tokens,
        )
        val effort = Caps.auxEffort(p.vendor)
        return try {
            LlmClient.complete(request(effort, maxTokens + Caps.auxHeadroom(p.vendor)), allowTruncated, record)
        } catch (e: LlmException) {
            // 有的模型不认思考参数（或不允许关闭思考）：去掉参数再试一次
            if (e.httpCode != 400 || effort == Effort.DEFAULT) throw e
            LlmClient.complete(request(Effort.DEFAULT, maxTokens + Caps.AUX_THINKING), allowTruncated, record)
        }
    }

    /** 估算 token：中文约 1 字 1 token，英文约 4 字符 1 token，这里统一按 0.75 粗算 */
    private fun estimateTokens(text: String) = (text.length * 0.75).toInt()

    private suspend fun compress(sid: Long, s: AppSettings, generation: Long, force: Boolean): Boolean {
        val session = db.sessions().get(sid) ?: return false
        val upTo = session.summarizedUpTo
        // 只取长度，不解码整段历史的工具数据。按实际会发送的内容计：原样回传的按原始消息，
        // 其余每条回答最多带 TOOL_LOG_PER_ANSWER 字工具记录（库里存着几十万字的网页全文，按全文算会过早压缩）
        val scope = s.provider?.let { replayScope(it, s.model) }.orEmpty()
        val tokens = db.messages().weights(sid, upTo, TOOL_LOG_PER_ANSWER, scope).associate {
            it.id to if (it.replayBytes > 0) it.replayBytes / REPLAY_BYTES_PER_TOKEN else (it.chars * 0.75).toInt()
        }
        if (!force && estimateTokens(session.summary) + tokens.values.sumOf { it.toLong() } < s.agent.compressAt) return false
        val all = db.messages().recent(sid, upTo, -1, false).asReversed()
        val msgs = all.filter { it.content.isNotBlank() }
        val end = compressionEnd(msgs, s.agent.keepRecent, room = s.agent.compressAt / 2) { tokens[it.id] ?: 0 }
        if (end == 0) return false
        val old = msgs.take(end)
        val (p, model) = s.auxTarget() ?: return false
        tasks.publish(generation) { _live.value = _live.value?.copy(phase = "压缩上下文…") }
        // 给较新的工具结果优先分配摘要输入预算，避免整页原文挤掉对话。
        var remaining = (s.agent.compressAt / 4).coerceIn(4000, 32000)
        val excerpts = mutableMapOf<Long, String>()
        for (batch in old.asReversed().filter { it.role == "assistant" }.chunked(6)) {
            if (remaining < 400) break
            val rows = db.messages().tools(batch.map { it.id }).associateBy { it.id }
            for (m in batch) {
                if (remaining < 400) break
                val row = rows[m.id] ?: continue
                val tools = StoredTools.decode(row.steps, row.sources)
                val log = ToolLog.build(tools.steps, tools.sources, minOf(remaining, 2400))
                remaining -= log.length
                excerpts[m.id] = log
            }
        }
        val text = buildString {
            if (session.summary.isNotBlank()) append("【之前的摘要】\n").append(session.summary).append("\n\n")
            old.forEach {
                append(if (it.role == "user") "用户：" else "助手：")
                if (it.role == "assistant") append(excerpts[it.id].orEmpty())
                Attachments.decode(it.attachments).forEach { a ->
                    val text = if (a.image) a.note else File(Attachments.dir(app), a.file).takeIf { f -> f.isFile }?.readText().orEmpty()
                    append("[附了").append(if (a.image) "图片 " else "文件 ").append(a.name).append("] ").append(text.take(4000)).append('\n')
                }
                append(it.content.take(20_000)).append("\n\n")
            }
        }
        val summary = aux(p, model, Prompts.COMPRESS, text, 2000)
        if (summary.isBlank()) return false
        currentCoroutineContext().ensureActive()
        return db.withTransaction {
            // 等待模型期间可能删除了消息，不能把失效的摘要写回去。
            val now = db.sessions().get(sid) ?: return@withTransaction false
            if (now.summarizedUpTo != session.summarizedUpTo || now.summary != session.summary ||
                db.messages().historyIds(sid, upTo) != all.map { it.id }
            ) return@withTransaction false
            db.sessions().setSummary(sid, summary, old.last().id)
            db.replays().deleteUpTo(sid, old.last().id)
            true
        }
    }

    // ---------------------------------------------------------------- 流式累积

    /** 累积一次回答的全部内容，按节流频率推送到 live，并定期落库防止进程被杀丢失 */
    private inner class Accumulator(
        private val sid: Long, private val msgId: Long, private val generation: Long, private val model: String,
    ) {
        val content = StringBuilder()
        val reasoning = StringBuilder()
        private val steps = mutableListOf<Step>()
        private val sources = LinkedHashMap<String, Source>()
        private var thinkStart = 0L
        private var thinkMs = 0L
        private var thinking = false
        /** 当前思考段在 steps 里的位置，以及它在 reasoning 里的起点 */
        private var thinkIndex = -1
        private var segStart = 0
        private var inTokens = 0
        private var outTokens = 0
        private var cachedTokens = 0
        private var contextTokens = 0
        private var requests = 0
        private var headTokens = 0
        private var headCached = 0
        var phase = ""
        private var lastPublish = 0L
        private var lastSave = SystemClock.elapsedRealtime()
        /** 开始生成的时刻，用于记录整条回答的总耗时 */
        private val startedAt = SystemClock.elapsedRealtime()

        private var lastContent = ""
        private var lastReasoning = ""

        fun replayOf(turn: List<TurnItem>, last: JsonElement, scope: String): ReplayEntity? {
            val log = ToolLog.build(steps, sources.values.toList(), TOOL_LOG_PER_ANSWER)
            val data = AnthropicAdapter.replayMessages(turn, last, log + contentText())?.toString() ?: return null
            val bytes = data.toByteArray().size
            return if (bytes <= MAX_REPLAY_BYTES) ReplayEntity(msgId, scope, data, bytes) else null
        }

        /** 降级重发时只撤回本次模型流，保留已执行工具、先前轮次和实际 token 用量。 */
        fun checkpoint(): () -> Unit {
            endThinking()
            val c = content.length
            val r = reasoning.length
            val ms = thinkMs
            val previous = steps.toList()
            val refs = LinkedHashMap(sources)
            val indices = HashMap(serverSteps)
            return {
                content.setLength(c)
                reasoning.setLength(r)
                lastContent = ""
                lastReasoning = ""
                thinkMs = ms
                thinking = false
                steps.clear()
                steps.addAll(previous)
                sources.clear()
                sources.putAll(refs)
                serverSteps.clear()
                serverSteps.putAll(indices)
            }
        }

        private fun contentText(): String {
            if (lastContent.length != content.length) lastContent = content.toString()
            return lastContent
        }

        private fun reasoningText(): String {
            if (lastReasoning.length != reasoning.length) lastReasoning = reasoning.toString()
            return lastReasoning
        }

        fun mark(): Int = content.length + reasoning.length + steps.size

        fun onReasoning(t: String) {
            if (!thinking) {
                // 新的一段思考（工具调用前后各算一段），和工具步骤按顺序排在一起
                thinking = true
                thinkStart = SystemClock.elapsedRealtime()
                segStart = reasoning.length
                steps += Step("think", "think", "思考")
                thinkIndex = steps.lastIndex
            }
            reasoning.append(t)
            phase = "思考中…"
            publish()
        }

        fun onText(t: String) {
            endThinking()
            content.append(t)
            phase = "回答中…"
            publish()
        }

        private fun endThinking() {
            if (thinking) {
                thinking = false
                val ms = SystemClock.elapsedRealtime() - thinkStart
                thinkMs += ms
                syncThink(ms)
            }
        }

        private fun syncThink(ms: Long) {
            if (thinkIndex in steps.indices) steps[thinkIndex] = steps[thinkIndex].copy(len = reasoning.length - segStart, ms = ms)
        }

        fun onSearch(query: String) {
            endThinking()
            if (steps.lastOrNull()?.let { it.kind == "search" && it.detail == "进行中…" } != true) {
                steps += Step("search", "native", if (query.isBlank()) "联网搜索" else "搜索：$query", "进行中…")
            }
            phase = "联网搜索中…"
            publish(force = true)
        }

        fun onSearchQuery(query: String) {
            val i = steps.indexOfLast { it.kind == "search" && it.name == "native" }
            if (i >= 0) steps[i] = steps[i].copy(title = "搜索：$query", detail = "完成")
            else steps += Step("search", "native", "搜索：$query", "完成")
            phase = "搜索：${query.take(12)}"
            publish(force = true)
        }

        fun addSources(list: List<Source>) {
            list.forEach { s ->
                if (s.url.isBlank()) return@forEach
                val old = sources[s.url]
                sources[s.url] = if (old == null) s else old.copy(
                    snippet = old.snippet.ifBlank { s.snippet },
                    // 同一网页可能被引用多次，引用片段累积起来
                    cited = when {
                        s.cited.isBlank() || old.cited.contains(s.cited) -> old.cited
                        old.cited.isBlank() -> s.cited
                        else -> (old.cited + " …… " + s.cited).take(CITED_KEEP)
                    },
                )
            }
            val i = steps.indexOfLast { it.kind == "search" && it.name == "native" && it.detail == "进行中…" }
            if (i >= 0) {
                val shown = list.filter { it.url.isNotBlank() }
                steps[i] = steps[i].copy(
                    detail = "${shown.size} 条",
                    text = shown.take(8).joinToString("\n") { "· " + it.title.take(40) },
                )
            }
            publish(force = true)
        }

        /** 服务端联网调用的 id → 在 steps 里的位置 */
        private val serverSteps = HashMap<String, Int>()

        fun onServerStep(id: String, kind: String, title: String) {
            endThinking()
            steps += Step(kind, "server", title, "进行中…")
            serverSteps[id] = steps.lastIndex
            phase = "$title…"
            publish(force = true)
        }

        fun onServerStepDone(id: String, detail: String, isError: Boolean, text: String, result: String) {
            val i = serverSteps[id] ?: return
            steps[i] = steps[i].copy(detail = detail, isError = isError, text = text, result = result.take(TOOL_RESULT_KEEP))
            publish(force = true)
        }

        fun onToolProgress(name: String, chars: Int) {
            endThinking()
            phase = if (name == MakePageTool.name) "正在写网页… $chars 字" else "正在准备工具… $chars 字"
            publish()
        }

        fun addStep(step: Step): Int {
            endThinking()
            steps += step
            publish(force = true)
            return steps.size - 1
        }

        fun updateStep(i: Int, step: Step) {
            if (i in steps.indices) steps[i] = step
            publish(force = true)
        }

        /** 每次请求都按完整上下文计费，所以累计值相加；另记最后一次请求的上下文大小（≈ 当前上下文占用） */
        fun addUsage(u: LlmEvent.Usage) {
            inTokens += u.input
            outTokens += u.output
            cachedTokens += u.cached
            if (u.context > 0) contextTokens = u.context
            if (requests++ == 0) {
                headTokens = u.head
                headCached = u.headCached
            }
        }

        fun publish(force: Boolean = false) {
            val now = SystemClock.elapsedRealtime()
            val interval = if (content.length + reasoning.length > 8000) 240L else 120L
            if (!force && now - lastPublish < interval) return
            lastPublish = now
            if (thinking) syncThink(now - thinkStart)
            val state = LiveState(
                sessionId = sid,
                messageId = msgId,
                content = contentText(),
                reasoning = reasoningText(),
                reasoningMs = thinkMs + if (thinking) now - thinkStart else 0,
                thinking = thinking,
                steps = steps.toList(),
                sources = sources.values.toList(),
                phase = phase,
            )
            if (!tasks.publish(generation) { _live.value = state }) return
            // 定期落库只为进程被杀时不丢内容；每次写库都会让聊天页重新查询整个会话，所以别太频繁
            if (now - lastSave > 10_000) save()
        }

        fun save() {
            lastSave = SystemClock.elapsedRealtime()
            val snapshot = toEntity(MsgStatus.STREAMING, final = false)
            scope.launch(Dispatchers.IO) {
                runCatching {
                    with(snapshot) {
                        db.messages().saveSnapshot(
                            id, content, reasoning, reasoningMs, steps, sources, inputTokens, outputTokens, durationMs,
                            cachedTokens, contextTokens, requests, headTokens, headCached,
                        )
                    }
                }
            }
        }

        /**
         * final=false 是生成途中定期落库的快照：不能结束当前思考段，
         * 否则后面的思考会被切成新的一段，界面上出现连续两个「已思考」、内容却是连着的。
         */
        fun toEntity(status: Int, error: String = "", final: Boolean = true): MessageEntity {
            if (final) endThinking()
            val now = SystemClock.elapsedRealtime()
            val curThink = if (thinking) now - thinkStart else 0L
            if (thinking) syncThink(curThink)
            return MessageEntity(
                id = msgId,
                sessionId = sid,
                role = "assistant",
                // 模型偶尔会模仿历史里附加的工具记录格式，落库前去掉
                content = contentText().replace(TOOL_LOG_ECHO, "").replace(SENT_AT_ECHO, ""),
                reasoning = reasoningText(),
                reasoningMs = thinkMs + curThink,
                steps = StoredTools.encodeSteps(steps),
                sources = StoredTools.encodeSources(sources.values.toList()),
                status = status,
                error = error,
                model = model,
                inputTokens = inTokens,
                cachedTokens = cachedTokens,
                contextTokens = contextTokens,
                requests = requests,
                headTokens = headTokens,
                headCached = headCached,
                outputTokens = outTokens,
                durationMs = now - startedAt,
            )
        }
    }

    companion object {
        const val TAG = "WristAI"

        /** 原始消息保留多久：DeepSeek 的缓存闲置几小时到几天就清了 */
        private const val REPLAY_KEEP_MS = 7 * 24 * 3600_000L

        /** 一次请求最多带几张历史图片 */
        private const val MAX_IMAGES = 16

        /** 工具结果在库里保留的长度（给后续对话回传用；读网页本身最多 3 万字，基本是全文） */
        const val TOOL_RESULT_KEEP = 40_000
        /** 同一网页被引用的原文片段最多保留多少字 */
        const val CITED_KEEP = 3000
        /** 历史工具记录的总预算下限（字），以及预算剩多少以下就只列调用不带结果 */
        const val TOOL_LOG_MIN_BUDGET = 16_000
        /** 每条回答回传的工具记录上限（字）：固定值，保证同一条回答每轮发出去的内容一样，缓存才能命中 */
        const val TOOL_LOG_PER_ANSWER = 12_000
        /** 模型偶尔模仿用户消息末尾附加的发送时间 */
        private val SENT_AT_ECHO = Regex("\\s*（发送于 [^）\\n]{1,40}）\\s*$")
        private val TOOL_LOG_ECHO = Regex("^\\s*<tool_log>[\\s\\S]*?</tool_log>\\s*")
    }
}
