package com.msfarmer.library

import android.app.Application
import com.msfarmer.library.engine.AutomationRuntime

class MSFarmerApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AutomationRuntime.get(this)
    }
}
