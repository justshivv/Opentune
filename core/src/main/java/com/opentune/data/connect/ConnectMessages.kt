package com.opentune.data.connect

import com.opentune.data.model.Song
import com.opentune.data.isYouTubeId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** A song as Connect passes it between devices: enough for another one to play it. */
@Serializable
data class CTrack(
    val id: String,
    val title: String,
    val artist: String = "",
    val thumb: String? = null,
    val length: String? = null,
    val album: String? = null,
    /** True when it's marked explicit, for a device that hides those. */
    val explicit: Boolean? = null,
) {
    fun toSong() = Song(videoId = id, title = title, artist = artist, thumbnailUrl = thumb, durationText = length, albumName = album, isExplicit = explicit)

    /** [length] ("3:45", "1:02:03") in ms; 0 when there's none. */
    val lengthMs: Long get() = length?.split(':')?.map { it.toLongOrNull() ?: return 0 }?.fold(0L) { a, b -> a * 60 + b }?.times(1000) ?: 0

    companion object {
        /** The track for [song], or null for one only this device can play (its own files, a private server). */
        fun of(song: Song): CTrack? =
            if (isYouTubeId(song.videoId)) CTrack(song.videoId, song.title, song.artist, song.thumbnailUrl, song.durationText, song.albumName, song.isExplicit?.takeIf { it }) else null
    }
}

/**
 * Everything one of a person's devices says to the others. Sealed with the
 * group's key; relays never see these. [from] is the sender's device id,
 * [seq] rises with each message it sends, [at] is its clock in ms.
 */
@Serializable
sealed interface ConnectMsg {
    val from: String
    val seq: Long
    val at: Long

    /** A device that is here, every 30 seconds and when something about it changes. */
    @Serializable @SerialName("presence")
    data class Presence(
        override val from: String,
        override val seq: Long,
        override val at: Long,
        val name: String,
        val form: String,
        val active: Boolean = false,
        /** Takes a [State] that leaves its queue out ([State.kept]); devices too old to say need it in every one. */
        val lite: Boolean = false,
        /**
         * The relays it hears on now, the ones that suit it best first (as it measures them). A state
         * goes only to some of them, picked to suit every device (see ConnectSession.route); a device
         * that doesn't say (one too old to) is sent everything on every relay.
         */
        val hears: List<String>? = null,
        /**
         * A tag it listens under too, made up afresh each time Connect starts there: a message for it
         * alone, or a state for the others, goes there instead of under the group's tag, so it isn't
         * sent back to the device that sent it. Being new each time, it ties nothing a relay sees to
         * the same device across its restarts. A device that doesn't say (one too old to) is sent
         * everything under the group's tag, as before.
         */
        val inbox: String? = null,
        /**
         * Which way of letting devices in it knows: 2 for invites with a code to check (older ones
         * say nothing). A group whose secret got into the account in the clear changes it once
         * every device says 2, so none writes it there again.
         */
        val doors: Int = 0,
        /**
         * This device found the group's secret in the account in the clear, and means to change it
         * ([ConnectSession] hears it from the others too, so one of them does, not every one).
         */
        val seen: Boolean = false,
        /**
         * Groups this device knows were left because their secret got out (their tags, newest last): a
         * device that joins hears them before it tells its old group where it went, and tells nothing
         * to one of them. Older versions say nothing, and ignore it.
         */
        val left: List<String>? = null,
    ) : ConnectMsg

    /** What the device playing is playing. [pos] is the position in ms at [at]; [queue] is what comes after [track]. */
    @Serializable @SerialName("state")
    data class State(
        override val from: String,
        override val seq: Long,
        override val at: Long,
        val track: CTrack? = null,
        /** Playing something the others can't (a file on this device). */
        val private: Boolean = false,
        val playing: Boolean = false,
        val pos: Long = 0,
        val queue: List<CTrack> = emptyList(),
        val volume: Float = 1f,
        val shuffle: Boolean = false,
        /** Smart shuffle (similar songs mixed in) is what [shuffle] is; only the app does it. */
        val smart: Boolean = false,
        /** Smart shuffle can be turned on there (a queue from a list). */
        val canSmart: Boolean = false,
        val repeat: String = "off",
        /** Similar music keeps playing after the queue there; null from a device that doesn't say. */
        val autoplay: Boolean? = null,
        /**
         * When this device took the music (started it, changed the song, or
         * was handed it), on its own clock. The others show whichever took it
         * last; pausing doesn't count.
         */
        val since: Long? = null,
        /** How it sounds there, in that device's words ("Lossless", "High Quality"). */
        val quality: String? = null,
        /**
         * Meant to play, stalled or not; [playing] is whether it moves. Missing
         * from devices too old to say: they're taken at [playing].
         */
        val wants: Boolean? = null,
        /**
         * The queue is left out: it's the one this device sent last. Sent only to devices that
         * said they take it (see [Presence.lite]), so a song's every few seconds don't carry
         * up to a hundred others each time.
         */
        val kept: Boolean = false,
        /**
         * With [kept]: which queue was left out ([queueId] of it). A device whose last full
         * queue from this one doesn't match (it restarted, or dropped this one a while) asks
         * for it whole instead of showing the wrong one.
         */
        val qid: String? = null,
    ) : ConnectMsg

    /** Asks device [to] to do [action]: play, pause, next, previous, seek, volume, shuffle, repeat, autoplay, playTrack, addToQueue, jump or remove. */
    @Serializable @SerialName("command")
    data class Command(
        override val from: String,
        override val seq: Long,
        override val at: Long,
        val to: String,
        val id: String,
        val action: String,
        val pos: Long = 0,
        val value: Float = 0f,
        val track: CTrack? = null,
        val tracks: List<CTrack> = emptyList(),
        /** For repeat: "off", "all" or "one"; for shuffle, "smart" for smart shuffle. */
        val mode: String? = null,
        /** For move: the place in Up Next the entry at [pos] goes to. */
        val index: Int? = null,
    ) : ConnectMsg

