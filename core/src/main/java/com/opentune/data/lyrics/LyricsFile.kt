package com.opentune.data.lyrics

/**
 * LRCLIB's Lyricsfile: a YAML document whose lines can carry a start for each word, which the
 * `syncedLyrics` beside it leaves out. Only the plain layout LRCLIB writes is read (a list of
 * lines, each with `text`, `start_ms`, `end_ms` and a list of `words`); in anything else a
 * listener may have uploaded, null, and the caller goes by the synced lyrics instead.
 */
internal object LyricsFile {
    private class Item(val text: String) { var start: Long? = null; var end: Long? = null; val words = mutableListOf<Item>() }

    private val FIELD = Regex("""^( *)(- +)?([a-z_]+):(?: +(.*))?$""")

    /** The lines, those with a time for each word marked so; null when it can't be read or most lines have none. */
    fun parse(yaml: String): List<LyricLine>? {
        val items = items(yaml) ?: return null
        val lines = items.mapIndexedNotNull { i, item ->
            val start = item.start ?: return@mapIndexedNotNull null
            val text = item.text.replace(SPACES, " ").trim()
            if (text.isEmpty()) return@mapIndexedNotNull null
            val end = item.end?.takeIf { it > start } ?: items.drop(i + 1).firstNotNullOfOrNull { n -> n.start?.takeIf { it > start } } ?: (start + LAST_LINE_MS)
            val words = words(text, item.words, end)
            LyricLine(start, end, text, words ?: LrcParser.spreadWords(text, start, end), wordSynced = words != null)
        }
        // A few timed lines among many that aren't would pass the whole song off as word by word.
        return lines.takeIf { l -> l.isNotEmpty() && l.count { it.wordSynced } * 2 >= l.size }
    }

    /**
     * [timed] laid over [text], each word taking the spaces and marks up to the next; null when
     * they aren't the same words, or one has no time.
     */
    private fun words(text: String, timed: List<Item>, lineEnd: Long): List<LyricWord>? {
        val sung = timed.filter { it.text.isNotBlank() }
        if (sung.isEmpty()) return null
        var from = 0
        val at = sung.map { w ->
            val word = w.text.replace(SPACES, " ").trim()
            val i = text.indexOf(word, from)
            // Only spaces and marks may lie between: letters would be words nobody timed.
            if (w.start == null || i < 0 || text.substring(from, i).any { it.isLetterOrDigit() }) return null
            from = i + word.length
            i
        }
        if (text.substring(from).any { it.isLetterOrDigit() }) return null
        val words = sung.mapIndexed { i, w ->
            LyricWord(text.substring(if (i == 0) 0 else at[i], at.getOrNull(i + 1) ?: text.length), w.start!!, w.end ?: 0)
        }
        // Most words come without an end.
        return LyricsQuality.fillWordEnds(words, lineEnd)
    }

    private fun items(yaml: String): List<Item>? {
        val rows = yaml.lineSequence().map { it.trimEnd('\r') }.dropWhile { it != "lines:" }.drop(1)
        val out = mutableListOf<Item>()
        var dash = -1
        var inWords = false
        for (row in rows) {
            if (row.isBlank()) continue
            // The next part of the document ("plain:").
            if (!row.startsWith(" ") && !row.startsWith("-")) break
            val (indent, mark, name, value) = (FIELD.matchEntire(row) ?: return null).destructured
            val at = indent.length
            if (mark.isNotEmpty()) {
                if (dash < 0) dash = at
                inWords = at > dash
                if (name != "text") return null
                val item = Item(scalar(value) ?: return null)
                if (inWords) (out.lastOrNull() ?: return null).words += item else out += item
                continue
            }
            val line = out.lastOrNull() ?: return null
            when (name) {
                "words" -> if (value.isNotEmpty() && value != "[]") return null
                "start_ms", "end_ms" -> {
                    val item = if (inWords) line.words.last() else line
                    val ms = value.toLongOrNull() ?: if (value == "null") null else return null
                    if (name == "start_ms") item.start = ms else item.end = ms
                }
            }
        }
        return out
    }

    /** A one-line YAML string; null for the styles that run over several. */
    private fun scalar(value: String): String? {
        val v = value.trim()
        return when {
            v.isEmpty() -> ""
            v.startsWith("'") -> v.takeIf { it.length >= 2 && it.endsWith("'") }?.let { it.substring(1, it.length - 1).replace("''", "'") }
            v.startsWith("\"") -> v.takeIf { it.length >= 2 && it.endsWith("\"") }?.let { unquoted(it.substring(1, it.length - 1)) }
            v[0] in "|>&*!{[%@`" -> null
            else -> v
        }
    }

    private fun unquoted(s: String): String? {
        if ('\\' !in s) return s
        val out = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i++]
            if (c != '\\') { out.append(c); continue }
            val e = s.getOrNull(i++) ?: return null
            val hex = when (e) { 'x' -> 2; 'u' -> 4; 'U' -> 8; else -> 0 }
            if (hex > 0) {
                val code = s.substring(i, minOf(i + hex, s.length)).takeIf { it.length == hex }?.toIntOrNull(16) ?: return null
                if (!Character.isValidCodePoint(code)) return null
                out.appendCodePoint(code)
                i += hex
            } else out.append(when (e) { 'n', 't', 'r', '_', 'N' -> ' '; '"', '\\', '/', ' ' -> e; else -> return null })
        }
        return out.toString()
    }

    private val SPACES = Regex("\\s+")
    private const val LAST_LINE_MS = 5_000L
}
