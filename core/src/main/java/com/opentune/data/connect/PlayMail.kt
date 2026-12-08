package com.opentune.data.connect

import com.opentune.data.history.PlayRecord
import com.opentune.data.together.NostrEvent
import com.opentune.data.together.Schnorr
import com.opentune.data.together.gcmOpen
import com.opentune.data.together.gcmSeal
import com.opentune.data.together.toHex
import java.time.Instant
import java.time.ZoneOffset
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/** One play as the devices pass it: the song, when it counted and how long it was heard. */
@Serializable
data class SharedPlay(
    val videoId: String,
    val title: String,
    val artist: String,
    val albumName: String? = null,
    val durationText: String? = null,
    val thumbnailUrl: String? = null,
    val playedAt: Long,
    val listenedMs: Long = 0,
)

/** Part of one device's plays on one day (UTC). Only [device] writes it. */
@Serializable
data class PlaysBox(val device: String, val day: String, val part: Int, val plays: List<SharedPlay>)

/**
 * The plays each of a person's devices has made, kept on the relays so the others can count
 * them in Replay and Wrapped, as stored events (kind [KIND], NIP-78 application data) that a
 * relay keeps in their newest version per author and `d` tag. Built as [WatchMail] is: a
 * signing key all the devices share, `d` tags and a sealing key, all from the group's secret,
 * so relays see only ciphertext under tags that say nothing.
 *
 * Each device writes only its own plays, one box per day and [PER_BOX] plays, and never
 * passes on another device's. Played on the web player too (web/app/src/connect/playMail.ts),
 * with the same keys.
 */
class PlayMail(secret: ByteArray) {
    private val signing = ConnectGroup.hkdf(secret, "opentune/plays/sign", 32)
    private val key = SecretKeySpec(ConnectGroup.hkdf(secret, "opentune/plays/key", 32), "AES")
    private val salt = ConnectGroup.hkdf(secret, "opentune/plays/d", 32)

    val author: String = Schnorr.publicKey(signing).toHex()

    fun tag(device: String, day: String, part: Int): String =
        ConnectGroup.hkdf(salt + "plays/$device/$day/$part".toByteArray(), "opentune/plays/tag", 16).toHex()

    fun filter(): JsonObject = buildJsonObject {
        put("kinds", JsonArray(listOf(JsonPrimitive(KIND))))
        put("authors", JsonArray(listOf(JsonPrimitive(author))))
    }

    fun event(box: PlaysBox, createdAt: Long): NostrEvent {
        val d = tag(box.device, box.day, box.part)
        return NostrEvent.signed(signing, KIND, listOf(listOf("d", d)), gcmSeal(key, d, json.encodeToString(PlaysBox.serializer(), box)), createdAt)
    }

    /** What a box says, or null if it isn't one of this group's or its tag doesn't match what's in it. */
    fun open(event: NostrEvent): PlaysBox? {
        if (event.kind != KIND || event.pubkey != author) return null
        val d = event.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1) ?: return null
        val plain = gcmOpen(key, d, event.content) ?: return null
        val box = runCatching { json.decodeFromString(PlaysBox.serializer(), plain) }.getOrNull() ?: return null
        return box.takeIf { tag(it.device, it.day, it.part) == d }
    }

    companion object {
        const val KIND = 30078
        /** Plays in one box: well inside what relays take for one event, with covers' links. */
        const val PER_BOX = 80
        /** How far back a device shares its plays: a year's Wrapped, and some. */
        const val KEEP_DAYS = 400L
        internal val json = Json { ignoreUnknownKeys = true; encodeDefaults = false; explicitNulls = false }
    }
}

/** The decisions about sharing plays, apart from the relays. */
object PlayMailRules {
    fun day(at: Long): String = Instant.ofEpochMilli(at).atZone(ZoneOffset.UTC).toLocalDate().toString()

    /** The plays this device shares: its own, heard long enough to count, from the last [PlayMail.KEEP_DAYS] days. */
    fun shareable(records: List<PlayRecord>, now: Long): List<PlayRecord> {
        val from = now - PlayMail.KEEP_DAYS * 86_400_000L
        return records.filter { it.device == null && !it.fromAccount && it.playedAt >= from }
    }

    /** [records] as boxes: by day, oldest first in each, [PlayMail.PER_BOX] to a box. */
    fun boxes(device: String, records: List<PlayRecord>): List<PlaysBox> =
        records.groupBy { day(it.playedAt) }.flatMap { (day, plays) ->
            plays.sortedBy { it.playedAt }.chunked(PlayMail.PER_BOX).mapIndexed { part, chunk ->
                PlaysBox(device, day, part, chunk.map { r ->
                    SharedPlay(r.videoId, r.title, r.artist, r.albumName, r.durationText, r.thumbnailUrl, r.playedAt, r.listenedMs)
                })
            }
        }

    /** A box's plays as records here, marked with the device they came from. */
    fun records(box: PlaysBox): List<PlayRecord> = box.plays.map {
        PlayRecord(it.videoId, it.title, it.artist, it.thumbnailUrl, it.durationText, it.albumName, it.playedAt, it.listenedMs, device = box.device)
    }

    /** A box's fingerprint, to tell whether it changed since it was last said. */
    fun fingerprint(box: PlaysBox): String = box.plays.joinToString(",") { "${it.videoId}@${it.playedAt}:${it.listenedMs / 1000}" }.hashCode().toString(16)
}
