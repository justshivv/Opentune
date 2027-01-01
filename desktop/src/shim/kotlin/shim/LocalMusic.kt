package com.opentune.data.local

/** The phone's music files are read through MediaStore; on the desktop there are none, only the id prefix. */
object LocalMusic {
    const val PREFIX = "local:"

    fun isLocal(videoId: String) = videoId.startsWith(PREFIX)
}

/** No music files here, so no lyrics in them either. */
object EmbeddedLyrics {
    suspend fun of(videoId: String, durationMs: Long): com.opentune.data.lyrics.Lyrics? = null
}
