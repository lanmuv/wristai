package com.wristai.web

import android.app.Activity
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.SharedMemory
import android.system.OsConstants
import com.wristai.WristApp
import com.wristai.llm.LlmException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 另外安装的网页内核「腕上浏览器」（watch-web 工程，手表系统没有 WebView）。
 * 内核在自己的进程里运行，这里绑定它的服务、提交网址、等结果。没装时 [isReady] 为 false，各处照旧。
 *
 * 内核按包名和签名认出本应用，替我们守住两件事：所有连接（跳转、子请求、DNS 重绑定都算）只能到公网；
 * 后台读取和用户看的网页都用隐私模式，互相看不到登录状态。消息约定与 watch-web 的 Protocol.kt 相同，要一起改。
 */
object WebEngine {
    const val PACKAGE = "com.wristweb"
    internal const val CERTIFICATE = "d3129869b4fbf18d8d4c5041c37cd0c5e997d32e6b67815541abe017145a0bc1"

    /** 能配合使用的最低版本 */
    const val MIN_VERSION = 1L

    private val app: Context get() = WristApp.instance

    /** 已装的版本号；没装，或者签名不对（冒名的包）时返回 null */
    fun installedVersion(): Long? = runCatching {
        val pm = app.packageManager
        val info = pm.getPackageInfo(PACKAGE, 0)
        val certificate = CERTIFICATE.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        info.longVersionCode.takeIf { pm.hasSigningCertificate(PACKAGE, certificate, PackageManager.CERT_INPUT_SHA256) }
    }.getOrNull()

    fun isReady() = (installedVersion() ?: 0) >= MIN_VERSION

    class Rendered(val url: String, val body: String)

    /** 后台打开网页，返回 [js] 的结果。[js] 返回 null 表示还没好，内核过一会儿再问 */
    suspend fun render(url: String, js: String, maxWaitMs: Long, timeoutMs: Long): Rendered {
        val answer = withTimeoutOrNull(timeoutMs) {
            submit(RENDER) {
                putString(URL, url)
                putText(JS, js)
                putLong(MAX_WAIT, maxWaitMs)
            }
        } ?: throw LlmException("网页加载超时")
        return withContext(Dispatchers.IO) { Rendered(answer.getString(URL).orEmpty(), answer.takeText(BODY)) }
    }

    /** 在手表上显示网页，用户关掉后返回 */
    suspend fun browse(activity: Activity, url: String) {
        try {
            submit(OPEN, onReady = { page -> activity.startIntentSender(page.intentSender, null, 0, 0, 0) }) {
                putString(URL, url)
            }
        } catch (e: LlmException) {
            if (e.message != CANCELLED) throw e
        }
    }

    // ---- 以下都在主线程 ----

    private class Waiting(val answer: CompletableDeferred<Bundle>, var onReady: ((PendingIntent) -> Unit)?)

    private val main = Handler(Looper.getMainLooper())
    private val waiting = HashMap<Int, Waiting>()
    private var link: Link? = null
    private var nextId = 0

    private val receiver = Messenger(
        Handler(Looper.getMainLooper()) { message ->
            val data = message.data
            val id = data.getInt(ID)
            when (message.what) {
                READY -> waiting[id]?.run {
                    @Suppress("DEPRECATION")
                    val page = data.getParcelable<PendingIntent>(PAGE)
                    val open = onReady
                    onReady = null
                    runCatching { open!!(page!!) }.onFailure { answer.completeExceptionally(LlmException("网页内核打不开网页")) }
                }
                RESULT -> waiting.remove(id)?.answer?.run {
                    val error = data.getString(ERROR)
                    if (error == null) complete(data) else completeExceptionally(LlmException(error))
                }
            }
            true
        },
    )

    private class Link : ServiceConnection {
        val remote = CompletableDeferred<Messenger>()

        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            remote.complete(Messenger(service))
        }

