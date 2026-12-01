package com.wristai.agent

import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.Immutable
import com.wristai.WristApp
import com.wristai.data.db.MessageEntity
import com.wristai.data.db.MsgStatus
import com.wristai.data.db.SessionEntity
import com.wristai.data.settings.AppSettings
import com.wristai.data.settings.Effort
import com.wristai.data.settings.ProviderConfig
import com.wristai.data.settings.SearchMode
import com.wristai.data.settings.Vendor
import com.wristai.llm.Caps
import com.wristai.llm.HistMsg
import com.wristai.llm.Http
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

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
class AskRequest(val question: String, val options: List<String>, val answer: CompletableDeferred<String>)

class ChatEngine(private val app: WristApp) {
    private val db = app.db
    private val settings get() = app.settings
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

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

    @Volatile
    private var job: Job? = null

    /** 每次开始生成 +1；收尾时只清理属于自己这一轮的界面状态 */
    @Volatile
    private var gen = 0L

    init {
        scope.launch {
            db.messages().markInterrupted()
            // 每次打开默认是新对话；历史会话在右滑的会话列表里
        }
    }

    fun notify(msg: String) {
        _notice.tryEmit(msg)
    }

    // ---------------------------------------------------------------- 会话

    fun openSession(id: Long) {
        _sessionId.value = id
        settings.update { it.copy(lastSessionId = id) }
    }

    fun newSession() {
        if (_busy.value) stop()
        _sessionId.value = 0
        settings.update { it.copy(lastSessionId = 0) }
    }

    fun rename(id: Long, title: String) = scope.launch {
        db.sessions().rename(id, title.trim().ifBlank { "新对话" }.take(40), locked = true)
    }

    fun setStarred(id: Long, starred: Boolean) = scope.launch { db.sessions().setStarred(id, starred) }

    fun deleteSession(id: Long) = scope.launch {
        if (_live.value?.sessionId == id) stop()
        db.sessions().delete(id)
        if (_sessionId.value == id) newSession()
    }

    fun deleteUnstarred() = scope.launch {
        stop()
        db.sessions().deleteUnstarred()
        if (_sessionId.value != 0L && db.sessions().get(_sessionId.value) == null) newSession()
    }

    // ---------------------------------------------------------------- 对话

    fun send(text: String) {
        val t = text.trim()
        if (t.isEmpty() || _busy.value) return
        start {
            var sid = _sessionId.value
            if (sid == 0L || db.sessions().get(sid) == null) {
                sid = db.sessions().insert(SessionEntity(title = t.take(16)))
                openSession(sid)
            }
            db.messages().insert(MessageEntity(sessionId = sid, role = "user", content = t))
            db.sessions().setSuggestions(sid, "")
            db.sessions().touch(sid)
            sid
        }
    }

    /** 重新生成某条回答（删掉它和之后的消息） */
    fun regenerate(assistantMsgId: Long) {
        if (_busy.value) return
        start {
            val m = db.messages().get(assistantMsgId) ?: return@start null
            db.messages().deleteFrom(m.sessionId, m.id)
            m.sessionId
        }
    }

    /** 原样重发一条用户消息：删掉它之后的所有消息，重新生成回答 */
    fun retryFrom(userMsgId: Long) {
        if (_busy.value) {
            notify("正在回答，先点停止再重试")
            return
        }
        start {
            val m = db.messages().get(userMsgId) ?: return@start null
            db.messages().deleteFrom(m.sessionId, m.id + 1)
            db.sessions().setSuggestions(m.sessionId, "")
            m.sessionId
        }
    }

    /** 修改一条用户消息并从那里重新开始 */
    fun editAndResend(userMsgId: Long, newText: String) {
        if (_busy.value || newText.isBlank()) return
        start {
            val m = db.messages().get(userMsgId) ?: return@start null
            db.messages().deleteFrom(m.sessionId, m.id)
            db.messages().insert(MessageEntity(sessionId = m.sessionId, role = "user", content = newText.trim()))
            m.sessionId
        }
    }

