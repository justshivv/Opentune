package com.opentune.data.connect

import java.security.MessageDigest
import kotlinx.serialization.Serializable

/*
 * Playlists, folders and likes between this person's devices, over Connect. Songs are
 * only ever added: see docs/superpowers/specs/2026-12-09-library-sync-design.md.
 * The Swift twin is ios/.../LibrarySync.swift. The Android app doesn't take part.
 */

@Serializable
data class SyncEntry(val id: String, val name: String, val hash: String)

@Serializable
data class SyncIndex(
    val likes: Map<String, String> = emptyMap(),
    val lists: List<SyncEntry> = emptyList(),
    /** A hash of the removals. */
    val marks: String = "",
)

/** Some of one playlist's songs, or with no [id] some liked songs. Times are in ms. */
@Serializable
data class SyncPart(
    val id: String? = null,
    val name: String = "",
    val folder: String? = null,
    val placedAt: Long = 0,
    val createdAt: Long = 0,
    val modifiedAt: Long = 0,
    val songs: List<CTrack> = emptyList(),
    /** Removals instead of songs: key to the time in ms, negative for removed, positive for put back. */
    val marks: Map<String, Long> = emptyMap(),
)

interface ConnectLibrary {
    fun index(): SyncIndex

    /** What the device with [theirs] is missing. */
    fun answer(theirs: SyncIndex): List<SyncPart>

    fun merge(part: SyncPart)
}

object LibrarySync {
    const val CHUNK = 80
    private val shared = Regex("^[A-Za-z0-9_-]{11}$")

    fun hash(lines: List<String>): String =
        MessageDigest.getInstance("SHA-256").digest(lines.joinToString("\n").toByteArray()).take(8).joinToString("") { "%02x".format(it) }

    fun hash(marks: Map<String, Long>): String = hash(marks.map { "${it.key}=${it.value}" }.sorted())

    fun bucket(id: String): String = (id.toByteArray().sumOf { it.toInt() and 0xff } % 24).toString()
    fun key(name: String): String = name.trim().lowercase()

    /** Only YouTube's songs mean anything to another device. */
    fun isShared(id: String): Boolean = shared.matches(id)

    fun likeHashes(ids: List<String>): Map<String, String> = ids.filter(::isShared).groupBy(::bucket).mapValues { hash(it.value.sorted()) }
}
