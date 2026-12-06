package com.opentune.i18n

import android.content.Context
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Desktop translation engine backed by the shared `i18n/<tag>.json` tables from `:core`.
 * Automatically detects the OS language (e.g. Spanish on Windows in Spanish) and allows
 * overriding the language at runtime from Desktop Settings.
 */
object Tr {
    private const val PREFS_NAME = "opentune_desktop_i18n"
    private const val KEY_LANG = "language"

    val TAGS = listOf(
        "ar", "bn", "cs", "de", "el", "es", "fa", "fr", "gu", "hi", "hu", "id", "it", "ja", "kn", "ko", "ml", "mr", "ms",
        "nl", "pa", "pl", "pt", "ro", "ru", "sv", "ta", "te", "th", "tr", "uk", "ur", "vi", "zh-CN", "zh-TW",
    )

    val CHOICES: List<Pair<String, String>> = listOf(
        "" to "System default",
        "es" to "Español",
        "en" to "English",
        "pt" to "Português",
        "fr" to "Français",
        "de" to "Deutsch",
        "it" to "Italiano",
    )

    private val json = Json { ignoreUnknownKeys = true }

    @Volatile private var table: Map<String, String> = emptyMap()
    @Volatile var language: String = "en"
        private set

    private var appCtx: Context? = null

    private val _selectedTag = MutableStateFlow("")
    val selectedTag: StateFlow<String> = _selectedTag.asStateFlow()

    /** Extra desktop-specific Spanish phrases not present in the mobile `es.json` table. */
    private val DESKTOP_ES_EXTRAS = mapOf(
        "System default" to "Automático (Sistema)",
        "PLAYING FROM" to "REPRODUCIENDO DESDE",
        "Playing from" to "Reproduciendo desde",
        "Up next" to "A continuación",
        "Up Next" to "A continuación",
        "OpenTune" to "OpenTune",
        "Home" to "Inicio",
        "Search" to "Buscar",
        "Library" to "Biblioteca",
        "Settings" to "Ajustes",
        "Sources" to "Fuentes",
        "Server" to "Servidor",
        "Playlists" to "Playlists",
        "Liked" to "Me gusta",
        "Liked Songs" to "Canciones que te gustan",
        "Recently Played" to "Escuchado recientemente",
        "Queue" to "Cola",
        "Lyrics" to "Letras",
        "No lyrics" to "Sin letra",
        "Nothing playing" to "Sin reproducción",
        "Appearance" to "Apariencia",
        "Language" to "Idioma",
        "App language" to "Idioma de la aplicación",
        "Playback" to "Reproducción",
        "Audio & Equalizer" to "Audio y ecualizador",
        "Integrations" to "Integraciones",
        "Local Server" to "Servidor local",
        "Audio Sources" to "Fuentes de audio",
        "Search songs, artists, albums..." to "Buscar canciones, artistas, álbumes...",
        "Search YouTube Music" to "Buscar en YouTube Music",
        "Play" to "Reproducir",
        "Pause" to "Pausar",
        "Shuffle" to "Aleatorio",
        "Repeat" to "Repetir",
        "Sleep timer" to "Temporizador",
        "Off" to "Desactivado",
        "End of song" to "Al terminar la canción",
        "System" to "Sistema",
        "Dark" to "Oscuro",
        "Light" to "Claro",
        "Theme" to "Tema",
        "Close" to "Cerrar",
        "Cancel" to "Cancelar",
        "Save" to "Guardar",
        "Delete" to "Eliminar",
        "Create" to "Crear",
        "New playlist" to "Nueva playlist",
    )

    fun init(context: Context) {
        appCtx = context
        val saved = context.getSharedPreferences(PREFS_NAME, 0).getString(KEY_LANG, "")?.trim().orEmpty()
        applyTag(saved, persist = false)
    }

    fun setLanguage(tag: String) {
        applyTag(tag.trim(), persist = true)
    }

    private fun applyTag(tag: String, persist: Boolean) {
        if (persist) {
            appCtx?.getSharedPreferences(PREFS_NAME, 0)?.edit()?.putString(KEY_LANG, tag)?.apply()
        }
        val resolved = resolve(tag.ifBlank { Locale.getDefault().toLanguageTag() })
        table = if (resolved == "en") {
            emptyMap()
        } else {
            val loaded = loadFromResources(resolved)
            if (resolved == "es") DESKTOP_ES_EXTRAS + loaded else loaded
        }
        language = resolved
        _selectedTag.value = tag
    }

    fun t(english: String): String = if (table.isEmpty()) english else table[english] ?: english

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
