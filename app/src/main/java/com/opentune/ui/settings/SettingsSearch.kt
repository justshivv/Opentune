package com.opentune.ui.settings

import java.text.Normalizer
import java.util.Locale

/**
 * Finding a setting by what someone types: accents and case don't matter, words can come in any
 * order, and the best match comes first. When nothing matches as typed, a small typo or another
 * ending of a word is let through, and after that a word too many.
 */
internal object SettingsSearch {
    /** What one setting can be found by. Each list holds the English and the app's own language. */
    class Words(titles: List<String>, keywords: List<String>, group: List<String>, page: List<String>) {
        val titles = titles.map(::plain).distinct()
        val title = this.titles.flatMap { it.split(' ') }.distinct()
        val keywords = keywords.flatMap(::words).distinct()
        val group = group.flatMap(::words).distinct()
        val place = this.group + page.flatMap(::words).distinct()
    }

    /** Accents that sit on a letter; vowel signs of scripts that spell with them stay. */
    private val MARKS = Regex("[\\u0300-\\u036F\\u064B-\\u065F\\u0670]")
    private val APART = Regex("[^\\p{L}\\p{M}\\p{N}]+")
    private val QUOTES = Regex("['’‘ʼ`]")

    /** Letters that aren't a plain one with an accent, but are typed as one. */
    private val LETTERS = mapOf(
        'ł' to "l", 'ø' to "o", 'đ' to "d", 'ð' to "d", 'ı' to "i", 'ß' to "ss", 'æ' to "ae", 'œ' to "oe", 'þ' to "th", 'ς' to "σ",
        'ي' to "ی", 'ك' to "ک", 'ـ' to "",
    )
    private val SPELLINGS = listOf("colour" to "color", "grey" to "gray", "centre" to "center", "favourite" to "favorite")

    /** [text] as it's compared: lower case, no accents, words parted by one space. */
    fun plain(text: String): String {
        val open = Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFKD).replace(MARKS, "").replace(QUOTES, "")
        val letters = buildString(open.length) { open.forEach { c -> LETTERS[c]?.let(::append) ?: append(c) } }
        return SPELLINGS.fold(letters.replace(APART, " ").trim()) { t, (from, to) -> t.replace(from, to) }
    }

    fun words(text: String): List<String> = plain(text).split(' ').filter { it.isNotEmpty() }

    /** The indices of [rows] that match [query], the best first. */
    fun find(query: String, rows: List<Words>): List<Int> {
        val asked = words(query)
        if (asked.isEmpty()) return emptyList()
        fun pass(loose: Boolean, spare: Int) = rows.indices.map { it to score(asked, rows[it], loose, spare) }
            .filter { it.second > 0 }.sortedByDescending { it.second }.map { it.first }
        return pass(loose = false, spare = 0)
            .ifEmpty { pass(loose = true, spare = 0) }
            .ifEmpty { if (asked.size > 1) pass(loose = true, spare = asked.size / 2) else emptyList() }
    }

    /** Whether [query] names a page called one of [titles]. */
    fun names(query: String, titles: List<String>): Boolean {
        val asked = words(query)
        val title = titles.flatMap(::words)
        return asked.isNotEmpty() && asked.all { q -> title.any { it.startsWith(q) } }
    }

    private fun score(asked: List<String>, row: Words, loose: Boolean, spare: Int): Int {
        var total = 0
        var missed = 0
        // A page's name alone would bring everything on it, so a word has to be the setting's own.
        var own = false
        for (q in asked) {
            val title = 10 * best(q, row.title, loose)
            val keyword = 4 * best(q, row.keywords, loose)
            val place = 2 * best(q, row.place, loose)
            if (title > 0 || keyword > 0) own = true
            val most = maxOf(title, keyword, place)
            if (most == 0) missed++
            total += most
        }
        val phrase = asked.joinToString(" ")
        // "seekbar" for "Seek bar".
        val joined = phrase.length >= 4 && row.titles.any { phrase.replace(" ", "") in it.replace(" ", "") }
        if (joined) { own = true; missed = 0; total += 10 }
        if (!own) own = asked.all { best(it, row.group, loose) > 0 }
        if (!own || missed > spare) return 0
        return total + when {
            phrase in row.titles -> 40
            row.titles.any { it.startsWith(phrase) } -> 20
            else -> 0
        }
    }

    private fun best(q: String, words: List<String>, loose: Boolean): Int = words.maxOfOrNull { match(q, it, loose) } ?: 0

    /** 4 the same word, 3 its beginning, 1 inside it or, when [loose], nearly it. */
    private fun match(q: String, word: String, loose: Boolean): Int = when {
        word == q -> 4
        word.startsWith(q) -> 3
        // Scripts written without spaces are searched from the first letter.
        (q.length >= 3 || q[0] >= '\u0E00') && q in word -> 1
        loose && near(q, word) -> 1
        else -> 0
    }

    private fun near(q: String, word: String): Boolean {
        if (q.length < 4 || word.length < 4) return false
        // Another ending of the same word.
        val same = q.commonPrefixWith(word).length
        if (same >= maxOf(4, q.length - 2) && word.length - same <= 3) return true
        // A typo, in a word that may not be finished yet.
        val allowed = if (q.length >= 8) 2 else 1
        return (q.length - allowed..q.length + allowed).any { n -> n in 1..word.length && distance(q, word.substring(0, n)) <= allowed }
    }

    /** Letters to add, drop or change, two swapped neighbours counting as one. */
    private fun distance(a: String, b: String): Int {
        val d = Array(a.length + 1) { i -> IntArray(b.length + 1) { j -> if (i == 0) j else if (j == 0) i else 0 } }
        for (i in 1..a.length) for (j in 1..b.length) {
            d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) d[i][j] = minOf(d[i][j], d[i - 2][j - 2] + 1)
        }
        return d[a.length][b.length]
    }
}
