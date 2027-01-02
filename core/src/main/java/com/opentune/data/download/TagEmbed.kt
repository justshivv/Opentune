package com.opentune.data.download

import com.opentune.data.library.SongRef
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile

/**
 * What an exported copy's ReplayGain 2.0 tags say of its loudness: the gain to
 * [REFERENCE_LUFS], which players read the tag by, and the true peak (1 is full scale) where it was measured.
 */
internal data class TrackGain(val gainDb: Double, val peak: Double? = null) {
    fun tags(): List<Pair<String, String>> = listOfNotNull(
        "REPLAYGAIN_TRACK_GAIN" to String.format(java.util.Locale.ROOT, "%.2f dB", gainDb),
        peak?.let { "REPLAYGAIN_TRACK_PEAK" to String.format(java.util.Locale.ROOT, "%.6f", it) },
    )

    companion object {
        const val REFERENCE_LUFS = -18.0

        /** From a loudness and true peak [measured] on the file, or else how far it is above the app's own level, [aboveOursDb]. */
        fun of(measured: MeasuredLoudness?, aboveOursDb: Double?): TrackGain? =
            measured?.let { TrackGain(REFERENCE_LUFS - it.lufs, Math.pow(10.0, it.truePeakDb / 20)) }
                ?: aboveOursDb?.let { TrackGain(REFERENCE_LUFS - com.opentune.playback.LoudnessCheck.REFERENCE_LUFS - it) }
    }
}

/**
 * Tags written into the exported copy itself, so other music apps read the
 * song's real title, artist and album from the file instead of guessing
 * from its name. The app's own download is never touched: tagging happens
 * on the copy that leaves for the Music folder, and a tagging failure
 * exports the plain copy rather than failing the export.
 *
 * The audio goes from file to file as it is, never held in memory: a few
 * lossless songs at once took more than an app is given.
 *
 * FLAC (Vorbis comments), MP3 (ID3v2.3) and M4A/MP4 (iTunes atoms) are
 * written here; the other exportable containers keep their MediaStore
 * rows until their writers land.
 */
object TagEmbed {

    /** A stretch of the copy: [bytes] written here, or the file's own from [from] until [until]. */
    internal class Piece(val bytes: ByteArray?, val from: Long = 0, val until: Long = 0)

    private fun part(from: Long, until: Long) = Piece(null, from, until)

    /** Writes [file] to [out] with its tags, or as it is when unsupported. */
    internal fun copy(file: File, out: OutputStream, song: SongRef, cover: ByteArray? = null, lyrics: String? = null, gain: TrackGain? = null) {
        RandomAccessFile(file, "r").use { input ->
            val pieces = runCatching {
                when (file.extension.lowercase()) {
                    "flac" -> flac(input, song, cover, lyrics, gain)
                    "mp3" -> mp3(input, song, cover, lyrics, gain)
                    "m4a", "mp4" -> mp4(input, song, cover, lyrics)
                    else -> null
                }
            }.getOrNull() ?: listOf(part(0, input.length()))
            val buffer = ByteArray(64 * 1024)
            for (piece in pieces) {
                if (piece.bytes != null) { out.write(piece.bytes); continue }
                input.seek(piece.from)
                var left = piece.until - piece.from
                while (left > 0) {
                    val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                    if (n < 0) throw EOFException("${file.name} ended early")
                    out.write(buffer, 0, n)
                    left -= n
                }
            }
        }
    }

    private fun RandomAccessFile.bytes(from: Long, count: Int) = ByteArray(count).also { seek(from); readFully(it) }

    // ---- FLAC: replace the Vorbis comment block, keep every other block ----

    internal fun flac(input: RandomAccessFile, song: SongRef, cover: ByteArray?, lyrics: String? = null, gain: TrackGain? = null): List<Piece>? {
        if (input.length() < 8 || input.bytes(0, 4).decodeToString() != "fLaC") return null
        val out = mutableListOf(part(0, 4))
        fun header(type: Int, size: Int) = byteArrayOf(type.toByte(), (size shr 16).toByte(), (size shr 8).toByte(), size.toByte())
        var pos = 4L
        var last = false
        while (!last) {
            if (pos + 4 > input.length()) return null
            val head = input.bytes(pos, 4)
            last = head[0].toInt() and 0x80 != 0
            val type = head[0].toInt() and 0x7F
            val body = pos + 4
            pos = body + (u32(head, 0) and 0xFFFFFF)
            if (pos > input.length()) return null
            if (type == 4 || (cover != null && type == 6)) continue
            out += Piece(header(type, (pos - body).toInt()))
            out += part(body, pos)
        }
        val added = listOfNotNull(4 to vorbisComment(song, lyrics, gain), cover?.let { 6 to flacPicture(it) })
        added.forEachIndexed { index, (type, body) ->
            out += Piece(header(if (index == added.lastIndex) type or 0x80 else type, body.size))
            out += Piece(body)
        }
        return out + part(pos, input.length())
    }