        override fun onServiceDisconnected(name: ComponentName) = drop("网页内核退出了，可能是内存不够")
        override fun onBindingDied(name: ComponentName) = drop("网页内核退出了")
        override fun onNullBinding(name: ComponentName) = drop("网页内核没有响应")

        fun drop(reason: String) {
            if (link !== this) return
            link = null
            runCatching { app.unbindService(this) }
            val error = LlmException(reason)
            remote.completeExceptionally(error)
            val lost = waiting.values.toList()
            waiting.clear()
            lost.forEach { it.answer.completeExceptionally(error) }
        }
    }

    private val release = Runnable {
        link?.let {
            link = null
            runCatching { app.unbindService(it) }
        }
    }

    private suspend fun connect(): Messenger {
        val current = link ?: Link().also {
            link = it
            val intent = Intent().setClassName(PACKAGE, "$PACKAGE.WebService")
            val bound = runCatching { app.bindService(intent, it, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
            if (!bound) it.drop("网页内核启动不了，请重新安装")
        }
        return withTimeoutOrNull(START_TIMEOUT) { current.remote.await() } ?: throw LlmException("网页内核启动超时")
    }

    private suspend fun submit(what: Int, onReady: ((PendingIntent) -> Unit)? = null, fill: Bundle.() -> Unit): Bundle =
        withContext(Dispatchers.Main) {
            // 绑定前先核对签名：同名的包可能是冒充的
            if (!isReady()) throw LlmException("还没有安装网页内核")
            main.removeCallbacks(release)
            val id = ++nextId
            val answer = CompletableDeferred<Bundle>()
            waiting[id] = Waiting(answer, onReady)
            var remote: Messenger? = null
            try {
                remote = connect()
                remote.send(Message.obtain(null, what).apply {
                    data = Bundle().apply { putInt(ID, id); fill() }
                    replyTo = receiver
                })
                answer.await()
            } finally {
                // 还没等到答复就离开了（停止、超时）
                if (waiting.remove(id) != null) {
                    val cancel = Message.obtain(null, CANCEL).apply { data = Bundle().apply { putInt(ID, id) } }
                    runCatching { remote?.send(cancel) }
                }
                main.removeCallbacks(release)
                if (waiting.isEmpty()) main.postDelayed(release, IDLE)
            }
        }

    /** 长文本放进共享内存，进程间一次能传的大小有限 */
    private fun Bundle.putText(key: String, text: String) {
        val bytes = text.toByteArray()
        val memory = SharedMemory.create(null, bytes.size + 1)
        val buffer = memory.mapReadWrite()
        buffer.put(bytes)
        SharedMemory.unmap(buffer)
        memory.setProtect(OsConstants.PROT_READ)
        putParcelable(key, memory)
    }

    @Suppress("DEPRECATION")
    private fun Bundle.takeText(key: String): String {
        classLoader = SharedMemory::class.java.classLoader
        return getParcelable<SharedMemory>(key)?.use {
            if (it.size > MAX_BODY) throw LlmException("网页太大")
            val buffer = it.mapReadOnly()
            val bytes = ByteArray(it.size - 1)
            buffer.get(bytes)
            SharedMemory.unmap(buffer)
            String(bytes)
        }.orEmpty()
    }

    private const val START_TIMEOUT = 20_000L

    /** 这么久没有网页要打开就断开，内核随后自己退出，把内存还给系统 */
    private const val IDLE = 20_000L
    private const val MAX_BODY = 12_000_000

    private const val RENDER = 1
    private const val OPEN = 2
    private const val CANCEL = 3
    private const val RESULT = 10
    private const val READY = 11
    private const val ID = "id"
    private const val URL = "url"
    private const val JS = "js"
    private const val MAX_WAIT = "maxWait"
    private const val BODY = "body"
    private const val ERROR = "error"
    private const val PAGE = "page"
    private const val CANCELLED = "cancelled"
}
