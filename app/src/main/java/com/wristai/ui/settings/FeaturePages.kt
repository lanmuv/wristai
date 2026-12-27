package com.wristai.ui.settings

import android.Manifest
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import com.wristai.agent.js.QuickJs
import com.wristai.data.db.MemoryEntity
import com.wristai.data.settings.Persona
import com.wristai.data.settings.SearchEngine
import com.wristai.data.settings.SearchMode
import com.wristai.llm.Caps
import com.wristai.search.SearchClient
import com.wristai.ui.LocalPermissions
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import java.util.UUID

@Composable
fun SearchPage(overlays: Overlays) {
    val s by app.settings.state.collectAsState()
    val scope = rememberCoroutineScope()
    val se = s.search
    fun set(f: (com.wristai.data.settings.SearchSettings) -> com.wristai.data.settings.SearchSettings) =
        upd { it.copy(search = f(it.search)) }

    Page("联网搜索") {
        item {
            ItemCard("搜索模式", se.mode.label) {
                overlays.pick("搜索模式", SearchMode.entries.map { it to it.label }, se.mode, subtitle = {
                    when (it) {
                        SearchMode.OFF -> "读网页、查天气有单独的开关"
                        SearchMode.AUTO -> "模型有原生搜索就用原生，否则用第三方"
                        SearchMode.NATIVE -> "只用模型自带的服务器搜索"
                        SearchMode.CLIENT -> "只用下面配置的第三方搜索"
                    }
                }) { m -> set { it.copy(mode = m) } }
            }
        }
        item {
            val p = s.provider
            Hint(
                if (p != null && Caps.nativeSearch(p)) "当前模型支持：${Caps.nativeSearchName(p)}（免额外 Key）"
                else "当前模型没有原生搜索，需要配置第三方搜索",
            )
        }
        item { SectionTitle("第三方搜索") }
        item {
            ItemCard("搜索引擎", se.engine.label) {
                overlays.pick("搜索引擎", SearchEngine.entries.map { it to it.label }, se.engine, subtitle = {
                    when (it) {
                        SearchEngine.DEEPSEEK -> "官方 Search API，默认用 DeepSeek 服务商的 Key"
                        SearchEngine.BOCHA -> "国内直连，中文结果好"
                        SearchEngine.TAVILY -> "为 AI 设计，每月有免费额度"
                        SearchEngine.EXA -> "语义搜索"
                        SearchEngine.JINA -> "s.jina.ai"
                        SearchEngine.SEARXNG -> "自建实例，需填地址"
                    }
                }) { e -> set { it.copy(engine = e) } }
            }
        }
        if (se.engine.needsKey) {
            item {
                val k = SearchClient.ownKey(s)
                val shown = if (k.isBlank() && SearchClient.keyOf(s).isNotBlank()) "用 DeepSeek 服务商的 Key" else mask(k)
                ItemCard("${se.engine.label} Key", shown) {
                    overlays.input(TextRequest("${se.engine.label} API Key", initial = k, secret = true, ascii = true) { t ->
                        set { it.copy(keys = it.keys + (it.engine.name to t.trim())) }
                    })
                }
            }
        }
        item {
            val u = se.urls[se.engine.name].orEmpty()
            ItemCard("接口地址", u.ifBlank { se.engine.defaultUrl.ifBlank { "未填写" } }) {
                overlays.input(TextRequest("接口地址（留空用默认）", initial = u, ascii = true) { t ->
                    set { it.copy(urls = it.urls + (it.engine.name to t.trim())) }
                })
            }
        }
        item {
            val active = SearchClient.active(s)
            val backups = SearchClient.available(s).drop(1).joinToString("、") { it.label }
            Hint(
                when {
                    active == null -> "还没有可用的第三方搜索：填一个搜索引擎的 Key。没有原生搜索的模型将无法联网"
                    active != se.engine -> "${se.engine.label} 还没配置好，暂时改用 ${active.label}" + if (backups.isNotEmpty()) "；失败时依次改用 $backups" else ""
                    backups.isNotEmpty() -> "失败或没结果时依次改用：$backups"
                    else -> "可以再给别的引擎填 Key，失败时自动换用"
                },
            )
        }
        item {
            // 各家搜索接口单次最多取 10 条（SearchClient 里也按 10 截断），不再提供 20
            val shown = se.maxResults.coerceIn(1, 10)
            ItemCard("每次结果数", "$shown 条") {
                overlays.pick("结果数", listOf(3, 5, 8, 10).map { it to "$it 条" }, shown) { n -> set { it.copy(maxResults = n) } }
            }
        }
        item {
            ActionButton("测试搜索") {
                overlays.input(TextRequest("搜索关键词", initial = "今天的新闻") { q ->
                    scope.launch {
                        runCatching { SearchClient.searchAny(app.settings.current, q) }
                            .onSuccess { o ->
                                val r = o.results
                                notify(if (r.isEmpty()) "${o.engine.label}：没有结果" else "✓ ${o.engine.label} ${r.size} 条：${r.first().title.take(20)}")
                            }
                            .onFailure { notify("✗ ${it.message}") }
                    }
                })
            }
        }
    }
}