    private fun vorbisComment(song: SongRef, lyrics: String?, gain: TrackGain? = null): ByteArray {
        val comments = listOfNotNull(
            "TITLE=${song.title}",
            "ARTIST=${song.artist}",
            song.albumName?.takeIf { it.isNotBlank() }?.let { "ALBUM=$it" },
            lyrics?.takeIf { it.isNotBlank() }?.let { "LYRICS=$it" },
        ) + gain?.tags().orEmpty().map { (name, value) -> "$name=$value" }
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

    internal fun mp3(input: RandomAccessFile, song: SongRef, cover: ByteArray?, lyrics: String? = null, gain: TrackGain? = null): List<Piece>? {
        var audioStart = 0L
        if (input.length() > 10) {
            val head = input.bytes(0, 10)
            if (head.decodeToString(0, 3) == "ID3") {
                val size = ((head[6].toInt() and 0x7F) shl 21) or ((head[7].toInt() and 0x7F) shl 14) or
                        ((head[8].toInt() and 0x7F) shl 7) or (head[9].toInt() and 0x7F)
                audioStart = 10L + size
                if (audioStart > input.length()) return null
            }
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
        lyrics?.takeIf { it.isNotBlank() }?.let { text ->
            val body = byteArrayOf(1) + "eng".encodeToByteArray() + byteArrayOf(0, 0) +
                    text.toByteArray(Charsets.UTF_16)
            frames.write("USLT".encodeToByteArray())
            for (shift in 24 downTo 0 step 8) frames.write(body.size shr shift)
            frames.write(0); frames.write(0)
            frames.write(body)
        }
        gain?.tags()?.forEach { (name, value) ->
            val body = byteArrayOf(0) + name.encodeToByteArray() + byteArrayOf(0) + value.encodeToByteArray()
            frames.write("TXXX".encodeToByteArray())
            for (shift in 24 downTo 0 step 8) frames.write(body.size shr shift)
            frames.write(0); frames.write(0)
            frames.write(body)
        }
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
        return listOf(Piece(out.toByteArray()), part(audioStart, input.length()))
    }

    // ---- M4A/MP4: an iTunes-style udta/meta/ilst inside moov ----

    private class Box(val type: String, val body: ByteArray)

    private fun boxes(bytes: ByteArray, from: Int, until: Int): List<Box>? {
        val out = mutableListOf<Box>()
        var pos = from
        while (pos + 8 <= until) {
            var size = u32(bytes, pos)
            val type = bytes.decodeToString(pos + 4, pos + 8)
            var header = 8
            if (size == 1L) { // 64-bit largesize
                if (pos + 16 > until) return null
                size = u64(bytes, pos + 8); header = 16
            } else if (size == 0L) size = (until - pos).toLong()
            if (size < header || pos + size > until) return null
            out += Box(type, bytes.copyOfRange(pos + header, (pos + size).toInt()))
            pos += size.toInt()
        }
        return if (pos == until) out else null
    }

    private fun u32(bytes: ByteArray, at: Int): Long =
        (0..3).fold(0L) { acc, i -> (acc shl 8) or (bytes[at + i].toLong() and 0xFF) }

    private fun u64(bytes: ByteArray, at: Int): Long =
        (0..7).fold(0L) { acc, i -> (acc shl 8) or (bytes[at + i].toLong() and 0xFF) }

    private fun box(type: String, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val size = body.size + 8
        for (shift in 24 downTo 0 step 8) out.write(size shr shift)
        // © is the single byte 0xA9 in atom names, not UTF-8.
        type.forEach { out.write(if (it == '©') 0xA9 else it.code) }
        out.write(body)
        return out.toByteArray()
    }

    /** The boxes the file is made of, each where it starts and ends, its header included. */
    private fun topBoxes(input: RandomAccessFile): List<Triple<String, LongRange, Int>>? {
        val out = mutableListOf<Triple<String, LongRange, Int>>()
        var pos = 0L
        while (pos + 8 <= input.length()) {
            val head = input.bytes(pos, 8)
            var size = u32(head, 0)
            var header = 8
            if (size == 1L) { // 64-bit largesize
                if (pos + 16 > input.length()) return null
                size = u64(input.bytes(pos + 8, 8), 0); header = 16
            } else if (size == 0L) size = input.length() - pos
            if (size < header || size > input.length() - pos) return null
            out += Triple(head.decodeToString(4, 8), pos until pos + size, header)
            pos += size
        }
        return if (pos == input.length()) out else null
    }

    internal fun mp4(input: RandomAccessFile, song: SongRef, cover: ByteArray?, lyrics: String? = null): List<Piece>? {
        val top = topBoxes(input) ?: return null
        val moovIndex = top.indexOfFirst { it.first == "moov" }
        if (moovIndex < 0) return null
        val (_, moovAt, moovHeader) = top[moovIndex]
        val moovSize = moovAt.last + 1 - moovAt.first
        if (moovSize > MAX_MOOV) return null
        val moov = input.bytes(moovAt.first + moovHeader, (moovSize - moovHeader).toInt())
        val children = boxes(moov, 0, moov.size) ?: return null

        fun dataAtom(kind: Int, payload: ByteArray): ByteArray {
            val body = ByteArrayOutputStream()
            for (shift in 24 downTo 0 step 8) body.write(kind shr shift)
            repeat(4) { body.write(0) } // locale
            body.write(payload)
            return box("data", body.toByteArray())
        }
        fun textAtom(type: String, value: String) = box(type, dataAtom(1, value.encodeToByteArray()))
        val ilst = ByteArrayOutputStream().apply {
            write(textAtom("©nam", song.title))
            write(textAtom("©ART", song.artist))
            song.albumName?.takeIf { it.isNotBlank() }?.let { write(textAtom("©alb", it)) }
            lyrics?.takeIf { it.isNotBlank() }?.let { write(textAtom("©lyr", it)) }
            cover?.let { write(box("covr", dataAtom(13, it))) }
        }.toByteArray()
        val hdlr = box("hdlr", ByteArrayOutputStream().apply {
            repeat(4) { write(0) } // version/flags
            repeat(4) { write(0) } // pre-defined
            write("mdir".encodeToByteArray())
            repeat(12) { write(0) } // reserved
            write("appl".encodeToByteArray()); write(0)
        }.toByteArray())
        val meta = box("meta", ByteArray(4) + hdlr + box("ilst", ilst))
        val udta = box("udta", meta)

        val kept = children.filter { it.type != "udta" }
        val newMoovBody = ByteArrayOutputStream().apply {
            kept.forEach { write(box(it.type, it.body)) }
            write(udta)
        }.toByteArray()
        val delta = (newMoovBody.size + 8 - moovSize).toInt()
        // A moov in front of mdat pushes the audio later: chunk offsets
        // inside it must move by the same amount or playback breaks.
        val mdatIndex = top.indexOfFirst { it.first == "mdat" }
        val adjusted = if (delta != 0 && mdatIndex > moovIndex) shiftChunkOffsets(newMoovBody, delta) else newMoovBody

        return top.mapIndexed { index, (_, at, _) -> if (index == moovIndex) Piece(box("moov", adjusted)) else part(at.first, at.last + 1) }
    }

    /** The index of a file of many hours is a few megabytes. */
    private const val MAX_MOOV = 32L * 1024 * 1024

    /** Adds [delta] to every stco/co64 chunk offset in a moov body. */
    private fun shiftChunkOffsets(moovBody: ByteArray, delta: Int): ByteArray {
        val out = moovBody.copyOf()
        fun walk(from: Int, until: Int) {
            val children = boxes(out, from, until) ?: return
            var pos = from
            for (child in children) {
                val bodyAt = pos + 8
                when (child.type) {
                    "stco", "co64" -> {
                        val count = u32(out, bodyAt + 4).toInt()
                        val width = if (child.type == "stco") 4 else 8
                        for (i in 0 until count) {
                            val at = bodyAt + 8 + i * width
                            var value = if (width == 4) u32(out, at) else u64(out, at)
                            value += delta
                            for (b in width - 1 downTo 0) { out[at + b] = value.toByte(); value = value shr 8 }
                        }
                    }
                    "trak", "mdia", "minf", "stbl", "edts", "dinf" -> walk(bodyAt, bodyAt + child.body.size)
                }
                pos = bodyAt + child.body.size
            }
        }
        walk(0, out.size)
        return out
    }
}
