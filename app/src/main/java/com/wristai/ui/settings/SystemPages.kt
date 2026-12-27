package com.wristai.ui.settings

import android.Manifest
import android.app.Activity
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.room.withTransaction
import com.wristai.BuildConfig
import com.wristai.agent.js.QuickJs
import com.wristai.agent.tools.DeviceTool
import com.wristai.data.db.ExportRow
import com.wristai.data.db.MessageEntity
import com.wristai.data.db.MsgStatus
import com.wristai.data.db.SessionEntity
import com.wristai.data.settings.VoiceSettings
import com.wristai.llm.Http
import com.wristai.ui.LocalPermissions
import com.wristai.ui.common.ActionButton
import com.wristai.ui.common.CrownBus
import com.wristai.ui.common.Hint
import com.wristai.ui.common.ItemCard
import com.wristai.ui.common.Overlays
import com.wristai.ui.common.Page
import com.wristai.ui.common.SectionTitle
import com.wristai.ui.common.ToggleCard
import com.wristai.ui.common.WIcons
import com.wristai.ui.common.confirm
import com.wristai.ui.common.pick
import com.wristai.ui.input.TextRequest
import com.wristai.ui.input.input
import com.wristai.ui.theme.Palettes
import com.wristai.update.Updater
import com.wristai.voice.VoicePlatforms
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import okhttp3.Request
import java.io.File

@Composable
fun VoicePage(overlays: Overlays) {
    val s by app.settings.state.collectAsState()
    val perms = LocalPermissions.current
    val v = s.voice
    fun set(f: (VoiceSettings) -> VoiceSettings) = upd { it.copy(voice = f(it.voice)) }

    Page("语音") {
        item {
            ItemCard("识别引擎", VoicePlatforms.byId(v.stt)?.name, icon = WIcons.Mic) {
                overlays.pick("识别引擎", VoicePlatforms.all.filter { it.stt }.map { it.id to it.name }, v.stt, subtitle = { id ->
                    VoicePlatforms.byId(id)?.note?.ifBlank { null }
                }) { id -> set { it.copy(stt = id) } }
            }
        }
        item {
            ItemCard("朗读引擎", VoicePlatforms.byId(v.tts)?.name, icon = WIcons.Speaker) {
                overlays.pick("朗读引擎", VoicePlatforms.all.filter { it.tts }.map { it.id to it.name }, v.tts) { id -> set { it.copy(tts = id) } }
            }
        }
        item { ToggleCard("识别后直接发送", v.sendAfterStt, "关闭则先让你确认文字") { b -> set { it.copy(sendAfterStt = b) } } }
        item { ToggleCard("自动朗读回答", v.autoRead) { b -> set { it.copy(autoRead = b) } } }
        item { ToggleCard("打开时自动听", v.autoListen, "进入 App 立刻开始录音") { b -> set { it.copy(autoListen = b) } } }
        item {
            ItemCard("朗读语速", "${v.speed}x") {
                overlays.pick("语速", listOf(0.8f, 1.0f, 1.2f, 1.5f, 1.8f).map { it to "${it}x" }, v.speed) { sp -> set { it.copy(speed = sp) } }
            }
        }
        item {
            ActionButton("试听朗读") { app.voice.speak(-1, "你好，我是腕上AI。今天有什么可以帮你的吗？") }
        }
        item {
            ActionButton("测试识别") {
                perms.request(Manifest.permission.RECORD_AUDIO) {
                    app.voice.startListening { t -> notify(if (t.isBlank()) "没有识别到内容" else "识别：$t") }
                }
            }
        }
        item { SectionTitle("各平台密钥") }
        VoicePlatforms.all.filter { it.fields.isNotEmpty() }.forEach { p ->
            item {
                val filled = p.fields.filter { it.secret }.any { f -> v.creds[p.id]?.get(f.key).orEmpty().isNotBlank() }
                ItemCard(p.name, if (filled) "已配置" else "未配置", trailing = buildString {
                    if (p.id == v.stt) append("识别 ")
                    if (p.id == v.tts) append("朗读")
                }.trim().ifBlank { null }) { overlays.push { VoicePlatformPage(overlays, p.id) } }
            }
        }
    }
}

