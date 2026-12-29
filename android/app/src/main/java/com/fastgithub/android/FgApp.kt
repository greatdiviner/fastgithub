package com.fastgithub.android

import android.app.Application
import com.fastgithub.android.core.AppState

class FgApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppState.log("应用启动")
    }
}
