package com.clouddesk.android

import android.app.Application
import android.content.Context

class CloudDeskApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Record uncaught crashes so the next launch can show what happened
        // instead of the app just closing with no explanation.
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                getSharedPreferences("crash", Context.MODE_PRIVATE).edit()
                    .putString("last", error.stackTraceToString().take(4000))
                    .apply()
            } catch (e: Exception) { /* never mask the original crash */ }
            previous?.uncaughtException(thread, error)
        }
    }
}
