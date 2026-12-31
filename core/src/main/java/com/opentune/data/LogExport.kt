package com.opentune.data

import android.os.Build
import android.os.Process
import com.opentune.core.BuildConfig
import com.opentune.data.account.AccountStore
import com.opentune.data.settings.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The log for "Copy log" when reporting a problem: a short header, the app's
 * own lines from [AppLog], then the warnings and errors logcat holds for this
 * process. Info lines from logcat are left out; on Android 15 they are mostly
 * one line per frame from the view system. Cookies are never logged, and
 * lines carrying a stream URL are cut at the query so its signature doesn't
 * travel. A music server URL's token and salt are blanked out too.
 */
object LogExport {
    suspend fun recent(): String = withContext(Dispatchers.IO) {
        val header = buildString {
            appendLine("NepTune ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})${if (BuildConfig.DEBUG) " debug" else ""}")
            appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Signed in: ${AccountStore.signedIn.value}")
            appendLine("Settings: ${AppSettings.playback.value}")
        }
        val lines = AppLog.all().map(AppLog::clean)
        val (earlier, own) = split(lines)
        val held = hangs(lines).ifEmpty { "None noted" }
        val system = runCatching {
            val process = ProcessBuilder(
                "logcat", "-d", "-t", "400", "--pid", Process.myPid().toString(), "*:W",
            ).redirectErrorStream(true).start()
            process.inputStream.bufferedReader().use { it.readText() }.takeLast(SYSTEM_CHARS)
        }.getOrElse { "Couldn't read logcat: ${it.message}" }
        val crash = CrashLog.last()?.let { "\n\n== Last crash ==\n$it" }.orEmpty()
        val text = "$header\n== Hangs and closings ==\n$held\n\n== Earlier, playback only ==\n$earlier\n\n== App log ==\n$own\n\n== System warnings and errors ==\n$system$crash"
        AppLog.clean(text)
    }

    // Clipboard and share intents travel through a 1 MB binder buffer, two bytes a character.
    private const val OWN_CHARS = 40_000
    private const val EARLIER_CHARS = 50_000

    private const val HANG_CHARS = 16_000

    /** What [HangWatch] and [AppExits] noted, wherever in the log: it says why the app hung, however much was logged since. */
    internal fun hangs(lines: List<String>): String {
        var inside = false
        return lines.filter { line ->
            if (!line.startsWith("    ")) inside = line.take(40).let { " ${HangWatch.TAG}: " in it || " ${AppExits.TAG}: " in it }
            inside
        }.joinToString("\n").takeLast(HANG_CHARS)
    }

    /** Tags that say a lot, and little of what was heard. */
    private val CHATTY = listOf("OpenTune", "InnerTubeX", "Connect", "RelayPool", "Opening", "Home", "PoTokenGenerator", "PoTokenWebView", "PlaylistImport")

    /** Of those, the ones whose warnings say why a song didn't play. */
    private val RESOLVERS = listOf("OpenTune", "InnerTubeX")

    /** The newest [lines] whole, and what of those before them tells how songs played: a drive an hour ago, not only the last minutes. */
    internal fun split(lines: List<String>): Pair<String, String> {
        var chars = 0
        val recent = lines.takeLastWhile { chars += it.length + 1; chars <= OWN_CHARS }
            // The newest alone may be longer: a server's whole error page, say.
            .ifEmpty { lines.takeLast(1).map { it.take(OWN_CHARS) } }
        // An error's own lines go with the one that names it.
        var chatty = false
        val earlier = lines.dropLast(recent.size).filter { line ->
            if (!line.startsWith("    ")) line.take(40).let { start ->
                chatty = CHATTY.any { " $it: " in start && " E $it: " !in start } && RESOLVERS.none { " W $it: " in start }
            }
            !chatty
        }
        return earlier.joinToString("\n").takeLast(EARLIER_CHARS) to recent.joinToString("\n")
    }
    private const val SYSTEM_CHARS = 20_000
}