@Composable
private fun VoicePlatformPage(overlays: Overlays, id: String) {
    val s by app.settings.state.collectAsState()
    val p = VoicePlatforms.byId(id) ?: return
    fun setField(key: String, value: String) = upd { st ->
        val cur = st.voice.creds[id].orEmpty() + (key to value.trim())
        st.copy(voice = st.voice.copy(creds = st.voice.creds + (id to cur)))
    }
    Page(p.name) {
        if (p.note.isNotBlank()) item { Hint(p.note) }
        p.fields.forEach { f ->
            item {
                val raw = s.voice.creds[id]?.get(f.key).orEmpty()
                val shown = when {
                    raw.isBlank() && f.default.isNotBlank() -> "默认：" + (f.options.firstOrNull { it.first == f.default }?.second ?: f.default)
                    f.secret -> mask(raw)
                    else -> f.options.firstOrNull { it.first == raw }?.second ?: raw.ifBlank { "未填写" }
                }
                ItemCard(f.label, shown) {
                    if (f.options.isNotEmpty()) {
                        val opts = f.options + ("\u0000custom" to "自定义…")
                        overlays.pick(f.label, opts, raw.ifBlank { f.default }) { value ->
                            if (value == "\u0000custom") {
                                overlays.input(TextRequest(f.label, initial = raw, ascii = true) { t -> setField(f.key, t) })
                            } else {
                                setField(f.key, value)
                            }
                        }
                    } else {
                        overlays.input(TextRequest(f.label, initial = raw, secret = f.secret, ascii = true) { t -> setField(f.key, t) })
                    }
                }
            }
        }
        if (p.tts) item { ActionButton("用此平台试听") {
            app.voice.speak(-1, "你好，这是${p.name}的声音。", platform = id)
        } }
    }
}

@Composable
fun AppearancePage(overlays: Overlays) {
    val s by app.settings.state.collectAsState()
    val u = s.ui
    fun set(f: (com.wristai.data.settings.UiSettings) -> com.wristai.data.settings.UiSettings) = upd { it.copy(ui = f(it.ui)) }
    Page("外观") {
        item {
            ItemCard("主题色", Palettes.getOrNull(u.palette)?.name) {
                overlays.pick("主题色", Palettes.indices.map { it to Palettes[it].name }, u.palette) { i -> set { it.copy(palette = i) } }
            }
        }
        item {
            ItemCard("字号", fontLabel(u.fontScale)) {
                overlays.pick("字号", listOf(0.85f, 1.0f, 1.15f, 1.3f).map { it to fontLabel(it) }, u.fontScale) { f -> set { it.copy(fontScale = f) } }
            }
        }
        item { ToggleCard("消息气泡", u.bubbles, "关闭后用户消息只用颜色区分") { b -> set { it.copy(bubbles = b) } } }
        item { ToggleCard("顶部显示时间", u.showTime) { b -> set { it.copy(showTime = b) } } }
        item { ToggleCard("显示思考过程", u.showReasoning) { b -> set { it.copy(showReasoning = b) } } }
        item { ToggleCard("显示 token 用量", u.showUsage) { b -> set { it.copy(showUsage = b) } } }
        item { ToggleCard("自动加载图片", u.loadImages, "关闭后图片需点一下才加载（省流量）") { b -> set { it.copy(loadImages = b) } } }
    }
}

private fun fontLabel(f: Float) = when {
    f < 0.9f -> "小"
    f < 1.1f -> "标准"
    f < 1.2f -> "大"
    else -> "特大"
}

@Composable
fun GeneralPage(overlays: Overlays) {
    val s by app.settings.state.collectAsState()
    val u = s.ui
    fun set(f: (com.wristai.data.settings.UiSettings) -> com.wristai.data.settings.UiSettings) = upd { it.copy(ui = f(it.ui)) }
    Page("通用") {
        item { ToggleCard("生成时保持亮屏", u.keepScreenOn) { b -> set { it.copy(keepScreenOn = b) } } }
        item { ToggleCard("息屏后继续生成", u.backgroundWork, "生成 / 朗读期间保持后台运行，结束即停（较耗电）") { b -> set { it.copy(backgroundWork = b) } } }
        item { ToggleCard("完成时震动", u.haptics) { b -> set { it.copy(haptics = b) } } }
        item {
            ItemCard("表冠灵敏度", listOf("慢", "中", "快")[u.crownSpeed.coerceIn(0, 2)]) {
                overlays.pick("表冠灵敏度", listOf(0 to "慢", 1 to "中", 2 to "快"), u.crownSpeed) { v -> set { it.copy(crownSpeed = v) } }
            }
        }
        item { ToggleCard("表冠方向反转", u.crownReverse) { b -> set { it.copy(crownReverse = b) } } }
    }
}

