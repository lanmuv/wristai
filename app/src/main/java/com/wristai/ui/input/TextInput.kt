package com.wristai.ui.input

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.icu.text.BreakIterator
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.method.PasswordTransformationMethod
import android.util.TypedValue
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.ColorUtils
import androidx.wear.compose.material.Icon
import androidx.wear.compose.material.Text
import com.wristai.WristApp
import com.wristai.ui.LocalPermissions
import com.wristai.ui.common.Overlays
import com.wristai.ui.common.RoundButton
import com.wristai.ui.common.WIcons
import com.wristai.ui.theme.LocalPalette
import com.wristai.ui.theme.WColors
import kotlinx.coroutines.delay
import kotlin.math.sqrt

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

private fun clipboardText(ctx: Context): String {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val clip = cm.primaryClip ?: return ""
    return (0 until clip.itemCount).joinToString("") { clip.getItemAt(it).coerceToText(ctx)?.toString().orEmpty() }
}

@Composable
fun TextInputScreen(req: TextRequest, close: () -> Unit) {
    var value by remember { mutableStateOf(TextFieldValue(req.initial, TextRange(req.initial.length))) }
    var ascii by remember { mutableStateOf(req.ascii) }
    var reveal by remember { mutableStateOf(!req.secret) }
    val ctx = LocalContext.current
    val voice = WristApp.instance.voice
    val perms = LocalPermissions.current

    /** 在光标处插入（系统输入法和内置键盘共用） */
    fun insert(s: String) {
        val t = value.text
        val start = value.selection.min.coerceIn(0, t.length)
        val end = value.selection.max.coerceIn(0, t.length)
        val nt = t.substring(0, start) + s + t.substring(end)
        value = TextFieldValue(nt, TextRange(start + s.length))
    }

    fun backspace() {
        val t = value.text
        val start = value.selection.min.coerceIn(0, t.length)
        val end = value.selection.max.coerceIn(0, t.length)
        value = when {
            start != end -> TextFieldValue(t.substring(0, start) + t.substring(end), TextRange(start))
            start > 0 -> {
                val chars = BreakIterator.getCharacterInstance().apply { setText(t) }
                val from = chars.preceding(start)
                val to = chars.following(from)
                TextFieldValue(t.removeRange(from, to), TextRange(from))
            }
            else -> value
        }
    }

    fun paste() {
        val clip = clipboardText(ctx).let { if (req.secret || ascii) it.trim() else it }
        if (clip.isEmpty()) WristApp.instance.engine.notify("剪贴板是空的") else insert(clip)
    }

    fun dictate() = perms.request(Manifest.permission.RECORD_AUDIO) {
        voice.startListening { r -> if (r.isNotBlank()) insert(r) }
    }

    fun submit() {
        req.onDone(value.text)
        close()
    }

    if (ascii) {
        AsciiLayout(
            req = req,
            value = value,
            reveal = reveal,
            onToggleReveal = { reveal = !reveal },
            onKey = ::insert,
            onDelete = ::backspace,
            onClear = { value = TextFieldValue("") },
            onPaste = ::paste,
            onMic = ::dictate,
            onSystemKeyboard = { ascii = false },
            onCancel = close,
            onDone = ::submit,
        )
    } else {
        ImeLayout(
            req = req,
            value = value,
            onValue = { value = it },
            reveal = reveal,
            onToggleReveal = { reveal = !reveal },
            onPaste = ::paste,
            onMic = ::dictate,
            onAscii = { ascii = true },
            onCancel = close,
            onDone = ::submit,
        )
    }
}

/** 系统输入法模式：输入框和按钮都放在圆屏中部，避开四角 */
@Composable
private fun ImeLayout(
    req: TextRequest,
    value: TextFieldValue,
    onValue: (TextFieldValue) -> Unit,
    reveal: Boolean,
    onToggleReveal: () -> Unit,
    onPaste: () -> Unit,
    onMic: () -> Unit,
    onAscii: () -> Unit,
    onCancel: () -> Unit,
    onDone: () -> Unit,
) {
    val p = LocalPalette.current
    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 22.dp, vertical = 30.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(req.title, fontSize = 12.sp, color = p.accent, maxLines = 1)
        Spacer(Modifier.height(6.dp))
        ImeField(
            value = value,
            onValue = onValue,
            reveal = reveal,
            secret = req.secret,
            hint = req.hint,
            accent = p.accent.toArgb(),
            // 按钮先占位置，字多时输入框只用剩下的高度，自己滚动
            modifier = Modifier
                .weight(1f, fill = false)
                .fillMaxWidth()
                .heightIn(min = 44.dp, max = 110.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0xFF1F2328))
                .padding(horizontal = 10.dp, vertical = 8.dp),
        )
        if (req.secret && reveal && value.text.length > 8) KeyPreview(value.text)
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundButton(WIcons.Close, "取消", size = 34.dp, onClick = onCancel)
            RoundButton(WIcons.Paste, "粘贴", size = 34.dp, onClick = onPaste)
            RoundButton(WIcons.Mic, "语音输入", size = 34.dp, onClick = onMic)
            RoundButton(WIcons.Letters, "内置英文键盘", size = 34.dp, onClick = onAscii)
            if (req.secret) RoundButton(WIcons.Eye, "显示", size = 34.dp, onClick = onToggleReveal)
        }
        Spacer(Modifier.height(8.dp))
        RoundButton(WIcons.Check, "确定", size = 40.dp, filled = true, onClick = onDone)
    }
}

