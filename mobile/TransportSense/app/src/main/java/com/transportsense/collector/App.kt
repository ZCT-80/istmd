package com.transportsense.collector

import android.app.Application
import com.transportsense.collector.core.Collector

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Collector.init(this)
    }
}
