package com.wristai

import android.app.Application
import com.wristai.data.db.AppDb

class WristApp : Application() {
    lateinit var db: AppDb
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        db = AppDb.create(this)
    }

    companion object {
        lateinit var instance: WristApp
            private set
    }
}
