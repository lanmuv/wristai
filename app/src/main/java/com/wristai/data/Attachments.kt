package com.wristai.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.compose.runtime.Immutable
import com.wristai.llm.Http
import com.wristai.llm.LlmException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import org.jsoup.parser.Parser
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.UUID
import java.util.zip.ZipFile

/** 用户消息带的一张图片，或者一个文件里的文字。内容在 [Attachments] 的目录里，这里只记名字 */
@Immutable
@Serializable
data class Attachment(
    val name: String,
    val file: String,
    val image: Boolean,
    /** 文字有多少字 */
    val chars: Int = 0,
    /** 主模型看不了图时，看图模型写下的内容。写一次就存着，之后每轮发出去的都一样 */
    val note: String = "",
)

/**
 * 图片缩小后存成 JPEG；文件只留文字；PDF 没有办法在手表上取文字，前几页变成图片。
 * 历史里的附件每一轮都要重新发送，所以都有上限。
 */
object Attachments {
    const val MAX_COUNT = 8
    const val MAX_BYTES = 30L * 1024 * 1024
    private const val MAX_SIDE = 1280
    private const val PDF_PAGES = 5
    internal const val MAX_CHARS = 60_000

    /** 一张图片大约相当于多少字（按 0.75 token 一个字算，约 1200 token） */
    private const val IMAGE_CHARS = 1600

    private val list = ListSerializer(Attachment.serializer())

    fun dir(context: Context) = File(context.filesDir, "attachments").apply { mkdirs() }

    fun decode(json: String): List<Attachment> =
        if (json.isEmpty()) emptyList() else runCatching { Http.json.decodeFromString(list, json) }.getOrDefault(emptyList())

    fun encode(items: List<Attachment>) = if (items.isEmpty()) "" else Http.json.encodeToString(list, items)

    fun weight(items: List<Attachment>) = items.sumOf { if (it.image) IMAGE_CHARS else it.chars }

    suspend fun import(context: Context, uri: Uri): List<Attachment> = withContext(Dispatchers.IO) {
        val name = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: "文件"
        val input = context.contentResolver.openInputStream(uri) ?: throw LlmException("打不开「$name」")
        input.use { import(context, name, it) }
    }

