package com.wristai.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.wristai.WristApp
import com.wristai.data.settings.AppSettings
import com.wristai.data.settings.Effort
import com.wristai.data.settings.Presets
import com.wristai.data.settings.Protocol
import com.wristai.data.settings.ProviderConfig
import com.wristai.data.settings.Vendor
import com.wristai.llm.Caps
import com.wristai.llm.HistMsg
import com.wristai.llm.LlmClient
import com.wristai.llm.LlmException
import com.wristai.llm.LlmRequest
import com.wristai.ui.Actions
import com.wristai.ui.common.ActionButton
import com.wristai.ui.common.Hint
import com.wristai.ui.common.ItemCard
import com.wristai.ui.common.MenuItem
import com.wristai.ui.common.Overlays
import com.wristai.ui.common.Page
import com.wristai.ui.common.SectionTitle
import com.wristai.ui.common.ToggleCard
import com.wristai.ui.common.WIcons
import com.wristai.ui.common.confirm
import com.wristai.ui.common.menu
import com.wristai.ui.common.pick
import com.wristai.ui.input.TextRequest
import com.wristai.ui.input.input
import kotlinx.coroutines.launch
import java.util.UUID

internal val app get() = WristApp.instance

internal fun upd(f: (AppSettings) -> AppSettings) = app.settings.update(f)

internal fun notify(msg: String) = app.engine.notify(msg)

internal fun mask(v: String): String = when {
    v.isBlank() -> "未填写"
    v.length <= 8 -> "••••"
    else -> v.take(4) + "••••" + v.takeLast(4)
}

object Pickers {
    fun effort(overlays: Overlays) {
        val s = app.settings.current
        overlays.pick(
            "思考强度",
            Effort.entries.map { it to it.label },
            s.effort,
            subtitle = {
                when (it) {
                    Effort.DEFAULT -> "不传参数，由模型决定"
                    Effort.OFF -> "不思考，回答最快"
                    Effort.LOW -> "简单推理，速度优先"
                    Effort.MEDIUM -> "平衡"
                    Effort.HIGH -> "深入推理，较慢"
                    Effort.MAX -> "最大推理预算，最慢"
                }
            },
        ) { e -> upd { it.copy(effort = e) } }
    }

    fun auxModel(overlays: Overlays) {
        val s = app.settings.current
        val options = mutableListOf<Pair<String, String>>("" to "跟随主模型")
        s.providers.filter { it.enabled }.forEach { p -> p.models.forEach { m -> options += "${p.id}\u0000$m" to "${p.name} · $m" } }
        val cur = if (s.auxModel.isBlank()) "" else "${s.auxProviderId}\u0000${s.auxModel}"
        overlays.pick("辅助模型", options, cur, subtitle = { if (it.isEmpty()) "标题、追问、压缩、记忆提取、翻译用；建议选便宜快速的模型" else null }) { v ->
            if (v.isEmpty()) upd { it.copy(auxProviderId = "", auxModel = "") }
            else {
                val (pid, m) = v.split('\u0000', limit = 2)
                upd { it.copy(auxProviderId = pid, auxModel = m) }
            }
        }
    }

    fun visionModel(overlays: Overlays) {
        val s = app.settings.current
        val options = mutableListOf("" to "自动")
        s.providers.filter { it.enabled }.forEach { p -> p.models.filter { Caps.canSee(p.vendor, it) }.forEach { m -> options += "${p.id}\u0000$m" to "${p.name} · $m" } }
        val a = s.agent
        val cur = if (a.visionModel.isBlank()) "" else "${a.visionProviderId}\u0000${a.visionModel}"
        overlays.pick("看图模型", options, cur, subtitle = { if (it.isEmpty()) "当前模型自己看；它看不了时交给 deepseek-flash" else null }) { v ->
            val (pid, m) = if (v.isEmpty()) listOf("", "") else v.split('\u0000', limit = 2)
            upd { it.copy(agent = it.agent.copy(visionProviderId = pid, visionModel = m)) }
        }
    }
}

