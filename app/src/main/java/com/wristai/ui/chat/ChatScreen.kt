package com.wristai.ui.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import android.os.SystemClock
import com.wristai.ui.markdown.warmMarkdown
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material.Icon
import androidx.wear.compose.material.Text
import com.wristai.WristApp
import com.wristai.agent.searchAccess
import com.wristai.data.db.MessageEntity
import com.wristai.llm.Caps
import com.wristai.llm.Http
import com.wristai.search.SearchClient
import com.wristai.ui.Actions
import com.wristai.ui.LocalFilePicker
import com.wristai.ui.LocalPermissions
import com.wristai.ui.settings.openMadePage
import com.wristai.ui.common.LocalOverlays
import com.wristai.ui.common.LocalSettings
import com.wristai.ui.common.MenuItem
import com.wristai.ui.common.Pill
import com.wristai.ui.common.RoundButton
import com.wristai.ui.common.WIcons
import com.wristai.ui.common.confirm
import com.wristai.ui.common.crownScroll
import com.wristai.ui.common.horizontalScrollContained
import com.wristai.ui.common.menu
import com.wristai.ui.input.TextRequest
import com.wristai.ui.input.input
import com.wristai.ui.theme.LocalAccentBrush
import com.wristai.ui.theme.LocalPalette
import com.wristai.ui.theme.WColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

internal fun restartWarningCount(messages: List<MessageEntity>, message: MessageEntity): Int {
    val index = messages.indexOfFirst { it.id == message.id }
    if (index < 0) return 0
    val count = messages.lastIndex - index
    // 最后一问及其回答算同一轮。
    return if (count == 1 && message.role == "user" && messages.last().role == "assistant") 0 else count
}

