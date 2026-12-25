package com.opentune.playback

import androidx.media3.common.Player
import androidx.media3.session.CommandButton
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.NotificationControls
import com.opentune.data.settings.PlaybackSettings
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class NotificationControlsTest {
    private val service = PlaybackService()

    @Test fun oldSettingsKeepLikeAndShuffleAndNewChoicesSurviveReload() {
        val json = AppSettings.json
        val old = json.decodeFromString(PlaybackSettings.serializer(), "{}")
        assertEquals(NotificationControls.LIKE_SHUFFLE, old.notificationControls)
        for (choice in NotificationControls.entries) {
            val saved = json.encodeToString(PlaybackSettings.serializer(), old.copy(notificationControls = choice))
            assertEquals(choice, json.decodeFromString(PlaybackSettings.serializer(), saved).notificationControls)
        }
    }

    @Test fun eachPairHasTwoActionsInOrder() {
        fun actions(choice: NotificationControls) =
            service.mediaButtons(true, true, Player.REPEAT_MODE_OFF, choice).map { it.sessionCommand?.customAction }
        val like = "com.opentune.LIKE"
        val shuffle = "com.opentune.SHUFFLE"
        val repeat = "com.opentune.REPEAT"
        assertEquals(listOf(like, shuffle), actions(NotificationControls.LIKE_SHUFFLE))
        assertEquals(listOf(like, repeat), actions(NotificationControls.LIKE_REPEAT))
        assertEquals(listOf(shuffle, repeat), actions(NotificationControls.SHUFFLE_REPEAT))
    }

    @Test fun repeatIconShowsCurrentModeWhileTapsAdvanceToAllOneAndOff() {
        var mode = Player.REPEAT_MODE_OFF
        for (icon in listOf(CommandButton.ICON_REPEAT_OFF, CommandButton.ICON_REPEAT_ALL, CommandButton.ICON_REPEAT_ONE)) {
            val button = service.mediaButtons(false, false, mode, NotificationControls.LIKE_REPEAT).last()
            assertEquals(icon, button.icon)
            mode = nextRepeatMode(mode)
        }
        assertEquals(Player.REPEAT_MODE_OFF, mode)
    }
}
