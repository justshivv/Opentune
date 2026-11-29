package com.opentune.ui.podcasts

/**
 * An episode's words as a list row shows them. YouTube descriptions open, as often as not,
 * with a wall of hashtags, @handles, links and "subscribe and support us" lines, which in two
 * lines under every row read as noise. Here they're taken out; what's left, if it says
 * anything, is the description, and a description with nothing left is no description.
 */
internal object EpisodeText {
    /** [raw] without hashtags, handles, links and channel boilerplate; null when nothing meaningful is left. */
    fun description(raw: String?, title: String? = null): String? {
        if (raw.isNullOrBlank()) return null
        val kept = raw.replace("\r", "").split('\n')
            .flatMap { line -> line.split(SENTENCE_END) }
            .map(::scrub)
            .filter { it.isNotEmpty() && !isBoilerplate(it) }
        val text = kept.joinToString(" ").replace(SPACES, " ").trim()
        if (!meaningful(text)) return null
        // Some channels repeat the title as the description's first line: that alone says nothing new.
        val t = title?.let(::title)?.trim()?.lowercase()
        if (t != null && text.trimEnd('…', '.', ' ').lowercase().let { it == t || t.startsWith(it) }) return null
        return text
    }

    /**
     * [raw] without the hashtags tacked onto its end ("… दी जाएगी #EP3577 #news #up"). A tag
     * that's only a number ("#1458") is an episode's number and stays; one inside the title
     * stays too, since it's part of what the title says. A title that's nothing but tags is
     * left as it was.
     */
    fun title(raw: String): String {
        val all = raw.trim().split(SPACES)
        var words = all
        while (words.isNotEmpty() && TAG_WORD.matches(words.last())) words = words.dropLast(1)
        val cut = words.joinToString(" ").trimEnd(*SEPARATORS).trim()
        return cut.ifEmpty { all.joinToString(" ") }
    }

    /**
     * [title] without the channel's credits, where the row already names the show: YouTube titles
     * often run on "| Show | Host | Sponsor", and the show's name among them says where the credits
     * start. "The Lantern Podcast | Harbour Talks | Ilan Varo | Tide Insurance" from Harbour Talks
     * Podcast is "The Lantern Podcast". A last part after " - ", " — " or ": " that is only the
     * show's name goes too, and so does a first part that is, when "|" parts follow it.
     *
     * Cautious on purpose: nothing is cut unless a part names [show]; a person's or sponsor's name
     * with no show name beside it stays; and a title that would be left with too little stays whole.
     */
    fun withoutCredits(title: String, show: String?): String {
        if (show.isNullOrBlank()) return title
        val keys = (show.split(PIPE) + show).map(::key).filter { it.length >= MIN_KEY }.distinct()
        if (keys.isEmpty()) return title
        fun namesShow(part: String): Boolean {
            val k = key(part)
            if (k.length < MIN_KEY) return false
            // The part is the show's name, within it (most of it), or the name with more around it.
            return keys.any { s -> k == s || (s.contains(k) && k.length * 2 >= s.length) || k.contains(s) }
        }
        val parts = title.split(PIPE).map { it.trim() }.filter { it.isNotEmpty() }
        val raw: String = if (parts.size >= 2) {
            val from = (1 until parts.size).firstOrNull { namesShow(parts[it]) }
            var kept = if (from != null) parts.take(from) else parts
            // "Show | Title": the show's name in front, when something follows it.
            if (kept.size >= 2 && namesShow(kept[0])) kept = kept.drop(1)
            if (kept.size == parts.size) return title
            kept.joinToString(" | ")
        } else {
            TRAILING_PART.find(title)?.takeIf { namesShow(it.groupValues[2]) }?.groupValues?.get(1) ?: return title
        }
        val cut = raw.trim().trimEnd(*TRAILING_SEPARATORS).trim()
        // Never down to a stub, nor to the show's own name.
        val left = key(cut)
        if (!enoughLeft(cut) || keys.any { it.contains(left) }) return title
        return cut
    }

    /** A name as compared: lower case, only its letters, marks and digits. */
    private fun key(s: String) = s.lowercase().filter { it.isLetterOrDigit() || Character.getType(it).let { t -> t == Character.NON_SPACING_MARK.toInt() || t == Character.COMBINING_SPACING_MARK.toInt() } }

    /** Two words or more, or one long one: a title, not a stub. */
    private fun enoughLeft(s: String): Boolean {
        val words = s.split(SPACES).count { w -> w.any(Char::isLetter) }
        return (words >= 2 && s.count(Char::isLetter) >= 6) || s.count(Char::isLetter) >= 10
    }

    private const val MIN_KEY = 4
    private val PIPE = Regex("""\s*[|｜]\s*""")
    /** The title's last part after " - ", " – ", " — " or ": ". */
    private val TRAILING_PART = Regex("""^(.*\S)(?:\s+[-–—]\s+|:\s+)([^:\-–—]+)$""")
    private val TRAILING_SEPARATORS = charArrayOf('-', '–', '—', '|', '｜', ':', ',', ';', ' ')

