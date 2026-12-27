package com.wristai.web

import android.app.Activity
import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.os.SharedMemory
import android.system.OsConstants
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.wristai.WristApp
import com.wristai.llm.LlmException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** 只在主线程使用。旧网页的关闭通知可能比下一次点击更晚到。 */
internal class PageOpening {
    private var current: Any? = null

    fun begin(): Any? = if (current == null) Any().also { current = it } else null

    fun release(token: Any) {
        if (current === token) current = null
    }
}

/** 主线程交接结果。先记下所有权，防止唤醒等待者后、开始读取前取消。 */
internal class WebReply<T : Any>(private val release: (T) -> Unit) {
    private val ready = CompletableDeferred<T>()
    private var result: T? = null

    fun complete(data: T) {
        if (ready.isCompleted) return release(data)
        result = data
        ready.complete(data)
    }

    fun fail(error: Exception) { ready.completeExceptionally(error) }

    suspend fun <R> read(block: suspend (T) -> R): R = try {
        block(ready.await())
    } finally {
        ready.cancel()
        result?.let(release)
        result = null
    }
}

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

    /** 能配合使用的最低版本。1.2 起认识 [NEED_BODY]，旧版不认识也不影响 */
    const val MIN_VERSION = 1L

    /** 从这个版本（1.5）起能显示交过去的 HTML */
    const val HTML_VERSION = 6L

    private val app: Context get() = WristApp.instance

    /** 已装的版本号；没装，或者签名不对（冒名的包）时返回 null */
    fun installedVersion(): Long? = runCatching {
        val pm = app.packageManager
        val info = pm.getPackageInfo(PACKAGE, 0)
        val certificate = CERTIFICATE.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        info.longVersionCode.takeIf { pm.hasSigningCertificate(PACKAGE, certificate, PackageManager.CERT_INPUT_SHA256) }
    }.getOrNull()

    /** 装的那个的版本名，不管是不是我们的包 */
    fun installedName(): String? = runCatching { app.packageManager.getPackageInfo(PACKAGE, 0).versionName }.getOrNull()

    fun isReady() = (installedVersion() ?: 0) >= MIN_VERSION

    class Rendered(val url: String, val body: String)

    /** 后台打开网页，返回 [js] 的结果。[js] 返回 null 表示还没好，内核过一会儿再问 */
    suspend fun render(url: String, js: String, maxWaitMs: Long, timeoutMs: Long): Rendered {
        return withTimeoutOrNull(timeoutMs) {
            submit(RENDER, read = { answer ->
                withContext(Dispatchers.IO) { Rendered(answer.getString(URL).orEmpty(), answer.readText(BODY)) }
            }) {
                putString(URL, url)
                putText(JS, js)
                putLong(MAX_WAIT, maxWaitMs)
            }
        } ?: throw LlmException("网页加载超时")
    }

    private val opening = PageOpening()

    /** 在手表上显示网页，用户关掉后返回。上一个还没显示出来时再点不算 */
    suspend fun browse(activity: ComponentActivity, url: String, onOpening: () -> Unit) = open(activity, onOpening) {
        putString(URL, url)
        putString(TITLE, url.toHttpUrlOrNull()?.host.orEmpty())
    }

    /** 显示 AI 做的网页。和打开链接一样在隐私模式里，读不到登录状态，也连不到局域网 */
    suspend fun show(activity: ComponentActivity, title: String, html: String, onOpening: () -> Unit) = open(activity, onOpening) {
        putString(URL, "")
        putString(TITLE, title)
        putText(HTML, html)
    }

    private suspend fun open(activity: ComponentActivity, onOpening: () -> Unit, content: Bundle.() -> Unit): Unit = withContext(Dispatchers.Main.immediate) {
        val token = opening.begin() ?: return@withContext
        // 网页还没显示出来时，点链接的界面没了就不用再等；显示出来以后，底下的界面被系统回收或重建不能把网页带走
        val job = currentCoroutineContext()[Job]
        val gone = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_DESTROY) job?.cancel() }
        activity.lifecycle.addObserver(gone)
        try {
            onOpening()
            submit(OPEN, read = {}, onReady = { page ->
                // 等内核启动时用户已经离开，就不要再弹出来
                if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) throw LlmException(CANCELLED)
                open(activity, page)
                activity.lifecycle.removeObserver(gone)
                opening.release(token)
            }) {
                content()
                // 这里不用网页源码。不说明的话，点「完成」要等内核取完整页源码才能回来
                putBoolean(NEED_BODY, false)
            }
        } catch (e: LlmException) {
            if (e.message != CANCELLED) throw e
        } finally {
            activity.lifecycle.removeObserver(gone)
            opening.release(token)
        }
    }

    private fun open(activity: Activity, page: PendingIntent) {
        // 安卓 14 起，启动别的应用给的页面要明确同意用自己的前台身份
        val options = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                .toBundle()
        } else {
            null
        }
        activity.startIntentSender(page.intentSender, null, 0, 0, 0, options)
    }

    // ---- 以下都在主线程 ----

    private class Waiting(val answer: WebReply<Bundle>, var onReady: ((PendingIntent) -> Unit)?) {
        val timeout = Runnable {
            if (onReady != null) {
                onReady = null
                answer.fail(LlmException("网页内核没有响应，请更新或重装腕上浏览器"))
            }
        }
    }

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
                    val open = onReady ?: return@run
                    onReady = null
                    main.removeCallbacks(timeout)
                    runCatching { open(page!!) }.onFailure {
                        answer.fail(it as? LlmException ?: LlmException("网页内核打不开网页"))
                    }
                }
                RESULT -> {
                    val answer = waiting.remove(id)?.answer
                    val error = data.getString(ERROR)
                    // 已经不等了（停止、超时）的结果要自己释放
                    if (answer == null || error != null) {
                        data.closeTexts()
                        if (error != null) answer?.fail(LlmException(error))
                    } else answer.complete(data)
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
            lost.forEach { it.answer.fail(error) }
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
        withTimeoutOrNull(START_TIMEOUT) { current.remote.await() }?.let { return it }
        // 不扔掉的话，马上重试还是等这个没有反应的连接
        current.drop("网页内核启动超时，请再试一次")
        throw LlmException("网页内核启动超时，请再试一次")
    }

    private suspend fun <T> submit(
        what: Int, read: suspend (Bundle) -> T, onReady: ((PendingIntent) -> Unit)? = null, fill: Bundle.() -> Unit,
    ): T =
        withContext(Dispatchers.Main.immediate) {
            // 绑定前先核对签名：同名的包可能是冒充的
            if (!isReady()) throw LlmException("还没有安装网页内核")
            main.removeCallbacks(release)
            val id = ++nextId
            val answer = WebReply<Bundle> { it.closeTexts() }
            val request = Waiting(answer, onReady).also { waiting[id] = it }
            var remote: Messenger? = null
            try {
                remote = connect()
                val content = Bundle()
                try {
                    content.putInt(ID, id)
                    content.fill()
                    remote.send(Message.obtain(null, what).apply { data = content; replyTo = receiver })
                } catch (e: RemoteException) {
                    link?.drop("网页内核退出了，请再试一次")
                    throw LlmException("网页内核退出了，请再试一次")
                } finally {
                    content.closeTexts()
                }
                if (onReady != null) main.postDelayed(request.timeout, START_TIMEOUT)
                answer.read(read)
            } finally {
                main.removeCallbacks(request.timeout)
                request.onReady = null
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
        putParcelable(key, memory)
        val buffer = memory.mapReadWrite()
        try {
            buffer.put(bytes)
        } finally {
            SharedMemory.unmap(buffer)
        }
        memory.setProtect(OsConstants.PROT_READ)
    }

    /** 对方收到的是另一份句柄，自己这份不关的话要等垃圾回收 */
    @Suppress("DEPRECATION")
    private fun Bundle.closeTexts() {
        classLoader = SharedMemory::class.java.classLoader
        keySet().toList().forEach { (get(it) as? SharedMemory)?.close() }
    }

    @Suppress("DEPRECATION")
    private fun Bundle.readText(key: String): String {
        classLoader = SharedMemory::class.java.classLoader
        return getParcelable<SharedMemory>(key)?.let {
            if (it.size > MAX_BODY) throw LlmException("网页太大")
            val buffer = it.mapReadOnly()
            try {
                String(ByteArray(it.size - 1).also(buffer::get))
            } finally {
                SharedMemory.unmap(buffer)
            }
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
    private const val TITLE = "title"
    private const val HTML = "html"
    private const val NEED_BODY = "needBody"
    private const val JS = "js"
    private const val MAX_WAIT = "maxWait"
    private const val BODY = "body"
    private const val ERROR = "error"
    private const val PAGE = "page"
    private const val CANCELLED = "cancelled"
}
