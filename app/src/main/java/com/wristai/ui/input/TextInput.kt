package com.wristai.ui.input

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material.Text
import com.wristai.WristApp
import com.wristai.ui.common.Overlays
import com.wristai.ui.common.RoundButton
import com.wristai.ui.common.WIcons
import com.wristai.ui.theme.LocalPalette
import com.wristai.ui.theme.WColors
import kotlinx.coroutines.delay

data class TextRequest(
    val title: String,
    val initial: String = "",
    /** API Key 等：默认遮挡显示 */
    val secret: Boolean = false,
    /** 默认打开内置英文键盘（Key / 网址 / 模型名） */
    val ascii: Boolean = false,
    val hint: String = "",
    val onDone: (String) -> Unit,
)

fun Overlays.input(req: TextRequest) = push { close -> TextInputScreen(req, close) }

@Composable
fun TextInputScreen(req: TextRequest, close: () -> Unit) {
    var text by remember { mutableStateOf(req.initial) }
    var ascii by remember { mutableStateOf(req.ascii) }
    var reveal by remember { mutableStateOf(!req.secret) }
    val focus = remember { FocusRequester() }
    val p = LocalPalette.current
    val voice = WristApp.instance.voice

    fun submit() {
        req.onDone(text)
        close()
    }

    Column(
        Modifier
            .fillMaxSize()
            .padding(top = 26.dp, bottom = 10.dp, start = 20.dp, end = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(req.title, fontSize = 12.sp, color = p.accent, maxLines = 1)
        Spacer(Modifier.height(4.dp))
        val fieldModifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp, max = if (ascii) 64.dp else 120.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF1F2328))
            .padding(horizontal = 10.dp, vertical = 8.dp)
        if (ascii) {
            Box(fieldModifier.verticalScroll(rememberScrollState(), reverseScrolling = true)) {
                val shown = if (reveal) text else "•".repeat(text.length)
                Text(
                    if (shown.isEmpty()) req.hint.ifEmpty { " " } else "$shown▏",
                    fontSize = 13.sp,
                    fontFamily = FontFamily.Monospace,
                    color = if (shown.isEmpty()) WColors.textFaint else Color.White,
                )
            }
        } else {
            BasicTextField(
                value = text,
                onValueChange = { text = it },
                textStyle = TextStyle(color = Color.White, fontSize = 14.sp),
                cursorBrush = SolidColor(p.accent),
                visualTransformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(
                    imeAction = ImeAction.Done,
                    keyboardType = if (req.secret) KeyboardType.Password else KeyboardType.Text,
                ),
                modifier = fieldModifier.focusRequester(focus),
                decorationBox = { inner ->
                    Box {
                        if (text.isEmpty() && req.hint.isNotEmpty()) Text(req.hint, fontSize = 13.sp, color = WColors.textFaint)
                        inner()
                    }
                },
            )
            LaunchedEffect(Unit) {
                delay(250)
                runCatching { focus.requestFocus() }
            }
        }
        if (req.secret && reveal && text.length > 8) {
            // 分段显示，方便核对长 Key
            Text(
                text.chunked(4).joinToString(" "),
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                color = WColors.textDim,
                textAlign = TextAlign.Center,
                maxLines = 3,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        Spacer(Modifier.height(6.dp))
        if (ascii) {
            AsciiKeyboard(
                onKey = { text += it },
                onDelete = { if (text.isNotEmpty()) text = text.dropLast(1) },
                onClear = { text = "" },
                modifier = Modifier.weight(1f),
            )
        } else {
            Spacer(Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundButton(WIcons.Close, "取消", size = 34.dp) { close() }
            RoundButton(WIcons.Mic, "语音输入", size = 34.dp) {
                voice.startListening { r -> if (r.isNotBlank()) text += r }
            }
            RoundButton(if (ascii) WIcons.Keyboard else WIcons.Spark, if (ascii) "系统键盘" else "英文键盘", size = 34.dp) {
                ascii = !ascii
            }
            if (req.secret) RoundButton(WIcons.Eye, "显示", size = 34.dp) { reveal = !reveal }
            RoundButton(WIcons.Check, "确定", size = 38.dp, filled = true) { submit() }
        }
    }
}

/** 紧凑英文键盘：输入 API Key、网址、模型名用 */
@Composable
fun AsciiKeyboard(onKey: (String) -> Unit, onDelete: () -> Unit, onClear: () -> Unit, modifier: Modifier = Modifier) {
    var page by remember { mutableStateOf(0) } // 0 小写 1 大写 2 符号
    val rows = when (page) {
        2 -> listOf("1234567890", "!@#$%^&*()", "~`=+[]{}\\|", ";:'\",<>?")
        else -> listOf("1234567890", "qwertyuiop", "asdfghjkl", "zxcvbnm")
    }.map { r -> if (page == 1) r.uppercase() else r }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        rows.forEachIndexed { ri, r ->
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                if (ri == 3) Key(if (page == 1) "⇩" else "⇧", wide = true) { page = if (page == 1) 0 else 1 }
                r.forEach { c -> Key(c.toString()) { onKey(c.toString()) } }
                if (ri == 3) Key("⌫", wide = true, onLongClick = onClear) { onDelete() }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            Key(if (page == 2) "abc" else "#+", wide = true) { page = if (page == 2) 0 else 2 }
            listOf("-", "_", ".", "/", ":").forEach { s -> Key(s) { onKey(s) } }
            Key("空格", wide = true) { onKey(" ") }
        }
    }
}

@Composable
private fun Key(label: String, wide: Boolean = false, onLongClick: (() -> Unit)? = null, onClick: () -> Unit) {
    val p = LocalPalette.current
    Box(
        Modifier
            .width(if (wide) 28.dp else 17.dp)
            .height(24.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(if (wide) Color(0xFF2E333A) else p.surface)
            .then(
                if (onLongClick != null) {
                    Modifier.combinedClickableCompat(onClick, onLongClick)
                } else {
                    Modifier.clickable(onClick = onClick)
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, fontSize = if (label.length > 1) 10.sp else 13.sp, color = Color.White, maxLines = 1)
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
private fun Modifier.combinedClickableCompat(onClick: () -> Unit, onLongClick: () -> Unit) =
    this.combinedClickable(onClick = onClick, onLongClick = onLongClick)