    /** The answer to a [Command], [Transfer] or [Settings] with the same [id]. */
    @Serializable @SerialName("ack")
    data class Ack(override val from: String, override val seq: Long, override val at: Long, val to: String, val id: String, val ok: Boolean = true, val reason: String? = null) : ConnectMsg

    /** Tells device [to] to take over playback: [queue] from [index], at [pos] ms as of [at]. */
    @Serializable @SerialName("transfer")
    data class Transfer(
        override val from: String,
        override val seq: Long,
        override val at: Long,
        val to: String,
        val id: String,
        val queue: List<CTrack> = emptyList(),
        val index: Int = 0,
        val pos: Long = 0,
        val playing: Boolean = true,
    ) : ConnectMsg

    /**
     * This phone's settings offered to device [to], for the person there to take or leave; answered
     * with an [Ack]: ok once taken (or when they already matched), "declined" or "unsupported" if
     * not, and nothing at all for an offer a newer one replaced on screen. [settings] is the phone's
     * SettingsState as AppSettings saves it (see [SharedSettings]), an object; it's typed loosely
     * here so a receiver can answer "unsupported" to anything else rather than drop it unheard.
     * [name] is the sender's name, for the question asked there.
     */
    @Serializable @SerialName("settings")
    data class Settings(
        override val from: String,
        override val seq: Long,
        override val at: Long,
        val to: String,
        val id: String,
        val name: String? = null,
        val settings: JsonElement,
    ) : ConnectMsg

    /**
     * A device turning Connect off or closing. [next] is set when it joins
     * another group of the person's devices: the secret of that group, so the
     * devices here follow it and no device is left behind by pairing.
     */
    @Serializable @SerialName("leave")
    data class Leave(override val from: String, override val seq: Long, override val at: Long, val next: String? = null) : ConnectMsg

    /** Clock check: [c] is the asker's clock. */
    @Serializable @SerialName("ping")
    data class Ping(
        override val from: String,
        override val seq: Long,
        override val at: Long,
        val to: String,
        val c: Long,
        /** Also asks [to] for its state with the queue whole (see [State.qid]); older devices ignore it. */
        val full: Boolean = false,
    ) : ConnectMsg

    /** The answer to a [Ping]: [h] is the answering device's clock. */
    @Serializable @SerialName("pong")
    data class Pong(override val from: String, override val seq: Long, override val at: Long, val to: String, val c: Long, val h: Long) : ConnectMsg

    companion object {
        const val MAX_QUEUE = 100
        const val MAX_SEALED = 48_000
        private val json = Json { classDiscriminator = "type"; ignoreUnknownKeys = true; encodeDefaults = false; explicitNulls = false }

        fun encode(msg: ConnectMsg): String = json.encodeToString(serializer(), msg)
        /** A short id of [queue] (FNV-1a over its ids), for [State.qid]; the web works it out the same way. */
        fun queueId(queue: List<CTrack>): String {
            var h = 0x811c9dc5.toInt()
            for (b in queue.joinToString("\n") { it.id }.encodeToByteArray()) {
                h = h xor (b.toInt() and 0xff)
                h *= 0x01000193
            }
            return "%08x".format(h)
        }

        fun decode(text: String): ConnectMsg? = runCatching { json.decodeFromString(serializer(), text) }.getOrNull()

        /**
         * [msg] sealed for [group], its queue cut from the end until it fits a relay's limit; for
         * settings, their biggest optional parts left out one by one (see [SharedSettings.lighter]).
         */
        fun fit(msg: ConnectMsg, group: ConnectGroup, limit: Int = MAX_SEALED): String = fitted(msg, group, limit).first

        /** As [fit], with the message as it was sealed: its queue, cut to fit, is what the receiver gets. */
        fun fitted(msg: ConnectMsg, group: ConnectGroup, limit: Int = MAX_SEALED): Pair<String, ConnectMsg> {
            if (msg is Settings) {
                var sealed = group.seal(encode(msg))
                val doc = msg.settings as? JsonObject ?: return sealed to msg
                var step = 0
                var m: ConnectMsg = msg
                while (sealed.length > limit) {
                    val lighter = SharedSettings.lighter(doc, step++) ?: break
                    m = msg.copy(settings = lighter)
                    sealed = group.seal(encode(m))
                }
                return sealed to m
            }
            var m = trimmed(msg, MAX_QUEUE)
            var sealed = group.seal(encode(m))
            while (sealed.length > limit) {
                val size = queueOf(m).size
                if (size == 0) break
                m = trimmed(m, size * 3 / 4)
                sealed = group.seal(encode(m))
            }
            return sealed to m
        }

        private fun queueOf(m: ConnectMsg) = when (m) {
            is State -> m.queue
            is Transfer -> m.queue
            is Command -> m.tracks
            else -> emptyList()
        }

        private fun trimmed(m: ConnectMsg, max: Int): ConnectMsg = when {
            m is State && m.queue.size > max -> m.copy(queue = m.queue.take(max))
            // A transfer keeps the track it starts on.
            m is Transfer && m.queue.size > max -> m.copy(queue = m.queue.drop(m.index).take(maxOf(max, 1)), index = 0)
            m is Command && m.tracks.size > max -> m.copy(tracks = m.tracks.take(maxOf(max, 1)))
            else -> m
        }
    }
}
