package com.aglayugtech.trading

import android.app.Application
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MarketPulseApplication : Application() {
    override fun onCreate() {
        super.onCreate()

        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val timestamp = SimpleDateFormat(
                    "yyyy-MM-dd HH:mm:ss",
                    Locale.US
                ).format(Date())

                val report = buildString {
                    appendLine("MARKETPULSE AI crash report")
                    appendLine("Time: $timestamp")
                    appendLine("Thread: ${thread.name}")
                    appendLine()
                    appendLine(throwable.stackTraceToString())
                }

                File(filesDir, "marketpulse-last-crash.txt")
                    .writeText(report.take(40000))
            }

            previousHandler?.uncaughtException(thread, throwable)
        }
    }
}
