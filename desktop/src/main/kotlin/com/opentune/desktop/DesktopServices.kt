package com.opentune.desktop

import com.opentune.core.BuildConfig
import com.opentune.data.Http
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Where library logging goes: SLF4J's simple logger, to standard error, which
 * [CrashLog] copies into desktop.log. Without it the libraries that log
 * through SLF4J (Ktor, NewPipe's) said nothing, after a warning saying so.
 * A -D on the command line wins over these.
 */
internal object Logging {
    fun install() {
        fun default(key: String, value: String) { if (System.getProperty(key) == null) System.setProperty(key, value) }
        default("org.slf4j.simpleLogger.logFile", "System.err")
        default("org.slf4j.simpleLogger.defaultLogLevel", "info")
        default("org.slf4j.simpleLogger.showDateTime", "true")
        default("org.slf4j.simpleLogger.dateTimeFormat", "HH:mm:ss.SSS")
        default("org.slf4j.simpleLogger.showThreadName", "false")
        default("org.slf4j.simpleLogger.log.io.ktor", "warn")
    }
}

/**
 * Whether a newer OpenTune is out, from GitHub's API for the latest release: its version, notes
 * and files. When the API says no (it allows 60 requests an hour from one address), the version
 * is read from where the "latest release" page redirects to, which has no such limit, and the
 * files' addresses are built from the names every release uses. Checked at start, at most every
 * six hours, and from Settings → About; a newer one shows a banner. Nothing is downloaded until
 * the listener asks (UpdateInstaller).
 */
internal object Updates {
    const val LATEST_API = "https://api.github.com/repos/justshivv/Opentune/releases/latest"
    const val LATEST_PAGE = "https://github.com/justshivv/Opentune/releases/latest"
    private const val EVERY_MS = 6L * 60 * 60 * 1000
    private val TAG = Regex("""/releases/tag/v?([0-9][0-9A-Za-z.\-]*)$""")

    /** A newer release: its version without the "v", its tag, page, a line of its notes and its files. */
    data class Found(
        val version: String,
        val tag: String,
        val page: String,
        val notes: String = "",
        val assets: List<UpdateFiles.Asset> = UpdateFiles.expectedAssets(tag),
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs by lazy { appContext.getSharedPreferences("updates", 0) }
    private val client by lazy { Http.client.newBuilder().followRedirects(false).followSslRedirects(false).callTimeout(10, TimeUnit.SECONDS).build() }

    private val _enabled = MutableStateFlow(true)
    /** Settings → About → Check automatically. */
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _found = MutableStateFlow<Found?>(null)
    /** A newer release, when one was found. */
    val found: StateFlow<Found?> = _found.asStateFlow()

    private val _checking = MutableStateFlow(false)
    val checking: StateFlow<Boolean> = _checking.asStateFlow()

    private val _checked = MutableStateFlow(0L)
    /** When the last check answered, or 0. */
    val checked: StateFlow<Long> = _checked.asStateFlow()

    private val _failed = MutableStateFlow(false)
    /** Whether the last check couldn't reach GitHub. */
    val failed: StateFlow<Boolean> = _failed.asStateFlow()

    private val _dismissed = MutableStateFlow<String?>(null)
    /** The version whose banner was closed: not shown again for that one. */
    val dismissed: StateFlow<String?> = _dismissed.asStateFlow()

    fun start() {
        _enabled.value = prefs.getBoolean("enabled", true)
        _dismissed.value = prefs.getString("dismissed", null)
        _checked.value = prefs.getLong("checked", 0L)
        prefs.getString("found", null)?.let { v ->
            if (newer(v, BuildConfig.VERSION_NAME)) {
                val tag = prefs.getString("foundTag", null) ?: "v$v"
                _found.value = Found(v, tag, pageFor(tag), prefs.getString("foundNotes", null).orEmpty())
            }
        }
        if (_enabled.value && System.currentTimeMillis() - _checked.value > EVERY_MS) scope.launch { check() }
    }

    fun setEnabled(on: Boolean) {
        _enabled.value = on
        prefs.edit().putBoolean("enabled", on).apply()
        if (on) scope.launch { check() }
    }

    fun dismiss(version: String) {
        _dismissed.value = version
        prefs.edit().putString("dismissed", version).apply()
    }

    fun checkNow() { scope.launch { check() } }

    private fun pageFor(tag: String) = "https://github.com/justshivv/Opentune/releases/tag/$tag"

    private suspend fun check() = withContext(Dispatchers.IO) {
        if (_checking.value) return@withContext
        _checking.value = true
        try {
            val latest = runCatching { latestRelease() }
            _failed.value = latest.isFailure
            latest.onFailure { System.err.println("[updates] ${it.message}"); return@withContext }
            val release = latest.getOrNull()
            val now = System.currentTimeMillis()
            _checked.value = now
            val edit = prefs.edit().putLong("checked", now)
            if (release != null && newer(release.version, BuildConfig.VERSION_NAME)) {
                _found.value = release
                edit.putString("found", release.version).putString("foundTag", release.tag).putString("foundNotes", release.notes)
            } else {
                _found.value = null
                edit.remove("found").remove("foundTag").remove("foundNotes")
            }
            edit.apply()
        } finally {
            _checking.value = false
        }
    }

    /** The latest release; null when there's none. Throws when GitHub can't be reached. */
    private fun latestRelease(): Found? {
        val viaApi = runCatching {
            client.newCall(Request.Builder().url(LATEST_API).header("Accept", "application/vnd.github+json").build()).execute().use { r ->
                if (r.code == 404) return null
                kotlin.check(r.isSuccessful) { "GitHub's API answered ${r.code}" }
                parseRelease(JSONObject(r.body?.string().orEmpty()))
            }
        }
        viaApi.getOrNull()?.let { return it }
        System.err.println("[updates] ${viaApi.exceptionOrNull()?.message ?: "No release in the API's answer"}; reading the releases page")
        client.newCall(Request.Builder().url(LATEST_PAGE).head().build()).execute().use { r ->
            val location = r.header("Location") ?: error("No redirect (HTTP ${r.code})")
            val version = versionIn(location) ?: error("No version in $location")
            val tag = location.substringBefore('?').substringAfterLast('/')
            return Found(version, tag, pageFor(tag))
        }
    }

    /** A release as GitHub's API gives it; null without a tag. */
    fun parseRelease(obj: JSONObject): Found? {
        val tag = obj.optString("tag_name").takeIf { it.isNotBlank() } ?: return null
        val assets = obj.optJSONArray("assets") ?: JSONArray()
        return Found(
            version = tag.removePrefix("v"),
            tag = tag,
            page = obj.optString("html_url").takeIf { it.startsWith("https://github.com/") } ?: pageFor(tag),
            notes = UpdateFiles.shortNotes(obj.optString("body")),
            assets = (0 until assets.length()).mapNotNull { i ->
                val a = assets.optJSONObject(i) ?: return@mapNotNull null
                val name = a.optString("name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val url = a.optString("browser_download_url").takeIf { it.startsWith("https://") } ?: return@mapNotNull null
                UpdateFiles.Asset(name, url, a.optLong("size", 0))
            },
        )
    }

    /** The version in a release page's address, without its "v". */
    fun versionIn(url: String): String? = TAG.find(url.substringBefore('?'))?.groupValues?.get(1)

    /**
     * Whether [candidate] is a later version than [current]: compared number by number, and a
     * release later than its own pre-release ("1.2.0" after "1.2.0-beta").
     */
    fun newer(candidate: String, current: String): Boolean {
        fun parts(v: String) = v.removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val a = parts(candidate)
        val b = parts(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return !candidate.contains('-') && current.contains('-')
    }
}

/**
 * The anonymous install count, off unless the listener turns it on (Settings →
 * About). When on, once a day: a random installation ID made on this computer
 * and the app's version, to the same service the phone reports to. No songs,
 * no account, no hardware IDs, no play counts.
 */
internal object DesktopUsage {
    private const val CONFIG = "https://justshivv.github.io/Opentune/usage-config.json"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs by lazy { appContext.getSharedPreferences("usage_desktop", 0) }
    private val client by lazy { Http.client.newBuilder().callTimeout(8, TimeUnit.SECONDS).build() }
    private val ist = ZoneId.of("Asia/Kolkata")

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    fun start() {
        _enabled.value = prefs.getBoolean("enabled", false)
        if (_enabled.value) scope.launch { report() }
    }

    fun setEnabled(on: Boolean) {
        _enabled.value = on
        prefs.edit().putBoolean("enabled", on).commit()
        if (on) scope.launch { report() }
    }

    /** The version as reported: marked as the desktop's, so the dashboard can tell it from the phone's. */
    fun reportedVersion(name: String = BuildConfig.VERSION_NAME) = if ('-' in name) "$name.desktop" else "$name-desktop"

    /** What goes out, and nothing else. */
    fun payload(id: String, version: String, revision: Long, day: LocalDate): JSONObject = JSONObject()
        .put("installationId", id)
        .put("currentVersion", version)
        .put("versionRevision", revision)
        .put("days", JSONArray().put(JSONObject().put("day", day.toString()).put("version", version).put("timeZone", "Asia/Kolkata").put("plays", 0)))

    private fun report() {
        if (!_enabled.value) return
        val today = LocalDate.now(ist)
        if (prefs.getString("sent-day", null) == today.toString()) return
        val id = prefs.getString("installation", null) ?: UUID.randomUUID().toString().also { prefs.edit().putString("installation", it).commit() }
        val version = reportedVersion()
        var revision = prefs.getLong("revision", 0L)
        if (prefs.getString("version", null) != version || revision < 1) {
            revision += 1
            prefs.edit().putString("version", version).putLong("revision", revision).commit()
        }
        runCatching {
            val base = endpoint() ?: return
            val body = payload(id, version, revision, today).toString().toRequestBody("application/json".toMediaType())
            client.newCall(Request.Builder().url("$base/v1/activity").post(body).build()).execute().use { r ->
                if (r.isSuccessful) prefs.edit().putString("sent-day", today.toString()).commit()
            }
        }.onFailure { System.err.println("[usage] not sent: ${it.message}") }
    }

    /** The service's address from the published configuration: HTTPS only. */
    private fun endpoint(): String? {
        client.newCall(Request.Builder().url(CONFIG).build()).execute().use { r ->
            if (!r.isSuccessful) return null
            val text = r.body?.string()?.takeIf { it.length <= 4096 } ?: return null
            val url = JSONObject(text).optString("apiBase").toHttpUrlOrNull() ?: return null
            if (!url.isHttps) return null
            return url.toString().trimEnd('/')
        }
    }
}
