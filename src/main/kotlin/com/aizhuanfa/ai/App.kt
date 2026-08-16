package com.aizhuanfa.ai

import android.app.Application
import android.content.Intent
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val logDir = File(getExternalFilesDir(null) ?: filesDir, "logs").apply { mkdirs() }
                val logFile = File(logDir, "proxy.log")
                val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault()).format(Date())
                val crashMsg = "💥 未捕获崩溃：${throwable.javaClass.simpleName}: ${throwable.message}\n${throwable.stackTraceToString()}"
                logFile.appendText("[$timestamp] $crashMsg\n")

                Intent(MainActivity.ACTION_LOG_UPDATE).apply {
                    setPackage(packageName)
                    putExtra("log", crashMsg)
                }.also { sendBroadcast(it) }
            } catch (e: Exception) {
                Log.e("App", "Failed to write crash log", e)
            }
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }
}