@Composable
fun ChatScreen(active: () -> Boolean) {
    val app = WristApp.instance
    val engine = app.engine
    val s = LocalSettings.current
    val overlays = LocalOverlays.current
    val perms = LocalPermissions.current
    val ctx = LocalContext.current
    val p = LocalPalette.current

    val sid by engine.sessionId.collectAsState()
    val showReasoning = rememberUpdatedState(s.ui.showReasoning)
    // 每次流式更新只在列表内部读取，整个页面不跟着重组
    val page = key(sid) {
        remember(sid) {
            if (sid == 0L) flowOf(ChatPage(emptyList(), emptyList()))
            else ChatRows { app.db.messages().flags(it) }
                .flow(
                    app.db.messages().observe(sid).distinctUntilChanged(),
                    engine.live.map { l -> l?.takeIf { it.sessionId == sid } }.distinctUntilChanged(),
                    snapshotFlow { showReasoning.value },
                )
                .catch { engine.notify("读取会话失败") }
        }.collectAsState(null)
    }
    val session by key(sid) {
        remember(sid) {
            if (sid == 0L) flowOf(null) else app.db.sessions().observe(sid).distinctUntilChanged().catch { engine.notify("读取会话失败") }
        }.collectAsState(null)
    }
    val liveState = engine.live.collectAsState()
    val otherSession by remember(sid) { derivedStateOf { liveState.value?.sessionId?.takeIf { it != sid } } }
    val ask by engine.ask.collectAsState()
    val busy by engine.busy.collectAsState()
    val speaking by app.voice.speaking.collectAsState()

    val suggestions = remember(session?.suggestions) {
        session?.suggestions?.takeIf { it.isNotBlank() }
            ?.let { runCatching { Http.json.decodeFromString(ListSerializer(String.serializer()), it) }.getOrNull() }
            .orEmpty()
    }
    val listState = key(sid) { rememberLazyListState() }
    val scope = rememberCoroutineScope()
    val atBottom by remember(listState) { derivedStateOf { !listState.canScrollBackward } }

    // 后台把最近的行内样式也渲染好：滑动时直接命中缓存，不在 UI 线程现算
    val accent = p.accent
    fun recent(count: Int) = page.value?.messages.orEmpty().takeLast(count).filter { it.role == "assistant" && it.content.isNotBlank() }.map { it.content }
    LaunchedEffect(sid, accent) {
        snapshotFlow { page.value?.messages }.collectLatest {
            val texts = recent(60)
            withContext(Dispatchers.Default) { texts.asReversed().forEach { ensureActive(); warmMarkdown(listOf(it), accent) } }
        }
    }
    // 长时间在后台后回到前台：系统可能已把内存换出、丢掉了编译好的代码，先在后台把解析流程跑一遍
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        var stoppedAt = 0L
        val observer = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_STOP -> stoppedAt = SystemClock.elapsedRealtime()
                Lifecycle.Event.ON_START -> if (stoppedAt != 0L && SystemClock.elapsedRealtime() - stoppedAt > 5 * 60_000) {
                    val texts = recent(12)
                    scope.launch(Dispatchers.Default) { warmMarkdown(texts, accent, fresh = true) }
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    // 发送或追问时，即使刚往上翻过也跟随新消息。
    LaunchedEffect(listState) {
        snapshotFlow { page.value?.messages?.size }.collect { if (it != null && (!listState.canScrollBackward || engine.busy.value)) listState.animateScrollToItem(0) }
    }

    fun copy(text: String) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("WristAI", text))
        engine.notify("已复制")
    }

    fun restart(m: MessageEntity, action: () -> Unit) {
        val count = restartWarningCount(page.value?.messages.orEmpty(), m)
        if (count == 0) action()
        else overlays.confirm("会删掉后面的 $count 条消息，继续？", yes = "继续", danger = true, onYes = action)
    }

    fun showUserMenu(m: MessageEntity) = overlays.menu(
        null,
        listOf(
            MenuItem("重试") { restart(m) { engine.retryFrom(m.id) } },
            MenuItem("编辑后重发") {
                overlays.input(TextRequest("编辑消息", initial = m.content) { t -> if (t.isNotBlank()) restart(m) { engine.editAndResend(m.id, t) } })
            },
            MenuItem("复制") { copy(m.content) },
            MenuItem("朗读") { app.voice.speak(m.id, m.content) },
            MenuItem("删除", danger = true) { engine.deleteMessage(m.id) },
        ),
    )

    fun showAnswerMenu(m: MessageEntity) = overlays.menu(
        null,
        listOf(
            MenuItem("重新生成") { restart(m) { engine.regenerate(m.id) } },
            MenuItem("朗读") { app.voice.speak(m.id, m.content) },
            MenuItem("复制") { copy(m.content) },
            MenuItem("从这里分支") { engine.branchFrom(m.id) },
            MenuItem("删除", danger = true) { engine.deleteMessage(m.id) },
        ),
    )

    val activity = ctx as ComponentActivity
    val files = LocalFilePicker.current
    val actions = remember(sid, listState) {
        object : ChatActions {
            private fun find(id: Long) = page.value?.messages?.firstOrNull { it.id == id }
            override fun userMenu(m: MessageEntity) = showUserMenu(m)
            override fun assistantMenu(id: Long) { find(id)?.let { showAnswerMenu(it) } }
            override fun retry(id: Long) { find(id)?.let { m -> restart(m) { engine.regenerate(id) } } }
            override fun speak(m: MessageEntity) = app.voice.toggleSpeak(m.id, m.content)
            override fun openPage(id: String) = openMadePage(activity, overlays, id)
            override fun grew(px: Int) { scope.launch { listState.scrollBy(px.toFloat()) } }
        }
    }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            reverseLayout = true,
            modifier = Modifier
                .fillMaxSize()
                .crownScroll(listState, reverse = true) { active() && overlays.isEmpty },
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 34.dp, bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            item(key = "input", contentType = "input") {
                otherSession?.let { other ->
                    Text(
                        "另一个会话正在回答，点此返回",
                        color = p.accent, fontSize = 11.sp, textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().clickable { engine.openSession(other) }.padding(vertical = 6.dp),
                    )
                }
                if (!busy) PendingAttachments(engine)
                InputBar(
                    busy = busy,
                    onMic = { Actions.voiceAsk(overlays, perms) },
                    onKeyboard = { Actions.typeAsk(overlays) },
                    onAdd = { addMenu(overlays, perms, files) { Actions.phrases(overlays, s) } },
                    onStop = { engine.stop() },
                )
            }
            val a = ask?.takeIf { it.sessionId == sid }
            if (a != null) {
                item(key = "ask") {
                    AskPanel(a.question, a.options, onAnswer = { engine.answerAsk(a, it) }, onType = {
                        overlays.input(TextRequest(a.question) { t -> if (t.isNotBlank()) engine.answerAsk(a, t) })
                    })
                }
            } else if (!busy && suggestions.isNotEmpty() && s.agent.followUps) {
                item(key = "sugg") {
                    // 横向一行，左右滑动查看，不占竖向空间
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .horizontalScrollContained(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        // 首尾留白：这一行靠近圆屏底部，两端会被圆角裁掉
                        Spacer(Modifier.width(18.dp))
                        suggestions.forEach { q -> Pill(q, singleLine = true) { engine.send(q) } }
                        Spacer(Modifier.width(18.dp))
                    }
                }
            }
            items(page.value?.rows.orEmpty(), key = { it.key }, contentType = { (it as? ChatRow.Block)?.block?.javaClass ?: it.javaClass }) { row ->
                ChatRowView(row, speaking = row is ChatRow.Footer && speaking == row.id, actions)
            }
            if (page.value?.messages?.isEmpty() == true) {
                item(key = "welcome") { Welcome(s.quickPhrases.take(2)) { engine.send(it) } }
            }
            item(key = "header") {
                Header(
                    title = session?.title ?: "新对话",
                    model = s.model,
                    effort = s.effort.label,
                    search = searchAccess(s.search.mode, s.provider?.let { Caps.nativeSearch(it) } == true, SearchClient.configured(s))
                        .let { it.native || it.client },
                ) { QuickSwitch.open(overlays, s) }
            }
        }
        if (!atBottom) {
            // 贴着圆屏底边：这时输入栏已滚出屏幕，底边是空的，不挡正文
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 6.dp)
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(Color(0x992A2E35))
                    .clickable { scope.launch { listState.animateScrollToItem(0) } },
                contentAlignment = Alignment.Center,
            ) { Icon(WIcons.Down, "到底部", Modifier.size(16.dp), tint = p.accent) }
        }
    }
}