/** 能把「仅移动光标」也报出来的 EditText（TextWatcher 只管文字变化） */
private class ImeEditText(ctx: Context) : EditText(ctx) {
    // 父类构造期间就会回调 onSelectionChanged，此时字段还没初始化，所以用可空类型
    var onSelection: (() -> Unit)? = null

    override fun onSelectionChanged(selStart: Int, selEnd: Int) {
        super.onSelectionChanged(selStart, selEnd)
        onSelection?.invoke()
    }
}

/**
 * 系统输入法输入框：用原生 EditText 而不是 Compose BasicTextField。
 * 部分手表输入法删字发的是 DEL 按键事件，BasicTextField 处理按键删字后不把新文本 / 光标回报给输入法，
 * 输入法自己的预览一直显示删之前的内容；EditText 与输入法的交互和其他应用一致。
 */
@Composable
private fun ImeField(
    value: TextFieldValue,
    onValue: (TextFieldValue) -> Unit,
    reveal: Boolean,
    secret: Boolean,
    hint: String,
    accent: Int,
    modifier: Modifier,
) {
    val currentOnValue by rememberUpdatedState(onValue)
    val density = LocalDensity.current
    var view by remember { mutableStateOf<ImeEditText?>(null) }
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            ImeEditText(ctx).apply {
                background = null
                setPadding(0, 0, 0, 0)
                gravity = Gravity.TOP or Gravity.START
                setTextColor(android.graphics.Color.WHITE)
                setHintTextColor(WColors.textFaint.toArgb())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                this.hint = hint
                highlightColor = ColorUtils.setAlphaComponent(accent, 0x66)
                textCursorDrawable = GradientDrawable().apply {
                    setColor(accent)
                    setSize(with(density) { 2.dp.roundToPx() }, 0)
                }
                // 多行排版，但告诉输入法的类型不带 MULTI_LINE，输入法才显示「完成」键而不是换行
                isSingleLine = false
                setRawInputType(InputType.TYPE_CLASS_TEXT or if (secret) InputType.TYPE_TEXT_VARIATION_PASSWORD else 0)
                imeOptions = EditorInfo.IME_ACTION_DONE
                setText(value.text)
                setSelection(value.selection.min.coerceIn(0, length()), value.selection.max.coerceIn(0, length()))
                fun report() = currentOnValue(TextFieldValue(text.toString(), TextRange(selectionStart.coerceAtLeast(0), selectionEnd.coerceAtLeast(0))))
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                    override fun afterTextChanged(s: Editable?) = report()
                })
                onSelection = ::report
                // 输入法「完成」：收起键盘，回到本页再点确定
                setOnEditorActionListener { v, actionId, _ ->
                    if (actionId == EditorInfo.IME_ACTION_DONE) {
                        ctx.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(v.windowToken, 0)
                        true
                    } else {
                        false
                    }
                }
                view = this
            }
        },
        update = { et ->
            // 粘贴 / 语音输入等从外部改了内容时同步进来；内容相同则不动，避免打断输入法的组字
            if (et.text.toString() != value.text) {
                et.setText(value.text)
            }
            val s = value.selection.min.coerceIn(0, et.length())
            val e = value.selection.max.coerceIn(0, et.length())
            if (et.selectionStart != s || et.selectionEnd != e) et.setSelection(s, e)
            val tm = if (reveal) null else PasswordTransformationMethod.getInstance()
            if (et.transformationMethod !== tm) {
                et.transformationMethod = tm
                et.setSelection(s, e)
            }
        },
    )
    val ctx = LocalContext.current
    LaunchedEffect(Unit) {
        delay(250)
        view?.let { et ->
            et.requestFocus()
            ctx.getSystemService(InputMethodManager::class.java)?.showSoftInput(et, InputMethodManager.SHOW_IMPLICIT)
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            view?.let { et -> ctx.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(et.windowToken, 0) }
        }
    }
}

