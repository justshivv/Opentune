package com.opentune.data.library

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The listener's own word on machine-made songs: channels hidden, songs allowed. */
object AiShieldStore {
    private val _hidden = MutableStateFlow<Set<String>>(emptySet())
    val hidden: StateFlow<Set<String>> = _hidden
    private val _allowed = MutableStateFlow<Set<String>>(emptySet())
    val allowed: StateFlow<Set<String>> = _allowed
    private var prefs: android.content.SharedPreferences? = null

    fun init(context: Context) {
        if (prefs != null) return
        prefs = context.getSharedPreferences("ai_shield", Context.MODE_PRIVATE)
        _hidden.value = prefs?.getStringSet("hidden", emptySet()) ?: emptySet()
        _allowed.value = prefs?.getStringSet("allowed", emptySet()) ?: emptySet()
    }

    fun hideChannel(artist: String) { _hidden.value = _hidden.value + artist; save() }
    fun unhideChannel(artist: String) { _hidden.value = _hidden.value - artist; save() }
    fun allowSong(videoId: String) { _allowed.value = _allowed.value + videoId; save() }

    private fun save() {
        prefs?.edit()?.putStringSet("hidden", _hidden.value)?.putStringSet("allowed", _allowed.value)?.apply()
    }
}