@Composable
fun AgentPage(overlays: Overlays) {
    val s by app.settings.state.collectAsState()
    val perms = LocalPermissions.current
    val a = s.agent
    fun set(f: (com.wristai.data.settings.AgentSettings) -> com.wristai.data.settings.AgentSettings) =
        upd { it.copy(agent = f(it.agent)) }

    Page("Agent 功能") {
        item { SectionTitle("对话增强") }
        item { ToggleCard("追问建议", a.followUps, "回答后给出 3 个可点的追问") { v -> set { it.copy(followUps = v) } } }
        item { ToggleCard("自动标题", a.autoTitle, "首轮对话后自动起会话名") { v -> set { it.copy(autoTitle = v) } } }
        item { ToggleCard("上下文压缩", a.compress, "历史过长时自动总结早期对话") { v -> set { it.copy(compress = v) } } }
        if (a.compress) {
            item {
                ItemCard("压缩阈值", "约 ${a.compressAt / 1000}k token") {
                    overlays.pick("超过多少 token 时压缩", listOf(32_000, 64_000, 128_000, 256_000, 512_000, 900_000).map { it to "${it / 1000}k" }, a.compressAt) { v ->
                        set { it.copy(compressAt = v) }
                    }
                }
            }
            item {
                ItemCard("保留最近消息", "${a.keepRecent} 条") {
                    overlays.pick("压缩时保留", listOf(6, 10, 20, 40, 80).map { it to "$it 条" }, a.keepRecent) { v -> set { it.copy(keepRecent = v) } }
                }
            }
        }
        item { ToggleCard("长期记忆", a.memory, "AI 可记住你的偏好，跨会话生效") { v -> set { it.copy(memory = v) } } }
        if (a.memory) {
            item { ToggleCard("自动提取记忆", a.autoMemory, "每轮结束额外调用一次辅助模型") { v -> set { it.copy(autoMemory = v) } } }
        }
        item { ToggleCard("自动翻译思考", a.translateThinking, "思考过程是外文时译成中文，多一次辅助调用。关着也能在思考里手动点翻译") { v -> set { it.copy(translateThinking = v) } } }
        item { ItemCard("辅助模型", if (s.auxModel.isBlank()) "跟随主模型" else s.auxModel) { Pickers.auxModel(overlays) } }
        item { ItemCard("看图模型", a.visionModel.ifBlank { "自动" }) { Pickers.visionModel(overlays) } }
        item { SectionTitle("工具") }
        item {
            ToggleCard("运行代码（QuickJS）", a.runJs, if (QuickJs.available) "本地执行 JS 做精确计算" else "此设备不可用") { v ->
                set { it.copy(runJs = v) }
            }
        }
        item { ToggleCard("做网页", a.makePages, "做小工具、小游戏和图表，用腕上浏览器打开") { v -> set { it.copy(makePages = v) } } }
        item { ToggleCard("读取网页", a.fetchUrl, "抓取网页正文") { v -> set { it.copy(fetchUrl = v) } } }
        if (a.fetchUrl) {
            item {
                ToggleCard("服务端抓取网页", a.deepseekFetch, "用已填 Key 的 DeepSeek / Tavily / Exa / Jina 抓取（联网搜索里选中的优先），能读更多网站；都失败再本地抓取") { v ->
                    set { it.copy(deepseekFetch = v) }
                }
            }
        }
        item { ToggleCard("获取时间", a.time, "真实日期、星期、农历") { v -> set { it.copy(time = v) } } }
        item { ToggleCard("查天气", a.weather, "Open-Meteo，免 Key") { v -> set { it.copy(weather = v) } } }
        if (a.weather) {
            item {
                ItemCard("默认城市", a.weatherCity.ifBlank { "未设置" }) {
                    overlays.input(TextRequest("默认城市", initial = a.weatherCity) { t -> set { it.copy(weatherCity = t.trim()) } })
                }
            }
        }
        item { ToggleCard("设备状态", a.device, "电量、网络") { v -> set { it.copy(device = v) } } }
        item { ToggleCard("主动提问", a.askUser, "信息不足时给你选项") { v -> set { it.copy(askUser = v) } } }
        item {
            ToggleCard("日程提醒", a.calendar, "写入系统日历并提醒") { v ->
                if (v) {
                    perms.request(Manifest.permission.WRITE_CALENDAR) {
                        perms.request(Manifest.permission.READ_CALENDAR) { set { it.copy(calendar = true) } }
                    }
                } else {
                    set { it.copy(calendar = false) }
                }
            }
        }
        item { SectionTitle("限制") }
        item {
            ItemCard("工具轮数上限", "${a.maxToolRounds} 轮") {
                overlays.pick("工具轮数上限", listOf(4, 8, 16, 32, 64).map { it to "$it 轮" }, a.maxToolRounds) { v -> set { it.copy(maxToolRounds = v) } }
            }
        }
        item {
            ItemCard("历史消息条数", "${a.historyLimit} 条") {
                overlays.pick("每次带的历史", listOf(20, 50, 100, 200, 500, 2000).map { it to "$it 条" }, a.historyLimit) { v -> set { it.copy(historyLimit = v) } }
            }
        }
        item {
            ItemCard("最大输出", "${a.maxOutputTokens} token") {
                overlays.pick("最大输出 token", listOf(2048, 4096, 8192, 16384, 32768, 65536).map { it to "$it" }, a.maxOutputTokens) { v ->
                    set { it.copy(maxOutputTokens = v) }
                }
            }
        }
    }
}

