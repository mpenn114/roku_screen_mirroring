package com.rokumirror.app

import android.app.Application

class RokuMirrorApp : Application() {
    override fun onCreate() {
        super.onCreate()
        WifiMonitor.start(this)
    }
}
