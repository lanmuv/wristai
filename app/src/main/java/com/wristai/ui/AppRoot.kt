package com.wristai.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
import com.wristai.WristApp
import com.wristai.llm.LlmException
import com.wristai.ui.chat.ChatScreen
import com.wristai.ui.common.LocalOverlays
import com.wristai.ui.common.LocalSettings
import com.wristai.ui.common.OverlayLayer
import com.wristai.ui.common.Overlays
import com.wristai.ui.sessions.SessionsScreen
import com.wristai.ui.settings.SettingsScreen
import com.wristai.ui.settings.UpdateReminder
import com.wristai.ui.theme.WristTheme
import com.wristai.ui.voice.VoiceOverlay
import com.wristai.web.WebEngine
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

/** 三页横向导航：0 会话列表（右滑进入）· 1 聊天（默认）· 2 设置（左滑进入） */
@Composable
fun AppRoot(permissions: Permissions, files: FilePicker, shared: MutableStateFlow<SharedText?>) {
    val app = WristApp.instance
    val settings by app.settings.state.collectAsState()
    val warning by app.settings.warning.collectAsState()
    LaunchedEffect(warning) {
        warning?.let { android.widget.Toast.makeText(app, it, android.widget.Toast.LENGTH_LONG).show() }
    }
    val overlays = remember { Overlays() }
    val mic by app.voice.mic.collectAsState()

    WristTheme(settings.ui.palette, settings.ui.fontScale) {
        CompositionLocalProvider(
            LocalSettings provides settings,
            LocalOverlays provides overlays,
            LocalPermissions provides permissions,
            LocalFilePicker provides files,
            LocalUriHandler provides rememberLinks(),
        ) {
            val pager = rememberPagerState(initialPage = 1) { 3 }
            val scope = rememberCoroutineScope()

            Box(Modifier.fillMaxSize().background(Color.Black)) {
                HorizontalPager(
                    state = pager,
                    modifier = Modifier.fillMaxSize(),
                    beyondViewportPageCount = 1,
                    userScrollEnabled = overlays.isEmpty,
                ) { page ->
                    // 传函数而不是值：左右翻页开始和结束时，三个页面都不用重组
                    val active = remember(page) { { pager.currentPage == page && !pager.isScrollInProgress } }
                    when (page) {
                        0 -> SessionsScreen(active) { scope.launch { pager.animateScrollToPage(1) } }
                        1 -> ChatScreen(active)
                        else -> SettingsScreen(active)
                    }
                }
                if (settings.ui.showTime && overlays.isEmpty) {
                    // 时间下面垫一层渐变，滚上来的文字淡出，不和时间叠在一起
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(34.dp)
                            .background(Brush.verticalGradient(listOf(Color.Black, Color.Black.copy(alpha = 0.85f), Color.Transparent))),
                    )
                    TimeText()
                }
                OverlayLayer(overlays)
                VoiceOverlay(mic, onFinish = { app.voice.finishListening() }, onCancel = { app.voice.cancelListening() })
                ToastHost()
            }

            // 子页面回到聊天页；在聊天页按返回则交给系统（退出）
            BackHandler(enabled = overlays.isEmpty && pager.currentPage != 1) {
                scope.launch { pager.animateScrollToPage(1) }
            }

            // 切换会话 / 新对话后回到聊天页
            val sid by app.engine.sessionId.collectAsState()
            LaunchedEffect(sid) { if (pager.currentPage != 1) pager.animateScrollToPage(1) }

            // 别的应用选中或分享过来的文字
            LaunchedEffect(Unit) {
                shared.filterNotNull().collect {
                    shared.value = null
                    overlays.clear()
                    Incoming.show(overlays, it)
                }
            }
            UpdateReminder(overlays)

            LaunchedEffect(Unit) {
                if (settings.voice.autoListen && overlays.isEmpty && shared.value == null) {
                    delay(400)
                    Actions.voiceAsk(overlays, permissions)
                }
            }
        }
    }
}

/** 点回答和来源里的链接：装了网页内核就在手表上打开，否则和以前一样交给系统 */
@Composable
private fun rememberLinks(): UriHandler {
    val activity = LocalContext.current as ComponentActivity
    val system = LocalUriHandler.current
    return remember(activity, system) {
        object : UriHandler {
            override fun openUri(uri: String) {
                if (!WebEngine.isReady()) return system.openUri(uri)
                val app = WristApp.instance
                app.appScope.launch {
                    try {
                        WebEngine.browse(activity, uri) { app.engine.notify("正在打开网页…") }
                    } catch (e: LlmException) {
                        app.engine.notify(e.message ?: "网页打不开")
                    }
                }
            }
        }
    }
}

@Composable
private fun ToastHost() {
    val engine = WristApp.instance.engine
    var text by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        engine.notice.collect { msg ->
            text = msg
            delay(2600L + (msg.length - 30).coerceAtLeast(0) * 70)
            if (text == msg) text = null
        }
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        AnimatedVisibility(text != null, enter = fadeIn(), exit = fadeOut()) {
            Text(
                text.orEmpty(),
                fontSize = 12.sp,
                textAlign = TextAlign.Center,
                color = Color.White,
                modifier = Modifier
                    .padding(bottom = 28.dp, start = 30.dp, end = 30.dp)
                    .widthIn(max = 190.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xE6303438))
                    .padding(horizontal = 12.dp, vertical = 7.dp),
            )
        }
    }
}
