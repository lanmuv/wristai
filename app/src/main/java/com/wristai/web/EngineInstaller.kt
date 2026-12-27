package com.wristai.web

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.wristai.llm.Http
import com.wristai.llm.LlmException
import com.wristai.llm.awaitUse
import com.wristai.update.UpdateSource
import com.wristai.update.firstWorking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

/** 查找、下载网页内核。安装包近百兆，所以支持断点续传 */
object EngineInstaller {

    @Serializable
    internal data class Manifest(
        val versionCode: Long,
        val versionName: String,
        val files: Map<String, ApkFile>,
        val notes: String = "",
    )

    @Serializable
    internal data class ApkFile(val apk: String, val sha256: String, val size: Long)

    class Release internal constructor(val versionCode: Long, val versionName: String, val notes: String, internal val file: ApkFile) {
        val size get() = file.size
        internal val urls get() = UpdateSource.ENGINE.apkUrls(versionName, file.apk)

        /** 给手机扫码用的，只给 GitHub 的 */
        val url get() = urls.first()
    }

    private const val DIR = "engine"
    /** 防止错误的清单把手表存储写满 */
    private const val MAX_BYTES = 150L * 1024 * 1024
    private val SHA256_HEX = Regex("^[0-9a-fA-F]{64}$")
    private val APK_NAME = Regex("^[A-Za-z0-9._-]+\\.apk$")

    suspend fun check(): Release = UpdateSource.ENGINE.manifest {
        pick(Http.json.decodeFromString(Manifest.serializer(), it), Build.SUPPORTED_ABIS.toList())
    }

    /** 每种架构一个安装包，取手表优先支持的那个 */
    internal fun pick(m: Manifest, abis: List<String>): Release {
        val file = abis.firstNotNullOfOrNull { m.files[it] } ?: throw LlmException("没有适合这块手表处理器的网页内核")
        // 没有合法校验值的安装包一律不装
        if (!SHA256_HEX.matches(file.sha256) || !APK_NAME.matches(file.apk) || file.size !in 1..MAX_BYTES) {
            throw LlmException("网页内核的版本信息有误，暂不能安装")
        }
        return Release(m.versionCode, m.versionName, m.notes, file)
    }

    private fun dir(ctx: Context) = File(ctx.cacheDir, DIR)

    /** 没下完的部分按校验值命名，换了版本不会接错 */
    private fun part(ctx: Context, r: Release) = File(dir(ctx), r.file.sha256.take(16) + ".part")

    /** 以前下载好、还没安装的包。重新核对一遍，坏了就删掉重下 */
    suspend fun downloaded(ctx: Context, r: Release): File? = withContext(Dispatchers.IO) {
        val file = File(dir(ctx), r.file.apk)
        if (!file.exists()) null else file.takeIf { it.length() == r.size && verify(ctx, it, r) == null } ?: null.also { file.delete() }
    }

    fun hasPart(ctx: Context, r: Release) = part(ctx, r).length() > 0

    fun clear(ctx: Context) {
        dir(ctx).listFiles()?.forEach { it.delete() }
    }

    /** 下载并核对。失败时保留已下载的部分，下次继续 */
    suspend fun download(ctx: Context, r: Release, onProgress: (Int) -> Unit): File = withContext(Dispatchers.IO) {
        val part = part(ctx, r)
        val dir = dir(ctx).apply { mkdirs() }
        dir.listFiles()?.forEach { if (it != part) it.delete() }
        // 安装时系统还要复制一份并解开
        val need = r.size * 4 - part.length()
        if (dir.usableSpace < need) throw LlmException("手表空间不够，先腾出 ${need / 1024 / 1024} MB")
        fetchAll(r.urls, part, r.size, onProgress)
        val problem = verify(ctx, part, r)
        if (problem != null) {
            part.delete()
            throw LlmException(problem)
        }
        val file = File(dir, r.file.apk)
        if (!part.renameTo(file)) throw LlmException("保存安装包失败")
        file
    }

    private fun verify(ctx: Context, apk: File, r: Release): String? {
        if (!sha256(apk).equals(r.file.sha256, ignoreCase = true)) return "安装包校验失败，请重试"
        @Suppress("DEPRECATION")
        val info = ctx.packageManager.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNATURES)
        if (info?.packageName != WebEngine.PACKAGE || info.longVersionCode != r.versionCode) return "安装包与版本信息不匹配"
        // 首次安装时系统没有旧签名可以比，由我们核对，免得装上冒名的包
        @Suppress("DEPRECATION")
        val signer = info.signatures?.singleOrNull()?.toByteArray() ?: return "安装包没有签名"
        val certificate = MessageDigest.getInstance("SHA-256").digest(signer).hex()
        return if (certificate == WebEngine.CERTIFICATE) null else "安装包签名不对，已删除"
    }

    /** 下载到 [part]，已有的部分不重复下。一个地址连续几次一点都没下到，就换 [urls] 里的下一个接着下；后面还有备用地址时早一点放弃 */
    internal suspend fun fetchAll(
        urls: List<String>,
        part: File,
        size: Long,
        onProgress: (Int) -> Unit,
        retryDelay: Long = 2_000,
        client: OkHttpClient = UpdateSource.client,
    ) = firstWorking(urls) { url ->
        if (url == urls.last()) fetchFrom(url, part, size, onProgress, 3, retryDelay, client)
        else fetchFrom(url, part, size, onProgress, 1, retryDelay, UpdateSource.impatient(client))
    }

    private suspend fun fetchFrom(
        url: String,
        part: File,
        size: Long,
        onProgress: (Int) -> Unit,
        retries: Int,
        retryDelay: Long,
        client: OkHttpClient,
    ) = withContext(Dispatchers.IO) {
        var failures = 0
        while (part.length() != size) {
            val before = part.length()
            try {
                fetch(client, url, part, size, onProgress)
                // 连接正常结束但没给全，也按断开处理
                if (part.length() < size) throw IOException("连接提前结束")
            } catch (e: IOException) {
                ensureActive()
                failures = if (part.length() > before) 1 else failures + 1
                if (failures > retries) throw LlmException("网络断开了，已下载的部分会保留，再点一次继续")
                delay(retryDelay * failures)
            }
        }
    }

    private suspend fun fetch(client: OkHttpClient, url: String, part: File, size: Long, onProgress: (Int) -> Unit) {
        if (part.length() > size) part.delete()
        val start = part.length()
        val req = Request.Builder().url(url).header("Accept-Encoding", "identity")
        if (start > 0) req.header("Range", "bytes=$start-")
        client.newCall(req.build()).awaitUse { r ->
            if (!r.isSuccessful) throw LlmException("下载失败 HTTP ${r.code}")
            // 服务器不支持续传时会从头给
            val resumed = r.code == 206
            var read = if (resumed) start else 0L
            var last = -1
            FileOutputStream(part, resumed).use { out ->
                val input = r.body!!.byteStream()
                val buf = ByteArray(32 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    read += n
                    if (read > size) {
                        out.close()
                        part.delete()
                        throw LlmException("安装包大小与版本信息不符")
                    }
                    out.write(buf, 0, n)
                    val pct = (read * 100 / size).toInt()
                    if (pct != last) {
                        last = pct
                        onProgress(pct)
                    }
                }
            }
        }
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().hex()
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
}
