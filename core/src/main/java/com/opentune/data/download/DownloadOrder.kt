package com.opentune.data.download

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The listener's own order for downloaded songs. Until they drag one, downloads stay
 * newest first; the first drag pins the whole list as theirs, new downloads land on
 * top without disturbing it, and removed songs fall out on their own.
 */
object DownloadOrder {
    private val _order = MutableStateFlow<List<String>>(emptyList())
    val order: StateFlow<List<String>> = _order
    private var prefs: android.content.SharedPreferences? = null

    fun init(context: Context) {
        if (prefs != null) return
        prefs = context.getSharedPreferences("downloads", Context.MODE_PRIVATE)
        _order.value = prefs?.getString(KEY, null)?.split('\n')?.filter { it.isNotBlank() } ?: emptyList()
    }

    /** [ids] in the listener's order; ones they never placed keep their given order on top. */
    fun apply(ids: List<String>): List<String> {
        val here = ids.toHashSet()
        val placed = _order.value.filter { it in here }
        if (placed.isEmpty()) return ids
        val moved = placed.toHashSet()
        return ids.filter { it !in moved } + placed
    }

    /** Pin [ids] as the listener's order, exactly as shown. */
    fun pin(ids: List<String>) {
        _order.value = ids
        prefs?.edit()?.putString(KEY, ids.joinToString("\n"))?.apply()
    }

    /** [all] in its order, with those of [shown] in the order they were dragged to and the hidden ones where they were. */
    fun merge(all: List<String>, shown: List<String>): List<String> {
        val moved = shown.toSet()
        val next = shown.iterator()
        return all.map { if (it in moved) next.next() else it }
    }

    private const val KEY = "song_order"
}
