package com.opentune.data.connect

import com.opentune.data.podcasts.PodcastBackup
import com.opentune.data.together.NostrEvent
import com.opentune.data.together.Schnorr
import com.opentune.data.together.gcmOpen
import com.opentune.data.together.gcmSeal
import com.opentune.data.together.toHex
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/** Each device replaces only its own parts. Every part can be merged independently. */
@Serializable
internal data class PodcastPart(val device: String, val index: Int, val data: PodcastBackup)

/** Stored Connect events, with keys independent of plays, watches and live controls. */
internal class PodcastMail(secret: ByteArray) {
    private val signing = ConnectGroup.hkdf(secret, "opentune/podcasts/sign", 32)
    private val key = SecretKeySpec(ConnectGroup.hkdf(secret, "opentune/podcasts/key", 32), "AES")
    private val salt = ConnectGroup.hkdf(secret, "opentune/podcasts/d", 32)
    private val author = Schnorr.publicKey(signing).toHex()

    private fun tag(device: String, index: Int) =
        ConnectGroup.hkdf(salt, "opentune/podcasts/$device/$index", 16).toHex()

    fun filter() = buildJsonObject {
        put("kinds", JsonArray(listOf(JsonPrimitive(KIND))))
        put("authors", JsonArray(listOf(JsonPrimitive(author))))
    }

    fun event(part: PodcastPart, created: Long): NostrEvent {
        val d = tag(part.device, part.index)
        val content = gcmSeal(key, d, json.encodeToString(PodcastPart.serializer(), part))
        return NostrEvent.signed(signing, KIND, listOf(listOf("d", d)), content, created)
    }

    /** The part [event] holds, or null. With [checked], what doesn't check out is left out (see [PodcastBackup.checkedShared]). */
    fun open(event: NostrEvent, checked: Boolean = true): PodcastPart? {
        if (event.kind != KIND || event.pubkey != author || event.content.length > 64_000) return null
        val d = event.tags.firstOrNull { it.firstOrNull() == "d" }?.getOrNull(1) ?: return null
        val plain = gcmOpen(key, d, event.content) ?: return null
        return runCatching {
            val part = json.decodeFromString(PodcastPart.serializer(), plain)
            require(part.device.length in 1..64 && part.index >= 0 && tag(part.device, part.index) == d)
            require(part.data.topics.isEmpty())
            // A row or date that doesn't check out is left out, not the whole part with it.
            if (checked) part.copy(data = part.data.checkedShared()) else part
        }.getOrNull()
    }

    companion object {
        private const val KIND = 30078
        private val json = Json { ignoreUnknownKeys = true }

        /**
         * [data] in parts, each row in one picked by a hash of its id: shows, removals and progress
         * each start as one part, and one grown past [PART_BYTES] is split in two by the hash's next
         * bit. So a row added, changed or gone touches its own part, never the ones after it.
         */
        fun parts(device: String, data: PodcastBackup): List<PodcastPart> = buildList {
            fun <T> add(kind: Int, rows: List<T>, id: (T) -> String, packet: (List<T>) -> PodcastBackup) {
                fun place(rows: List<T>, depth: Int, path: Int) {
                    if (rows.isEmpty()) return
                    val part = PodcastPart(device, (kind shl KIND_SHIFT) or (1 shl depth) or path, packet(rows))
                    val size = json.encodeToString(PodcastPart.serializer(), part).toByteArray().size
                    if (size > PART_BYTES && rows.size > 1 && depth < MAX_DEPTH) {
                        val (left, right) = rows.partition { (spot(id(it)) shr depth) and 1 == 0 }
                        place(left, depth + 1, path)
                        place(right, depth + 1, path or (1 shl depth))
                    } else if (size <= MAX_BYTES) add(part)
                }
                place(rows.sortedBy(id), 0, 0)
            }
            add(0, data.shows, { it.browseId }) { shows ->
                PodcastBackup(shows = shows, followedAt = shows.mapNotNull { s -> data.followedAt[s.browseId]?.let { s.browseId to it } }.toMap())
            }
            add(1, data.removedAt.toList(), { it.first }) { PodcastBackup(removedAt = it.toMap()) }
            add(2, data.sharedProgress(), { it.episode.videoId }) { PodcastBackup(progress = it) }
        }

        /** The same for an id on every run and version. */
        private fun spot(id: String): Int {
            var h = id.hashCode()
            h = (h xor (h ushr 16)) * 0x85ebca6b.toInt()
            h = (h xor (h ushr 13)) * 0xc2b2ae35.toInt()
            return h xor (h ushr 16)
        }

        /** Above the longest path, so the three kinds' indices stay apart (and under [PodcastSync.RECENT]). */
        private const val KIND_SHIFT = 18
        private const val MAX_DEPTH = 17
        /** What a part is split past: about twenty episodes. */
        private const val PART_BYTES = 16_000
        /** The most one row may take, a long encoded RSS address's: relays turn away larger events. */
        private const val MAX_BYTES = 46_000
    }
}
