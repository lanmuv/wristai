package com.wristai.ui.markdown

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.LruCache
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material.Text
import com.wristai.WristApp
import com.wristai.agent.tools.FetchUrlTool
import com.wristai.llm.Http
import com.wristai.ui.common.LocalOverlays
import com.wristai.ui.common.LocalSettings
import com.wristai.ui.theme.LocalPalette
import com.wristai.ui.theme.WColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.File
import java.security.MessageDigest

/**
 * 回答里的图片：内存 LRU + 磁盘缓存，解码时按需降采样（手表内存小，原图动辄几十 MB）。
 * 只加载 http(s) 公网地址和 data: 内联图，重定向逐跳校验，不让模型输出的链接打到内网。
 */
object ImageLoader {
    /** 解码后的最长边：聊天列表里约 400px 宽，留出查看大图放大的余量 */
    private const val MAX_SIDE = 1024
    private const val MAX_BYTES = 10L * 1024 * 1024
    private const val DISK_LIMIT = 40L * 1024 * 1024

    private val mem = object : LruCache<String, ImageBitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }
    private val locks = HashMap<String, Mutex>()

    private val dir by lazy { File(WristApp.instance.cacheDir, "img").apply { mkdirs() } }

    fun cached(url: String): ImageBitmap? = mem.get(url)

    suspend fun load(url: String): ImageBitmap {
        mem.get(url)?.let { return it }
        val lock = synchronized(locks) { locks.getOrPut(url) { Mutex() } }
        return lock.withLock {
            mem.get(url) ?: withContext(Dispatchers.IO) { decode(bytesOf(url)) }.also { mem.put(url, it) }
        }
    }

    private fun bytesOf(url: String): ByteArray {
        if (url.startsWith("data:image/")) {
            val comma = url.indexOf(',')
            require(comma > 0 && url.substring(0, comma).endsWith(";base64")) { "不支持的图片数据" }
            return Base64.decode(url.substring(comma + 1), Base64.DEFAULT)
        }
        val file = File(dir, sha1(url))
        if (file.exists()) {
            file.setLastModified(System.currentTimeMillis())
            return file.readBytes()
        }
        val bytes = download(url.toHttpUrlOrNull() ?: throw IllegalArgumentException("图片地址无效"))
        runCatching {
            file.writeBytes(bytes)
            trimDisk()
        }
        return bytes
    }

    private fun download(start: HttpUrl): ByteArray {
        var url = start
        repeat(5) {
            require(url.isHttps || url.scheme == "http") { "只支持 http/https 图片" }
            require(FetchUrlTool.isPublic(url.host)) { "不加载内网地址的图片" }
            val req = Request.Builder().url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36")
                .header("Accept", "image/webp,image/png,image/jpeg,image/*;q=0.8")
                .build()
            Http.noRedirect.newCall(req).execute().use { resp ->
                if (resp.isRedirect) {
                    url = resp.header("Location")?.let { url.resolve(it) } ?: throw IllegalStateException("重定向地址无效")
                    return@use
                }
                if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                val body = resp.body ?: throw IllegalStateException("空响应")
                if (body.contentLength() > MAX_BYTES) throw IllegalStateException("图片太大")
                val source = body.source()
                source.request(MAX_BYTES + 1)
                if (source.buffer.size > MAX_BYTES) throw IllegalStateException("图片太大")
                return source.buffer.readByteArray()
            }
        }
        throw IllegalStateException("重定向次数过多")
    }

    private fun decode(bytes: ByteArray): ImageBitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IllegalStateException("不支持的图片格式")
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_SIDE) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: throw IllegalStateException("图片解码失败")
        val side = maxOf(bmp.width, bmp.height)
        if (side > MAX_SIDE) {
            val k = MAX_SIDE.toFloat() / side
            val scaled = Bitmap.createScaledBitmap(bmp, (bmp.width * k).toInt().coerceAtLeast(1), (bmp.height * k).toInt().coerceAtLeast(1), true)
            if (scaled !== bmp) bmp.recycle()
            bmp = scaled
        }
        return bmp.asImageBitmap()
    }

    private fun trimDisk() {
        val files = dir.listFiles()?.sortedByDescending { it.lastModified() } ?: return
        var total = 0L
        files.forEach { f ->
            total += f.length()
            if (total > DISK_LIMIT) f.delete()
        }
    }

    private fun sha1(s: String): String =
        MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
}

private val MAX_IMAGE_HEIGHT = 260.dp

/** Markdown 里的一张图：加载中占位，失败显示说明文字（点一下重试），成功后点击看大图 */
@Composable
fun MdImage(alt: String, url: String, widthDp: Int? = null) {
    val p = LocalPalette.current
    val overlays = LocalOverlays.current
    val auto = LocalSettings.current.ui.loadImages
    var bitmap by remember(url) { mutableStateOf(ImageLoader.cached(url)) }
    var error by remember(url) { mutableStateOf<String?>(null) }
    var attempt by remember(url) { mutableIntStateOf(if (auto) 1 else 0) }

    LaunchedEffect(url, attempt) {
        if (bitmap != null || attempt == 0) return@LaunchedEffect
        error = null
        runCatching { ImageLoader.load(url) }
            .onSuccess { bitmap = it }
            .onFailure { error = it.message ?: "加载失败" }
    }

    val label = alt.ifBlank { "图片" }
    val bmp = bitmap
    if (bmp != null) {
        // 默认居中：宽度取「可用宽度 / 原图宽度 / HTML width / 高度上限换算的宽度」中最小的，按原比例算高度
        val native = with(LocalDensity.current) { bmp.width.toDp() }
        val aspect = bmp.width.toFloat() / bmp.height.coerceAtLeast(1)
        BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            val w = minOf(maxWidth, native, widthDp?.dp ?: maxWidth, MAX_IMAGE_HEIGHT * aspect)
            Image(
                bmp,
                contentDescription = alt,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .size(w, w / aspect)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { overlays.push { close -> ImageViewer(bmp, alt, close) } },
            )
        }
    } else {
        val text = when {
            attempt == 0 -> "🖼 $label · 点按加载"
            error != null -> "🖼 $label（${error}，点按重试）"
            else -> "🖼 $label · 加载中…"
        }
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0xFF1A1D21))
                .clickable(enabled = attempt == 0 || error != null) { attempt++ }
                .padding(horizontal = 10.dp, vertical = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(text, fontSize = 11.sp, color = if (error != null) WColors.textFaint else p.accent, textAlign = TextAlign.Center, maxLines = 3)
        }
    }
}

/** 全屏看图：双指缩放、拖动，双击放大 / 还原；未放大时右滑关闭 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ImageViewer(bmp: ImageBitmap, alt: String, close: () -> Unit) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val state = rememberTransformableState { zoom, pan, _ ->
        scale = (scale * zoom).coerceIn(1f, 6f)
        offset = if (scale <= 1f) Offset.Zero else offset + pan
    }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .transformable(state, canPan = { scale > 1f })
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = {
                        if (scale > 1f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            scale = 2.5f
                        }
                    },
                    onTap = { if (scale <= 1f) close() },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            bmp,
            contentDescription = alt,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                },
        )
    }
}
