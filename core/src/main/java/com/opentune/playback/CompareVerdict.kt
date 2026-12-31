package com.opentune.playback

/**
 * The comparison in words a listener can act on. The numbers decide, the
 * wording only reports them: identical, same master at another level,
 * lossy twin with its missing top named, or not the same recording.
 */
object CompareVerdict {

    fun describe(report: AudioCompare.Report, cutoffAHz: Int?, cutoffBHz: Int?): String {
        if (report.correlation < 0.5) return "Not the same recording"
        if (report.nullDepthDb >= 60) {
            return if (kotlin.math.abs(report.gainMatchDb) < 0.1) {
                "Identical audio"
            } else {
                "Same audio, level matched by %.1f dB".format(report.gainMatchDb)
            }
        }
        val top = when {
            cutoffAHz != null && cutoffBHz != null && cutoffBHz < cutoffAHz - 1000 ->
                ", missing everything above %.1f kHz".format(cutoffBHz / 1000.0)
            cutoffAHz != null && cutoffBHz != null && cutoffAHz < cutoffBHz - 1000 ->
                ", the first is missing everything above %.1f kHz".format(cutoffAHz / 1000.0)
            else -> ""
        }
        return "Same recording, difference %.0f dB down$top".format(report.nullDepthDb)
    }
}
