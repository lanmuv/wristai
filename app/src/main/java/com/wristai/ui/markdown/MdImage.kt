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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import com.wristai.llm.awaitUse
import com.wristai.llm.secure
import com.wristai.ui.common.LocalOverlays
import com.wristai.ui.common.LocalSettings
import com.wristai.ui.theme.LocalPalette
import com.wristai.ui.theme.WColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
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
    /** 按地址分片加锁（同一张图不重复下载）；固定数量，不会像按地址建锁那样越积越多 */
    private val locks = Array(16) { Mutex() }
    /** 全局同时下载 + 解码的图片数：手表内存小，一条回答里多张大图同时解码容易 OOM */
    private val slots = Semaphore(2)

    /** 内存缓存的 key：data: 图片的地址本身就是整张图，别把它当 key 长期留在内存里 */
    private fun key(url: String) = if (url.length > 512) "h:" + sha1(url) else url

    private val dir by lazy { File(WristApp.instance.cacheDir, "img").apply { mkdirs() } }

    fun cached(url: String): ImageBitmap? = mem.get(key(url))

    /** 整个加载（含重定向）最多等这么久：国内连不上的图床不至于一直转圈 */
    private const val TIMEOUT_MS = 20_000L

    suspend fun load(url: String): ImageBitmap {
        val k = key(url)
        mem.get(k)?.let { return it }
        val lock = locks[(url.hashCode() and Int.MAX_VALUE) % locks.size]
        // 排队（同分片锁、全局并发槽）、下载、解码共用一个总超时
        return withTimeoutOrNull(TIMEOUT_MS) {
            lock.withLock {
                mem.get(k) ?: slots.withPermit { fetchAndDecode(url, k) }
            }
        } ?: throw IOException("超时，该图片地址可能在国内无法访问")
    }

    private suspend fun fetchAndDecode(url: String, k: String): ImageBitmap {
        val bytes = bytesOf(url)
        val bmp = try {
            withContext(Dispatchers.Default) { decode(bytes) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 解码失败的数据（损坏的图、伪装成图片的错误页）不能留在磁盘缓存里，否则点重试永远读到同一份坏数据
            if (!url.startsWith("data:")) withContext(NonCancellable + Dispatchers.IO) { File(dir, sha1(url)).delete() }
            throw e
        }
        return bmp.also { mem.put(k, it) }
    }

    /** 把各种异常变成手表上看得懂的一句话 */
    fun describe(e: Throwable): String = when (e) {
        is UnknownHostException -> "域名无法解析，网络不通或地址有误"
        is SocketTimeoutException -> "连接超时，该网站可能在国内无法访问"
        is ConnectException -> "连接失败，该网站可能在国内无法访问"
        is SSLException -> "安全连接失败"
        else -> e.message?.takeIf { it.isNotBlank() } ?: "加载失败"
    }

    private suspend fun bytesOf(url: String): ByteArray {
        if (url.startsWith("data:image/")) {
            val comma = url.indexOf(',')
            require(comma > 0 && url.substring(0, comma).endsWith(";base64")) { "不支持的图片数据" }
            return Base64.decode(url.substring(comma + 1), Base64.DEFAULT)
        }
        val file = File(dir, sha1(url))
        withContext(Dispatchers.IO) {
            if (file.exists()) {
                file.setLastModified(System.currentTimeMillis())
                file.readBytes()
            } else {
                null
            }
        }?.let { return it }
        val bytes = download(url.toHttpUrlOrNull() ?: throw IllegalArgumentException("图片地址无效"))
        withContext(Dispatchers.IO) {
            runCatching {
                file.writeBytes(bytes)
                trimDisk()
            }
        }
        return bytes
    }

    private suspend fun download(start: HttpUrl): ByteArray {
        var url = start
        repeat(5) {
            url = url.secure()
            val host = url.host
            when (withContext(Dispatchers.IO) { FetchUrlTool.hostKind(host) }) {
                FetchUrlTool.HostKind.PRIVATE -> throw IllegalArgumentException("不加载内网地址的图片")
                FetchUrlTool.HostKind.UNKNOWN -> throw IOException("域名解析失败：$host")
                FetchUrlTool.HostKind.PUBLIC -> Unit
            }
            val req = Request.Builder().url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36")
                .header("Accept", "image/webp,image/png,image/jpeg,image/*;q=0.8")
                .build()
            val current = url
            val result: Pair<HttpUrl?, ByteArray?> = Http.noRedirect.newCall(req).awaitUse { resp ->
                if (resp.isRedirect) {
                    return@awaitUse (resp.header("Location")?.let { current.resolve(it) } ?: throw IOException("重定向地址无效")) to null
                }
                if (!resp.isSuccessful) {
                    throw IOException(
                        when (resp.code) {
                            403 -> "HTTP 403：网站禁止外部引用这张图"
                            404 -> "HTTP 404：图片不存在"
                            else -> "HTTP ${resp.code}"
                        },
                    )
                }
                val body = resp.body ?: throw IOException("空响应")
                val type = body.contentType()?.toString().orEmpty()
                if (type.startsWith("text/html")) throw IOException("这是网页地址，不是图片直链")
                if (body.contentLength() > MAX_BYTES) throw IOException("图片太大")
                val source = body.source()
                source.request(MAX_BYTES + 1)
                if (source.buffer.size > MAX_BYTES) throw IOException("图片太大")
                null to source.buffer.readByteArray()
            }
            result.second?.let { return it }
            url = result.first ?: throw IOException("重定向地址无效")
        }
        throw IOException("重定向次数过多")
    }

    private fun decode(bytes: ByteArray): ImageBitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IllegalStateException("不支持的图片格式（如 SVG）")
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
        try {
            bitmap = ImageLoader.load(url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            error = ImageLoader.describe(e)
        }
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
        val host = remember(url) { url.toHttpUrlOrNull()?.host.orEmpty() }
        val err = error
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0xFF1A1D21))
                .clickable(enabled = attempt == 0 || err != null) { attempt++ }
                .padding(horizontal = 10.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            when {
                attempt == 0 -> Text("🖼 $label · 点按加载", fontSize = 11.sp, color = p.accent, textAlign = TextAlign.Center, maxLines = 2)
                err != null -> {
                    // 失败：说明原因 + 明显的重试按钮（整块都可以点）
                    Text("⚠ 图片加载失败", fontSize = 12.sp, color = WColors.error)
                    Text(err, fontSize = 10.sp, color = WColors.textDim, textAlign = TextAlign.Center, maxLines = 3)
                    if (host.isNotEmpty()) Text(host, fontSize = 9.sp, color = WColors.textFaint, maxLines = 1)
                    Text(
                        "↻ 重试",
                        fontSize = 12.sp,
                        color = Color.Black,
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(p.accent)
                            .padding(horizontal = 14.dp, vertical = 4.dp),
                    )
                }
                else -> {
                    Text("🖼 $label · 加载中…", fontSize = 11.sp, color = p.accent, textAlign = TextAlign.Center, maxLines = 2)
                    if (host.isNotEmpty()) Text(host, fontSize = 9.sp, color = WColors.textFaint, maxLines = 1)
                }
            }
        }
    }
}

/** 全屏看图：双指缩放、拖动，双击放大 / 还原；未放大时右滑关闭 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ImageViewer(bmp: ImageBitmap, alt: String, close: () -> Unit) {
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