@Composable
fun ProvidersPage(overlays: Overlays) {
    val s by app.settings.state.collectAsState()
    Page("模型服务") {
        item {
            ItemCard("当前模型", "${s.provider?.name ?: "未选择"} · ${s.model}", icon = WIcons.Spark) {
                Actions.pickModel(overlays, s) { pid, m -> upd { it.copy(providerId = pid, model = m) } }
            }
        }
        item {
            ItemCard("辅助模型", if (s.auxModel.isBlank()) "跟随主模型" else s.auxModel, icon = WIcons.Bolt) { Pickers.auxModel(overlays) }
        }
        item {
            ItemCard("用手机填 Key", "扫码在手机上粘贴，不用在手表上敲", icon = WIcons.Phone) { overlays.push { close -> PhonePage(keys = true, close = close) } }
        }
        item { SectionTitle("服务商") }
        s.providers.forEach { p ->
            item {
                ItemCard(
                    p.name,
                    "${p.protocol.label} · ${p.models.size} 个模型" + if (p.apiKey.isBlank()) " · 未填 Key" else "",
                    selected = p.id == s.providerId,
                    titleColor = if (p.enabled) androidx.compose.ui.graphics.Color.White else com.wristai.ui.theme.WColors.textFaint,
                ) { overlays.push { ProviderEditPage(overlays, p.id) } }
            }
        }
        item {
            ItemCard("添加服务商", "DeepSeek、通义、Kimi、智谱、豆包、OpenAI…", icon = WIcons.Plus) {
                val templates = Presets.providerTemplates()
                overlays.pick("选择模板", templates.indices.map { it to templates[it].name }, null, subtitle = { i ->
                    "${templates[i].protocol.label}" + if (Caps.nativeSearch(templates[i])) " · 支持原生搜索" else ""
                }) { i ->
                    val t = templates[i]
                    val id = UUID.randomUUID().toString()
                    val names = app.settings.current.providers.map { it.name }.toSet()
                    var name = t.name
                    var n = 2
                    while (name in names) name = "${t.name} ${n++}"
                    upd { st ->
                        val first = st.providers.isEmpty() || st.provider == null
                        st.copy(
                            providers = st.providers + t.copy(id = id, name = name),
                            providerId = if (first) id else st.providerId,
                            model = if (first) t.models.firstOrNull().orEmpty() else st.model,
                        )
                    }
                    overlays.push { ProviderEditPage(overlays, id) }
                }
            }
        }
        item { Hint("DeepSeek 默认走 Anthropic 兼容端点，支持服务器联网搜索") }
    }
}

