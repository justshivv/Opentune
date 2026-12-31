package com.opentune.data.download

import com.opentune.data.library.SongRef
import java.io.ByteArrayOutputStream
import java.io.File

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
 * FLAC (Vorbis comments), MP3 (ID3v2.3) and M4A/MP4 (iTunes atoms) are
 * written here; the other exportable containers keep their MediaStore
 * rows until their writers land.
 */
object TagEmbed {

    /** A tagged copy of [file] in a temp file, or [file] itself when unsupported. */
    internal fun taggedCopy(file: File, song: SongRef, cover: ByteArray? = null, lyrics: String? = null, gain: TrackGain? = null): File {
        val tagged = runCatching {
            when (file.extension.lowercase()) {
                "flac" -> flac(file.readBytes(), song, cover, lyrics, gain)
                "mp3" -> mp3(file.readBytes(), song, cover, lyrics, gain)
                "m4a", "mp4" -> mp4(file.readBytes(), song, cover, lyrics)
                else -> null
            }
        }.getOrNull() ?: return file
        val out = File.createTempFile("neptune-tagged-", "." + file.extension, file.parentFile)
        out.writeBytes(tagged)
        return out
    }

    // ---- FLAC: replace the Vorbis comment block, keep every other block ----

    internal fun flac(bytes: ByteArray, song: SongRef, cover: ByteArray?, lyrics: String? = null, gain: TrackGain? = null): ByteArray? {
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
        val all = kept + listOf(4 to vorbisComment(song, lyrics, gain)) +
                listOfNotNull(cover?.let { 6 to flacPicture(it) })
        all.forEachIndexed { index, (type, body) ->
            out.write((if (index == all.lastIndex) 0x80 else 0) or type)
            out.write(body.size shr 16); out.write(body.size shr 8); out.write(body.size)
            out.write(body)
        }
        out.write(audio)
        return out.toByteArray()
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

    internal fun mp3(bytes: ByteArray, song: SongRef, cover: ByteArray?, lyrics: String? = null, gain: TrackGain? = null): ByteArray? {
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
        out.write(bytes, audioStart, bytes.size - audioStart)
        return out.toByteArray()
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

    internal fun mp4(bytes: ByteArray, song: SongRef, cover: ByteArray?, lyrics: String? = null): ByteArray? {
        val top = boxes(bytes, 0, bytes.size) ?: return null
        val moovIndex = top.indexOfFirst { it.type == "moov" }
        if (moovIndex < 0) return null
        val moov = top[moovIndex]
        val children = boxes(moov.body, 0, moov.body.size) ?: return null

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
        val delta = (newMoovBody.size + 8) - (moov.body.size + 8)
        // A moov in front of mdat pushes the audio later: chunk offsets
        // inside it must move by the same amount or playback breaks.
        val mdatIndex = top.indexOfFirst { it.type == "mdat" }
        val adjusted = if (delta != 0 && mdatIndex > moovIndex) shiftChunkOffsets(newMoovBody, delta) else newMoovBody

        val out = ByteArrayOutputStream()
        top.forEachIndexed { index, item ->
            if (index == moovIndex) out.write(box("moov", adjusted)) else out.write(box(item.type, item.body))
        }
        return out.toByteArray()
    }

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
