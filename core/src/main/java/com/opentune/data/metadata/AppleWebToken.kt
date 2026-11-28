package com.opentune.data.metadata

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.opentune.data.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Request

/**
 * The token Apple Music's web player uses for its catalogue reads, taken
 * from the player's own script (as BitChord does). Apple answers 401 unless
 * the request also says it comes from music.apple.com, so [request] sets
 * both. Shared by the Apple lyrics lookup and the animated covers.
 *
 * Kept on the phone between launches. Taking it costs a megabyte (Apple's
 * page and its script, measured, issue #48) and it stays good for months,
 * but it used to be held in memory only, so every time the app started
 * afresh the first song played paid that megabyte again. A kept token is
 * used until the date it carries itself, or until Apple refuses it.
 */
internal object AppleWebToken {
    const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"
    private val INDEX_SCRIPT = Regex("""/assets/index~[^"]+\.js""")
    private val TOKEN = Regex("""eyJ[A-Za-z0-9_-]+\.eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+""")

    private val lock = Mutex()
    @Volatile private var token: String? = null
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        val p = context.getSharedPreferences("apple_web_token", Context.MODE_PRIVATE)
        prefs = p
        token = p.getString(K_TOKEN, null)?.takeIf { usable(it, System.currentTimeMillis()) }
    }

    suspend fun get(): String? = token?.takeIf { usable(it, System.currentTimeMillis()) } ?: lock.withLock {
        token?.takeIf { usable(it, System.currentTimeMillis()) } ?: run {
            val page = text("https://music.apple.com/us/new") ?: return@run null
            val script = INDEX_SCRIPT.find(page)?.value ?: return@run null
            text("https://music.apple.com$script")?.let { TOKEN.find(it)?.value }
        }?.also {
            token = it
            prefs?.edit { putString(K_TOKEN, it) }
        }
    }

    /** After a refusal: Apple has turned the token over, so the next read takes a fresh one. */
    fun forget() {
        token = null
        prefs?.edit { remove(K_TOKEN) }
    }

    /**
     * Whether [jwt] may still be sent at [nowMs]: it says when it runs out
     * (`exp`, in seconds), and a day short of that is taken as the end. One
     * that can't be read is used as it was before it could be kept: until refused.
     */
    internal fun usable(jwt: String, nowMs: Long): Boolean {
        val exp = expiryMs(jwt) ?: return true
        return nowMs < exp - DAY_MS
    }

    internal fun expiryMs(jwt: String): Long? = runCatching {
        val payload = jwt.split('.').getOrNull(1) ?: return@runCatching null
        val json = String(java.util.Base64.getUrlDecoder().decode(payload), Charsets.UTF_8)
        Json.parseToJsonElement(json).jsonObject["exp"]?.jsonPrimitive?.longOrNull?.let { it * 1000 }
    }.getOrNull()

    fun request(url: String, bearer: String): Request = Request.Builder().url(url)
        .header("User-Agent", USER_AGENT)
        .header("Authorization", "Bearer $bearer")
        .header("Origin", "https://music.apple.com")
        .header("Referer", "https://music.apple.com/")
        .build()

    private suspend fun text(url: String): String? = runInterruptible(Dispatchers.IO) {
        Http.client.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build()).execute()
            .use { if (it.isSuccessful) it.body?.string() else null }
    }

    private const val K_TOKEN = "token"
    private const val DAY_MS = 24L * 60 * 60 * 1000
}
