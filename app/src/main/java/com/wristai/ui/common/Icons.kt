package com.wristai.ui.common

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

/** 手绘的 24dp 线性图标（material-icons-core 里没有的那些） */
object WIcons {
    private fun icon(name: String, vararg paths: String, stroke: Boolean = true): ImageVector {
        val b = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
        paths.forEach { d ->
            val nodes = PathParser().parsePathString(d).toNodes()
            if (stroke) {
                b.addPath(
                    nodes,
                    stroke = SolidColor(Color.White),
                    strokeLineWidth = 2f,
                    strokeLineCap = StrokeCap.Round,
                    strokeLineJoin = StrokeJoin.Round,
                )
            } else {
                b.addPath(nodes, fill = SolidColor(Color.White))
            }
        }
        return b.build()
    }

    val Mic = icon("mic", "M12,3a3,3 0,0 1,3 3v6a3,3 0,0 1,-6 0V6a3,3 0,0 1,3 -3z", "M5,11a7,7 0,0 0,14 0", "M12,18v3")
    val Stop = icon("stop", "M7,7h10v10H7z", stroke = false)
    val Keyboard = icon(
        "keyboard", "M3,6h18v12H3z", "M7,10h0.01", "M11,10h0.01", "M15,10h0.01", "M8,14h8",
    )
    /** 小键盘上带 A：换成内置英文键盘 */
    val Letters = icon("letters", "M3,18l4,-12l4,12", "M4.4,14h5.2", "M17.5,11a3.5,3.5 0,1 0,0.01 0z", "M21,11v7")
    val Shift = icon("shift", "M12,4l8,8h-4.5v7h-7v-7H4z")
    val ShiftOn = icon("shiftOn", "M12,4l8,8h-4.5v7h-7v-7H4z", stroke = false)
    val Space = icon("space", "M4,10v5h16v-5")
    val Paste = icon("paste", "M8,5H5v16h14V5h-3", "M9,3h6v4H9z", "M9,12h6", "M9,16h4")
    val File = icon("file", "M6,3h8l5,5v13H6z", "M14,3v5h5")
    val Phone = icon("phone", "M7,3h10v18H7z", "M11,18h2")
    val Chart = icon("chart", "M4,20h16", "M7,16v-5", "M12,16V5", "M17,16v-8")
    val Tune = icon("tune", "M4,8h9", "M17,8h3", "M15,6v4", "M4,16h3", "M11,16h9", "M9,14v4")
    val Send = icon("send", "M4,12l16,-8l-6,16l-3,-7z", "M11,13l9,-9")
    val Speaker = icon("speaker", "M4,9h4l5,-4v14l-5,-4H4z", "M16,9a4,4 0,0 1,0 6", "M19,6a8,8 0,0 1,0 12")
    val Globe = icon("globe", "M12,3a9,9 0,1 0,0.01 0z", "M3,12h18", "M12,3c3,3.5 3,14.5 0,18", "M12,3c-3,3.5 -3,14.5 0,18")
    val Brain = icon("brain", "M9,4a3,3 0,0 0,-3 3a3,3 0,0 0,-2 5a3,3 0,0 0,2 5a3,3 0,0 0,3 3h0V4z", "M15,4a3,3 0,0 1,3 3a3,3 0,0 1,2 5a3,3 0,0 1,-2 5a3,3 0,0 1,-3 3V4z")
    val Copy = icon("copy", "M9,9h11v11H9z", "M5,15H4V4h11v1")
    val Plus = icon("plus", "M12,5v14", "M5,12h14")
    val Back = icon("back", "M15,5l-7,7l7,7")
    val Search = icon("search", "M11,4a7,7 0,1 0,0.01 0z", "M20,20l-4,-4")
    val Spark = icon("spark", "M12,3c0.9,4.6 2.8,6.5 7.4,7.4c-4.6,0.9 -6.5,2.8 -7.4,7.4c-0.9,-4.6 -2.8,-6.5 -7.4,-7.4c4.6,-0.9 6.5,-2.8 7.4,-7.4z", stroke = false)
    val Bolt = icon("bolt", "M13,3L5,13h6l-1,8l8,-10h-6z")
    val Down = icon("down", "M6,9l6,6l6,-6")
    val Check = icon("check", "M5,12l5,5l9,-10")
    val Close = icon("close", "M6,6l12,12", "M18,6L6,18")
    val Eye = icon("eye", "M2,12c3,-6 17,-6 20,0c-3,6 -17,6 -20,0z", "M12,9.5a2.5,2.5 0,1 0,0.01 0z")
    val Del = icon("del", "M9,5h12v14H9l-7,-7z", "M12.5,9.5l5,5", "M17.5,9.5l-5,5")
}
