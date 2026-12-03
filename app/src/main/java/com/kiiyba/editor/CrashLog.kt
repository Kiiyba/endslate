package com.kiiyba.editor

import android.content.Context
import java.io.File

/**
 * If the app crashes, write the error to a file before Android closes it.
 * On the next launch the app shows it, so it can be copied and pasted to Claude.
 * Without this, a crash on the phone leaves no trace we can read.
 */
object CrashLog {
    private fun file(context: Context) = File(context.filesDir, "last_crash.txt")

    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            runCatching {
                file(app).writeText(
                    "Endslate ${BuildConfig.VERSION_NAME} crashed on ${thread.name}\n\n" +
                        e.stackTraceToString().take(6000)
                )
            }
            previous?.uncaughtException(thread, e)
        }
    }

    /** Returns the last crash report (once), or null. */
    fun take(context: Context): String? {
        val f = file(context)
        if (!f.exists()) return null
        return f.readText().also { f.delete() }
    }
}
