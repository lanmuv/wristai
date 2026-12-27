package com.wristai

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.os.SystemClock
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.wristai.agent.ChatEngine
import com.wristai.data.db.AppDb
import com.wristai.data.db.MsgStatus
import com.wristai.data.settings.SettingsRepo
import com.wristai.llm.Http
import com.wristai.service.Notices
import com.wristai.voice.VoiceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.SupervisorJob

class WristApp : Application() {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var db: AppDb
        private set
    lateinit var settings: SettingsRepo
        private set
    lateinit var engine: ChatEngine
        private set
    lateinit var voice: VoiceManager
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        db = AppDb.create(this)
        settings = SettingsRepo(this, appScope)
        engine = ChatEngine(this)
        voice = VoiceManager(this)
        watchConnections()
        watchAnswers()
    }

    val inForeground get() = ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    /** 不在前台时，回答好了、出错了、在等用户选择都发通知；回到前台就收掉 */
    private fun watchAnswers() {
        fun away() = !inForeground && settings.current.ui.notifyDone
        engine.scope.launch {
            engine.ended.collect { m ->
                if (!away()) return@collect
                val title = db.sessions().get(m.sessionId)?.title ?: return@collect
                Notices.show(this@WristApp, m.sessionId, if (m.status == MsgStatus.DONE) title else "回答没有完成", m.content.ifBlank { m.error })
            }
        }
        engine.scope.launch {
            engine.ask.filterNotNull().collect { if (away()) Notices.show(this@WristApp, it.sessionId, "等你回答", it.question) }
        }
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = Notices.clear(this@WristApp)
        })
    }

    /**
     * 在后台待久了（息屏、被系统冻结）或网络切换后，连接池里的旧连接多半已失效，
     * 回到前台 / 网络变化时直接丢掉，下一次提问建新连接。
     */
    private fun watchConnections() {
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            private var stoppedAt = 0L

            override fun onStop(owner: LifecycleOwner) {
                stoppedAt = SystemClock.elapsedRealtime()
            }

            override fun onStart(owner: LifecycleOwner) {
                if (stoppedAt != 0L && SystemClock.elapsedRealtime() - stoppedAt > 10_000) {
                    // 关闭 TLS 连接要写网络：在主线程上会抛 NetworkOnMainThreadException，只清掉第一条就中断
                    appScope.launch(Dispatchers.IO) { Http.resetConnections() }
                }
            }
        })
        runCatching {
            getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = Http.resetConnections()
                override fun onLost(network: Network) = Http.resetConnections()
            })
        }
    }

    companion object {
        lateinit var instance: WristApp
            private set
    }
}
