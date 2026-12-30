package com.fastgithub.android

import android.app.Application
import com.fastgithub.android.core.AppState

class FgApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val ver = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }
            .getOrNull() ?: "?"
        AppState.log("应用启动 v$ver")
    }
}