    fun deleteMessage(id: Long) = scope.launch { db.messages().delete(id) }

    /** 从某条消息处复制出一个新会话 */
    fun branchFrom(msgId: Long) = scope.launch {
        val m = db.messages().get(msgId) ?: return@launch
        val src = db.sessions().get(m.sessionId) ?: return@launch
        val newId = db.sessions().insert(SessionEntity(title = "${src.title}（分支）".take(40)))
        db.messages().insertAll(
            db.messages().list(m.sessionId).filter { it.id <= msgId && it.status != MsgStatus.STREAMING }
                .map { it.copy(id = 0, sessionId = newId) },
        )
        openSession(newId)
        notify("已创建分支会话")
    }

    fun stop() {
        _ask.value?.answer?.cancel()
        _ask.value = null
        val j = job ?: return
        if (!j.isActive) return
        j.cancel()
        _live.value = _live.value?.copy(phase = "正在停止…")
        // 兜底：网络调用都已可取消，正常会立刻结束；万一 3 秒后还没退出，先把界面放出来，旧任务稍后自己收尾
        scope.launch {
            delay(3000)
            if (j.isActive && job === j) {
                Log.w(TAG, "停止超时，强制释放界面")
                gen++
                job = null
                _live.value = null
                _busy.value = false
            }
        }
    }

    fun answerAsk(text: String) {
        val a = _ask.value ?: return
        _ask.value = null
        a.answer.complete(text)
    }

    /** 手动压缩当前会话上下文 */
    fun compressNow() {
        val sid = _sessionId.value
        if (sid == 0L || _busy.value) return
        scope.launch(Dispatchers.Default) {
            _busy.value = true
            try {
                val ok = compress(sid, force = true)
                notify(if (ok) "上下文已压缩" else "消息太少，无需压缩")
            } catch (e: Exception) {
                notify("压缩失败：${e.message}")
            } finally {
                _busy.value = false
            }
        }
    }

    /**
     * prepare 返回要生成回答的会话 id（null 表示放弃）。
     * 生成放在后台线程：长会话的历史整理、请求 JSON 拼装、逐字处理流式事件都不占 UI 线程，否则越聊越卡。
     */
    private fun start(prepare: suspend () -> Long?) {
        _busy.value = true
        val myGen = ++gen
        job = scope.launch(Dispatchers.Default) {
            val sid = try {
                prepare()
            } catch (e: Exception) {
                null
            }
            if (sid == null) {
                if (gen == myGen) _busy.value = false
                return@launch
            }
            generate(sid, myGen)
        }
    }

    // ---------------------------------------------------------------- 生成

