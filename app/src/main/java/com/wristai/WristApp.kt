package com.wristai

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.os.SystemClock
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.wristai.agent.ChatEngine
import com.wristai.data.db.AppDb
import com.wristai.data.settings.SettingsRepo
import com.wristai.llm.Http
import com.wristai.voice.VoiceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
