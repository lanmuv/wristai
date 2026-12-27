package com.wristai.ui.common

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.abs

/**
 * 表冠总线：在 Activity 层直接截获表冠事件，不经过 Compose 焦点系统
 * （手表系统的焦点分配不可靠，onRotaryScrollEvent 经常收不到事件）。
 *
 * 支持两类输入：
 * - MotionEvent ACTION_SCROLL（旋钮 AXIS_SCROLL，或部分系统映射的 AXIS_VSCROLL）
 * - 方向 / 导航类按键（有些表冠按格发 DPAD_UP/DOWN、NAVIGATE_NEXT/PREVIOUS 等）
 *
 * 最后注册的处于前台的列表接收滚动（覆盖层 > 当前页）。
 */
object CrownBus {
    /** 处理函数：传入「向内容末尾方向」的像素数 */
    private val targets = mutableListOf<Pair<Any, (Float) -> Unit>>()

    /** 最近收到的原始事件（表冠诊断用） */
    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log.asStateFlow()

    @Volatile
    var speed: Int = 1

    @Volatile
    var reverse: Boolean = false

    fun register(owner: Any, handler: (Float) -> Unit) {
        targets.removeAll { it.first === owner }
        targets += owner to handler
    }

    fun unregister(owner: Any) {
        targets.removeAll { it.first === owner }
    }

    private fun record(s: String) {
        _log.value = (listOf(s) + _log.value).take(12)
    }

    private fun factor() = when (speed) {
        0 -> 0.5f
        2 -> 1.8f
        else -> 1f
    }

    private fun dispatch(px: Float): Boolean {
        val t = targets.lastOrNull()?.second ?: return false
        t(px * factor() * if (reverse) -1f else 1f)
        return true
    }

    /** 在 Activity.dispatchGenericMotionEvent 里调用；返回 true 表示已消费 */
    fun onGenericMotion(ev: MotionEvent, vc: ViewConfiguration): Boolean {
        if (ev.action != MotionEvent.ACTION_SCROLL) return false
        val rotary = ev.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)
        val axisScroll = ev.getAxisValue(MotionEvent.AXIS_SCROLL)
        val axisV = ev.getAxisValue(MotionEvent.AXIS_VSCROLL)
        record("滚动 src=0x${Integer.toHexString(ev.source)} SCROLL=${"%.2f".format(axisScroll)} VSCROLL=${"%.2f".format(axisV)}")
        val raw = when {
            axisScroll != 0f -> axisScroll
            axisV != 0f -> axisV
            else -> return false
        }
        // Android 约定：旋钮 / 滚轮正值 = 向上（内容往回），所以取负得到「向末尾」的像素
        if (!rotary && targets.isEmpty()) return false
        return dispatch(-raw * vc.scaledVerticalScrollFactor)
    }

    private val keyStep = mapOf(
        KeyEvent.KEYCODE_DPAD_DOWN to 1,
        KeyEvent.KEYCODE_DPAD_UP to -1,
        KeyEvent.KEYCODE_NAVIGATE_NEXT to 1,
        KeyEvent.KEYCODE_NAVIGATE_PREVIOUS to -1,
        KeyEvent.KEYCODE_SYSTEM_NAVIGATION_DOWN to 1,
        KeyEvent.KEYCODE_SYSTEM_NAVIGATION_UP to -1,
        KeyEvent.KEYCODE_PAGE_DOWN to 1,
        KeyEvent.KEYCODE_PAGE_UP to -1,
    )

    /** 在 Activity.dispatchKeyEvent 里调用 */
    fun onKey(ev: KeyEvent, density: Float): Boolean {
        if (ev.action == KeyEvent.ACTION_DOWN) {
            record("按键 ${KeyEvent.keyCodeToString(ev.keyCode)} src=0x${Integer.toHexString(ev.source)}")
        }
        val dir = keyStep[ev.keyCode] ?: return false
        if (ev.action != KeyEvent.ACTION_DOWN) return targets.isNotEmpty()
        return dispatch(dir * 48f * density)
    }
}

/**
 * 让列表接收表冠滚动。[active] 为 true 时注册为当前目标；传函数是为了左右翻页开始和结束时不用重组整个页面。
 * [reverse]：倒序列表（聊天页）里「向末尾」是往上，需要反向。
 *
 * 表冠一格就是几十个像素，直接跳过去看着一顿一顿的，所以每帧走剩下距离的一部分。
 */
@Composable
fun Modifier.crownScroll(state: ScrollableState, reverse: Boolean = false, active: () -> Boolean): Modifier {
    val ui = LocalSettings.current.ui
    CrownBus.speed = ui.crownSpeed
    CrownBus.reverse = ui.crownReverse
    val maxPx = with(LocalDensity.current) { 120.dp.toPx() }
    val currentState = rememberUpdatedState(state)
    val currentActive = rememberUpdatedState(active)
    val rev = rememberUpdatedState(reverse)
    LaunchedEffect(Unit) {
        snapshotFlow { currentActive.value() }.collectLatest { on ->
            if (!on) return@collectLatest
            val owner = Any()
            val wake = Channel<Unit>(Channel.CONFLATED)
            var left = 0f
            CrownBus.register(owner) { px ->
                val d = px.coerceIn(-maxPx, maxPx) * if (rev.value) -1f else 1f
                // 反方向转时马上掉头，不用先走完剩下的
                left = if (left * d < 0) d else (left + d).coerceIn(-maxPx * 4, maxPx * 4)
                wake.trySend(Unit)
            }
            try {
                while (true) {
                    wake.receive()
                    while (left != 0f) {
                        withFrameNanos { }
                        val step = glideStep(left)
                        left -= step
                        // 到头了
                        if (currentState.value.dispatchRawDelta(step) == 0f) left = 0f
                    }
                }
            } finally {
                CrownBus.unregister(owner)
            }
        }
    }
    return this
}

internal fun glideStep(left: Float): Float = if (abs(left) < 3f) left else left * 0.38f