    /** 不看扩展名，看内容：从别的应用来的名字经常不对 */
    suspend fun import(context: Context, name: String, input: InputStream): List<Attachment> = withContext(Dispatchers.IO) {
        val short = safeName(name)
        val temp = File.createTempFile("import", null, context.cacheDir)
        try {
            temp.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > MAX_BYTES) throw LlmException("「$short」超过 ${MAX_BYTES / 1024 / 1024} MB，太大了")
                    out.write(buffer, 0, n)
                }
            }
            if (temp.length() == 0L) throw LlmException("「$short」是空的")
            val head = temp.inputStream().use { s -> ByteArray(1024).let { it.copyOf(s.read(it).coerceAtLeast(0)) } }
            when {
                head.startsWith("%PDF") -> pdf(context, short, temp)
                head.startsWith("PK") -> listOf(text(context, short, office(temp) ?: throw LlmException("读不了「$short」：支持图片、PDF、Word、PPT 和文本文件")))
                isImage(temp) -> listOf(image(context, short, shrink(temp)))
                0.toByte() in head -> throw LlmException("读不了「$short」：支持图片、PDF、Word、PPT 和文本文件")
                else -> listOf(text(context, short, decodeText(temp.readBytes())))
            }
        } catch (e: OutOfMemoryError) {
            throw LlmException("「$short」太大，手表内存不够")
        } finally {
            temp.delete()
        }
    }

    fun delete(context: Context, items: List<Attachment>) = items.forEach { File(dir(context), it.file).delete() }

    /** 删掉哪条消息都没有用到的。刚选好还没发送的不能动，所以留一天 */
    fun sweep(context: Context, used: Set<String>) {
        val before = System.currentTimeMillis() - 24 * 3600_000L
        dir(context).listFiles()?.forEach { if (it.name !in used && it.lastModified() < before) it.delete() }
    }

    private fun ByteArray.startsWith(text: String) = size >= text.length && text.indices.all { this[it] == text[it].code.toByte() }

    internal fun safeName(name: String) = name.substringAfterLast('/').filter { it >= ' ' && it !in "<>\"" }.trim().take(60).ifEmpty { "文件" }

    /** 国内的文本文件不少是 GBK 的 */
    internal fun decodeText(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: java.nio.charset.CharacterCodingException) {
        String(bytes, Charset.forName("GB18030"))
    }.removePrefix("\uFEFF")

    /** Word 和 PPT 是一包 XML。不是这两种就返回 null */
    internal fun office(file: File): String? = runCatching {
        ZipFile(file).use { zip ->
            val names = zip.entries().asSequence().map { it.name }.toList()
            val parts = when {
                "word/document.xml" in names -> listOf("word/document.xml")
                else -> names.filter { SLIDE.matches(it) }.sortedBy { SLIDE.find(it)!!.groupValues[1].toInt() }
            }
            if (parts.isEmpty()) return null
            val out = StringBuilder()
            for (part in parts) {
                if (out.length > MAX_CHARS) break
                // 压缩包能解出远大于自身的内容，只读到够用为止
                val xml = zip.getInputStream(zip.getEntry(part)).use { String(it.readNBytesCompat(MAX_XML), Charsets.UTF_8) }
                out.append(xmlText(xml)).append("\n\n")
            }
            out.toString().trim()
        }
    }.getOrNull()

    private fun InputStream.readNBytesCompat(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(32 * 1024)
        while (out.size() < limit) {
            val n = read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    internal fun xmlText(xml: String): String = Parser.unescapeEntities(
        xml.replace(Regex("</[wa]:p>|<[wa]:br[ />]"), "\n$0").replace(Regex("<w:tab[ />]"), "\t$0").replace(Regex("<[^>]*>"), ""),
        false,
    ).replace(Regex("\n{3,}"), "\n\n")

    private fun text(context: Context, name: String, content: String): Attachment {
        val clean = content.trim()
        if (clean.isEmpty()) throw LlmException("「$name」里没有文字")
        val kept = if (clean.length <= MAX_CHARS) clean else clean.take(MAX_CHARS) + "\n…（文件太长，只取了前 $MAX_CHARS 字，全文 ${clean.length} 字）"
        val id = UUID.randomUUID().toString() + ".txt"
        File(dir(context), id).writeText(kept)
        return Attachment(name, id, image = false, chars = kept.length)
    }

    private fun image(context: Context, name: String, bitmap: Bitmap): Attachment {
        val id = UUID.randomUUID().toString() + ".jpg"
        File(dir(context), id).outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 82, it) }
        bitmap.recycle()
        return Attachment(name, id, image = true)
    }

    private fun bounds(file: File) = BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { BitmapFactory.decodeFile(file.path, it) }

    private fun isImage(file: File) = bounds(file).outWidth > 0

    private fun shrink(file: File): Bitmap {
        val size = bounds(file)
        val options = BitmapFactory.Options()
        var sample = 1
        while (maxOf(size.outWidth, size.outHeight) / (sample * 2) >= MAX_SIDE) sample *= 2
        options.inSampleSize = sample
        val raw = BitmapFactory.decodeFile(file.path, options) ?: throw LlmException("图片打不开")
        val turn = runCatching { ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 0) }.getOrDefault(0)
        val matrix = Matrix().apply {
            val scale = minOf(1f, MAX_SIDE.toFloat() / maxOf(raw.width, raw.height))
            postScale(scale, scale)
            when (turn) {
                ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(270f)
            }
        }
        val scaled = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
        if (scaled !== raw) raw.recycle()
        if (!scaled.hasAlpha()) return scaled
        // JPEG 没有透明，透明的地方会变黑，黑字就看不见了
        return onWhite(scaled.width, scaled.height).also {
            Canvas(it).drawBitmap(scaled, 0f, 0f, null)
            scaled.recycle()
        }
    }

    private fun onWhite(width: Int, height: Int) = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }

    private fun pdf(context: Context, name: String, file: File): List<Attachment> = try {
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            PdfRenderer(fd).use { pdf ->
                val shown = minOf(pdf.pageCount, PDF_PAGES)
                (0 until shown).map { i ->
                    pdf.openPage(i).use { page ->
                        val scale = MAX_SIDE.toFloat() / maxOf(page.width, page.height)
                        val bitmap = onWhite((page.width * scale).toInt().coerceAtLeast(1), (page.height * scale).toInt().coerceAtLeast(1))
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        image(context, "$name 第 ${i + 1} 页" + if (pdf.pageCount > shown) "（共 ${pdf.pageCount} 页）" else "", bitmap)
                    }
                }
            }
        }
    } catch (e: SecurityException) {
        throw LlmException("「$name」有密码，读不了")
    } catch (e: java.io.IOException) {
        throw LlmException("「$name」读不了，可能已经损坏")
    }

    private val SLIDE = Regex("ppt/slides/slide(\\d+)\\.xml")
    private const val MAX_XML = 12 * 1024 * 1024
}