    /** One sentence or line with the links, emails, tags and handles taken out, and the separators they leave behind. */
    private fun scrub(part: String): String {
        var s = part
        s = EMAIL.replace(s, " ")
        s = URL.replace(s, " ")
        s = BARE_DOMAIN.replace(s, " ")
        s = HASHTAG.replace(s, " ")
        s = HANDLE.replace(s, " ")
        s = s.replace(SPACES, " ").trim()
        // Separators left with nothing beside them: "Watch: |", "— or", "• •".
        s = s.replace(EMPTY_SEPARATORS, " ").replace(SPACES, " ").trim()
        s = s.trimStart(*SEPARATORS).trimEnd(*SEPARATORS).trim()
        // A lone leading marker or emoji ("🔴 ", "► ") in front of the words.
        s = s.replace(LEADING_MARKS, "").trim()
        return if (s.none(Char::isLetter)) "" else s
    }

    private fun isBoilerplate(s: String): Boolean {
        if (BOILERPLATE.containsMatchIn(s)) return true
        if (SOCIAL_LABEL.matches(s)) return true
        // A short label whose links were taken away: "Watch the full episode here:", "Follow:".
        val words = s.split(SPACES)
        return words.size <= 5 && s.trimEnd().let { it.endsWith(':') || it.endsWith("->") || it.endsWith("👇") }
    }

    /** At least three words and a dozen letters, in whatever script. */
    private fun meaningful(s: String): Boolean =
        s.split(SPACES).count { w -> w.any(Char::isLetter) } >= 3 && s.count(Char::isLetter) >= 12

    private val SPACES = Regex("""\s+""")
    private val SENTENCE_END = Regex("""(?<=[.!?।|])\s+""")
    private val EMAIL = Regex("""\S+@\S+\.\S+""")
    private val URL = Regex("""(?i)\b(?:https?://|www\.)\S+""")
    private val BARE_DOMAIN = Regex("""(?i)\b[\w-]+(?:\.[\w-]+)*\.(?:com|in|org|net|io|co|me|ly|gg|tv|app|link|fm|be|to|xyz|info|page)(?:/\S*)?(?![\w.])""")
    /** A tag with at least one letter in it: "#Congress", "#EP3577", "#राजनीति"; not "#1458". */
    private val HASHTAG = Regex("""(?<![\p{L}\p{N}_&/])#(?=[\p{L}\p{M}\p{N}_]*\p{L})[\p{L}\p{M}\p{N}_]+""")
    private val TAG_WORD = Regex("""#(?=[\p{L}\p{M}\p{N}_]*\p{L})[\p{L}\p{M}\p{N}_]+[.,…]*""")
    private val HANDLE = Regex("""(?<![\p{L}\p{N}_.])@[\p{L}\p{M}\p{N}_.]+""")
    private val SEPARATORS = charArrayOf('-', '–', '—', '|', '•', '·', ',', ';', '/', ' ', '►', '▶', '➡', '→', '>', '+', '&')
    private val EMPTY_SEPARATORS = Regex("""(?:\s*[|•·/]\s*){2,}|\s+(?:or|and|और)\s*$""", RegexOption.IGNORE_CASE)
    private val LEADING_MARKS = Regex("""^[^\p{L}\p{N}"'“‘(\[]+""")
    private val SOCIAL_LABEL = Regex(
        """(?i)^(?:(?:instagram|insta|twitter|x|facebook|fb|telegram|whatsapp|youtube|yt|threads|linkedin|spotify|apple podcasts|website|web|email|e-mail|contact|discord|tiktok|snapchat|koo)\s*[:\-–|,&]*\s*)+$""",
    )
    private val BOILERPLATE = Regex(
        listOf(
            """\bsubscrib(?:e|ing)\b""",
            """\bsupport (?:our|the|this|my) (?:work|channel|show|podcast)""",
            """\bpatreon\b""",
            """\bjoin (?:this|our|the|my) (?:channel|membership)""",
            """\bjoin button\b""",
            """\bmembership\b""",
            """\bfollow (?:us|me)\b""",
            """\blike,? (?:share|comment)""",
            """\b(?:hit|press|smash|click) the (?:bell|like|subscribe)""",
            """\bbell icon\b""",
            """\b(?:business|brand|sponsorship) (?:enquir|inquir)""",
            """\bfor (?:collaborations?|sponsorships?|business)\b""",
            """\bdownload (?:our|the) app\b""",
            """\buse (?:my |our )?code\b""",
            """सब्सक्राइब""",
            """(?:चैनल|चैनेल) को (?:ज्वाइन|जॉइन|फॉलो)""",
            """फॉलो करें""",
        ).joinToString("|"),
        RegexOption.IGNORE_CASE,
    )
}
