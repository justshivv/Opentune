package com.opentune.data

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi

/**
 * Notes in the app's log how it was closed since it last looked, as Android tells it: by the
 * person, by a crash, for memory, or because it stopped answering, then with what its main
 * thread was doing. Android keeps this from version 11 on.
 */
object AppExits {
    internal const val TAG = "Exit"
    private const val LAST = "last"
    private const val MOST = 8
    private const val MAX_FRAMES = 40

    fun note(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val app = context.applicationContext
        Thread({ runCatching { read(app) }.onFailure { DebugLog.w(TAG, "Couldn't read how the app was closed: ${it.message}") } }, "app-exits")
            .apply { isDaemon = true }.start()
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun read(app: Context) {
        val prefs = app.getSharedPreferences("app_exits", Context.MODE_PRIVATE)
        val seen = prefs.getLong(LAST, 0L)
        val exits = app.getSystemService(ActivityManager::class.java)
            ?.getHistoricalProcessExitReasons(app.packageName, 0, MOST).orEmpty()
            .filter { it.timestamp > seen }.sortedBy { it.timestamp }
        if (exits.isEmpty()) return
        val time = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US)
        for (e in exits) {
            val trace = if (e.reason != ApplicationExitInfo.REASON_ANR) "" else
                runCatching { e.traceInputStream?.bufferedReader()?.useLines { mainThread(it) } }.getOrNull().orEmpty()
            DebugLog.i(TAG, "Closed at ${time.format(java.util.Date(e.timestamp))}: ${reason(e.reason)}" +
                    (e.description?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: "") +
                    ", ${if (e.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) "on screen" else "in the background"}, ${e.pss / 1024} MB" + trace)
        }
        prefs.edit().putLong(LAST, exits.last().timestamp).apply()
    }

    /** The main thread's part of an Android "not responding" trace, each line indented as the log's own stacks are. */
    internal fun mainThread(lines: Sequence<String>): String =
        lines.dropWhile { !it.startsWith("\"main\"") }.takeWhile { it.isNotBlank() }
            .filter { !it.trimStart().startsWith("| ") }.take(MAX_FRAMES)
            .joinToString("") { "\n    ${it.trim()}" }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun reason(code: Int): String = when (code) {
        ApplicationExitInfo.REASON_ANR -> "it stopped answering"
        ApplicationExitInfo.REASON_CRASH -> "it crashed"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "it crashed in native code"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "the phone was short of memory"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "it used too much of the phone"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "closed by the person"
        ApplicationExitInfo.REASON_USER_STOPPED -> "the phone's user was stopped"
        ApplicationExitInfo.REASON_SIGNALED -> "ended by the system"
        ApplicationExitInfo.REASON_EXIT_SELF -> "it ended itself"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "it couldn't start"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "a permission changed"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "something it depends on died"
        else -> "reason $code"
    }
}
