package com.wristai.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import com.wristai.BuildConfig
import com.wristai.llm.Http
import com.wristai.llm.LlmException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.Request
import java.io.File
import java.security.MessageDigest

@Serializable
data class LatestInfo(
    val versionCode: Int,
    val versionName: String,
    val apk: String,
    val sha256: String = "",
    val size: Long = 0,
    val notes: String = "",
)

/** App 内更新：读取对象存储上公开的 latest.json，下载 APK 后调起系统安装 */
object Updater {
    val latestApkUrl get() = BuildConfig.UPDATE_BASE + "latest.apk"

    suspend fun check(): LatestInfo = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(BuildConfig.UPDATE_BASE + "latest.json?t=${System.currentTimeMillis()}").build()
        Http.client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw LlmException("检查更新失败 HTTP ${r.code}")
            Http.json.decodeFromString(LatestInfo.serializer(), r.body?.string().orEmpty())
        }
    }

    fun hasUpdate(info: LatestInfo) = info.versionCode > BuildConfig.VERSION_CODE

    suspend fun download(ctx: Context, info: LatestInfo, onProgress: (Int) -> Unit): File = withContext(Dispatchers.IO) {
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val file = File(dir, info.apk.substringAfterLast('/'))
        val req = Request.Builder().url(BuildConfig.UPDATE_BASE + info.apk).build()
        Http.client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw LlmException("下载失败 HTTP ${r.code}")
            val body = r.body ?: throw LlmException("下载失败")
            val total = body.contentLength().takeIf { it > 0 } ?: info.size
            val md = MessageDigest.getInstance("SHA-256")
            body.byteStream().use { input ->
                file.outputStream().use { out ->
                    val buf = ByteArray(32 * 1024)
                    var read = 0L
                    var last = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        md.update(buf, 0, n)
                        read += n
                        if (total > 0) {
                            val pct = (read * 100 / total).toInt()
                            if (pct != last) {
                                last = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
            }
            val sha = md.digest().joinToString("") { "%02x".format(it) }
            if (info.sha256.isNotBlank() && !sha.equals(info.sha256, ignoreCase = true)) {
                file.delete()
                throw LlmException("安装包校验失败，请重试")
            }
        }
        file
    }

    /** 调起系统安装器；没有「安装未知应用」权限时先跳到授权页 */
    fun install(ctx: Context, file: File): Boolean {
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            runCatching {
                ctx.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            return false
        }
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", file)
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        return true
    }
}
