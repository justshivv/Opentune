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

        /** Keep the wire size bounded even for long encoded RSS URLs. Split only oversized parts. */
        fun parts(device: String, data: PodcastBackup): List<PodcastPart> = buildList {
            fun <T> addRows(rows: List<T>, packet: (List<T>) -> PodcastBackup) {
                if (rows.isEmpty()) return
                val part = PodcastPart(device, size, packet(rows))
                if (json.encodeToString(PodcastPart.serializer(), part).toByteArray().size <= 46_000) {
                    add(part)
                } else if (rows.size > 1) {
                    val mid = rows.size / 2
                    addRows(rows.take(mid), packet)
                    addRows(rows.drop(mid), packet)
                }
            }
            data.shows.sortedBy { it.browseId }.chunked(40).forEach { chunk ->
                addRows(chunk) { shows ->
                    val dates = shows.mapNotNull { s -> data.followedAt[s.browseId]?.let { s.browseId to it } }.toMap()
                    PodcastBackup(shows = shows, followedAt = dates)
                }
            }
            data.removedAt.toSortedMap().toList().chunked(200).forEach { chunk ->
                addRows(chunk) { PodcastBackup(removedAt = it.toMap()) }
            }
            data.progress.filter { it.hasProgress }.sortedBy { it.episode.videoId }.chunked(40).forEach { chunk ->
                addRows(chunk) { PodcastBackup(progress = it) }
            }
        }
    }
}
