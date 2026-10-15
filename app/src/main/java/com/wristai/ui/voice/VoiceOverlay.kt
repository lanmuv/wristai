package com.wristai.ui.voice

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material.CircularProgressIndicator
import androidx.wear.compose.material.Icon
import androidx.wear.compose.material.Text
import com.wristai.ui.common.WIcons
import com.wristai.ui.theme.LocalAccentBrush
import com.wristai.ui.theme.LocalPalette
import com.wristai.ui.theme.WColors
import com.wristai.voice.MicState

/** 全屏录音界面：音量脉动圆、计时、实时识别文字；点圆圈说完，点空白取消 */
@Composable
fun VoiceOverlay(state: MicState, onFinish: () -> Unit, onCancel: () -> Unit) {
    if (state == MicState.Idle) return
    BackHandler { onCancel() }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0xF0000000))
            .pointerInput(Unit) { detectTapGestures { onCancel() } },
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            when (state) {
                is MicState.Listening -> {
                    val scale by animateFloatAsState(1f + state.level * 0.45f, label = "level")
                    Box(contentAlignment = Alignment.Center) {
                        Box(
                            Modifier
                                .size(86.dp)
                                .scale(scale)
                                .clip(CircleShape)
                                .background(LocalPalette.current.accent.copy(alpha = 0.25f)),
                        )
                        Box(
                            Modifier
                                .size(64.dp)
                                .clip(CircleShape)
                                .background(LocalAccentBrush.current)
                                .clickable { onFinish() },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(WIcons.Mic, "说完了", Modifier.size(30.dp), tint = Color.White)
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        if (state.partial.isNotBlank()) state.partial else "正在听… ${state.elapsedMs / 1000}s",
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 30.dp),
                    )
                    Text("点圆圈结束 · 点空白取消", fontSize = 10.sp, color = WColors.textFaint)
                }
                MicState.Recognizing -> {
                    CircularProgressIndicator(Modifier.size(40.dp), indicatorColor = LocalPalette.current.accent)
                    Spacer(Modifier.height(8.dp))
                    Text("识别中…", fontSize = 13.sp)
                }
                MicState.Idle -> Unit
            }
        }
    }
}