    private suspend fun generate(sid: Long, myGen: Long) {
        val s = settings.current
        val provider = s.provider
        val asstId = db.messages().insert(
            MessageEntity(sessionId = sid, role = "assistant", content = "", status = MsgStatus.STREAMING, model = s.model),
        )
        val acc = Accumulator(sid, asstId)
        _live.value = LiveState(sid, asstId, phase = "连接中…")
        if (s.ui.backgroundWork) WorkService.start(app)
        var finalMsg: MessageEntity? = null
        try {
            if (provider == null) throw LlmException("请先在 设置 → 模型服务 里添加并选择一个服务商")
            if (s.agent.compress) {
                runCatching { compress(sid, force = false) }.onFailure { Log.w(TAG, "压缩失败", it) }
            }
            val session = db.sessions().get(sid) ?: throw LlmException("会话已被删除")
            val history = buildHistory(sid, asstId, session, s)

            val nativeOk = Caps.nativeSearch(provider)
            val mode = s.search.mode
            val useNative = nativeOk && (mode == SearchMode.AUTO || mode == SearchMode.NATIVE)
            val useClient = SearchClient.configured(s) &&
                (mode == SearchMode.CLIENT || (mode == SearchMode.AUTO && !nativeOk))
            var tools = ToolRegistry.enabled(s, useClient)
            val searchName = when {
                useNative -> Caps.nativeSearchName(provider) +
                    if (provider.vendor == Vendor.DEEPSEEK && provider.protocol == com.wristai.data.settings.Protocol.ANTHROPIC) {
                        "，能自己打开网页、读取用户消息里的链接"
                    } else {
                        ""
                    }
                useClient -> SearchClient.active(s)?.label ?: s.search.engine.label
                else -> null
            }
            val hasToolLog = history.any { it.role == "assistant" && it.text.startsWith(ToolLog.OPEN) }
            val system = Prompts.system(s, session.summary, db.memories().all(), tools, searchName, hasToolLog)
            val ctx = ToolContext(app, s, db.memories()) { q, opts -> askUser(q, opts) }

            val turn = mutableListOf<TurnItem>()
            var round = 0
            while (true) {
                val req = LlmRequest(
                    provider = provider,
                    model = s.model,
                    system = system,
                    history = history,
                    turn = turn.toList(),
                    tools = tools.map { it.spec() },
                    effort = s.effort,
                    nativeSearch = useNative,
                    maxTokens = s.agent.maxOutputTokens,
                )
                val result = streamWithRetry(req, acc)
                if (result.calls.isEmpty() && result.stop != "pause_turn") break
                turn += TurnItem.Assistant(result.raw)
                if (result.calls.isEmpty()) continue // pause_turn：服务端搜索未完，原样续上

                val outputs = result.calls.map { call -> runTool(call, tools, ctx, acc) }
                turn += TurnItem.ToolResults(outputs)
                round++
                // 达到轮数上限：最后一轮不再提供工具，逼模型给出答案
                if (round >= s.agent.maxToolRounds) tools = emptyList()
                acc.phase = "思考中…"
                acc.publish(force = true)
            }
            if (acc.content.isBlank()) throw LlmException("模型没有返回内容")
            finalMsg = acc.toEntity(MsgStatus.DONE)
        } catch (e: CancellationException) {
            finalMsg = acc.toEntity(MsgStatus.STOPPED)
        } catch (e: Exception) {
            Log.e(TAG, "生成失败", e)
            finalMsg = acc.toEntity(MsgStatus.ERROR, error = e.message ?: e.javaClass.simpleName)
        } finally {
            withContext(NonCancellable) {
                finalMsg?.let { db.messages().update(it) }
                db.sessions().touch(sid)
                // 被强制释放过的旧任务不要清掉新一轮生成的状态
                if (gen == myGen) {
                    _live.value = null
                    _ask.value = null
                    _busy.value = false
                }
                WorkService.stop(app)
            }
        }
        val done = finalMsg ?: return
        if (done.status == MsgStatus.DONE) {
            _finished.tryEmit(done)
            launchPostTasks(sid, done)
        }
    }

    private suspend fun buildHistory(sid: Long, asstId: Long, session: SessionEntity, s: AppSettings): List<HistMsg> {
        val msgs = db.messages().list(sid)
            .filter { it.id != asstId && it.id > session.summarizedUpTo }
            .filter { it.content.isNotBlank() && (it.status == MsgStatus.DONE || it.status == MsgStatus.STOPPED) }
            .takeLast(s.agent.historyLimit.coerceAtLeast(2))
            .dropWhile { it.role != "user" }
        // 工具记录从最新的回答往前带，总量不超过预算（压缩阈值的一半）；超出预算的更早回答只列出调用了什么
        var budget = (s.agent.compressAt / 2).coerceAtLeast(TOOL_LOG_MIN_BUDGET)
        val logs = HashMap<Long, String>()
        msgs.asReversed().forEach { m ->
            if (m.role != "assistant") return@forEach
            val full = toolLog(m, budget)
            val log = if (budget >= TOOL_LOG_MIN_ITEM || full.isEmpty()) full else toolLog(m, 0)
            budget -= log.length
            logs[m.id] = log
        }
        return msgs.map { m -> HistMsg(m.role, logs[m.id].orEmpty() + m.content, m.reasoning) }
    }

