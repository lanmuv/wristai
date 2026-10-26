package com.wristai.ui.common

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Velocity

/** 吃掉子元素横向滑到头后剩下的距离和惯性，不让它传给外层的翻页 / 右滑关闭 */
private object ContainHorizontal : NestedScrollConnection {
    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource) = Offset(available.x, 0f)
    override suspend fun onPostFling(consumed: Velocity, available: Velocity) = Velocity(available.x, 0f)
}

/**
 * 表格、代码块等的横向滚动：
 * - 内容放得下时不接管手势，左右滑照常翻页；
 * - 内容超宽时在块内滑动，滑到头也不会带动整个界面翻页。
 */
fun Modifier.horizontalScrollContained(state: ScrollState): Modifier =
    nestedScroll(ContainHorizontal).horizontalScroll(state, enabled = state.maxValue > 0)
