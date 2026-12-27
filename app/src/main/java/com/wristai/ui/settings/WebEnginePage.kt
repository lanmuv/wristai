package com.wristai.ui.settings

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.wristai.ui.common.ActionButton
import com.wristai.ui.common.Hint
import com.wristai.ui.common.ItemCard
import com.wristai.ui.common.Overlays
import com.wristai.ui.common.Page
import com.wristai.ui.common.confirm
import com.wristai.ui.theme.WColors
import com.wristai.update.Updater
import com.wristai.web.EngineInstaller
import com.wristai.web.WebEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.File

/** 下载、更新和卸载网页内核 */
@Composable
fun WebEnginePage(overlays: Overlays) {
    val activity = LocalContext.current as Activity
    val scope = rememberCoroutineScope()
    var attempt by remember { mutableIntStateOf(0) }
    var version by remember { mutableStateOf(WebEngine.installedVersion()) }
    var name by remember { mutableStateOf(WebEngine.installedName()) }
    var release by remember { mutableStateOf<EngineInstaller.Release?>(null) }
    var file by remember { mutableStateOf<File?>(null) }
    var percent by remember { mutableIntStateOf(-1) }
    var error by remember { mutableStateOf("") }
    var needPermission by remember { mutableStateOf(false) }

    LaunchedEffect(attempt) {
        error = ""
        try {
            release = EngineInstaller.check().also { file = EngineInstaller.downloaded(activity, it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = "检查失败：${e.message}"
        }
    }
    // 从系统安装或卸载页面回来
    LifecycleResumeEffect(Unit) {
        version = WebEngine.installedVersion()
        name = WebEngine.installedName()
        val r = release
        if (file != null && r != null && (version ?: 0) >= r.versionCode) {
            EngineInstaller.clear(activity)
            file = null
            needPermission = false
        }
        onPauseOrDispose {}
    }
    // 熄屏会断 Wi-Fi，下载时保持亮屏
    DisposableEffect(percent >= 0) {
        val on = percent >= 0
        if (on) activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { if (on) activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    fun install(apk: File) {
        error = ""
        runCatching { needPermission = !Updater.install(activity, apk) }
            .onFailure { error = "手表系统不让应用安装别的应用，请用手机下载安装包" }
    }

    fun openBrowser() {
        error = ""
        runCatching { activity.startActivity(activity.packageManager.getLaunchIntentForPackage(WebEngine.PACKAGE)!!) }
            .onFailure { error = "打不开腕上浏览器" }
    }

    fun download(r: EngineInstaller.Release) {
        error = ""
        percent = 0
        scope.launch {
            try {
                file = EngineInstaller.download(activity, r) { percent = it }.also(::install)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "下载失败"
            } finally {
                percent = -1
            }
        }
    }

    Page("网页内核") {
        val installed = version
        val latest = release
        val apk = file
        val conflict = installed == null && name != null
        if (conflict) {
            item { Hint("手表上已经有一个「腕上浏览器」，但签名和正式版不同，不能用。先卸载它，再回来安装。") }
        } else if (installed == null) {
            item { Hint("手表系统没有网页组件。装上「腕上浏览器」后，可以点开回答里的链接，读取网页工具也能读需要运行脚本的网页。\n不装也不影响其他功能。") }
        } else {
            item { Hint("已安装 ${name.orEmpty()}，不用时不占内存。回答里的链接点一下就能打开；四角的按钮点不到时，点网页上方的标题，选「完整显示四个角」。") }
            item { ItemCard("打开腕上浏览器", "自己输入网址、搜索和看收藏") { openBrowser() } }
        }
        if (error.isNotEmpty()) item { Hint("⚠ $error") }
        when {
            latest == null && error.isEmpty() -> item { Hint("正在检查版本…") }
            latest == null -> item { ActionButton("重试") { attempt++ } }
            conflict -> Unit
            installed != null && latest.versionCode <= installed -> item { Hint("已是最新版 ${name.orEmpty()}") }
            else -> {
                item { Hint("${if (installed == null) "版本" else "新版本"} ${latest.versionName} · 下载 ${latest.size / 1024 / 1024} MB，安装后约 260 MB\n建议连 Wi-Fi 下载") }
                item {
                    when {
                        percent >= 0 -> ActionButton("下载 $percent%", enabled = false) {}
                        apk != null -> ActionButton("安装") { install(apk) }
                        EngineInstaller.hasPart(activity, latest) -> ActionButton("继续下载") { download(latest) }
                        else -> ActionButton("下载并安装") { download(latest) }
                    }
                }
                if (needPermission) {
                    item { Hint("先在系统页面里允许「安装未知应用」，回来再点一次安装。授权后应用可能会自己关掉，重新打开即可。") }
                }
                if (latest.notes.isNotBlank()) item { Hint(latest.notes) }
                item {
                    ItemCard("装不上？", "用手机下载安装包") { overlays.push { EngineLinkPage(latest.url) } }
                }
            }
        }
        if (installed != null || conflict) {
            item {
                ItemCard("卸载", "可以腾出两百多兆空间", titleColor = WColors.error) {
                    overlays.confirm("腕上阅读也用这个内核，卸载后它的网页功能也会停用。继续？", yes = "卸载", danger = true) {
                        activity.startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:${WebEngine.PACKAGE}")))
                    }
                }
            }
        }
    }
}

/** 有的手表不允许应用自己安装别的应用 */
@Composable
private fun EngineLinkPage(url: String) = Page("用手机下载") {
    item {
        val image = remember(url) { qrCode(url).asImageBitmap() }
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Image(
                image, "下载地址二维码",
                Modifier.background(Color.White, RoundedCornerShape(10.dp)).padding(6.dp).size(116.dp),
                filterQuality = FilterQuality.None,
            )
        }
    }
    item { Hint("用手机扫码下载安装包，再用当初安装本应用的方法装到手表上") }
    item { Hint(url) }
}

private fun qrCode(text: String): Bitmap {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 0))
    val pixels = IntArray(m.width * m.height) { if (m[it % m.width, it / m.width]) android.graphics.Color.BLACK else android.graphics.Color.WHITE }
    return Bitmap.createBitmap(pixels, m.width, m.height, Bitmap.Config.ARGB_8888)
}
