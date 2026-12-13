package com.wristai.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import com.wristai.BuildConfig
import com.wristai.llm.Http
import com.wristai.llm.LlmException
import com.wristai.llm.awaitUse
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

    /** 安装包大小上限：防止错误的清单 / 响应把手表存储写满 */
    private const val MAX_APK_BYTES = 100L * 1024 * 1024
    private val SHA256_HEX = Regex("^[0-9a-fA-F]{64}$")
    private val APK_NAME = Regex("^[A-Za-z0-9._-]+\\.apk$")

    suspend fun download(ctx: Context, info: LatestInfo, onProgress: (Int) -> Unit): File = withContext(Dispatchers.IO) {
        // 清单必须带合法的 SHA-256；没有校验值的安装包一律不装
        if (!SHA256_HEX.matches(info.sha256)) throw LlmException("更新信息缺少校验值，暂不能更新")
        if (!APK_NAME.matches(info.apk)) throw LlmException("更新信息里的安装包名无效")
        if (info.size > MAX_APK_BYTES) throw LlmException("安装包过大")
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val file = File(dir, info.apk)
        val req = Request.Builder().url(BuildConfig.UPDATE_BASE + info.apk).build()
        Http.client.newCall(req).awaitUse { r ->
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
                        read += n
                        if (read > MAX_APK_BYTES) throw LlmException("安装包过大")
                        out.write(buf, 0, n)
                        md.update(buf, 0, n)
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
            if (!sha.equals(info.sha256, ignoreCase = true) || (info.size > 0 && file.length() != info.size)) {
                file.delete()
                throw LlmException("安装包校验失败，请重试")
            }
        }
        // 再确认是本应用、且确实是更新的版本（防止清单和安装包不一致，装了又提示更新的循环）
        val pkg = ctx.packageManager.getPackageArchiveInfo(file.path, 0)
        if (pkg == null || pkg.packageName != ctx.packageName || pkg.longVersionCode <= BuildConfig.VERSION_CODE ||
            pkg.longVersionCode != info.versionCode.toLong()) {
            file.delete()
            throw LlmException("安装包与本应用不匹配")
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
