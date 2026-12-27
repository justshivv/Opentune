package com.opentune.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.util.LruCache
import android.view.KeyEvent
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.edit
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.opentune.data.settings.AppSettings
import com.opentune.data.ContentFilter
import com.opentune.R
import com.opentune.data.history.History
import com.opentune.data.library.LibraryStore
import com.opentune.data.model.Song
import com.opentune.data.model.artworkAt
import com.opentune.data.subsonic.Subsonic
import com.opentune.playback.PlaySongs
import com.opentune.playback.PlaybackService
import com.opentune.ui.theme.AppIcons
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * The hub: three tabs (Home, Library, Radio) of things to play, the song playing with the
 * heart, play and next, and the tab bar. A tab is a tap away and remembered. A row plays at once,
 * straight from the widget: the player service is started with the songs, and no screen of the
 * app opens. Only the open button in the corner opens the app.
 */
class HubWidget : NowPlayingWidget() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == HubWidgets.ACTION_TAB) {
            HubWidgets.select(context, intent.getIntExtra(HubWidgets.EXTRA_TAB, 0))
            return
        }
        super.onReceive(context, intent)
    }
}

internal object HubWidgets {
    const val ACTION_TAB = "com.opentune.widget.HUB_TAB"
    const val EXTRA_TAB = "tab"
    private const val PREFS = "widget"
    /** The tab shown, by name, so a tab added or taken away doesn't move it to another. */
    private const val TAB_KEY = "hub-tab-name"

    enum class Tab(val label: Int, val heading: Int) {
        HOME(R.string.widget_hub_home, R.string.widget_hub_recent),
        LIBRARY(R.string.widget_hub_library, R.string.widget_hub_liked),
        RADIO(R.string.widget_hub_radio, R.string.widget_hub_for_you),
    }

    /** One row: what it says, its cover (or an icon instead), and what a tap does. */
    internal class Row(val title: String, val subtitle: String, val thumb: String?, val icon: Int?, val tap: Tap)

    /** What a row's tap does. */
    internal sealed interface Tap {
        /** Plays these songs from the first, without opening the app; one song has its radio follow. */
        data class Songs(val songs: List<Song>) : Tap
        /** Plays the liked songs in a random order, without opening the app. */
        data object ShuffleLiked : Tap
    }

    private val ROWS = listOf(
        Ids(R.id.widget_row_0, R.id.widget_row_0_cover, R.id.widget_row_0_title, R.id.widget_row_0_subtitle),
        Ids(R.id.widget_row_1, R.id.widget_row_1_cover, R.id.widget_row_1_title, R.id.widget_row_1_subtitle),
        Ids(R.id.widget_row_2, R.id.widget_row_2_cover, R.id.widget_row_2_title, R.id.widget_row_2_subtitle),
        Ids(R.id.widget_row_3, R.id.widget_row_3_cover, R.id.widget_row_3_title, R.id.widget_row_3_subtitle),
    )
    private val TABS = listOf(
        Triple(R.id.widget_tab_0, R.id.widget_tab_0_icon, R.id.widget_tab_0_label),
        Triple(R.id.widget_tab_1, R.id.widget_tab_1_icon, R.id.widget_tab_1_label),
        Triple(R.id.widget_tab_2, R.id.widget_tab_2_icon, R.id.widget_tab_2_label),
    )

    private class Ids(val row: Int, val cover: Int, val title: Int, val subtitle: Int)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val covers = LruCache<String, Bitmap>(32)
    private val failed = HashSet<String>()
    private var loading: Job? = null
    private var watching = false
    private var accent: Pair<Bitmap?, Int>? = null
    private fun ids(context: Context, manager: AppWidgetManager) = manager.getAppWidgetIds(ComponentName(context, HubWidget::class.java))

    /** Drops decoded covers when the system trims memory; they reload on next render. */
    fun trimCovers() {
        covers.evictAll()
        failed.clear()
        accent = null
    }

    fun tab(context: Context): Tab {
        val name = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(TAB_KEY, null)
        return Tab.entries.firstOrNull { it.name == name } ?: Tab.HOME
    }