@Serializable
internal data class SessionExport(val session: SessionEntityDto, val messages: List<MessageDto>)

@Serializable
internal data class SessionEntityDto(
    val title: String, val starred: Boolean, val createdAt: Long, val summary: String,
    val summaryIndex: Int = -1,
) {
    fun restoredBoundary(ids: List<Long>) = ids.getOrNull(summaryIndex)?.takeIf { summary.isNotBlank() }
}

@Serializable
internal data class MessageDto(
    val role: String, val content: String, val reasoning: String, val createdAt: Long,
    val status: Int = MsgStatus.DONE, val sources: String = "",
    val inputTokens: Int = 0, val outputTokens: Int = 0, val cachedTokens: Int = 0, val contextTokens: Int = 0,
    val requests: Int = 0, val headTokens: Int = 0, val headCached: Int = 0,
) {
    fun restore(sid: Long) = MessageEntity(
        sessionId = sid, role = role, content = content, reasoning = reasoning, createdAt = createdAt,
        status = if (status == MsgStatus.STREAMING) MsgStatus.STOPPED else status, sources = sources,
        inputTokens = inputTokens, outputTokens = outputTokens, cachedTokens = cachedTokens, contextTokens = contextTokens,
        requests = requests, headTokens = headTokens, headCached = headCached,
    )
}

internal fun ExportRow.toDto() = MessageDto(
    role, content, reasoning, createdAt, status, sources,
    inputTokens, outputTokens, cachedTokens, contextTokens, requests, headTokens, headCached,
)

internal fun File.writeBackup(text: String) {
    val temp = File.createTempFile("backup-", ".tmp", parentFile)
    try {
        temp.outputStream().use { it.write(text.toByteArray()); it.fd.sync() }
        check(temp.renameTo(this)) { "备份文件替换失败" }
    } finally {
        temp.delete()
    }
}

@Composable
fun BackupPage(overlays: Overlays) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
    val settingsFile = File(dir, "wristai-settings.json")
    val chatsFile = File(dir, "wristai-chats.json")
    var busy by remember { mutableStateOf(false) }

    fun backup(action: String, work: suspend () -> String) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                notify(withContext(Dispatchers.IO) { work() })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                notify("${action}失败：${e.message}")
            } finally {
                busy = false
            }
        }
    }

    Page("备份与恢复") {
        item { Hint("文件位置：${dir.absolutePath}\n可用 adb pull / push 在电脑上备份") }
        item {
            ActionButton("导出设置", enabled = !busy) {
                overlays.confirm("导出的文件包含明文 API Key，请妥善保管。继续？") {
                    backup("导出") {
                        settingsFile.writeBackup(app.settings.exportJson())
                        "已导出到 ${settingsFile.name}"
                    }
                }
            }
        }
        item {
            ActionButton("导入设置", enabled = !busy) {
                if (!settingsFile.exists()) {
                    notify("没有找到 ${settingsFile.name}")
                    return@ActionButton
                }
                overlays.confirm("用 ${settingsFile.name} 覆盖当前全部设置？", yes = "导入", danger = true) {
                    backup("导入") {
                        app.settings.replace(app.settings.importJson(settingsFile.readText()))
                        "已导入设置"
                    }
                }
            }
        }
        item { Hint("会话备份包含明文对话、思考过程、摘要和来源，请妥善保管。") }
        item {
            ActionButton("导出全部会话", enabled = !busy) {
                backup("导出") {
                    val all = app.db.withTransaction {
                        app.db.sessions().all().map { se ->
                            val rows = app.db.messages().exportRows(se.id)
                            val index = rows.indexOfLast { it.id <= se.summarizedUpTo }
                            SessionExport(
                                SessionEntityDto(se.title, se.starred, se.createdAt, se.summary, index),
                                rows.map { it.toDto() },
                            )
                        }
                    }
                    chatsFile.writeBackup(Http.json.encodeToString(ListSerializer(SessionExport.serializer()), all))
                    "已导出 ${all.size} 个会话"
                }
            }
        }
        item {
            ActionButton("导入会话", enabled = !busy) {
                if (!chatsFile.exists()) {
                    notify("没有找到 ${chatsFile.name}")
                    return@ActionButton
                }
                backup("导入") {
                    val list = Http.json.decodeFromString(ListSerializer(SessionExport.serializer()), chatsFile.readText())
                    app.db.withTransaction {
                        list.forEach { e ->
                            val sid = app.db.sessions().insert(
                                SessionEntity(title = e.session.title, titleLocked = true, starred = e.session.starred,
                                    createdAt = e.session.createdAt),
                            )
                            val ids = app.db.messages().insertAll(e.messages.map { it.restore(sid) })
                            e.session.restoredBoundary(ids)?.let { app.db.sessions().setSummary(sid, e.session.summary, it) }
                        }
                    }
                    "已导入 ${list.size} 个会话"
                }
            }
        }
    }
}

