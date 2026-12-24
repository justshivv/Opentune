package com.opentune.wear

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Whether music may play from the watch's own speaker. Off until turned on in Settings: without
 * headphones the music waits, so it never starts out loud on the wrist by surprise.
 */
object WatchSpeaker {
    private const val KEY = "play_on_speaker"
    private var prefs: SharedPreferences? = null
    private val _allowed = MutableStateFlow(false)
    val allowed: StateFlow<Boolean> = _allowed.asStateFlow()

    fun init(context: Context) {
        val p = context.getSharedPreferences("watch", Context.MODE_PRIVATE).also { prefs = it }
        _allowed.value = p.getBoolean(KEY, false)
    }

    /** Some watches have no speaker, or none that apps can play to. */
    fun exists(context: Context): Boolean =
        context.getSystemService(AudioManager::class.java)?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            ?.any { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER } == true

    fun set(on: Boolean) {
        if (on == _allowed.value) return
        prefs?.edit { putBoolean(KEY, on) }
        _allowed.value = on
        // The player takes this only when it's built.
        WatchNow.reopenPlayer()
    }
}
