package com.opentune.data.addons

import com.opentune.data.lossless.LosslessHeader
import com.opentune.data.lossless.TrackMatcher
import com.opentune.data.lossless.LosslessSource
import com.opentune.data.model.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

object AddonResolver {
    /**
     * Holds on an add-on, each for one song only ("addon:song"): the next song asks it
     * afresh. A file whose playback failed is left a short while, then asked for anew
     * (its link, not the cached one); an add-on that answered HTTP 429 waits out the
     * time it gave.
     */
    private val failures = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val staleLinks = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val limitedUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private fun now() = System.nanoTime() / 1_000_000
    /** Add-ons whose owner paused them, each until it said to come back: left alone for every song. */
    private val pausedUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
    fun paused(addon: String): Boolean = (pausedUntil[addon] ?: 0) > now()
    /** Notes a reply saying [addon] was paused; true when [e] was one. */
    fun notePaused(addon: String, e: Exception): Boolean {
        if (e !is AddonHttp.Failure || !e.paused) return false
        pausedUntil[addon] = now() + maxOf(e.retryAfterSeconds * 1_000, PAUSED_MIN_MS)
        return true
    }
    fun failed(addon: String, song: String, hold: Boolean = true) {
        if (failures.size > 256) failures.clear()
        if (hold) failures["$addon:$song"] = now() + FAILED_HOLD_MS
        staleLinks += "$addon:$song"
    }
    fun retry() { failures.clear() }
    private fun limit(addon: String, song: String, e: AddonHttp.Failure) {
        if (limitedUntil.size > 256) limitedUntil.clear()
        limitedUntil["$addon:$song"] = now() + maxOf(e.retryAfterSeconds * 1_000, RATE_LIMIT_MS)
    }

    /**
     * A new link to the file [addon] verified for [song]: its stream asked for again by
     * [trackId], with no search and no new check of the recording. For a link that
     * stopped working (expired, say) while the song played. Null when it has none.
     */
    suspend fun freshLink(addon: String, trackId: String, tier: String, song: String,
                          clientFor: (String) -> AddonClient = AddonClient::forBase): String? {
        val source = AddonStore.addons.value.firstOrNull { it.key == addon && it.enabled && AddonStore.usable(it) } ?: return null
        if ((limitedUntil["$addon:$song"] ?: 0) > now()) return null
        return try {
            clientFor(source.base).stream(trackId, source.manifest, tier.ifEmpty { "HI_RES_LOSSLESS" }, fresh = true)
                .takeIf { it.lossless || (it.dolby && com.opentune.playback.DolbyOutput.wanted(it.codec)) }?.url
        } catch (e: CancellationException) { throw e }
        catch (e: AddonHttp.Failure) { if (e.status == 429) limit(addon, song, e); null }
        catch (_: Exception) { null }
    }

    /**
     * Every usable add-on is asked at once; of the verified matches that come
     * back, the best quality wins, and between equals the one higher in the
     * listener's order. Downloads await all bounded lookups so fallback files are not lost.
     * For playback, once one add-on has a verified match, the others get [FIRST_GRACE_MS] more and the best so
     * far is returned, while any still working carry on in the background
     * (up to [ADDON_LIMIT_MS], a guard against a hung connection). A later
     * answer of higher quality than the one returned goes to [late], so it
     * can still be switched to. With no match yet, it waits for them all.
     * [skip] names add-ons already heard from for this song, left out; each one
     * asked is told to [settled] once it's done, with whether it erred (an HTTP
     * error, no answer, a broken reply) rather than answered.
     */
    suspend fun resolve(song: Song, durationMs: Long, download: Boolean = false, bestAvailable: Boolean = false,
                        report: (String) -> Unit = {},
                        late: (AddonStream) -> Unit = {},
                        clientFor: (String) -> AddonClient = AddonClient::forBase,
                        probe: suspend (String, Int, Boolean) -> ByteArray = AddonHttp::bytes,
                        dolby: (String?) -> Boolean = ::dolbyWanted): AddonStream? =
        resolveAll(song, durationMs, download, bestAvailable, report, late, clientFor = clientFor, probe = probe, dolby = dolby).firstOrNull()

