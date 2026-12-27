package com.wristai.ui.settings

import android.app.Activity
import android.graphics.Bitmap
import android.view.WindowManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.wristai.ui.common.ActionButton
import com.wristai.ui.common.Hint
import com.wristai.ui.common.Page
import com.wristai.web.PhoneFiles
import com.wristai.web.PhoneKeys
import com.wristai.web.PhoneServer
import kotlinx.coroutines.delay

/** 二维码页面：开着的时候手机能打开网页填 Key（[keys]）或者传文件，关掉或过了十分钟就失效 */
@Composable
fun PhonePage(keys: Boolean, close: () -> Unit) {
    val activity = LocalContext.current as Activity
    var done by remember { mutableStateOf("") }
    var expired by remember { mutableStateOf(false) }
    val server = remember {
        runCatching {
            PhoneServer.address(activity)?.let { address ->
                PhoneServer(address, page = { if (keys) PhoneKeys.html(app.settings.current) else PhoneFiles.html() }) { name, body ->
                    if (keys) {
                        val values = PhoneKeys.parse(body.readBytes().decodeToString())
                        var count = 0
                        app.settings.update { s -> PhoneKeys.apply(s, values).also { count = it.second }.first }
                        done = "已保存 $count 项"
                    } else {
                        app.engine.attachFromPhone(name, body)
                        done = "收到「${name.take(20)}」"
                    }
                    done
                }.open()
            }
        }.getOrNull()
    }
    DisposableEffect(Unit) {
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            server?.close()
        }
    }
    LaunchedEffect(Unit) {
        delay(10 * 60_000)
        server?.close()
        expired = true
    }
    LaunchedEffect(done) {
        // Key 填完就关，等手机先收到「已保存」
        if (keys && done.isNotEmpty()) {
            delay(1500)
            server?.close()
        }
    }
    Page(if (keys) "用手机填 Key" else "从手机传") {
        when {
            server == null -> item { Hint("手表没有连 Wi-Fi。\n手表和手机要连同一个 Wi-Fi，通过蓝牙上网时用不了。") }
            expired -> item { Hint("二维码已经失效，请关掉重新打开") }
            keys && done.isNotEmpty() -> item { Hint("✓ $done") }
            else -> {
                item { QrImage(server.url) }
                item { Hint("手机连同一个 Wi-Fi，扫码打开网页" + if (keys) "填写" else "选文件") }
                if (done.isNotEmpty()) item { Hint("✓ $done") }
                item { Hint("传输不加密，别在公共 Wi-Fi 上用。关掉这一页，网页就失效") }
                item { Hint(server.url) }
            }
        }
        item { ActionButton(if (done.isEmpty()) "关闭" else "完成", onClick = close) }
    }
}

@Composable
internal fun QrImage(text: String) {
    val image = remember(text) { qrCode(text).asImageBitmap() }
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Image(
            image, "二维码",
            Modifier.background(Color.White, RoundedCornerShape(10.dp)).padding(6.dp).size(116.dp),
            filterQuality = FilterQuality.None,
        )
    }
}

private fun qrCode(text: String): Bitmap {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 0))
    val pixels = IntArray(m.width * m.height) { if (m[it % m.width, it / m.width]) android.graphics.Color.BLACK else android.graphics.Color.WHITE }
    return Bitmap.createBitmap(pixels, m.width, m.height, Bitmap.Config.ARGB_8888)
}
