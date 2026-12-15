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

    /** Allowed songs by video id, with the name the listener saw when allowing. */
    private val _allowedSongs = MutableStateFlow<Map<String, String>>(emptyMap())
    val allowedSongs: StateFlow<Map<String, String>> = _allowedSongs
    /** Songs YouTube itself disclosed as machine-made, learned while playing. */
    private val _marked = MutableStateFlow<Set<String>>(emptySet())
    val marked: StateFlow<Set<String>> = _marked
    private var prefs: android.content.SharedPreferences? = null

    fun init(context: Context) {
        if (prefs != null) return
        prefs = context.getSharedPreferences("ai_shield", Context.MODE_PRIVATE)
        _hidden.value = prefs?.getStringSet("hidden", emptySet()) ?: emptySet()
        _allowed.value = prefs?.getStringSet("allowed", emptySet()) ?: emptySet()
        val labels = (prefs?.getStringSet("allowed_labels", emptySet()) ?: emptySet())
            .mapNotNull { entry ->
                val cut = entry.indexOf('\u0001')
                if (cut <= 0) null else entry.substring(0, cut) to entry.substring(cut + 1)
            }.toMap()
        _allowedSongs.value = _allowed.value.associateWith { labels[it].orEmpty() }
        _marked.value = prefs?.getStringSet("marked", emptySet()) ?: emptySet()
    }

    fun hideChannel(artist: String) { _hidden.value = _hidden.value + artist; save() }
    fun unhideChannel(artist: String) { _hidden.value = _hidden.value - artist; save() }

    fun allowSong(videoId: String, label: String = "") {
        _allowed.value = _allowed.value + videoId
        _allowedSongs.value = _allowedSongs.value + (videoId to label)
        save()
    }

    fun disallowSong(videoId: String) {
        _allowed.value = _allowed.value - videoId
        _allowedSongs.value = _allowedSongs.value - videoId
        save()
    }

    fun markSong(videoId: String) {
        if (videoId in _marked.value) return
        _marked.value = _marked.value + videoId
        save()
    }

    private fun save() {
        prefs?.edit()
            ?.putStringSet("hidden", _hidden.value)
            ?.putStringSet("allowed", _allowed.value)
            ?.putStringSet("marked", _marked.value)
            ?.putStringSet(
                "allowed_labels",
                _allowedSongs.value.entries
                    .filter { it.value.isNotBlank() }
                    .map { it.key + '\u0001' + it.value.replace('\u0001', ' ') }
                    .toSet(),
            )
            ?.apply()
    }
}