@Composable
fun MemoryPage(overlays: Overlays) {
    val memories by remember { app.db.memories().observeAll().catch { notify("读取记忆失败") } }.collectAsState(emptyList())
    val scope = rememberCoroutineScope()
    fun write(block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                notify("记忆保存失败，请检查存储空间")
            }
        }
    }
    Page("长期记忆") {
        if (memories.isEmpty()) item { Hint("还没有记忆。对 AI 说「记住我喜欢…」即可添加") }
        memories.forEach { m ->
            item {
                ItemCard(m.text, "#${m.id}") {
                    overlays.menu(null, listOf(
                        MenuItem("编辑") {
                            overlays.input(TextRequest("编辑记忆", initial = m.text) { t ->
                                write { app.db.memories().update(m.copy(text = t.trim())) }
                            })
                        },
                        MenuItem("删除", danger = true) { write { app.db.memories().delete(m.id) } },
                    ))
                }
            }
        }
        item {
            ItemCard("添加记忆", icon = WIcons.Plus) {
                overlays.input(TextRequest("关于你的一条信息", hint = "例如：我住在杭州") { t ->
                    if (t.isNotBlank()) write { app.db.memories().add(MemoryEntity(text = t.trim())) }
                })
            }
        }
        if (memories.isNotEmpty()) {
            item {
                ActionButton("清空全部记忆", danger = true) {
                    overlays.confirm("清空全部 ${memories.size} 条记忆？", yes = "清空", danger = true) {
                        write { app.db.memories().clear() }
                    }
                }
            }
        }
    }
}

@Composable
fun PersonaPage(overlays: Overlays) {
    val s by app.settings.state.collectAsState()
    fun edit(id: String, f: (Persona) -> Persona) = upd { st -> st.copy(personas = st.personas.map { if (it.id == id) f(it) else it }) }
    Page("角色与提示词") {
        item { Hint("角色提示词会放在系统提示最前面；手表显示规则会自动附加") }
        s.personas.forEach { p ->
            item {
                ItemCard(p.name, p.prompt.take(40), selected = p.id == s.personaId) {
                    overlays.menu(p.name, listOfNotNull(
                        MenuItem("使用这个角色") { upd { it.copy(personaId = p.id) } },
                        MenuItem("改名") {
                            overlays.input(TextRequest("角色名", initial = p.name) { t -> if (t.isNotBlank()) edit(p.id) { it.copy(name = t.trim()) } })
                        },
                        MenuItem("编辑提示词") {
                            overlays.input(TextRequest("提示词", initial = p.prompt) { t -> edit(p.id) { it.copy(prompt = t) } })
                        },
                        if (s.personas.size > 1) MenuItem("删除", danger = true) {
                            upd { st ->
                                val rest = st.personas.filter { it.id != p.id }
                                st.copy(personas = rest, personaId = if (st.personaId == p.id) rest.first().id else st.personaId)
                            }
                        } else null,
                    ))
                }
            }
        }
        item {
            ItemCard("新建角色", icon = WIcons.Plus) {
                overlays.input(TextRequest("角色名") { name ->
                    if (name.isBlank()) return@TextRequest
                    overlays.input(TextRequest("「$name」的提示词", hint = "你是…") { prompt ->
                        val id = UUID.randomUUID().toString().take(8)
                        upd { it.copy(personas = it.personas + Persona(id, name.trim(), prompt), personaId = id) }
                    })
                })
            }
        }
    }
}

@Composable
fun PhrasesPage(overlays: Overlays) {
    val s by app.settings.state.collectAsState()
    Page("快捷短语") {
        s.quickPhrases.forEachIndexed { i, ph ->
            item {
                ItemCard(ph) {
                    overlays.listItemMenu(
                        ph,
                        onEdit = {
                            overlays.input(TextRequest("编辑短语", initial = ph) { t ->
                                if (t.isNotBlank()) upd { it.copy(quickPhrases = it.quickPhrases.toMutableList().also { l -> l[i] = t.trim() }) }
                            })
                        },
                        onUp = if (i > 0) ({ upd { it.copy(quickPhrases = it.quickPhrases.moveUp(i)) } }) else null,
                        onDelete = { upd { it.copy(quickPhrases = it.quickPhrases.filterIndexed { j, _ -> j != i }) } },
                    )
                }
            }
        }
        item {
            ItemCard("添加短语", icon = WIcons.Plus) {
                overlays.input(TextRequest("新短语") { t -> if (t.isNotBlank()) upd { it.copy(quickPhrases = it.quickPhrases + t.trim()) } })
            }
        }
    }
}
