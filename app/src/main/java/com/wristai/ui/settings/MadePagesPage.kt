package com.wristai.ui.settings

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.wristai.llm.LlmException
import com.wristai.ui.common.Hint
import com.wristai.ui.common.ItemCard
import com.wristai.ui.common.MenuItem
import com.wristai.ui.common.Overlays
import com.wristai.ui.common.Page
import com.wristai.ui.common.confirm
import com.wristai.ui.common.menu
import com.wristai.ui.sessions.timeLabel
import com.wristai.web.Pages
import com.wristai.web.WebEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** AI 做过的网页 */
@Composable
fun MadePagesPage(overlays: Overlays) {
    val activity = LocalContext.current as ComponentActivity
    var version by remember { mutableStateOf(0) }
    val pages by produceState<List<Pages.Made>?>(null, version) { value = withContext(Dispatchers.IO) { Pages.all(activity) } }
    Page("做好的网页") {
        val all = pages ?: return@Page
        if (all.isEmpty()) item { Hint("还没有网页。对 AI 说「做一个番茄钟」试试") }
        all.forEach { page ->
            item {
                ItemCard(page.title, timeLabel(page.time), onLongClick = {
                    overlays.menu(page.title, listOf(
                        MenuItem("删除", danger = true) {
                            overlays.confirm("删除「${page.title}」？", yes = "删除", danger = true) {
                                Pages.delete(activity, page.id)
                                version++
                            }
                        },
                    ))
                }) { openMadePage(activity, overlays, page.id) }
            }
        }
        if (all.isNotEmpty()) item { Hint("长按可以删除，最多保留最近 60 个") }
    }
}

/** 用腕上浏览器打开。没装或者太旧时带到安装页面 */
fun openMadePage(activity: ComponentActivity, overlays: Overlays, id: String) {
    val installed = WebEngine.installedVersion()
    if (installed == null || installed < WebEngine.HTML_VERSION) {
        notify(if (installed == null) "装上腕上浏览器才能打开网页" else "腕上浏览器太旧，更新后才能打开")
        overlays.push { WebEnginePage(overlays) }
        return
    }
    app.appScope.launch {
        val html = withContext(Dispatchers.IO) { Pages.read(activity, id) } ?: return@launch notify("这个网页已经删掉了")
        try {
            WebEngine.show(activity, Pages.titleOf(html), html) { notify("正在打开网页…") }
        } catch (e: LlmException) {
            notify(e.message ?: "网页打不开")
        }
    }
}
