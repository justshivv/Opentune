package com.opentune.data.lyrics

import com.opentune.data.Http
import com.opentune.data.innertube.Innertube
import com.opentune.data.innertube.PlayerClient
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.Request

/**
 * What's said in a podcast episode, shown where a song's lyrics would be.
 * The song lyrics sources have nothing for an episode, but its video's
 * captions do: hand-made ones in the language spoken when there are any,
 * else YouTube's automatic ones, which nearly every episode has and which
 * time each word. Those come a few words at a time; they're put back
 * together into sentences.
 */
object PodcastTranscripts {
    const val SOURCE = "Transcript"
    const val SOURCE_AUTO = "Transcript · auto-generated"

    /** A sentence ends here once a line has this many characters. */
    private const val MIN_CHARS = 20
    /** No line of several sentences, or of words that end none, longer than this: lyrics are shown large. */
    private const val MAX_CHARS = 70
    /** One sentence is let finish up to here; a longer one is split evenly. */
    private const val MAX_SENTENCE_CHARS = 120
    /** A silence this long starts a new line. */
    private const val PAUSE_MS = 1_500L

    suspend fun lookup(videoId: String, durationMs: Long = 0): Lyrics? {
        val player = Innertube.player(videoId, PlayerClient.ANDROID_VR)
        val renderer = (player["captions"] as? JsonObject)?.get("playerCaptionsTracklistRenderer") as? JsonObject ?: return null
        val track = pick(renderer) ?: return null
        val url = (track["baseUrl"] as? JsonPrimitive)?.contentOrNull ?: return null
        val body = Http.client.newCall(Request.Builder().url(url).header("User-Agent", PlayerClient.ANDROID_VR.userAgent).build()).execute().use {
            if (!it.isSuccessful) return null
            it.body?.string().orEmpty()
        }
        val lines = lines(body)
        if (lines.isEmpty()) return null
        return Lyrics.Synced(lines, if (kind(track) == "asr") SOURCE_AUTO else SOURCE, recordingMs = durationMs.coerceAtLeast(0))
    }