@Composable
private fun KeyPreview(text: String) {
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

/** 一行按键：label 为显示文字，weight 为相对宽度 */
private class K(val label: String, val weight: Float = 1f, val icon: ImageVector? = null, val dark: Boolean = false, val long: (() -> Unit)? = null, val tap: () -> Unit)

/**
 * 内置英文键盘（全屏）。圆屏每一行可用宽度不同：按该行中心离圆心的距离算出弦长，
 * 行宽 = 弦长 × 0.9，所以不会被圆角挡住；所有行等高。
 */
@Composable
private fun AsciiLayout(
    req: TextRequest,
    value: TextFieldValue,
    reveal: Boolean,
    onToggleReveal: () -> Unit,
    onKey: (String) -> Unit,
    onDelete: () -> Unit,
    onClear: () -> Unit,
    onPaste: () -> Unit,
    onMic: () -> Unit,
    onSystemKeyboard: () -> Unit,
    onCancel: () -> Unit,
    onDone: () -> Unit,
) {
    var page by remember { mutableStateOf(0) } // 0 小写 1 大写 2 符号
    val p = LocalPalette.current
    fun chars(s: String) = s.map { c -> K(c.toString()) { onKey(c.toString()) } }
    val letters = when (page) {
        2 -> listOf("1234567890", "!@#$%^&*()", "~`=+[]{}|\\", ";:'\",<>?")
        1 -> listOf("1234567890", "QWERTYUIOP", "ASDFGHJKL", "ZXCVBNM")
        else -> listOf("1234567890", "qwertyuiop", "asdfghjkl", "zxcvbnm")
    }
    val rows: List<List<K>> = listOf(
        chars(letters[0]),
        chars(letters[1]),
        chars(letters[2]),
        listOf(K("大小写", 1.4f, icon = if (page == 1) WIcons.ShiftOn else WIcons.Shift, dark = true) { page = if (page == 1) 0 else 1 }) +
            chars(letters[3]) +
            listOf(K("⌫", 1.4f, icon = WIcons.Del, dark = true, long = onClear, tap = onDelete)),
        listOf(K(if (page == 2) "abc" else "#+=", 1.5f, dark = true) { page = if (page == 2) 0 else 2 }) +
            chars("-_./:") + listOf(K("空格", 2f, icon = WIcons.Space, dark = true) { onKey(" ") }),
        listOf(
            K("取消", 1f, icon = WIcons.Close, dark = true, tap = onCancel),
            K("粘贴", 1f, icon = WIcons.Paste, dark = true, tap = onPaste),
            K("语音", 1f, icon = WIcons.Mic, dark = true, tap = onMic),
            K("换成系统输入法", 1f, icon = WIcons.Keyboard, dark = true, tap = onSystemKeyboard),
            K("确定", 1.3f, icon = WIcons.Check, tap = onDone),
        ),
    )

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val d = minOf(maxWidth, maxHeight)
        val r = d / 2
        val fieldTop = d * 0.11f
        val fieldH = d * 0.15f
        val rowsTop = d * 0.28f
        val rowH = d * 0.103f
        /** y 处（离顶部）的可用行宽 */
        fun chordAt(y: Dp): Dp {
            val dy = (y - r).value
            val half = sqrt((r.value * r.value - dy * dy).coerceAtLeast(0f))
            return (half * 2 * 0.9f).dp
        }

        // 输入框
        val fieldW = chordAt(fieldTop)
        val scroll = rememberScrollState()
        var cursorTop by remember { mutableStateOf(0) }
        LaunchedEffect(cursorTop) { scroll.scrollTo(cursorTop) }
        Column(
            Modifier
                .fillMaxWidth()
                .padding(top = fieldTop),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                Modifier
                    .width(fieldW)
                    .height(fieldH)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF1F2328))
                    .clickable(enabled = req.secret, onClick = onToggleReveal)
                    .padding(horizontal = 8.dp, vertical = 4.dp)
                    .verticalScroll(scroll),
            ) {
                val shown = if (reveal) value.text else "•".repeat(value.text.length)
                val selection = value.selection
                Text(
                    buildAnnotatedString {
                        when {
                            shown.isEmpty() -> append(req.hint.ifEmpty { req.title })
                            selection.collapsed -> {
                                append(shown.substring(0, selection.start))
                                append("▏")
                                append(shown.substring(selection.start))
                            }
                            else -> {
                                append(shown)
                                addStyle(SpanStyle(background = p.accent.copy(alpha = 0.5f)), selection.min, selection.max)
                            }
                        }
                    },
                    onTextLayout = { cursorTop = it.getCursorRect(selection.min).top.toInt() },
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    color = if (shown.isEmpty()) WColors.textFaint else Color.White,
                )
            }
        }

        // 键盘行
        rows.forEachIndexed { i, keys ->
            val top = rowsTop + rowH * i
            // 取该行离圆心更远的那条边计算弦长，保证整行都在圆内
            val edge = if (top + rowH / 2 > r) top + rowH else top
            val w = chordAt(edge)
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = top)
                    .height(rowH),
                horizontalArrangement = Arrangement.Center,
            ) {
                Row(Modifier.width(w).fillMaxHeight().padding(vertical = 1.5.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    keys.forEach { k -> KeyCell(k, Modifier.weight(k.weight), accent = p.accent) }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun KeyCell(k: K, modifier: Modifier, accent: Color) {
    val primary = k.label == "确定"
    Box(
        modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(6.dp))
            .background(
                when {
                    primary -> accent
                    k.dark -> Color(0xFF2E333A)
                    else -> LocalPalette.current.surface
                },
            )
            .combinedClickable(onClick = k.tap, onLongClick = k.long),
        contentAlignment = Alignment.Center,
    ) {
        if (k.icon != null) {
            Icon(k.icon, k.label, Modifier.size(17.dp), tint = if (primary) Color.Black else Color.White)
        } else {
            Text(k.label, fontSize = if (k.label.length > 1) 10.sp else 13.sp, color = Color.White, maxLines = 1)
        }
    }
}
