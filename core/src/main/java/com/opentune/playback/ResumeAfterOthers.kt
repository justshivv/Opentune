package com.opentune.playback

/**
 * Whether to play again after another app took the sound for good (issue #142).
 *
 * A Reel, a Short or another player asks for the audio permanently, so Android
 * pauses OpenTune with a full focus loss and never hands the focus back: unlike
 * a notification or a call, nothing says when the other app is done. So, with
 * the setting on, a pause of that kind is remembered, and once no other app is
 * playing sound (and no call is going on) for a moment, playback carries on.
 * Only for a while after the pause: an hour later, music starting by itself
 * would be a surprise.
 */
internal object ResumeAfterOthers {
    /** How long the other app has to be quiet first, so swiping from one Short to the next doesn't count. */
    const val QUIET_MS = 1_500L

    /** How long after the pause playback may still carry on by itself. */
    const val WINDOW_MS = 10 * 60_000L

    enum class Decision {
        /** Play again. */
        RESUME,
        /** Not yet: something else is still playing, or a call is on. Ask again when that changes. */
        WAIT,
        /** No longer: the pause is forgotten. */
        FORGET,
    }

    fun decide(
        enabled: Boolean,
        /** When the focus loss paused playback (elapsed realtime), or 0 for none. */
        pausedAt: Long,
        now: Long,
        playing: Boolean,
        otherAudioPlaying: Boolean,
        inCall: Boolean,
    ): Decision = when {
        pausedAt == 0L || !enabled || playing -> Decision.FORGET
        now - pausedAt > WINDOW_MS -> Decision.FORGET
        otherAudioPlaying || inCall -> Decision.WAIT
        else -> Decision.RESUME
    }
}