    /** 某条回答的工具记录；limit <= 0 只列调用了什么 */
    private fun toolLog(m: MessageEntity, limit: Int): String {
        if (m.steps.isBlank() && m.sources.isBlank()) return ""
        val steps = if (m.steps.isBlank()) emptyList() else
            runCatching { Http.json.decodeFromString(ListSerializer(Step.serializer()), m.steps) }.getOrDefault(emptyList())
        val sources = if (m.sources.isBlank()) emptyList() else
            runCatching { Http.json.decodeFromString(ListSerializer(Source.serializer()), m.sources) }.getOrDefault(emptyList())
        return ToolLog.build(steps, sources, limit)
    }

    private class RoundResult(val calls: List<LlmEvent.ToolCall>, val raw: kotlinx.serialization.json.JsonElement, val stop: String)

    /** 一次模型请求；在还没收到任何内容前遇到可重试错误时自动重试两次 */
    private suspend fun streamWithRetry(req: LlmRequest, acc: Accumulator): RoundResult {
        var attempt = 0
        while (true) {
            val before = acc.mark()
            try {
                return streamOnce(req, acc)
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

    private suspend fun streamOnce(req: LlmRequest, acc: Accumulator): RoundResult {
        val calls = mutableListOf<LlmEvent.ToolCall>()
        var raw: kotlinx.serialization.json.JsonElement = kotlinx.serialization.json.JsonNull
        var stop = "stop"
        // 用量按「这次请求」取最大值：有的服务每个分片都带累计用量，直接相加会重复计算
        var usageIn = 0
        var usageOut = 0
        acc.phase = if (req.effort == Effort.OFF) "生成中…" else "思考中…"
        acc.publish(force = true)
        LlmClient.stream(req).collect { ev ->
            when (ev) {
                is LlmEvent.Reasoning -> acc.onReasoning(ev.text)
                is LlmEvent.Text -> acc.onText(ev.text)
                is LlmEvent.SearchStarted -> acc.onSearch(ev.query)
                is LlmEvent.SearchQuery -> acc.onSearchQuery(ev.query)
                is LlmEvent.Sources -> acc.addSources(ev.sources)
                is LlmEvent.ServerStep -> acc.onServerStep(ev.id, ev.kind, ev.title)
                is LlmEvent.ServerStepDone -> acc.onServerStepDone(ev.id, ev.detail, ev.isError, ev.text, ev.result)
                is LlmEvent.ToolCall -> calls += ev
                is LlmEvent.Usage -> {
                    usageIn = maxOf(usageIn, ev.input)
                    usageOut = maxOf(usageOut, ev.output)
                }
                is LlmEvent.Completed -> {
                    raw = ev.raw
                    stop = ev.stopReason
                }
            }
        }
        acc.addUsage(usageIn, usageOut)
        acc.publish(force = true)
        return RoundResult(calls, raw, stop)
    }

    private suspend fun runTool(
        call: LlmEvent.ToolCall,
        tools: List<AgentTool>,
        ctx: ToolContext,
        acc: Accumulator,
    ): ToolResult {
        // Kimi 内置联网：把参数原样回传即可，由服务端执行搜索
        if (call.name.startsWith("$")) return ToolResult(call.id, call.name, call.args)
        val tool = tools.firstOrNull { it.name == call.name }
            ?: ToolRegistry.enabled(ctx.settings, true).firstOrNull { it.name == call.name }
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

    private suspend fun askUser(question: String, options: List<String>): String {
        val d = CompletableDeferred<String>()
        _ask.value = AskRequest(question, options, d)
        _live.value = _live.value?.copy(phase = "等你回答…")
        return try {
            d.await()
        } finally {
            if (_ask.value?.answer === d) _ask.value = null
        }
    }

    // ---------------------------------------------------------------- 辅助任务

    private var postJob: Job? = null

    private fun launchPostTasks(sid: Long, answer: MessageEntity) {
        val s = settings.current
        val (p, model) = s.auxTarget() ?: return
        postJob = scope.launch(Dispatchers.Default) {
            val msgs = db.messages().list(sid).filter { it.status == MsgStatus.DONE && it.content.isNotBlank() }
            val lastUser = msgs.lastOrNull { it.role == "user" && it.id < answer.id }?.content.orEmpty()
            val exchange = "用户：${lastUser.take(6000)}\n\n助手：${answer.content.take(12_000)}"

            val session = db.sessions().get(sid)
            if (s.agent.autoTitle && session != null && !session.titleLocked && msgs.count { it.role == "assistant" } == 1) {
                runCatching {
                    val title = aux(p, model, Prompts.TITLE, exchange, 40)
                        .lineSequence().firstOrNull().orEmpty().trim().trim('"', '“', '”', '《', '》', '。').take(20)
                    if (title.isNotBlank()) db.sessions().rename(sid, title, locked = false)
                }.onFailure { Log.w(TAG, "标题生成失败", it) }
            }
            if (s.agent.followUps) {
                runCatching {
                    val lines = aux(p, model, Prompts.FOLLOW_UPS, exchange, 120).lines()
                        .map { it.trim().trimStart('-', '•', '*', ' ').replace(Regex("^\\d+[.、)]\\s*"), "") }
                        .filter { it.length in 2..30 }
                        .take(3)
                    if (lines.isNotEmpty() && db.sessions().get(sid) != null) {
                        db.sessions().setSuggestions(sid, Http.json.encodeToString(ListSerializer(String.serializer()), lines))
                    }
                }.onFailure { Log.w(TAG, "追问建议失败", it) }
            }
            if (s.agent.memory && s.agent.autoMemory) {
                runCatching {
                    val existing = db.memories().all().joinToString("\n") { "- ${it.text}" }.ifBlank { "（暂无）" }
                    val out = aux(p, model, Prompts.MEMORY_EXTRACT, "已有记忆：\n$existing\n\n本轮对话：\n$exchange", 200)
                    val known = db.memories().all().map { it.text }
                    out.lines().map { it.trim().trimStart('-', '•', '*', ' ') }
                        .filter { it.isNotBlank() && it != "无" && it.length <= 60 }
                        .filter { t -> known.none { k -> k.contains(t) || t.contains(k) } }
                        .take(3)
                        .forEach { db.memories().insert(com.wristai.data.db.MemoryEntity(text = it)) }
                    db.memories().trim(MAX_MEMORIES)
                }.onFailure { Log.w(TAG, "记忆提取失败", it) }
            }
        }
    }

    /** 辅助调用：关闭思考、不带工具、不联网 */
    private suspend fun aux(p: ProviderConfig, model: String, instruction: String, content: String, maxTokens: Int): String {
        val fastOff = p.vendor in setOf(Vendor.DEEPSEEK, Vendor.QWEN, Vendor.GLM, Vendor.SILICONFLOW, Vendor.DOUBAO, Vendor.KIMI)
        return LlmClient.complete(
            LlmRequest(
                provider = p,
                model = model,
                system = instruction,
                history = listOf(HistMsg("user", content)),
                effort = if (fastOff) Effort.OFF else Effort.DEFAULT,
                maxTokens = maxTokens,
            ),
        )
    }

    /** 估算 token：中文约 1 字 1 token，英文约 4 字符 1 token，这里统一按 0.75 粗算 */
    private fun estimateTokens(text: String) = (text.length * 0.75).toInt()

    private suspend fun compress(sid: Long, force: Boolean): Boolean {
        val s = settings.current
        val session = db.sessions().get(sid) ?: return false
        val msgs = db.messages().list(sid).filter {
            it.id > session.summarizedUpTo && it.content.isNotBlank() && it.status != MsgStatus.STREAMING
        }
        // 工具记录也会随历史发出去，一起算进去
        val total = estimateTokens(session.summary) +
            msgs.sumOf { estimateTokens(it.content) + if (it.role == "assistant") estimateTokens(toolLog(it, Int.MAX_VALUE)) else 0 }
        if (!force && total < s.agent.compressAt) return false
        val keep = s.agent.keepRecent.coerceAtLeast(2)
        if (msgs.size <= keep) return false
        val old = msgs.dropLast(keep)
        val (p, model) = s.auxTarget() ?: return false
        _live.value = _live.value?.copy(phase = "压缩上下文…")
        val text = buildString {
            if (session.summary.isNotBlank()) append("【之前的摘要】\n").append(session.summary).append("\n\n")
            old.forEach {
                append(if (it.role == "user") "用户：" else "助手：")
                if (it.role == "assistant") append(toolLog(it, 0))
                append(it.content.take(20_000)).append("\n\n")
            }
        }
        val summary = aux(p, model, Prompts.COMPRESS, text, 2000)
        if (summary.isBlank()) return false
        db.sessions().setSummary(sid, summary, old.last().id)
        return true
    }

    // ---------------------------------------------------------------- 流式累积

    /** 累积一次回答的全部内容，按节流频率推送到 live，并定期落库防止进程被杀丢失 */
    private inner class Accumulator(private val sid: Long, private val msgId: Long) {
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
        var phase = ""
        private var lastPublish = 0L
        private var lastSave = SystemClock.elapsedRealtime()
        /** 开始生成的时刻，用于记录整条回答的总耗时 */
        private val startedAt = SystemClock.elapsedRealtime()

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

        fun addUsage(i: Int, o: Int) {
            inTokens += i
            outTokens += o
        }

        fun publish(force: Boolean = false) {
            val now = SystemClock.elapsedRealtime()
            if (!force && now - lastPublish < 120) return
            lastPublish = now
            if (thinking) syncThink(now - thinkStart)
            _live.value = LiveState(
                sessionId = sid,
                messageId = msgId,
                content = content.toString(),
                reasoning = reasoning.toString(),
                reasoningMs = thinkMs + if (thinking) now - thinkStart else 0,
                thinking = thinking,
                steps = steps.toList(),
                sources = sources.values.toList(),
                phase = phase,
            )
            // 定期落库只为进程被杀时不丢内容；每次写库都会让聊天页重新查询整个会话，所以别太频繁
            if (now - lastSave > 10_000) {
                lastSave = now
                val snapshot = toEntity(MsgStatus.STREAMING, final = false)
                scope.launch(Dispatchers.IO) { runCatching { db.messages().update(snapshot) } }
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
                content = content.toString().replace(TOOL_LOG_ECHO, ""),
                reasoning = reasoning.toString(),
                reasoningMs = thinkMs + curThink,
                steps = if (steps.isEmpty()) "" else Http.json.encodeToString(ListSerializer(Step.serializer()), steps),
                sources = if (sources.isEmpty()) "" else Http.json.encodeToString(ListSerializer(Source.serializer()), sources.values.toList()),
                status = status,
                error = error,
                model = settings.current.model,
                inputTokens = inTokens,
                outputTokens = outTokens,
                durationMs = now - startedAt,
            )
        }
    }

    companion object {
        const val TAG = "WristAI"

        /** 自动提取的记忆只保留最新这么多条，避免系统提示词越积越长 */
        const val MAX_MEMORIES = 150

        /** 工具结果在库里保留的长度（给后续对话回传用；读网页本身最多 3 万字，基本是全文） */
        const val TOOL_RESULT_KEEP = 40_000
        /** 同一网页被引用的原文片段最多保留多少字 */
        const val CITED_KEEP = 3000
        /** 历史工具记录的总预算下限（字），以及预算剩多少以下就只列调用不带结果 */
        const val TOOL_LOG_MIN_BUDGET = 16_000
        const val TOOL_LOG_MIN_ITEM = 1500
        private val TOOL_LOG_ECHO = Regex("^\\s*<tool_log>[\\s\\S]*?</tool_log>\\s*")
    }
}
