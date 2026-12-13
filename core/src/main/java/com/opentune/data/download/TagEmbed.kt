package com.opentune.data.download

import com.opentune.data.library.SongRef
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Tags written into the exported copy itself, so other music apps read the
 * song's real title, artist and album from the file instead of guessing
 * from its name. The app's own download is never touched: tagging happens
 * on the copy that leaves for the Music folder, and a tagging failure
 * exports the plain copy rather than failing the export.
 *
 * FLAC (Vorbis comments) and MP3 (ID3v2.3) are written here; the other
 * exportable containers keep their MediaStore rows until their writers
 * land.
 */
object TagEmbed {

    /** A tagged copy of [file] in a temp file, or [file] itself when unsupported. */
    fun taggedCopy(file: File, song: SongRef, cover: ByteArray? = null): File {
        val tagged = runCatching {
            when (file.extension.lowercase()) {
                "flac" -> flac(file.readBytes(), song, cover)
                "mp3" -> mp3(file.readBytes(), song, cover)
                else -> null
            }
        }.getOrNull() ?: return file
        val out = File.createTempFile("neptune-tagged-", "." + file.extension, file.parentFile)
        out.writeBytes(tagged)
        return out
    }

    // ---- FLAC: replace the Vorbis comment block, keep every other block ----

    internal fun flac(bytes: ByteArray, song: SongRef, cover: ByteArray?): ByteArray? {
        if (bytes.size < 8 || bytes.decodeToString(0, 4) != "fLaC") return null
        val blocks = mutableListOf<Pair<Int, ByteArray>>()
        var pos = 4
        var last = false
        while (!last) {
            if (pos + 4 > bytes.size) return null
            val header = bytes[pos].toInt() and 0xFF
            last = header and 0x80 != 0
            val type = header and 0x7F
            val length = ((bytes[pos + 1].toInt() and 0xFF) shl 16) or
                ((bytes[pos + 2].toInt() and 0xFF) shl 8) or (bytes[pos + 3].toInt() and 0xFF)
            if (pos + 4 + length > bytes.size) return null
            blocks += type to bytes.copyOfRange(pos + 4, pos + 4 + length)
            pos += 4 + length
        }
        val audio = bytes.copyOfRange(pos, bytes.size)
        val kept = blocks.filter { it.first != 4 && !(cover != null && it.first == 6) }
        val out = ByteArrayOutputStream()
        out.write("fLaC".encodeToByteArray())
        val all = kept + listOf(4 to vorbisComment(song)) +
            listOfNotNull(cover?.let { 6 to flacPicture(it) })
        all.forEachIndexed { index, (type, body) ->
            out.write((if (index == all.lastIndex) 0x80 else 0) or type)
            out.write(body.size shr 16); out.write(body.size shr 8); out.write(body.size)
            out.write(body)
        }
        out.write(audio)
        return out.toByteArray()
    }

    private fun vorbisComment(song: SongRef): ByteArray {
        val comments = listOfNotNull(
            "TITLE=${song.title}",
            "ARTIST=${song.artist}",
            song.albumName?.takeIf { it.isNotBlank() }?.let { "ALBUM=$it" },
        )
        val out = ByteArrayOutputStream()
        fun le32(value: Int) { repeat(4) { out.write(value shr (8 * it)) } }
        val vendor = "NepTune".encodeToByteArray()
        le32(vendor.size); out.write(vendor)
        le32(comments.size)
        comments.forEach { val raw = it.encodeToByteArray(); le32(raw.size); out.write(raw) }
        return out.toByteArray()
    }

    private fun flacPicture(cover: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        fun be32(value: Int) { for (shift in 24 downTo 0 step 8) out.write(value shr shift) }
        be32(3) // front cover
        val mime = "image/jpeg".encodeToByteArray()
        be32(mime.size); out.write(mime)
        be32(0) // description
        repeat(4) { be32(0) } // width, height, depth, colours: unknown is allowed
        be32(cover.size); out.write(cover)
        return out.toByteArray()
    }

    // ---- MP3: a fresh ID3v2.3 tag in front of the audio ----

    internal fun mp3(bytes: ByteArray, song: SongRef, cover: ByteArray?): ByteArray? {
        var audioStart = 0
        if (bytes.size > 10 && bytes.decodeToString(0, 3) == "ID3") {
            val size = ((bytes[6].toInt() and 0x7F) shl 21) or ((bytes[7].toInt() and 0x7F) shl 14) or
                ((bytes[8].toInt() and 0x7F) shl 7) or (bytes[9].toInt() and 0x7F)
            audioStart = 10 + size
            if (audioStart > bytes.size) return null
        }
        val frames = ByteArrayOutputStream()
        fun textFrame(id: String, value: String) {
            val body = byteArrayOf(1) + value.toByteArray(Charsets.UTF_16) // BOM + UTF-16
            frames.write(id.encodeToByteArray())
            for (shift in 24 downTo 0 step 8) frames.write(body.size shr shift)
            frames.write(0); frames.write(0)
            frames.write(body)
        }
        textFrame("TIT2", song.title)
        textFrame("TPE1", song.artist)
        song.albumName?.takeIf { it.isNotBlank() }?.let { textFrame("TALB", it) }
        cover?.let {
            val body = ByteArrayOutputStream().apply {
                write(0) // Latin-1
                write("image/jpeg".encodeToByteArray()); write(0)
                write(3) // front cover
                write(0) // empty description
                write(it)
            }.toByteArray()
            frames.write("APIC".encodeToByteArray())
            for (shift in 24 downTo 0 step 8) frames.write(body.size shr shift)
            frames.write(0); frames.write(0)
            frames.write(body)
        }
        val tag = frames.toByteArray()
        val out = ByteArrayOutputStream()
        out.write("ID3".encodeToByteArray()); out.write(3); out.write(0); out.write(0)
        for (shift in 21 downTo 0 step 7) out.write((tag.size shr shift) and 0x7F)
        out.write(tag)
        out.write(bytes, audioStart, bytes.size - audioStart)
        return out.toByteArray()
    }
}
