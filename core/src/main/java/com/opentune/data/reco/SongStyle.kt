package com.opentune.data.reco

import com.opentune.data.model.Song

/**
 * What a song's title says about how it sounds, without hearing it: the script it's written
 * in, which mostly follows the language it's sung in, and the style words uploads put in
 * their titles ("Lofi", "Slowed + Reverb", "Remix", "Acoustic", "Live", ...).
 *
 * How a song really sounds (tempo, key, energy) is only known once it has been played here
 * and read (see [SongTraits]); a radio's new picks haven't been. Their titles are always
 * there, so AutoPlay keeps to the language and the style of what the listener is playing
 * through with these, and moves with them when they change (see QueueEngine and Autoplay).
 */
object SongStyle {
    enum class Script {
        LATIN, CYRILLIC, GREEK, ARABIC, HEBREW, DEVANAGARI, BENGALI, GURMUKHI, GUJARATI, ORIYA,
        TAMIL, TELUGU, KANNADA, MALAYALAM, SINHALA, THAI, HANGUL, KANA, HAN, OTHER,
    }

    data class Style(val script: Script?, val tags: Set<String>)

    /** What [songs] (the latest first) have in common: their main script and how many carry each tag. */
    data class Target(val script: Script?, val scriptShare: Double, val tagShare: Map<String, Double>)

    /** Style words, by tag. "live" only counts in brackets or after a dash: "Live Forever" is a name. */
    private val TAGS: List<Pair<String, Regex>> = listOf(
        "lofi" to Regex("""\blo[\s-]?fi\b"""),
        "slowed" to Regex("""\b(slowed|reverb)\b"""),
        "spedup" to Regex("""\b(sped|speed)\s*up\b|\bnightcore\b"""),
        "remix" to Regex("""\b(remix|bootleg|flip|club mix|vip mix)\b"""),
        "acoustic" to Regex("""\b(acoustic|unplugged)\b"""),
        "instrumental" to Regex("""\b(instrumental|karaoke|bgm)\b"""),
        "phonk" to Regex("""\bphonk\b"""),
        "devotional" to Regex("""\b(bhajan|aarti|qawwali|kirtan|naat|gospel|worship|mantra|stotram|chalisa)\b"""),
        "8d" to Regex("""\b8d\b"""),
    )
    private val LIVE = Regex("""\blive\b""")
    private val ASIDES = Regex("""[(\[【]([^)\]】]*)[)\]】]|\s[-–—|]\s(.*)$""")

    fun of(song: Song): Style = Style(scriptOf(song.title) ?: scriptOf(song.artist), tagsOf(song.title))

    internal fun tagsOf(title: String): Set<String> {
        val t = title.lowercase()
        val tags = TAGS.filter { (_, re) -> re.containsMatchIn(t) }.mapTo(HashSet()) { it.first }
        val asides = ASIDES.findAll(t).joinToString(" ") { it.value }
        if (LIVE.containsMatchIn(asides)) tags += "live"
        return tags
    }

    /** The script most of [text]'s letters are in; null with no letters. Any kana means Japanese. */
    internal fun scriptOf(text: String): Script? {
        val counts = HashMap<Script, Int>()
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            // Vowel signs count with their letters: an Indic word is half signs.
            val script = Character.UnicodeScript.of(cp)
            if (script == Character.UnicodeScript.COMMON || script == Character.UnicodeScript.INHERITED || script == Character.UnicodeScript.UNKNOWN) continue
            val s = when (script) {
                Character.UnicodeScript.LATIN -> Script.LATIN
                Character.UnicodeScript.CYRILLIC -> Script.CYRILLIC
                Character.UnicodeScript.GREEK -> Script.GREEK
                Character.UnicodeScript.ARABIC -> Script.ARABIC
                Character.UnicodeScript.HEBREW -> Script.HEBREW
                Character.UnicodeScript.DEVANAGARI -> Script.DEVANAGARI
                Character.UnicodeScript.BENGALI -> Script.BENGALI
                Character.UnicodeScript.GURMUKHI -> Script.GURMUKHI
                Character.UnicodeScript.GUJARATI -> Script.GUJARATI
                Character.UnicodeScript.ORIYA -> Script.ORIYA
                Character.UnicodeScript.TAMIL -> Script.TAMIL
                Character.UnicodeScript.TELUGU -> Script.TELUGU
                Character.UnicodeScript.KANNADA -> Script.KANNADA
                Character.UnicodeScript.MALAYALAM -> Script.MALAYALAM
                Character.UnicodeScript.SINHALA -> Script.SINHALA
                Character.UnicodeScript.THAI -> Script.THAI
                Character.UnicodeScript.HANGUL -> Script.HANGUL
                Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> Script.KANA
                Character.UnicodeScript.HAN -> Script.HAN
                else -> Script.OTHER
            }
            counts.merge(s, 1, Int::plus)
        }
        if (counts.isEmpty()) return null
        if ((counts[Script.KANA] ?: 0) > 0) return Script.KANA
        // A title in its own script with a Latin word or two ("Kesariya (From Brahmastra)") is in its own script.
        val nonLatin = counts.filterKeys { it != Script.LATIN && it != Script.OTHER }.maxByOrNull { it.value }
        if (nonLatin != null && nonLatin.value * 3 >= (counts[Script.LATIN] ?: 0)) return nonLatin.key
        return counts.maxBy { it.value }.key
    }

    /** What the latest of [songs] share, the latest counting most; null for no songs. */
    fun target(songs: List<Song>): Target? {
        if (songs.isEmpty()) return null
        val styles = songs.take(TARGET_SONGS).map(::of)
        val weights = styles.indices.map { 1.0 / (it + 1) }
        val total = weights.sum()
        val scripts = HashMap<Script, Double>()
        styles.forEachIndexed { i, s -> s.script?.let { scripts.merge(it, weights[i], Double::plus) } }
        val main = scripts.maxByOrNull { it.value }
        val tags = HashMap<String, Double>()
        styles.forEachIndexed { i, s -> s.tags.forEach { tags.merge(it, weights[i] / total, Double::plus) } }
        return Target(main?.key, (main?.value ?: 0.0) / total, tags)
    }

    /**
     * How well [style] goes with [target], 0..1: written in the same script, and carrying the
     * style words the target's songs carry, not ones they don't. A target that is itself mixed
     * asks less of a song.
     */
    fun fit(style: Style, target: Target?): Double {
        if (target == null) return 1.0
        val script = when {
            target.script == null || style.script == null -> 1.0
            style.script == target.script -> 1.0
            else -> 1.0 - target.scriptShare
        }
        val wanted = target.tagShare.filterValues { it >= 0.5 }.keys
        val missing = wanted.count { it !in style.tags }
        val extra = style.tags.count { (target.tagShare[it] ?: 0.0) < 0.25 }
        val tags = (1.0 - 0.5 * (missing + extra)).coerceIn(0.0, 1.0)
        return SCRIPT_PART * script + (1 - SCRIPT_PART) * tags
    }

    /** How many of the latest songs played through make up the target. */
    const val TARGET_SONGS = 3
    private const val SCRIPT_PART = 0.65
}
