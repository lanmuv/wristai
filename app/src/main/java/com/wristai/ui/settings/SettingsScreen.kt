package com.wristai.ui.settings

import kotlinx.coroutines.flow.catch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.PositionIndicator
import com.wristai.BuildConfig
import com.wristai.WristApp
import com.wristai.data.settings.SearchMode
import com.wristai.llm.Caps
import com.wristai.search.SearchClient
import com.wristai.ui.common.ItemCard
import com.wristai.ui.common.LocalOverlays
import com.wristai.ui.common.LocalSettings
import com.wristai.ui.common.PageTitle
import com.wristai.ui.common.WIcons
import com.wristai.ui.common.crownScroll
import com.wristai.voice.VoicePlatforms
import com.wristai.web.WebEngine

/** 设置首页（聊天页左滑进入），各项点进去是全屏二级页 */
@Composable
fun SettingsScreen(active: () -> Boolean) {
    val app = WristApp.instance
    val s = LocalSettings.current
    val overlays = LocalOverlays.current
    val memCount by remember { app.db.memories().observeAll().catch { notify("读取记忆失败") } }.collectAsState(emptyList())
    val state = rememberScalingLazyListState(initialCenterItemIndex = 0)
    // 从系统的安装、卸载页面回来时更新
    var engineReady by remember { mutableStateOf(WebEngine.isReady()) }
    LifecycleResumeEffect(Unit) {
        engineReady = WebEngine.isReady()
        onPauseOrDispose {}
    }

    Box(Modifier.fillMaxSize()) {
        ScalingLazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .crownScroll(state) { active() && overlays.isEmpty },
            state = state,
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 30.dp, bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            autoCentering = null,
            rotaryScrollableBehavior = null,
        ) {
            item { PageTitle("设置") }
            item {
                ItemCard("模型服务", "${s.provider?.name ?: "未配置"} · ${s.model}", icon = WIcons.Spark) {
                    overlays.push { ProvidersPage(overlays) }
                }
            }
            item {
                ItemCard("用手机填 Key", "扫码在手机上粘贴", icon = WIcons.Phone) { overlays.push { close -> PhonePage(keys = true, close = close) } }
            }
            item {
                ItemCard("思考强度", s.effort.label, icon = WIcons.Brain) { Pickers.effort(overlays) }
            }
            item {
                val p = s.provider
                val sub = when {
                    s.search.mode == SearchMode.OFF -> "关闭搜索"
                    p != null && Caps.nativeSearch(p) && s.search.mode != SearchMode.CLIENT -> "${s.search.mode.label} · ${Caps.nativeSearchName(p)}"
                    SearchClient.configured(s) -> "${s.search.mode.label} · ${SearchClient.active(s)?.label}"
                    else -> "${s.search.mode.label} · 当前模型无原生搜索"
                }
                ItemCard("联网搜索", sub, icon = WIcons.Globe) { overlays.push { SearchPage(overlays) } }
            }
            item {
                val a = s.agent
                val on = listOf(a.followUps, a.compress, a.memory, a.runJs, a.fetchUrl, a.time, a.weather, a.device, a.askUser, a.calendar, a.makePages).count { it }
                ItemCard("Agent 功能", "已开启 $on 项", icon = WIcons.Bolt) { overlays.push { AgentPage(overlays) } }
            }
            item {
                ItemCard("网页内核", if (engineReady) "腕上浏览器 · 可打开链接" else "未安装", icon = WIcons.Globe) { overlays.push { WebEnginePage(overlays) } }
            }
            item {
                ItemCard("做好的网页", "AI 做的小工具和小游戏", icon = WIcons.File) { overlays.push { MadePagesPage(overlays) } }
            }
            item {
                ItemCard("长期记忆", "${memCount.size} 条", icon = WIcons.Brain) { overlays.push { MemoryPage(overlays) } }
            }
            item {
                val stt = VoicePlatforms.byId(s.voice.stt)?.name ?: "-"
                val tts = VoicePlatforms.byId(s.voice.tts)?.name ?: "-"
                ItemCard("语音", "识别 $stt · 朗读 $tts", icon = WIcons.Mic) { overlays.push { VoicePage(overlays) } }
            }
            item {
                ItemCard("角色与提示词", s.persona.name, icon = WIcons.Spark) { overlays.push { PersonaPage(overlays) } }
            }
            item {
                ItemCard("快捷短语", "${s.quickPhrases.size} 条", icon = WIcons.Bolt) { overlays.push { PhrasesPage(overlays) } }
            }
            item {
                ItemCard("外观", com.wristai.ui.theme.Palettes.getOrNull(s.ui.palette)?.name, icon = WIcons.Eye) {
                    overlays.push { AppearancePage(overlays) }
                }
            }
            item {
                ItemCard("通用", "亮屏、后台、通知、表冠", icon = WIcons.Tune) { overlays.push { GeneralPage(overlays) } }
            }
            item {
                ItemCard("用量统计", "每天、每个模型用了多少 token", icon = WIcons.Chart) { overlays.push { UsagePage(overlays) } }
            }
            item {
                ItemCard("备份与恢复", "导出 / 导入设置", icon = WIcons.Copy) { overlays.push { BackupPage(overlays) } }
            }
            item {
                ItemCard("关于与更新", "版本 ${BuildConfig.VERSION_NAME}", icon = WIcons.Check) { overlays.push { AboutPage(overlays) } }
            }
        }
        PositionIndicator(scalingLazyListState = state)
    }
}