@Composable
private fun Header(title: String, model: String, effort: String, search: Boolean, onClick: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(title, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(
            listOfNotNull(model.substringAfterLast('/'), "思考$effort", if (search) "联网" else null).joinToString(" · ") + " ▾",
            fontSize = 10.sp,
            color = WColors.textDim,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun Welcome(phrases: List<String>, onPick: (String) -> Unit) {
    // 列表从底部排起，欢迎区太高时标题会被顶到时间下面：图标缩成标题前的小图标，只放 2 条快捷短语（+ 里有全部）
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(LocalAccentBrush.current),
                contentAlignment = Alignment.Center,
            ) { Icon(WIcons.Spark, null, Modifier.size(12.dp), tint = Color.White) }
            Spacer(Modifier.width(6.dp))
            Text("有什么可以帮你？", fontSize = 15.sp, fontWeight = FontWeight.Medium)
        }
        Text("右滑看会话 · 左滑进设置", fontSize = 10.sp, color = WColors.textFaint)
        phrases.forEach { ph -> Pill(ph) { onPick(ph) } }
    }
}

@Composable
private fun InputBar(busy: Boolean, onMic: () -> Unit, onKeyboard: () -> Unit, onAdd: () -> Unit, onStop: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(top = 6.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (busy) {
            RoundButton(WIcons.Stop, "停止", size = 48.dp, filled = true, onClick = onStop)
        } else {
            RoundButton(WIcons.Keyboard, "打字", size = 38.dp, onClick = onKeyboard)
            Spacer(Modifier.width(10.dp))
            Box(
                Modifier
                    .size(52.dp)
                    .clip(CircleShape)
                    .background(LocalAccentBrush.current)
                    .clickable(onClick = onMic),
                contentAlignment = Alignment.Center,
            ) { Icon(WIcons.Mic, "语音", Modifier.size(26.dp), tint = Color.White) }
            Spacer(Modifier.width(10.dp))
            RoundButton(WIcons.Plus, "图片、文件和快捷短语", size = 38.dp, onClick = onAdd)
        }
    }
}

@Composable
private fun AskPanel(question: String, options: List<String>, onAnswer: (String) -> Unit, onType: () -> Unit) {
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(5.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(question, fontSize = 13.sp, textAlign = TextAlign.Center, color = LocalPalette.current.accent)
        options.forEach { o -> Pill(o, modifier = Modifier.fillMaxWidth()) { onAnswer(o) } }
        Pill("自己输入…", modifier = Modifier.fillMaxWidth(), onClick = onType)
    }
}
