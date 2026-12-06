package com.opentune.i18n

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Desktop translation engine backed by the shared `i18n/<tag>.json` tables from `:core`.
 * Starts in English unless the listener picks a language in Settings. Backed by Compose
 * snapshot state so switching languages updates every label in place without rebuilding
 * the app or losing the open page.
 */
object Tr {
    private const val PREFS_NAME = "opentune_desktop_i18n"
    private const val KEY_LANG = "language"
    private val RTL_LANGS = setOf("ar", "fa", "ur")

    data class Choice(val tag: String, val label: String)

    /** English plus all 35 translated languages shipped in `core/src/main/assets/i18n/`. */
    val CHOICES: List<Choice> = listOf(
        Choice("en", "English"),
        Choice("ar", "العربية"),
        Choice("bn", "বাংলা"),
        Choice("cs", "Čeština"),
        Choice("de", "Deutsch"),
        Choice("el", "Ελληνικά"),
        Choice("es", "Español"),
        Choice("fa", "فارسی"),
        Choice("fr", "Français"),
        Choice("gu", "ગુજરાતી"),
        Choice("hi", "हिन्दी"),
        Choice("hu", "Magyar"),
        Choice("id", "Bahasa Indonesia"),
        Choice("it", "Italiano"),
        Choice("ja", "日本語"),
        Choice("kn", "ಕನ್ನಡ"),
        Choice("ko", "한국어"),
        Choice("ml", "മലയാളം"),
        Choice("mr", "मराठी"),
        Choice("ms", "Bahasa Melayu"),
        Choice("nl", "Nederlands"),
        Choice("pa", "ਪੰਜਾਬੀ"),
        Choice("pl", "Polski"),
        Choice("pt", "Português"),
        Choice("ro", "Română"),
        Choice("ru", "Русский"),
        Choice("sv", "Svenska"),
        Choice("ta", "தமிழ்"),
        Choice("te", "తెలుగు"),
        Choice("th", "ไทย"),
        Choice("tr", "Türkçe"),
        Choice("uk", "Українська"),
        Choice("ur", "اردو"),
        Choice("vi", "Tiếng Việt"),
        Choice("zh-CN", "简体中文"),
        Choice("zh-TW", "繁體中文"),
    )

    val TAGS: List<String> = CHOICES.map { it.tag }.filter { it != "en" }

    private val json = Json { ignoreUnknownKeys = true }
    private var appCtx: Context? = null

    private var table by mutableStateOf<Map<String, String>>(emptyMap())
    var language by mutableStateOf("en")
        private set

    val isRtl: Boolean get() = language in RTL_LANGS

    fun init(context: Context) {
        appCtx = context
        val saved = context.getSharedPreferences(PREFS_NAME, 0).getString(KEY_LANG, "en")?.trim().orEmpty()
        applyTag(saved.ifBlank { "en" }, persist = false)
    }

    fun select(tag: String) {
        applyTag(tag.trim().ifBlank { "en" }, persist = true)
    }

    private fun applyTag(tag: String, persist: Boolean) {
        val resolved = resolve(tag)
        if (persist) {
            appCtx?.getSharedPreferences(PREFS_NAME, 0)?.edit()?.putString(KEY_LANG, resolved)?.apply()
        }
        table = if (resolved == "en") emptyMap() else loadFromResources(resolved)
        language = resolved
    }

    fun t(english: String): String {
        val map = table
        return if (map.isEmpty()) english else map[english] ?: english
    }

    /** [template] with `{0}`, `{1}`… replaced by [args] in order. */
    fun f(template: String, vararg args: Any?): String {
        val text = t(template)
        if (args.isEmpty() || '{' !in text) return text
        val out = StringBuilder(text.length + 16)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '{') {
                val close = text.indexOf('}', i + 1)
                val index = if (close > i + 1) text.substring(i + 1, close).toIntOrNull() else null
                if (index != null && index in args.indices) {
                    out.append(args[index]); i = close + 1; continue
                }
            }
            out.append(c); i++
        }
        return out.toString()
    }

    private fun resolve(tag: String): String {
        val locale = Locale.forLanguageTag(tag.replace('_', '-'))
        val lang = when (locale.language) { "in" -> "id"; "iw" -> "he"; else -> locale.language }
        if (lang.isBlank() || lang == "en") return "en"
        if (lang == "zh") {
            val traditional = locale.script == "Hant" || locale.country in setOf("TW", "HK", "MO") ||
                tag.equals("zh-TW", true)
            return if (traditional) "zh-TW" else "zh-CN"
        }
        return if (lang in TAGS) lang else "en"
    }

    private fun loadFromResources(tag: String): Map<String, String> = runCatching {
        val stream = Thread.currentThread().contextClassLoader.getResourceAsStream("i18n/$tag.json")
            ?: return emptyMap()
        val raw = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val obj = json.decodeFromString<JsonObject>(raw)
        HashMap<String, String>(obj.size * 2).apply {
            for ((k, v) in obj) {
                val str = v.jsonPrimitive.contentOrNull
                if (!str.isNullOrEmpty()) put(k, str)
            }
        }
    }.getOrDefault(emptyMap())
}