@Composable
fun ProviderEditPage(overlays: Overlays, id: String) {
    val s by app.settings.state.collectAsState()
    val p = s.providers.firstOrNull { it.id == id }
    val scope = rememberCoroutineScope()
    var testing by remember { mutableStateOf(false) }

    fun edit(f: (ProviderConfig) -> ProviderConfig) = upd { st ->
        st.copy(providers = st.providers.map { if (it.id == id) f(it) else it })
    }

    Page(p?.name ?: "服务商") {
        if (p == null) {
            item { Hint("该服务商已删除") }
            return@Page
        }
        item {
            ItemCard("名称", p.name) {
                overlays.input(TextRequest("名称", initial = p.name) { t -> if (t.isNotBlank()) edit { it.copy(name = t.trim()) } })
            }
        }
        item {
            ItemCard("API Key", mask(p.apiKey)) {
                overlays.input(TextRequest("API Key", initial = p.apiKey, secret = true, ascii = true) { t -> edit { it.copy(apiKey = t.trim()) } })
            }
        }
        item {
            ItemCard("接口地址", p.baseUrl) {
                overlays.input(TextRequest("接口地址", initial = p.baseUrl, ascii = true) { t -> edit { it.copy(baseUrl = t.trim()) } })
            }
        }
        item {
            ItemCard("协议", p.protocol.label) {
                overlays.pick("协议", Protocol.entries.map { it to it.label }, p.protocol) { v -> edit { it.copy(protocol = v) } }
            }
        }
        item {
            ItemCard("厂商方言", p.vendor.label) {
                overlays.pick("厂商（决定思考 / 搜索参数）", Vendor.entries.map { it to it.label }, p.vendor) { v -> edit { it.copy(vendor = v) } }
            }
        }
        item {
            Hint(if (Caps.nativeSearch(p)) "原生联网：${Caps.nativeSearchName(p)}" else "此组合没有原生联网，可配置第三方搜索")
        }
        item { ToggleCard("启用", p.enabled) { v -> edit { it.copy(enabled = v) } } }
        item { SectionTitle("模型（点选设为当前，长按删除）") }
        p.models.forEach { m ->
            item {
                ItemCard(
                    m,
                    selected = s.providerId == id && s.model == m,
                    onLongClick = {
                        overlays.confirm("从列表移除 $m？", yes = "移除", danger = true) { edit { it.copy(models = it.models - m) } }
                    },
                ) {
                    upd { it.copy(providerId = id, model = m) }
                    notify("已切换到 $m")
                }
            }
        }
        item {
            ItemCard("拉取模型列表", "从服务商获取可用模型", icon = WIcons.Down) {
                scope.launch {
                    notify("正在获取…")
                    runCatching { LlmClient.listModels(p) }
                        .onSuccess { list ->
                            if (list.isEmpty()) notify("没有获取到模型")
                            else overlays.push { FetchedModelsPage(id, list) }
                        }
                        .onFailure { notify("获取失败：${it.message}") }
                }
            }
        }
        item {
            ItemCard("手动添加模型", icon = WIcons.Plus) {
                overlays.input(TextRequest("模型名", ascii = true, hint = "例如 deepseek-flash") { t ->
                    val m = t.trim()
                    if (m.isNotEmpty()) edit { it.copy(models = (it.models + m).distinct()) }
                })
            }
        }
        item {
            ActionButton(if (testing) "测试中…" else "测试连接", enabled = !testing) {
                testing = true
                scope.launch {
                    val model = if (s.providerId == id) s.model else p.models.firstOrNull().orEmpty()
                    val t0 = System.currentTimeMillis()
                    runCatching {
                        LlmClient.complete(
                            LlmRequest(p, model, "只回复两个字：成功", listOf(HistMsg("user", "测试")), maxTokens = 512,
                                effort = if (p.vendor == Vendor.DEEPSEEK) Effort.OFF else Effort.DEFAULT),
                        )
                    }.onSuccess { r -> notify("✓ ${System.currentTimeMillis() - t0}ms：${r.take(30)}") }
                        .onFailure { e ->
                            // 思考模型可能把这点额度都用来思考：能走到长度上限，说明连接、Key 和模型名都没问题
                            if (e is LlmException && e.truncated) notify("✓ ${System.currentTimeMillis() - t0}ms：连接正常")
                            else notify("✗ ${e.message}")
                        }
                    testing = false
                }
            }
        }
        item {
            ActionButton("删除服务商", danger = true) {
                overlays.confirm("删除「${p.name}」？", yes = "删除", danger = true) {
                    upd { it.withoutProvider(id) }
                    overlays.pop()
                }
            }
        }
    }
}

@Composable
private fun FetchedModelsPage(id: String, list: List<String>) {
    val s by app.settings.state.collectAsState()
    val p = s.providers.firstOrNull { it.id == id } ?: return
    Page("点选加入（${list.size}）") {
        list.forEach { m ->
            item {
                ItemCard(m, selected = m in p.models) {
                    upd { st ->
                        st.copy(providers = st.providers.map {
                            if (it.id == id) it.copy(models = if (m in it.models) it.models - m else it.models + m) else it
                        })
                    }
                }
            }
        }
    }
}

/** 在列表里给某项提供「上移 / 删除」等操作的小工具 */
internal fun <T> List<T>.moveUp(i: Int): List<T> =
    if (i <= 0 || i >= size) this else toMutableList().apply { add(i - 1, removeAt(i)) }

internal fun Overlays.listItemMenu(title: String, onEdit: () -> Unit, onUp: (() -> Unit)?, onDelete: () -> Unit) = menu(
    title,
    listOfNotNull(
        MenuItem("编辑", action = onEdit),
        onUp?.let { MenuItem("上移", action = it) },
        MenuItem("删除", danger = true, action = onDelete),
    ),
)