    /** Switches every hub to [index]'s tab. */
    fun select(context: Context, index: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putString(TAB_KEY, Tab.entries[index.coerceIn(0, Tab.entries.size - 1)].name) }
        val state = NowPlayingWidget.current(context)
        val manager = AppWidgetManager.getInstance(context) ?: return
        render(context, manager, state, NowPlayingWidget.coverFor(context, state), state.videoId == null, null)
    }

    fun render(context: Context, manager: AppWidgetManager, state: NowPlayingWidget.State, cover: Bitmap?, empty: Boolean, only: Class<out NowPlayingWidget>?) {
        if (only != null && only != HubWidget::class.java) return
        val ids = ids(context, manager)
        if (ids.isEmpty()) return
        watch(context.applicationContext)
        val tab = tab(context)
        val rows = rows(context, tab)
        for (id in ids) {
            val options = manager.getAppWidgetOptions(id)
            val w = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0).takeIf { it > 0 } ?: 330
            val h = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0).takeIf { it > 0 } ?: 380
            manager.updateAppWidget(id, views(context, tab, rows, state, cover, empty, w, h))
        }
        fetchCovers(context.applicationContext, rows)
    }

    private fun views(context: Context, tab: Tab, rows: List<Row>, state: NowPlayingWidget.State, cover: Bitmap?, empty: Boolean, wDp: Int, hDp: Int): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_hub)
        val d = min(context.resources.displayMetrics.density, 3f)
        fun px(dp: Number) = (dp.toFloat() * d).roundToInt().coerceAtLeast(1)
        val color = accent?.takeIf { it.first === cover }?.second ?: WidgetArt.accentOf(cover).also { accent = cover to it }
        views.setImageViewBitmap(R.id.widget_backdrop, WidgetArt.wash(color, px(wDp), px(hDp), 28 * d))
        views.setTextViewText(R.id.widget_hub_heading, context.getString(tab.heading))
        // Only the button in the corner opens the app; a tap anywhere else does what it shows.
        views.setOnClickPendingIntent(R.id.widget_open, NowPlayingWidget.openApp(context))

        ROWS.forEachIndexed { i, ids ->
            val row = rows.getOrNull(i)
            views.setViewVisibility(ids.row, if (row != null) View.VISIBLE else View.INVISIBLE)
            row ?: return@forEachIndexed
            views.setTextViewText(ids.title, row.title)
            views.setTextViewText(ids.subtitle, row.subtitle)
            views.setContentDescription(ids.row, "${row.title}, ${row.subtitle}")
            val art = row.thumb?.let(covers::get)
            if (art != null) {
                views.setImageViewBitmap(ids.cover, art)
                views.setViewPadding(ids.cover, 0, 0, 0, 0)
                views.setInt(ids.cover, "setColorFilter", 0)
            } else {
                views.setImageViewResource(ids.cover, row.icon ?: AppIcons.MusicNote)
                val pad = px(10)
                views.setViewPadding(ids.cover, pad, pad, pad, pad)
                views.setInt(ids.cover, "setColorFilter", INK)
            }
            views.setOnClickPendingIntent(ids.row, pendingFor(context, 300 + i, row.tap))
        }
        views.setViewVisibility(R.id.widget_hub_empty, if (rows.isEmpty()) View.VISIBLE else View.GONE)
        views.setTextViewText(R.id.widget_hub_empty, context.getString(when (tab) {
            Tab.LIBRARY -> R.string.widget_hub_empty_library
            else -> R.string.widget_hub_empty_home
        }))

        // The song playing.
        views.setTextViewText(R.id.widget_title, if (empty) context.getString(R.string.widget_nothing_playing) else state.title)
        views.setTextViewText(R.id.widget_artist, if (empty) context.getString(R.string.widget_open) else state.artist)
        if (cover != null) views.setImageViewBitmap(R.id.widget_cover, WidgetArt.rounded(cover, px(42), px(42), 10 * d))
        else views.setImageViewResource(R.id.widget_cover, R.drawable.ic_widget_cover)
        views.setImageViewResource(R.id.widget_play, if (state.playing) AppIcons.Pause else AppIcons.PlayArrow)
        views.setContentDescription(R.id.widget_play, context.getString(if (state.playing) R.string.widget_pause else R.string.widget_play))
        views.setOnClickPendingIntent(R.id.widget_play, if (state.playing) {
            NowPlayingWidget.mediaKey(context, KeyEvent.KEYCODE_MEDIA_PAUSE)
        } else {
            NowPlayingWidget.mediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY, foreground = true)
        })
        views.setOnClickPendingIntent(R.id.widget_next, NowPlayingWidget.mediaKey(context, KeyEvent.KEYCODE_MEDIA_NEXT))
        views.setImageViewResource(R.id.widget_like, if (state.liked) AppIcons.Favorite else AppIcons.FavoriteBorder)
        views.setContentDescription(R.id.widget_like, context.getString(if (state.liked) R.string.widget_unlike else R.string.widget_like))
        views.setViewVisibility(R.id.widget_like, if (empty) View.GONE else View.VISIBLE)
        views.setOnClickPendingIntent(R.id.widget_like, NowPlayingWidget.likeIntent(context))

        // The tabs.
        TABS.forEachIndexed { i, (box, icon, label) ->
            val on = i == tab.ordinal
            views.setInt(box, "setBackgroundResource", if (on) R.drawable.widget_hub_tab_selected else R.drawable.widget_hub_tab)
            views.setInt(icon, "setColorFilter", if (on) INK else FADED)
            views.setTextColor(label, if (on) INK else FADED)
            views.setOnClickPendingIntent(box, PendingIntent.getBroadcast(
                context, 400 + i, Intent(context, HubWidget::class.java).setAction(ACTION_TAB).putExtra(EXTRA_TAB, i),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ))
        }
        return views
    }

    /** What [tab] lists, at most four rows. */
    internal fun rows(context: Context, tab: Tab): List<Row> = when (tab) {
        Tab.HOME -> History.recents(ContentFilter.records(History.records.value), ROWS.size).map {
            Row(it.title, it.artist, it.thumbnailUrl, null, Tap.Songs(listOf(it)))
        }
        Tab.LIBRARY -> {
            val liked = ContentFilter.allowed(LibraryStore.liked.value.map { it.toSong() })
            if (liked.isEmpty()) emptyList()
            else listOf(Row(context.getString(R.string.widget_hub_shuffle_liked), context.getString(R.string.widget_hub_shuffle_liked_hint), null,
                AppIcons.Shuffle, Tap.ShuffleLiked)) +
                    liked.take(ROWS.size - 1).map { Row(it.title, it.artist, it.thumbnailUrl, null, Tap.Songs(listOf(it))) }
        }
        // A radio for each of the artists played lately, from the last song of theirs played.
        Tab.RADIO -> ContentFilter.records(History.records.value).asSequence().filter { it.artist.isNotBlank() }.distinctBy { it.artist.lowercase() }.take(ROWS.size).map {
            Row(context.getString(R.string.widget_hub_artist_radio, it.artist), context.getString(R.string.widget_hub_radio_from, it.title),
                it.thumbnailUrl, AppIcons.Radio, Tap.Songs(listOf(it.toSong())))
        }.toList()
    }

    /**
     * A row's tap. Songs go straight to the player service as a foreground start, as the play
     * key does: playing them is what keeps it in the foreground, and no screen of the app opens.
     */
    internal fun pendingFor(context: Context, code: Int, tap: Tap): PendingIntent = when (tap) {
        is Tap.ShuffleLiked -> service(context, code, playIntent(context).putExtra(PlaySongs.EXTRA_LIST, PlaySongs.LIST_LIKED))
        is Tap.Songs -> service(context, code, playIntent(context).apply {
            putExtra(PlaySongs.EXTRA_IDS, tap.songs.map { it.videoId }.toTypedArray())
            putExtra(PlaySongs.EXTRA_TITLES, tap.songs.map { it.title }.toTypedArray())
            putExtra(PlaySongs.EXTRA_ARTISTS, tap.songs.map { it.artist }.toTypedArray())
            putExtra(PlaySongs.EXTRA_THUMBS, tap.songs.map { it.thumbnailUrl.orEmpty() }.toTypedArray())
            putExtra(PlaySongs.EXTRA_EXPLICIT, tap.songs.map { it.isExplicit == true }.toBooleanArray())
        })
    }

    private fun playIntent(context: Context) = Intent(PlaySongs.ACTION).setComponent(ComponentName(context, PlaybackService::class.java))

    private fun service(context: Context, code: Int, intent: Intent): PendingIntent =
        PendingIntent.getForegroundService(context, code, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /** Fetches the covers the rows lack, then shows them. */
    private fun fetchCovers(context: Context, rows: List<Row>) {
        val wanted = rows.mapNotNull { it.thumb }.filter { covers.get(it) == null && it !in failed }.distinct()
        if (wanted.isEmpty() || loading?.isActive == true) return
        val d = min(context.resources.displayMetrics.density, 3f)
        val side = (42 * d).roundToInt()
        loading = scope.launch {
            var got = false
            for (thumb in wanted) {
                val url = Subsonic.resolveCover(thumb.artworkAt(ROW_COVER_PX))
                val bitmap = url?.let {
                    val request = ImageRequest.Builder(context).data(it).size(ROW_COVER_PX).allowHardware(false).build()
                    (runCatching { context.imageLoader.execute(request) }.getOrNull() as? SuccessResult)?.image?.toBitmap()
                }
                if (bitmap == null) failed += thumb
                else {
                    covers.put(thumb, WidgetArt.rounded(bitmap, side, side, 10 * d))
                    got = true
                }
            }
            if (got) select(context, tab(context).ordinal)
        }
    }

    /** Follows history and likes, so the rows stay current while the hub is placed. */
    @OptIn(FlowPreview::class)
    private fun watch(context: Context) {
        if (watching) return
        watching = true
        scope.launch {
            combine(History.records, LibraryStore.liked, AppSettings.library.map { it.hideExplicit }.distinctUntilChanged()) { _, _, _ -> }
                .drop(1)
                .debounce(WATCH_DEBOUNCE_MS)
                .collect {
                    val manager = AppWidgetManager.getInstance(context) ?: return@collect
                    if (ids(context, manager).isNotEmpty()) select(context, tab(context).ordinal)
                }
        }
    }

    private const val INK = 0xFF16181D.toInt()
    private const val FADED = 0x9916181D.toInt()
    private const val ROW_COVER_PX = 144
    private const val WATCH_DEBOUNCE_MS = 1_500L
}