    /** Whether Dolby is wanted and playable here: for [codec], or for any Dolby codec when null. */
    private fun dolbyWanted(codec: String?): Boolean =
        if (codec == null) com.opentune.playback.DolbyOutput.wanted() else com.opentune.playback.DolbyOutput.wanted(codec)

    /** A segmented stream's playlist or manifest that is one, and not encrypted. */
    private fun manifestValid(transport: String, text: String): Boolean =
        if (transport == "hls") text.trimStart().startsWith("#EXTM3U") && !Regex("#EXT-X-(?:SESSION-)?KEY:.*METHOD=(?!NONE)").containsMatchIn(text)
        else text.contains("<MPD") && !text.contains("ContentProtection", true)

    /**
     * Every verified match [resolve] found, best first (ties in the
     * listener's order): when the best one's stream won't load, the next
     * can be tried rather than giving up on lossless.
     */
    suspend fun resolveAll(song: Song, durationMs: Long, download: Boolean = false, bestAvailable: Boolean = false,
                           report: (String) -> Unit = {},
                           late: (AddonStream) -> Unit = {},
                           skip: Set<String> = emptySet(),
                           settled: (addon: String, erred: Boolean) -> Unit = { _, _ -> },
                           clientFor: (String) -> AddonClient = AddonClient::forBase,
                           probe: suspend (String, Int, Boolean) -> ByteArray = AddonHttp::bytes,
                           dolby: (String?) -> Boolean = ::dolbyWanted): List<AddonStream> = withContext(Dispatchers.IO) {
        if (durationMs <= 0) return@withContext emptyList()
        // Dolby is for listening: a download keeps to lossless files.
        fun dolbyOk(codec: String?) = !download && dolby(codec)
        // What the add-ons are asked for and judged against: BitChord's matcher, so the packaging
        // on a YouTube title ("(From …)", "(feat. …)", "- Remastered") and a credit that names one
        // singer where the catalogue names two don't hide a recording the add-on has.
        val target = TrackMatcher.Target(song.title, song.artist, (durationMs / 1000).toInt().takeIf { it > 0 },
            song.albumName, isVideo = song.isVideo)
        // The listener's quality choice: Auto steps down on metered connections,
        // a fixed quality is asked for exactly (see QualityPolicy).
        val qualityMode = QualityPolicy.parse(com.opentune.data.settings.AppSettings.playback.value.addonQuality)
        val tier = QualityPolicy.tier(qualityMode, com.opentune.data.settings.AppSettings.onMeteredNetwork())
        /**
         * [stream], a Dolby file an add-on offered, once its first bytes (or its playlist) say it is
         * Dolby audio and not encrypted; null, said why, when they don't.
         */
        suspend fun dolbyChecked(stream: AddonStream, name: String): AddonStream? {
            val prefix = try { probe(stream.url, 65536, true) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            if (stream.transport != null) {
                if (prefix == null || !manifestValid(stream.transport, prefix.toString(Charsets.UTF_8))) {
                    report(com.opentune.i18n.Tr.f("{0}: invalid or protected media manifest", name)); return null
                }
                return stream.copy(bits = null)
            }
            return when (prefix?.let(DolbyAudio::header) ?: DolbyAudio.Header.UNCHECKED) {
                DolbyAudio.Header.NOT_DOLBY -> { report(com.opentune.i18n.Tr.f("{0}: file labelled Dolby is not Dolby audio", name)); null }
                DolbyAudio.Header.PROTECTED -> { report(com.opentune.i18n.Tr.f("{0}: Dolby file is encrypted", name)); null }
                // Read as Dolby, or not readable from its start (then the decoder says once it plays).
                else -> stream.copy(bits = null)
            }
        }
        /** [outcome]: asked over the network at all, and erred rather than answered. */
        suspend fun attempt(addon: AudioAddon, outcome: BooleanArray): AddonStream? {
            if (!addon.enabled) return null
            if (addon.ownerOff) { report(com.opentune.i18n.Tr.f("{0}: turned off by its owner", addon.manifest.name)); return null }
            if (paused(addon.key)) { report(com.opentune.i18n.Tr.f("{0}: paused by its owner for now", addon.manifest.name)); return null }
            if ((failures["${addon.key}:${song.videoId}"] ?: 0) > now()) {
                // Not a no: asked again once the hold is over.
                outcome[0] = true; outcome[1] = true
                report(com.opentune.i18n.Tr.f("{0}: its file failed moments ago; asked again shortly", addon.manifest.name)); return null
            }
            if (!AddonStore.usable(addon)) { report(com.opentune.i18n.Tr.f("{0}: only used with wired headphones, a USB DAC or HDMI, as its owner asks", addon.manifest.name)); return null }
            if (download && !addon.manifest.downloads) { report(com.opentune.i18n.Tr.f("{0}: streaming only", addon.manifest.name)); return null }
            val wait = (limitedUntil["${addon.key}:${song.videoId}"] ?: 0) - now()
            if (wait > 0) {
                // Still an error to come back to, but nothing is sent until the add-on said it may be.
                outcome[0] = true; outcome[1] = true
                report(com.opentune.i18n.Tr.f("{0}: rate limited; asked again in {1} s", addon.manifest.name, (wait + 999) / 1_000)); return null
            }
            var stage = "loading source manifest"
            val started = System.nanoTime()
            outcome[0] = true
            val answer = withTimeoutOrNull(ADDON_LIMIT_MS) {
                withContext(AddonRequestStatus { nextStage ->
                    stage = nextStage
                    report("${addon.manifest.name}: $nextStage")
                }) lookup@ {
                    try {
                        val client = clientFor(addon.base)
                        val manifest = client.manifest().let { if (addon.admin) it.copy(name = addon.manifest.name) else it }
                        AddonStore.refreshed(addon.key, manifest)
                        fun permitted(): Boolean = AddonStore.addons.value.firstOrNull { it.key == addon.key }?.let {
                            AddonStore.usable(it) && (!download || it.manifest.downloads)
                        } == true
                        if (!permitted()) return@lookup null
                        stage = "searching catalogue"
                        report("${addon.manifest.name}: $stage")
                        val candidates = matching(target) { query -> client.search(query, manifest, tier) }
                        if (candidates.isEmpty()) { report(com.opentune.i18n.Tr.f("{0}: no matching recording", manifest.name)); return@lookup null }
                        // Its last link for this song broke: a new one, not the cached one.
                        val fresh = staleLinks.remove("${addon.key}:${song.videoId}")
                        for (track in candidates.take(3)) {
                            if (!permitted()) return@lookup null
                            stage = "resolving audio"
                            report("${addon.manifest.name}: $stage")
                            fun found(s: AddonStream, at: String) = s.copy(addonId = addon.key, provider = manifest.name,
                                trackId = if (track.streamUrl != null && s.url == track.streamUrl) "" else track.id, tier = at)
                            // Dolby first, where it's wanted and the add-on has a quality for it.
                            val dolbyTier = if (dolbyOk(null)) DolbyAudio.tier(manifest.qualities) else null
                            if (dolbyTier != null) {
                                val offered = try { client.stream(track.id, manifest, dolbyTier, fresh) }
                                catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                                if (offered != null && offered.dolby && dolbyOk(offered.codec)) {
                                    stage = "checking audio header"
                                    report("${addon.manifest.name}: $stage")
                                    dolbyChecked(offered, manifest.name)?.let { checked ->
                                        report(com.opentune.i18n.Tr.f("{0}: {1}", manifest.name, DolbyAudio.name(checked.codec)))
                                        return@lookup found(checked, dolbyTier)
                                    }
                                }
                                if (!permitted()) return@lookup null
                            }
                            var asked = tier
                            var stream = try { client.stream(track.id, manifest, tier, fresh) }
                            catch (e: AddonHttp.Failure) {
                                if (e.status != 404 || track.streamUrl == null) throw e
                                AddonProtocol.stream(org.json.JSONObject().put("url", track.streamUrl).put("format", track.format).toString())
                            }
                            // An add-on that answers its best quality in Dolby, with no tier named for it.
                            if (stream.dolby && dolbyOk(stream.codec)) {
                                stage = "checking audio header"
                                report("${addon.manifest.name}: $stage")
                                dolbyChecked(stream, manifest.name)?.let { checked ->
                                    report(com.opentune.i18n.Tr.f("{0}: {1}", manifest.name, DolbyAudio.name(checked.codec)))
                                    return@lookup found(checked, asked)
                                }
                            }
                            // An add-on with no hi-res setting can take that ask as its first (lossy) quality:
                            // asked once more for plain lossless before it's passed over.
                            if (!stream.lossless && tier != "LOSSLESS") {
                                val plain = try { client.stream(track.id, manifest, "LOSSLESS", fresh) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                                if (plain?.lossless == true) { stream = plain; asked = "LOSSLESS" }
                            }
                            if (!stream.lossless && !QualityPolicy.acceptsCompressed(qualityMode)) { report(com.opentune.i18n.Tr.f("{0}: has this song only in compressed quality, not lossless", manifest.name)); continue }
                            // A fixed HIGH is a ceiling, not a suggestion: a source with only a
                            // lossless file is passed over rather than silently exceeding it.
                            if (stream.lossless && qualityMode == QualityMode.HIGH) { report(com.opentune.i18n.Tr.f("{0}: has this song only above your chosen quality", manifest.name)); continue }
                            if (download && stream.transport != null) {
                                report(com.opentune.i18n.Tr.f("{0}: segmented stream; trying the next source for a downloadable file", manifest.name)); continue
                            }
                            if (!permitted()) return@lookup null
                            stage = "checking audio header"
                            report("${addon.manifest.name}: $stage")
                            var verified = false
                            val checked = if (stream.transport == null && stream.codec == "flac") {
                                when (val header = LosslessHeader.read(stream.url, probe)) {
                                    is LosslessHeader.Flac -> {
                                        val info = header.info
                                        if (!LosslessHeader.sameRecording(durationMs, track.durationMs, info.durationMs)) {
                                            report(com.opentune.i18n.Tr.f("{0}: FLAC header or duration did not match", manifest.name)); continue
                                        }
                                        verified = true
                                        // FLAC has no fixed bitrate and most add-ons don't state one: its average is the
                                        // file's size over its length (bytes × 8 ÷ ms is kbit/s).
                                        val average = AddonHttp.lengthOf(stream.url)?.takeIf { info.durationMs > 0 }?.let { (it * 8 / info.durationMs).toInt() }
                                        stream.copy(bits = info.bits, sampleRate = info.sampleRate, kbps = stream.kbps ?: average)
                                    }
                                    // FLAC (or ALAC) in an MP4, as some catalogues serve it: the decoder reads
                                    // its depth and rate once it plays, when the header here didn't have them.
                                    is LosslessHeader.Mp4 -> stream.copy(bits = header.info?.bits, sampleRate = header.info?.rate)
                                    // Lossless, but not a header read here (Ogg FLAC, WAV), or the start of the
                                    // file couldn't be fetched just now: taken on the add-on's word, as BitChord
                                    // does, and the decoder says what it really is once it plays. Its claimed depth
                                    // and rate are left out, so it never outranks a file whose header was measured.
                                    LosslessHeader.Unchecked -> stream.copy(bits = null, sampleRate = null)
                                    LosslessHeader.NotLossless -> {
                                        report(com.opentune.i18n.Tr.f("{0}: file labelled lossless is not lossless audio", manifest.name)); continue
                                    }
                                }
                            } else {
                                val prefix = probe(stream.url, 65536, true)
                                if (stream.transport != null) {
                                    if (!manifestValid(stream.transport, prefix.toString(Charsets.UTF_8))) { report(com.opentune.i18n.Tr.f("{0}: invalid or protected media manifest", manifest.name)); continue }
                                }
                                if (stream.transport == "hls") {
                                    val text = prefix.toString(Charsets.UTF_8)
                                    val initialization = Regex("#EXT-X-MAP:.*?URI=\"([^\"]+)\"").find(text)?.groupValues?.get(1)
                                    val info = initialization?.let { relative ->
                                        val address = AddonProtocol.url(stream.url).resolve(relative)?.toString() ?: return@let null
                                        com.opentune.playback.LosslessAudioPolicy.mp4StreamInfo(probe(address, 65536, true))
                                    }
                                    if (info != null) stream.copy(bits = info.bits, sampleRate = info.rate)
                                    else stream.copy(bits = null, sampleRate = null)
                                } else stream
                            }
                            // A fixed FLAC is a ceiling too: a hi-res file above it is passed
                            // over once its header has said what it really is.
                            if (qualityMode == QualityMode.LOSSLESS && ((checked.bits ?: 16) > 16 || (checked.sampleRate ?: 48000) > 48000)) {
                                report(com.opentune.i18n.Tr.f("{0}: has this song only above your chosen quality", manifest.name)); continue
                            }
                            report("${manifest.name}: ${if (verified) "verified FLAC" else "lossless requested; decoder confirms quality during playback"}")
                            return@lookup found(checked, asked)
                        }
                        null
                    } catch (e: CancellationException) { throw e }
                    catch (e: AddonHttp.Failure) {
                        if (notePaused(addon.key, e)) { report(com.opentune.i18n.Tr.f("{0}: paused by its owner for now", addon.manifest.name)); return@lookup null }
                        outcome[1] = true
                        if (e.status == 429) limit(addon.key, song.videoId, e)
                        report("${addon.manifest.name}: ${failureDescription(stage, e)}"); null
                    }
                    catch (e: Exception) { outcome[1] = true; report("${addon.manifest.name}: ${failureDescription(stage, e)}"); null }
                }
            }
            if (answer == null && System.nanoTime() - started >= ADDON_LIMIT_MS * 1_000_000) { outcome[1] = true; report(com.opentune.i18n.Tr.f("{0}: timed out while {1} after {2} s", addon.manifest.name, stage, ADDON_LIMIT_MS / 1_000)) }
            // Health from real answers only: a verified file is a success,
            // an errored attempt a failure; a clean no-match is neither.
            if (answer != null) {
                AddonHealthStore.record(addon.key, true, (System.nanoTime() - started) / 1_000_000)
            } else if (outcome[1]) {
                AddonHealthStore.record(addon.key, false, 0)
            }
            return answer
        }
        val addons = AddonStore.addons.value.filterNot { it.key in skip }
        if (addons.isEmpty()) return@withContext emptyList()
        // The add-ons run here, apart from the caller, so returning early cancels none of them.
        val work = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
        val answers = kotlinx.coroutines.channels.Channel<Pair<Int, AddonStream?>>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        addons.forEachIndexed { i, addon ->
            work.launch {
                val outcome = BooleanArray(2)
                val stream = try { attempt(addon, outcome) } catch (e: CancellationException) { throw e } catch (_: Exception) { outcome[1] = outcome[0]; null }
                if (outcome[0]) settled(addon.key, outcome[1])
                answers.send(i to stream)
            }
        }
        val found = arrayOfNulls<AddonStream>(addons.size)
        var received = 0
        var firstMatch = 0L
        // Playing: the first verified file is used at once and the rest follow through [late],
        // so a song never waits on the slower add-ons to start sounding lossless. A download
        // waits for every bounded lookup, so a failed host cannot hide a later fallback.
        val grace = if (download) Long.MAX_VALUE else FIRST_GRACE_MS
        try {
            while (received < addons.size) {
                val wait = if (firstMatch == 0L) Long.MAX_VALUE else grace - (System.nanoTime() - firstMatch) / 1_000_000
                if (wait <= 0) break
                val (i, stream) = withTimeoutOrNull(wait) { answers.receive() } ?: break
                received++
                found[i] = stream
                if (stream != null && firstMatch == 0L) firstMatch = System.nanoTime()
            }
        } catch (e: CancellationException) {
            work.cancel()
            throw e
        }
        val best = pickBest(found.toList())
        if (received == addons.size) {
            work.cancel()
        } else {
            // The slower ones finish on their own; every verified file among them is passed on,
            // to switch to when it's better and to fall back on when it isn't.
            work.launch {
                repeat(addons.size - received) {
                    val (_, stream) = answers.receive()
                    if (stream != null) late(stream)
                }
                work.cancel()
            }
        }
        ranked(found.toList())
    }

    /**
     * The rows of an add-on's catalogue that are [target], in the order worth opening, as BitChord
     * finds them: its queries in turn (the title without its packaging and the first artist, then
     * the title alone, and the other script for a kana title), stopping at the first that turns up
     * the recording. Within that, a row of the same length (to [SAME_RECORDING_SEC]) goes first,
     * and only those when there are any: a different cut under the right title loses to the album
     * one. A later query that fails is taken as no more to find, not as the add-on failing.
     */
    internal suspend fun matching(target: TrackMatcher.Target, search: suspend (String) -> List<AddonTrack>): List<AddonTrack> {
        for ((i, query) in TrackMatcher.queries(target).withIndex()) {
            val rows = if (i == 0) search(query) else try { search(query) } catch (e: CancellationException) { throw e } catch (_: Exception) { return emptyList() }
            val of = java.util.IdentityHashMap<TrackMatcher.Candidate, AddonTrack>()
            val candidates = rows.map { row -> TrackMatcher.Candidate.of(row.title, row.artist, row.album, row.durationMs).also { of[it] = row } }
            val ranked = TrackMatcher.ranked(candidates, target)
            if (ranked.isEmpty()) continue
            val sameLength = ranked.filter { TrackMatcher.withinSeconds(it, target, SAME_RECORDING_SEC) }
            return sameLength.ifEmpty { ranked }.mapNotNull { of[it] }
        }
        return emptyList()
    }

    /** Runtimes this close are one recording; a row this close to the song is opened before any other. */
    private const val SAME_RECORDING_SEC = 3

    /** [found]'s streams, best quality first, the earlier in the listener's order on a tie. */
    internal fun ranked(found: List<AddonStream?>): List<AddonStream> =
        found.filterNotNull().sortedByDescending { qualityScore(it.bits, it.sampleRate, it.codec) }

    /** The best of [found] (in the listener's order, nulls for add-ons with nothing): highest quality, the earlier one on a tie. */
    internal fun pickBest(found: List<AddonStream?>): AddonStream? {
        var best: AddonStream? = null
        for (s in found) {
            if (s == null) continue
            if (best == null || qualityScore(s.bits, s.sampleRate, s.codec) > qualityScore(best.bits, best.sampleRate, best.codec)) best = s
        }
        return best
    }

    /** The same for playing: only enough to take answers that came in together. */
    private const val FIRST_GRACE_MS = 250L
    /** The least an add-on that answered HTTP 429 is left alone for, when it doesn't say. */
    private const val RATE_LIMIT_MS = 30_000L
    /** The least a paused add-on is left alone, whatever it says. */
    private const val PAUSED_MIN_MS = 30 * 60_000L
    /** How long an add-on whose file failed in playback is left for that song before it's asked again. */
    private const val FAILED_HOLD_MS = 20_000L
    /** Only a guard against a connection that never answers; a slow add-on is waited for. */
    private const val ADDON_LIMIT_MS = 45_000L
    /**
     * Unknown quality never outranks measured CD quality; ties preserve source priority. A Dolby
     * stream is only ever found when the listener asked for Dolby, so it ranks above every
     * lossless file: a FLAC turning up later doesn't take its place.
     */
    fun qualityScore(bits: Int?, rate: Int?, codec: String? = null): Long =
        if (DolbyAudio.isDolby(codec)) DOLBY_SCORE else (bits ?: 0).toLong() * (rate ?: 0)
    private const val DOLBY_SCORE = 1L shl 40

    /** Fixed diagnostics only: exceptions may contain private add-on URLs or tokens. */
    internal fun failureDescription(stage: String, error: Exception): String = when (error) {
        is FirstPartyAddonAuth.VerificationFailure -> error.message.orEmpty()
        is AddonStreamException -> "$stage: ${error.reason.description}"
        is AddonHttp.Failure -> com.opentune.i18n.Tr.f("{0}: {1}", stage, addonFailureMessage(error))
        // The limit on a whole request is said as a plain InterruptedIOException, which a socket's own limit is too.
        is java.io.InterruptedIOException -> com.opentune.i18n.Tr.f("{0}: connection timed out", stage)
        is java.net.UnknownHostException -> com.opentune.i18n.Tr.f("{0}: could not resolve server; check DNS or connection", stage)
        is javax.net.ssl.SSLException -> com.opentune.i18n.Tr.f("{0}: secure connection failed", stage)
        is org.json.JSONException -> com.opentune.i18n.Tr.f("{0}: invalid JSON response", stage)
        is java.io.IOException -> com.opentune.i18n.Tr.f("{0}: network request failed", stage)
        else -> com.opentune.i18n.Tr.f("{0}: invalid source response", stage)
    }

    /**
     * Human words for an add-on refusal, keyed by its stable [AddonHttp.Failure.code]
     * when it sent one; an unknown code falls back to the add-on's own sentence,
     * and only a refusal with neither shows its status. Raw codes never reach
     * the screen.
     */
    internal fun addonFailureMessage(error: AddonHttp.Failure): String = when (error.code) {
        "link_not_active" -> com.opentune.i18n.Tr.t("This link is not active. Get your own link and add it again.")
        "play_outdated" -> com.opentune.i18n.Tr.t("This saved track link is outdated. Play it again from search.")
        "rate_limited" -> com.opentune.i18n.Tr.t("Too many requests in a short time. Wait a minute, then play again.")
        "temporarily_unavailable", "unavailable" ->
            com.opentune.i18n.Tr.t("The source is briefly unavailable. Try again in a minute.")
        "ceiling_lossless" -> com.opentune.i18n.Tr.t("No CD-quality FLAC version of this track is available. Try Hi-Res or Auto quality.")
        "ceiling_high" -> com.opentune.i18n.Tr.t("No compressed version of this track is available. Try Auto quality.")
        "track_not_found" -> com.opentune.i18n.Tr.t("We could not find a verified copy of this track. Try another version from search.")
        "source_busy" -> com.opentune.i18n.Tr.t("The music source is busy right now. Wait a moment and try again.")
        "source_timeout" -> com.opentune.i18n.Tr.t("This track took too long to load. Try again.")
        "source_unavailable" -> com.opentune.i18n.Tr.t("The music source is unavailable right now. Try again in a minute.")
        "unverified_copy" -> com.opentune.i18n.Tr.t("The source sent something we could not verify, so we refused it. Try again or pick another version.")
        "invalid_track" -> com.opentune.i18n.Tr.t("This track link is not valid anymore. Find the song again from search.")
        "search_too_long" -> com.opentune.i18n.Tr.t("That search is too long. Shorten it and try again.")
        "denied" -> com.opentune.i18n.Tr.t("Device check did not pass. Open the official NepTune app and play the song again.")
        else -> error.serverMessage ?: when (error.status) {
            429 -> com.opentune.i18n.Tr.f("rate limited; retry in {0}s", error.retryAfterSeconds.coerceAtLeast(1))
            401, 403 -> com.opentune.i18n.Tr.t("access refused")
            else -> com.opentune.i18n.Tr.f("HTTP {0}", error.status)
        }
    }
}
