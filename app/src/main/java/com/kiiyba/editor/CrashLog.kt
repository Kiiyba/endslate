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

    private fun breadcrumb(context: Context) = File(context.filesDir, "doing.txt")

    /**
     * Note what the app is in the middle of (e.g. an export and its settings). If Android
     * kills the app outright, no Java error is thrown, so this is how we know what it was doing.
     */
    fun doing(context: Context, what: String?) {
        val f = breadcrumb(context)
        runCatching { if (what == null) f.delete() else f.writeText(what) }
    }

    /** Returns the last crash report (once), or null. */
    fun take(context: Context): String? {
        val f = file(context)
        val doing = breadcrumb(context).takeIf { it.exists() }?.let { b -> b.readText().also { b.delete() } }
        val java = if (f.exists()) f.readText().also { f.delete() } else null
        val system = systemReport(context)
        if (java == null && system == null && doing == null) return null
        return buildString {
            if (doing != null) append("It was in the middle of: ").append(doing).append("\n\n")
            if (java != null) append(java).append("\n\n")
            if (system != null) append(system)
            if (java == null && system == null) append("Android closed the app without saying why.")
        }.trim()
    }

    /**
     * Crashes outside Java (in the phone's video/graphics drivers) and being killed for using
     * too much memory leave no Java error. Android 11+ keeps a record of why the app last
     * closed; report it if it was abnormal and we haven't shown it before.
     */
    private fun systemReport(context: Context): String? {
        if (android.os.Build.VERSION.SDK_INT < 30) return null
        return runCatching {
            val am = context.getSystemService(android.app.ActivityManager::class.java)
            val info = am.getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull() ?: return null
            val prefs = context.getSharedPreferences("crashlog", Context.MODE_PRIVATE)
            if (info.timestamp <= prefs.getLong("seen", 0L)) return null
            prefs.edit().putLong("seen", info.timestamp).apply()
            val reason = when (info.reason) {
                android.app.ApplicationExitInfo.REASON_CRASH -> "crash (Java)"
                android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash (inside the phone's media/graphics code)"
                android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "killed: phone ran low on memory"
                android.app.ApplicationExitInfo.REASON_ANR -> "frozen (not responding)"
                android.app.ApplicationExitInfo.REASON_SIGNALED -> "killed by signal ${info.status}"
                android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "killed: excessive resource use"
                android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "failed to start"
                else -> return null // normal exits (swiped away, updated, etc.)
            }
            buildString {
                val whenText = java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.UK).format(java.util.Date(info.timestamp))
                // (the record doesn't say which version was running, so no version here)
                append("Endslate closed at $whenText: $reason\n")
                val shown = info.importance <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
                append("It was ${if (shown) "on screen" else "in the background (screen off or another app open)"}.\n")
                info.description?.let { append("Details: $it\n") }
                append("Memory at the time: ${info.pss / 1024} MB (PSS), ${info.rss / 1024} MB (RSS)\n")
                val trace = runCatching { info.traceInputStream?.use { it.readBytes() } }.getOrNull()
                if (trace != null) {
                    // ANR traces are text; native crash records are binary, so keep the readable parts.
                    val text = if (info.reason == android.app.ApplicationExitInfo.REASON_ANR) String(trace)
                    else readable(trace)
                    append("\n").append(text.take(5000))
                }
            }
        }.getOrNull()
    }

    /** The human-readable runs of characters in a binary crash record. */
    internal fun readable(bytes: ByteArray): String {
        val out = StringBuilder(); val run = StringBuilder()
        fun flush() { if (run.length >= 6) out.append(run).append('\n'); run.clear() }
        for (b in bytes) {
            val c = b.toInt() and 0xff
            if (c in 0x20..0x7e) run.append(c.toChar()) else flush()
        }
        flush()
        return out.lineSequence().filter { line ->
            listOf("signal", "Abort", "abort", "lib", "Cause", "fault", "SIG", "#0", "pc ", "media", "codec", "OMX", "c2.", "Fatal", "assert")
                .any { it in line }
        }.distinct().take(80).joinToString("\n")
    }
}
