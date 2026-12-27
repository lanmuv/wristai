package com.wristai.ui.chat

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material.CircularProgressIndicator
import androidx.wear.compose.material.Icon
import androidx.wear.compose.material.Text
import com.wristai.WristApp
import com.wristai.agent.ChatEngine
import com.wristai.data.Attachment
import com.wristai.data.Attachments
import com.wristai.ui.FilePicker
import com.wristai.ui.Permissions
import com.wristai.ui.common.Hint
import com.wristai.ui.common.LocalOverlays
import com.wristai.ui.common.MenuItem
import com.wristai.ui.common.Overlays
import com.wristai.ui.common.Page
import com.wristai.ui.common.Pill
import com.wristai.ui.common.WIcons
import com.wristai.ui.common.horizontalScrollContained
import com.wristai.ui.common.menu
import com.wristai.ui.markdown.ImageViewer
import com.wristai.ui.settings.PhonePage
import com.wristai.ui.theme.LocalPalette
import com.wristai.ui.theme.WColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** 输入栏的「+」 */
internal fun addMenu(overlays: Overlays, permissions: Permissions, files: FilePicker, onPhrases: () -> Unit) = overlays.menu(
    null,
    listOf(
        MenuItem("手表里的图片") { permissions.request(Manifest.permission.READ_EXTERNAL_STORAGE) { overlays.push { close -> PicturePage(close) } } },
        MenuItem("从手机传") { overlays.push { close -> PhonePage(keys = false, close = close) } },
        MenuItem("手表里的文件") { files.open() },
        MenuItem("快捷短语", action = onPhrases),
    ),
)

/** 选好还没发送的附件 */
@Composable
internal fun PendingAttachments(engine: ChatEngine) {
    val items by engine.pending.collectAsState()
    val importing by engine.importing.collectAsState()
    if (items.isEmpty() && importing == 0) return
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
        Row(
            Modifier.fillMaxWidth().horizontalScrollContained(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spacer(Modifier.width(14.dp))
            items.forEach { AttachmentChip(it) { engine.removePending(it) } }
            if (importing > 0) CircularProgressIndicator(Modifier.size(22.dp), indicatorColor = LocalPalette.current.accent)
            Spacer(Modifier.width(14.dp))
        }
        if (items.isNotEmpty()) Pill("直接发送", icon = WIcons.Send) { engine.send("") }
    }
}

/** 消息里带的附件：图片点开看大图 */
@Composable
internal fun AttachmentList(items: List<Attachment>) {
    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        items.forEach { AttachmentChip(it, onRemove = null) }
    }
}

@Composable
private fun AttachmentChip(item: Attachment, onRemove: (() -> Unit)?) {
    val overlays = LocalOverlays.current
    val context = LocalContext.current
    val file = remember(item.file) { File(Attachments.dir(context), item.file) }
    Row(
        Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(LocalPalette.current.surface)
            .clickable(enabled = item.image) { overlays.push { close -> LocalImageViewer(file, item.name, close) } }
            .padding(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (item.image) {
            val image = rememberLocalImage(file, 160)
            Box(Modifier.size(if (onRemove == null) 72.dp else 40.dp).clip(RoundedCornerShape(9.dp)).background(Color(0xFF2A2E35))) {
                if (image != null) Image(image, item.name, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
            }
        } else {
            Icon(WIcons.File, null, Modifier.padding(4.dp).size(18.dp), tint = LocalPalette.current.accent)
            Column(Modifier.widthIn(max = 110.dp)) {
                Text(item.name, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${item.chars} 字", fontSize = 10.sp, color = WColors.textDim)
            }
            Spacer(Modifier.width(4.dp))
        }
        if (onRemove != null) {
            Icon(WIcons.Close, "去掉", Modifier.size(28.dp).clip(CircleShape).clickable(onClick = onRemove).padding(7.dp), tint = Color.White)
        }
    }
}

@Composable
private fun LocalImageViewer(file: File, name: String, close: () -> Unit) {
    rememberLocalImage(file, 1280)?.let { ImageViewer(it, name, close) }
}

private val thumbs = LruCache<String, ImageBitmap>(40)

@Composable
private fun rememberLocalImage(file: File, side: Int): ImageBitmap? {
    val key = "${file.name}@$side"
    return produceState(thumbs.get(key), key) {
        if (value == null) value = withContext(Dispatchers.IO) {
            val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { BitmapFactory.decodeFile(file.path, it) }
            var sample = 1
            while (minOf(size.outWidth, size.outHeight) / (sample * 2) >= side) sample *= 2
            BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
        }?.also { if (side <= 200) thumbs.put(key, it) }
    }.value
}

/** 手表里的图片，新的在前。不少手表没有相册应用可以调用，所以自己列 */
@Composable
private fun PicturePage(close: () -> Unit) {
    val context = LocalContext.current
    val pictures by produceState<List<Uri>?>(null) { value = withContext(Dispatchers.IO) { runCatching { pictures(context) }.getOrDefault(emptyList()) } }
    val engine = WristApp.instance.engine
    Page("选图片") {
        val all = pictures
        if (all == null) item { Hint("正在读取…") }
        else if (all.isEmpty()) item { Hint("手表里没有图片。可以从手机传") }
        all.orEmpty().chunked(2).forEach { row ->
            item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    row.forEach { uri ->
                        Box(
                            Modifier
                                .weight(1f)
                                .aspectRatio(1f)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xFF2A2E35))
                                .clickable {
                                    engine.attach { Attachments.import(context, uri) }
                                    close()
                                },
                        ) {
                            val image by produceState<ImageBitmap?>(null, uri) {
                                value = withContext(Dispatchers.IO) {
                                    runCatching { context.contentResolver.loadThumbnail(uri, Size(200, 200), null).asImageBitmap() }.getOrNull()
                                }
                            }
                            image?.let { Image(it, null, Modifier.matchParentSize(), contentScale = ContentScale.Crop) }
                        }
                    }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

private fun pictures(context: Context): List<Uri> {
    val base = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    return context.contentResolver.query(base, arrayOf(MediaStore.Images.Media._ID), null, null, "${MediaStore.Images.Media.DATE_ADDED} DESC")?.use { c ->
        buildList { while (c.moveToNext() && size < 100) add(ContentUris.withAppendedId(base, c.getLong(0))) }
    }.orEmpty()
}
