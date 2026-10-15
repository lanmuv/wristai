package com.wristai.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.wristai.WristApp
import com.wristai.data.settings.AppSettings
import com.wristai.data.settings.Effort
import com.wristai.data.settings.SearchMode
import com.wristai.llm.Caps
import com.wristai.ui.Actions
import com.wristai.ui.common.ItemCard
import com.wristai.ui.common.Overlays
import com.wristai.ui.common.Page
import com.wristai.ui.common.Pill
import com.wristai.ui.common.SectionTitle
import com.wristai.ui.common.WIcons
import com.wristai.ui.common.pick
import com.wristai.ui.input.TextRequest
import com.wristai.ui.input.input

/** 点聊天页顶部标题弹出：快速切换模型 / 思考强度 / 联网 / 角色 */
object QuickSwitch {
    fun open(overlays: Overlays, initial: AppSettings) = overlays.push { close -> Content(overlays, close) }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun Content(overlays: Overlays, close: () -> Unit) {
        val app = WristApp.instance
        val s by app.settings.state.collectAsState()
        val sid by app.engine.sessionId.collectAsState()
        Page("快速设置") {
            item {
                ItemCard("模型", "${s.provider?.name ?: "未选择"} · ${s.model}", icon = WIcons.Spark) {
                    Actions.pickModel(overlays, s) { pid, m -> app.settings.update { it.copy(providerId = pid, model = m) } }
                }
            }
            item { SectionTitle("思考强度") }
            item {
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Effort.entries.forEach { e ->
                        Pill(e.label, selected = s.effort == e) { app.settings.update { it.copy(effort = e) } }
                    }
                }
            }
            item {
                val native = s.provider?.let { Caps.nativeSearch(it) } == true
                SectionTitle("联网搜索" + if (native) "（${Caps.nativeSearchName(s.provider!!)}）" else "")
            }
            item {
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SearchMode.entries.forEach { m ->
                        Pill(m.label, selected = s.search.mode == m) { app.settings.update { it.copy(search = it.search.copy(mode = m)) } }
                    }
                }
            }
            item {
                ItemCard("角色", s.persona.name, icon = WIcons.Brain) {
                    overlays.pick("选择角色", s.personas.map { it.id to it.name }, s.personaId) { id ->
                        app.settings.update { it.copy(personaId = id) }
                    }
                }
            }
            item {
                ItemCard("新对话", icon = WIcons.Plus) {
                    app.engine.newSession()
                    close()
                }
            }
            if (sid != 0L) {
                item {
                    ItemCard("重命名会话", icon = WIcons.Keyboard) {
                        overlays.input(TextRequest("会话名称") { t -> app.engine.rename(sid, t) })
                    }
                }
                item {
                    ItemCard("压缩上下文", "把较早的消息总结成摘要，节省 token", icon = WIcons.Bolt) {
                        app.engine.compressNow()
                        close()
                    }
                }
            }
        }
    }
}
