package com.wristai.ui.common

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material.Icon
import androidx.wear.compose.material.Text
import com.wristai.ui.theme.LocalPalette
import com.wristai.ui.theme.WColors
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sign

/**
 * 表冠滚动：系统每格脉冲可能映射成很大的像素值，这里按设置的灵敏度缩放并限幅，
 * 转多少滚多少，不做惯性，长回答也能精确定位。
 * [active] 为 true 时自动抢焦点（表冠事件只发给有焦点的组件）。
 */
@Composable
fun Modifier.crownScroll(state: ScrollableState, active: Boolean = true, reverse: Boolean = false): Modifier {
    val focus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val ui = LocalSettings.current.ui
    val (factor, maxStep) = when (ui.crownSpeed) {
        0 -> 0.25f to 14.dp
        2 -> 0.6f to 40.dp
        else -> 0.4f to 24.dp
    }
    val maxPx = with(LocalDensity.current) { maxStep.toPx() }
    val dir = (if (reverse) -1f else 1f) * (if (ui.crownReverse) -1f else 1f)
    LaunchedEffect(active) { if (active) runCatching { focus.requestFocus() } }
    return this
        .onRotaryScrollEvent { ev ->
            val d = ev.verticalScrollPixels
            val step = d.sign * min(abs(d) * factor, maxPx) * dir
            scope.launch { state.scrollBy(step) }
            true
        }
        .focusRequester(focus)
        .focusable()
}

/** 列表卡片：支持点击和长按 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Card(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    color: Color = LocalPalette.current.surface,
    padding: PaddingValues = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
    content: @Composable () -> Unit,
) {
    Box(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(color)
            .then(
                if (onClick != null || onLongClick != null) {
                    Modifier.combinedClickable(onClick = { onClick?.invoke() }, onLongClick = onLongClick)
                } else {
                    Modifier
                },
            )
            .padding(padding),
    ) { content() }
}

/** 标题 + 副标题的列表项 */
@Composable
fun ItemCard(
    title: String,
    subtitle: String? = null,
    icon: ImageVector? = null,
    trailing: String? = null,
    selected: Boolean = false,
    titleColor: Color = Color.White,
    onLongClick: (() -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    Card(
        onClick = onClick,
        onLongClick = onLongClick,
        modifier = if (selected) Modifier.border(1.5.dp, LocalPalette.current.accent, RoundedCornerShape(22.dp)) else Modifier,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                Icon(icon, null, Modifier.size(18.dp), tint = LocalPalette.current.accent)
                Spacer(Modifier.width(8.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(title, color = titleColor, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (!subtitle.isNullOrBlank()) {
                    Text(subtitle, color = WColors.textDim, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            if (trailing != null) {
                Spacer(Modifier.width(6.dp))
                Text(trailing, color = LocalPalette.current.accent, fontSize = 12.sp, maxLines = 1)
            }
            if (selected) {
                Spacer(Modifier.width(6.dp))
                Icon(WIcons.Check, null, Modifier.size(16.dp), tint = LocalPalette.current.accent)
            }
        }
    }
}

/** 开关项 */
@Composable
fun ToggleCard(title: String, checked: Boolean, subtitle: String? = null, onChange: (Boolean) -> Unit) {
    Card(onClick = { onChange(!checked) }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, fontSize = 14.sp, maxLines = 2)
                if (!subtitle.isNullOrBlank()) Text(subtitle, color = WColors.textDim, fontSize = 11.sp, maxLines = 3)
            }
            Spacer(Modifier.width(8.dp))
            MiniSwitch(checked)
        }
    }
}

@Composable
fun MiniSwitch(checked: Boolean) {
    val accent = LocalPalette.current.accent
    Box(
        Modifier
            .size(width = 34.dp, height = 20.dp)
            .clip(CircleShape)
            .background(if (checked) accent else Color(0xFF3A3F45)),
        contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .padding(2.dp)
                .size(16.dp)
                .clip(CircleShape)
                .background(if (checked) Color.Black else Color(0xFFBDC1C6)),
        )
    }
}

@Composable
fun SectionTitle(text: String) {
    Text(
        text,
        color = LocalPalette.current.accent,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp, bottom = 2.dp, start = 8.dp),
    )
}

@Composable
fun PageTitle(text: String) {
    Text(
        text,
        fontSize = 16.sp,
        fontWeight = FontWeight.Bold,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 4.dp),
    )
}

@Composable
fun Hint(text: String) {
    Text(
        text,
        color = WColors.textDim,
        fontSize = 11.sp,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp),
    )
}

/** 圆形图标按钮 */
@Composable
fun RoundButton(
    icon: ImageVector,
    desc: String,
    size: Dp = 44.dp,
    filled: Boolean = false,
    color: Color? = null,
    onClick: () -> Unit,
) {
    val p = LocalPalette.current
    val bg = color ?: if (filled) p.accent else p.surface
    Box(
        Modifier
            .size(size)
            .clip(CircleShape)
            .background(bg)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, desc, Modifier.size(size * 0.48f), tint = if (filled || color != null) Color.Black else Color.White)
    }
}

/** 胶囊按钮 */
@Composable
fun Pill(
    text: String,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    icon: ImageVector? = null,
    onClick: () -> Unit,
) {
    val p = LocalPalette.current
    Row(
        modifier
            .heightIn(min = 32.dp)
            .clip(CircleShape)
            .background(if (selected) p.accent else p.surface)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(14.dp), tint = if (selected) Color.Black else p.accent)
            Spacer(Modifier.width(4.dp))
        }
        Text(text, fontSize = 12.sp, color = if (selected) Color.Black else Color.White, maxLines = 2, textAlign = TextAlign.Center)
    }
}

/** 主操作按钮（宽） */
@Composable
fun ActionButton(text: String, danger: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val p = LocalPalette.current
    Box(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .clip(CircleShape)
            .background(
                when {
                    !enabled -> Color(0xFF2A2D31)
                    danger -> Color(0xFF5C1E1E)
                    else -> p.accent
                },
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            color = when {
                !enabled -> WColors.textFaint
                danger -> WColors.error
                else -> Color.Black
            },
        )
    }
}