    /**
     * The captions to read: hand-made ones in the language spoken, else the automatic ones of
     * that language. YouTube names the spoken one: the first caption track of the video's
     * own sound (an episode can list automatic tracks in several languages, the spoken one
     * not first).
     */
    internal fun pick(renderer: JsonObject): JsonObject? {
        val tracks = (renderer["captionTracks"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        if (tracks.isEmpty()) return null
        val audio = (renderer["audioTracks"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val main = audio.getOrNull((renderer["defaultAudioTrackIndex"] as? JsonPrimitive)?.intOrNull ?: 0) ?: audio.firstOrNull()
        val spokenIndex = ((main?.get("captionTrackIndices") as? JsonArray)?.firstOrNull() as? JsonPrimitive)?.intOrNull
        val spokenTrack = spokenIndex?.let { tracks.getOrNull(it) } ?: tracks.firstOrNull { kind(it) == "asr" }
        val manual = tracks.filter { kind(it) != "asr" }
        val spoken = spokenTrack?.let(::lang)
        if (spoken != null) {
            manual.firstOrNull { lang(it) == spoken }?.let { return it }
            manual.firstOrNull { lang(it).substringBefore('-') == spoken.substringBefore('-') }?.let { return it }
        }
        return spokenTrack ?: manual.firstOrNull()
    }

    /**
     * A piece of the captions: a word of the automatic ones, a caption of hand-made ones.
     * [newSpeaker] where YouTube marks another voice taking over (">>").
     */
    private class Piece(val startMs: Long, var endMs: Long, val text: String, val newSpeaker: Boolean = false)

    /** [raw] without YouTube's ">>" speaker marks, noting whether it had one. */
    private fun piece(start: Long, end: Long, raw: String): Piece? {
        val speaker = raw.trimStart().startsWith(">>")
        // "[odkašlání]", "[Music]": a sound, not something said.
        val text = raw.replace(">>", " ").replace(CUE, " ").replace(SPACES, " ").trim()
        return if (text.isEmpty()) null else Piece(start, end, text, speaker)
    }

    /** YouTube's timed text (`<p t d>`, with `<s t>` words in automatic captions) as lines of whole sentences. */
    internal fun lines(body: String): List<LyricLine> {
        val pieces = mutableListOf<Piece>()
        var wordTimed = false
        P.findAll(body).forEach { p ->
            val start = attr(p.groupValues[1], "t")?.toLongOrNull() ?: return@forEach
            val end = start + (attr(p.groupValues[1], "d")?.toLongOrNull() ?: 0)
            val inner = p.groupValues[2]
            val words = S.findAll(inner).toList()
            if (words.isNotEmpty()) {
                wordTimed = true
                words.forEach { s ->
                    piece(start + (attr(s.groupValues[1], "t")?.toLongOrNull() ?: 0), end, clean(s.groupValues[2]))?.let { pieces += it }
                }
            } else {
                val text = clean(inner.replace(TAG, ""))
                // "[Music]", "(laughs)": not something said.
                if (text.isNotEmpty() && !(text.startsWith("[") && text.endsWith("]")) && !(text.startsWith("(") && text.endsWith(")")))
                    piece(start, end, text)?.let { pieces += it }
            }
        }
        pieces.sortBy { it.startMs }
        // Automatic captions show two lines at once, so their times overlap: each piece ends where the next begins.
        for (i in 0 until pieces.size - 1) {
            val next = pieces[i + 1].startMs
            if (next >= pieces[i].startMs) pieces[i].endMs = minOf(pieces[i].endMs, next).coerceAtLeast(pieces[i].startMs)
        }
        val lines = mutableListOf<LyricLine>()
        fun line(current: List<Piece>) {
            val text = current.joinToString(" ") { it.text }
            val words = if (wordTimed) current.mapIndexed { i, w -> LyricWord(if (i < current.size - 1) w.text + " " else w.text, w.startMs, w.endMs) }
            else current.flatMapIndexed { i, c ->
                LrcParser.spreadWords(c.text, c.startMs, c.endMs).let { ws ->
                    if (i < current.size - 1 && ws.isNotEmpty()) ws.dropLast(1) + ws.last().let { it.copy(text = it.text.trimEnd() + " ") } else ws
                }
            }
            lines += LyricLine(current.first().startMs, current.last().endMs, text, words, wordSynced = wordTimed)
        }
        // A sentence too short for a line of its own, waiting for the next to join it.
        var short = emptyList<Piece>()
        var sentence = mutableListOf<Piece>()
        fun flush(mayJoinNext: Boolean) {
            if (sentence.isEmpty()) return
            var whole: List<Piece> = sentence
            sentence = mutableListOf()
            if (short.isNotEmpty()) {
                if (length(short + whole) <= MAX_CHARS) whole = short + whole else line(short)
                short = emptyList()
            }
            if (mayJoinNext && length(whole) + 1 < MIN_CHARS) short = whole
            else split(whole, if (endsSentence(whole.last().text)) MAX_SENTENCE_CHARS else MAX_CHARS).forEach(::line)
        }
        for (piece in pieces) {
            val last = sentence.lastOrNull() ?: short.lastOrNull()
            if (last != null && (piece.newSpeaker || piece.startMs - last.endMs > PAUSE_MS)) {
                flush(mayJoinNext = false)
                if (short.isNotEmpty()) line(short).also { short = emptyList() }
            } else if (sentence.isNotEmpty() && endsSentence(sentence.last().text)) {
                flush(mayJoinNext = true)
            }
            sentence += piece
        }
        flush(mayJoinNext = false)
        if (short.isNotEmpty()) line(short)
        return lines
    }

    private fun length(pieces: List<Piece>) = pieces.sumOf { it.text.length + 1 } - 1

    /**
     * [sentence] as the fewest lines of at most [max] characters, about as long as each other:
     * filled one after the other, its last word was often left on a line of its own.
     */
    private fun split(sentence: List<Piece>, max: Int): List<List<Piece>> {
        // cost[i]: the best for the first i pieces, their last line starting at from[i]. A line
        // costs more than any unevenness, so none is added for looks.
        val cost = IntArray(sentence.size + 1) { if (it == 0) 0 else Int.MAX_VALUE }
        val from = IntArray(sentence.size + 1)
        for (end in 1..sentence.size) {
            var length = -1
            for (start in end - 1 downTo 0) {
                length += sentence[start].text.length + 1
                // A single piece longer than a line (a hand-made caption) stands as it is.
                if (length > max && start < end - 1) break
                val free = (max - length).coerceAtLeast(0)
                val total = cost[start] + max * max + free * free
                if (total < cost[end]) {
                    cost[end] = total
                    from[end] = start
                }
            }
        }
        val lines = ArrayDeque<List<Piece>>()
        var end = sentence.size
        while (end > 0) {
            lines.addFirst(sentence.subList(from[end], end))
            end = from[end]
        }
        return lines
    }

    /** Ends a sentence; a number's dot doesn't, as in Czech dates ("v neděli 15. listopadu"). */
    private fun endsSentence(text: String) = text.trimEnd('"', '\'', '”', '’', ')').let { t ->
        (t.endsWith('.') && !ORDINAL.matches(t.substringAfterLast(' '))) || t.endsWith('?') || t.endsWith('!') || t.endsWith('…')
    }

    private fun clean(s: String) = s.replace("&#39;", "'").replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
        .replace(SPACES, " ").trim()

    private val SPACES = Regex("\\s+")
    private val CUE = Regex("\\[[^\\]]*]")
    private val ORDINAL = Regex("\\d{1,2}\\.")

    private fun kind(t: JsonObject) = (t["kind"] as? JsonPrimitive)?.contentOrNull
    private fun lang(t: JsonObject) = (t["languageCode"] as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun attr(attrs: String, name: String) = Regex("""\b$name="([^"]*)"""").find(attrs)?.groupValues?.get(1)

    private val P = Regex("""<p\b([^>]*)>(.*?)</p>""", RegexOption.DOT_MATCHES_ALL)
    private val S = Regex("""<s\b([^>]*)>([^<]*)</s>""")
    private val TAG = Regex("<[^>]+>")
}
