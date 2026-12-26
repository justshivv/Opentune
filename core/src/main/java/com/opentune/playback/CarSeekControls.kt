package com.opentune.playback

import android.os.Bundle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.SessionCommand
import com.opentune.data.audiobooks.Audiobooks
import com.opentune.data.podcasts.PodcastFeeds
import com.opentune.data.podcasts.Podcasts
import com.opentune.i18n.Tr

@UnstableApi
internal object CarSeekControls {
    private const val STEP_MS = 10_000L
    const val BACK = "com.opentune.car.SEEK_BACK_10"
    const val FORWARD = "com.opentune.car.SEEK_FORWARD_10"
    const val REPEAT = "com.opentune.car.REPEAT"
    const val RADIO = "com.opentune.car.START_RADIO"
    val repeat = SessionCommand(REPEAT, Bundle.EMPTY)
    val radio = SessionCommand(RADIO, Bundle.EMPTY)
    val back = SessionCommand(BACK, Bundle.EMPTY)
    val forward = SessionCommand(FORWARD, Bundle.EMPTY)

    fun isSpokenAudio(item: MediaItem?): Boolean {
        val id = item?.mediaId ?: return false
        return item.mediaMetadata.mediaType == MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE ||
            Podcasts.isEpisode(id) || PodcastFeeds.isFeedEpisode(id) || Audiobooks.isChapter(id)
    }

    fun position(current: Long, duration: Long, forward: Boolean): Long {
        val start = current.coerceIn(0L, Long.MAX_VALUE - STEP_MS)
        val target = if (forward) start + STEP_MS else start - STEP_MS
        return target.coerceIn(0L, duration.takeIf { it != C.TIME_UNSET && it >= 0 } ?: Long.MAX_VALUE)
    }

    fun canStartRadio(item: MediaItem?): Boolean = item != null &&
        com.opentune.data.isYouTubeId(item.mediaId) && !isSpokenAudio(item)

    fun layout(
        item: MediaItem?,
        seekable: Boolean,
        repeatMode: Int,
        like: CommandButton,
        shuffle: CommandButton,
    ): List<CommandButton> = buildList {
        if (isSpokenAudio(item)) {
            if (seekable) addAll(buttons())
        } else {
            add(shuffle)
        }
        add(like)
        val (icon, label) = when (repeatMode) {
            Player.REPEAT_MODE_ALL -> CommandButton.ICON_REPEAT_ALL to "Repeat all"
            Player.REPEAT_MODE_ONE -> CommandButton.ICON_REPEAT_ONE to "Repeat one"
            else -> CommandButton.ICON_REPEAT_OFF to "Repeat off"
        }
        add(overflow(icon, label, repeat))
        if (canStartRadio(item)) add(overflow(CommandButton.ICON_RADIO, "Start radio", radio))
    }

    private fun overflow(icon: Int, label: String, command: SessionCommand) =
        CommandButton.Builder(icon).setDisplayName(Tr.t(label)).setSessionCommand(command)
            .setSlots(CommandButton.SLOT_OVERFLOW).build()

    fun buttons(): List<CommandButton> = listOf(
        CommandButton.Builder(CommandButton.ICON_SKIP_BACK_10)
            .setDisplayName(Tr.t("Back 10 seconds"))
            .setSessionCommand(back)
            .setSlots(CommandButton.SLOT_BACK)
            .build(),
        CommandButton.Builder(CommandButton.ICON_SKIP_FORWARD_10)
            .setDisplayName(Tr.t("Forward 10 seconds"))
            .setSessionCommand(forward)
            .setSlots(CommandButton.SLOT_FORWARD)
            .build(),
    )
}
