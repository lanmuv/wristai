package com.wristai

import android.app.Application
import com.wristai.agent.ChatEngine
import com.wristai.data.db.AppDb
import com.wristai.data.settings.SettingsRepo
import com.wristai.voice.VoiceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
    }

    companion object {
        lateinit var instance: WristApp
            private set
    }
}
