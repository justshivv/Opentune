package com.opentune.ui.wrapped

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.layer.GraphicsLayer
import com.opentune.data.history.Wrapped
import com.opentune.i18n.Tr
import com.opentune.ui.share.ShareCard

/**
 * What Wrapped shares: any page, the summary included, laid out again as a story-sized
 * picture (9:16, [SHARE_WIDTH] by [SHARE_HEIGHT]), finished, on its wash to every edge, with
 * the name row and NepTune mark at the top and none of the screen's buttons or bars. It's
 * the same page as on screen, so a shared picture always looks like the story.
 */
object WrappedPoster {
    /** Hands [picture] to the phone's share sheet, with a line naming the [title]'s Wrapped. */
    suspend fun share(context: Context, picture: Bitmap?, title: String, summary: Boolean) {
        val text = if (summary) Tr.f("My {0} Wrapped on NepTune", title) else null
        ShareCard.sendImage(context, picture, "NepTune-Wrapped.png", text, "Wrapped")
    }
}

/**
 * Wrapped [slide] for [s] as the shared picture, recorded into [layer] without being drawn.
 * Laid out off screen at the picture's own size, so it's the same on every phone.
 */
@Composable
internal fun WrappedSharePicture(
    slide: Slide, s: Wrapped.Summary, period: WrappedPeriod, year: Int, now: Long, title: String, label: String,
    look: Palette, layer: GraphicsLayer,
) {
    StorySharePicture(look, label, layer) {
        WrappedSlide(slide, s, period, year, now, title, look, still = true)
    }
}

/** One page of the story, filling the room it's given; [onPlay] and the rest are the summary's buttons. */
@Composable
internal fun WrappedSlide(
    slide: Slide, s: Wrapped.Summary, period: WrappedPeriod, year: Int, now: Long, title: String, look: Palette, still: Boolean,
    onPeriod: (WrappedPeriod) -> Unit = {}, onPlay: () -> Unit = {}, onShuffle: () -> Unit = {}, onShare: () -> Unit = {}, onAgain: () -> Unit = {},
) {
    when (slide) {
        Slide.INTRO -> IntroSlide(s, period, year, look, still, onPeriod)
        Slide.MINUTES -> MinutesSlide(s, period, look, still)
        Slide.DAY -> DaySlide(s, period, now, look, still)
        Slide.CLOCK -> ClockSlide(s, look, still)
        Slide.GENRES -> GenresSlide(s, look, still)
        Slide.TOP_ARTIST -> TopArtistSlide(s, look, still)
        Slide.ARTISTS -> TopArtistsSlide(s, look, still)
        Slide.TOP_SONG -> TopSongSlide(s, look, still)
        Slide.SONGS -> MoreSongsSlide(s, look, still)
        Slide.ALBUMS -> AlbumsSlide(s, look, still)
        Slide.SUMMARY -> SummarySlide(title, s, look, still, onPlay, onShuffle, onShare, onAgain)
    }
}