@Composable
fun AboutPage(overlays: Overlays) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    Page("关于") {
        item { Hint("腕上AI ${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）\n为 OPPO Watch X2 圆屏设计") }
        item {
            ActionButton(if (busy) status.ifBlank { "处理中…" } else "检查更新", enabled = !busy) {
                busy = true
                status = "检查中…"
                scope.launch {
                    runCatching { Updater.check() }
                        .onSuccess { info ->
                            if (!Updater.hasUpdate(info)) {
                                notify("已是最新版本")
                                busy = false
                            } else {
                                busy = false
                                overlays.confirm("发现新版本 ${info.versionName}\n${info.notes}", yes = "下载并安装") {
                                    busy = true
                                    scope.launch {
                                        runCatching { Updater.download(ctx, info) { pct -> status = "下载 $pct%" } }
                                            .onSuccess { f ->
                                                if (!Updater.install(ctx as Activity, f)) notify("请允许「安装未知应用」后再点一次")
                                            }
                                            .onFailure { notify("更新失败：${it.message}") }
                                        busy = false
                                    }
                                }
                            }
                        }
                        .onFailure { notify("检查失败：${it.message}"); busy = false }
                }
            }
        }
        item { Hint("也可在手表浏览器打开：\n${Updater.latestApkUrl}") }
        item { SectionTitle("设备诊断") }
        item { Hint("${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}\nABI：${Build.SUPPORTED_ABIS.joinToString()}") }
        item {
            ItemCard("网络", DeviceTool.network(ctx)) {
                scope.launch {
                    val t0 = System.currentTimeMillis()
                    val r = withContext(Dispatchers.IO) {
                        runCatching {
                            Http.client.newCall(Request.Builder().url("https://api.deepseek.com").build()).execute().use { it.code }
                        }
                    }
                    notify(r.fold({ "可达 HTTP $it · ${System.currentTimeMillis() - t0}ms" }, { "不可达：${it.message}" }))
                }
            }
        }
        item {
            ItemCard("表冠诊断", "转动表冠，查看收到的原始事件") { overlays.push { CrownDiagPage() } }
        }
        item {
            ItemCard("QuickJS", if (QuickJs.available) "可用" else "不可用") {
                scope.launch {
                    val r = QuickJs.eval("[1,2,3,4].reduce((a,b)=>a+b)*1.5")
                    notify(if (r.ok) "✓ 结果 ${r.result}" else "✗ ${r.error}")
                }
            }
        }
        item {
            Hint(
                "系统识别：${if (app.voice.systemSttAvailable) "有" else "无"} · 系统朗读：${if (app.voice.systemTtsAvailable) "有" else "无"}",
            )
        }
    }
}

@Composable
private fun CrownDiagPage() {
    val log by CrownBus.log.collectAsState()
    Page("表冠诊断") {
        item { Hint("转动表冠：这一页应能上下滚动，下方会列出收到的事件。没有任何记录说明系统没有把表冠事件发给 App") }
        if (log.isEmpty()) item { Hint("（还没有收到事件）") }
        log.forEach { line -> item { Hint(line) } }
        repeat(12) { i -> item { ItemCard("滚动测试 ${i + 1}") {} } }
    }
}
