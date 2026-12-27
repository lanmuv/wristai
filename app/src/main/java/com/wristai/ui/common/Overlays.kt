package com.wristai.ui.common

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.ScalingLazyListScope
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.PositionIndicator
import com.wristai.data.settings.AppSettings
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

val LocalSettings = staticCompositionLocalOf { AppSettings() }

/** 当前页面是否处于最上层（决定表冠焦点） */
val LocalPageActive = compositionLocalOf { true }

val LocalOverlays = staticCompositionLocalOf<Overlays> { error("Overlays 未提供") }

@Immutable
class OverlayEntry(val id: Int, val content: @Composable (close: () -> Unit) -> Unit)

/** 全屏覆盖层栈：二级页面、菜单、确认框、输入框都放这里，右滑或返回键关闭 */
class Overlays {
    val stack = mutableStateListOf<OverlayEntry>()
    private var nextId = 0

    fun push(content: @Composable (close: () -> Unit) -> Unit) {
        stack += OverlayEntry(nextId++, content)
    }

    fun close(id: Int) {
        stack.removeAll { it.id == id }
    }

    fun pop() {
        if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
    }

    fun clear() = stack.clear()

    val isEmpty get() = stack.isEmpty()
}

@Composable
fun OverlayLayer(overlays: Overlays) {
    val entries = overlays.stack.toList()
    entries.forEachIndexed { i, e ->
        key(e.id) {
            val top = i == entries.lastIndex
            CompositionLocalProvider(LocalPageActive provides top) {
                SwipeToClose(enabled = top, onClose = { overlays.close(e.id) }) {
                    e.content { overlays.close(e.id) }
                }
            }
            if (top) BackHandler { overlays.close(e.id) }
        }
    }
}

/** 覆盖层容器：不透明背景、拦截点击穿透、向右拖动超过 30% 宽度即关闭 */
@Composable
fun SwipeToClose(enabled: Boolean, onClose: () -> Unit, content: @Composable () -> Unit) {
    val offset = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val width = with(LocalDensity.current) { maxWidth.toPx() }
        Box(
            Modifier
                .fillMaxSize()
                .offset { IntOffset(offset.value.roundToInt(), 0) }
                .background(Color.Black)
                .pointerInput(Unit) { detectTapGestures { } }
                .draggable(
                    enabled = enabled,
                    orientation = Orientation.Horizontal,
                    state = rememberDraggableState { d ->
                        scope.launch { offset.snapTo((offset.value + d).coerceAtLeast(0f)) }
                    },
                    onDragStopped = { v ->
                        if (offset.value > width * 0.3f || v > 1500f) {
                            offset.animateTo(width)
                            onClose()
                        } else {
                            offset.animateTo(0f)
                        }
                    },
                ),
        ) { content() }
    }
}

/** 标准二级页面：圆屏缩放列表 + 位置指示 + 表冠滚动 */
@Composable
fun Page(title: String? = null, content: ScalingLazyListScope.() -> Unit) {
    val state = rememberScalingLazyListState(initialCenterItemIndex = 0)
    val top = LocalPageActive.current
    Box(Modifier.fillMaxSize()) {
        ScalingLazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .crownScroll(state) { top },
            state = state,
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 30.dp, bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            autoCentering = null,
            rotaryScrollableBehavior = null,
        ) {
            if (title != null) item { PageTitle(title) }
            content()
        }
        PositionIndicator(scalingLazyListState = state)
    }
}

data class MenuItem(val label: String, val danger: Boolean = false, val action: () -> Unit)

fun Overlays.menu(title: String?, items: List<MenuItem>) = push { close ->
    Page(title) {
        items.forEach { m ->
            item {
                ItemCard(m.label, titleColor = if (m.danger) com.wristai.ui.theme.WColors.error else Color.White) {
                    close()
                    m.action()
                }
            }
        }
    }
}

fun Overlays.confirm(text: String, yes: String = "确定", danger: Boolean = false, onYes: () -> Unit) = push { close ->
    Page {
        item { Hint(text) }
        item { ActionButton(yes, danger = danger) { close(); onYes() } }
        item { ActionButton("取消", enabled = true) { close() } }
    }
}

fun <T> Overlays.pick(title: String, options: List<Pair<T, String>>, selected: T?, subtitle: (T) -> String? = { null }, onPick: (T) -> Unit) =
    push { close ->
        Page(title) {
            options.forEach { (value, label) ->
                item {
                    ItemCard(label, subtitle = subtitle(value), selected = value == selected) {
                        close()
                        onPick(value)
                    }
                }
            }
        }
    }
