package com.opentune.ui.library

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.opentune.data.history.History
import com.opentune.data.library.LibraryStore
import com.opentune.data.reco.ListenerPortrait
import com.opentune.data.reco.ListenerPortrait.Trait
import com.opentune.data.settings.AppSettings
import com.opentune.i18n.Tr
import com.opentune.ui.components.PageHeader
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.AppShapes
import com.opentune.ui.theme.Icon
import com.opentune.ui.theme.Text
import com.opentune.ui.wrapped.type
import kotlin.math.roundToInt

/**
 * The listener's profile: what kind of listener the last 90 days say they are, the habits
 * behind it (when they listen, what they finish, skip and come back to, how it sounds), and
 * where the recommendation engine stands. All of it from [ListenerPortrait], worked out on the
 * phone from what's already kept there.
 */
@Composable
fun ListeningProfileScreen(contentPadding: PaddingValues, onBack: () -> Unit) {
    val records by History.records.collectAsState()
    val liked by LibraryStore.liked.collectAsState()
    val still = AppSettings.ui.collectAsState().value.reduceAnimation
    // Read over the whole history, so off the main thread; worked out again after each listen.
    val portrait = com.opentune.ui.home.rememberHomeDerived("profile:portrait", records, liked, initial = null as ListenerPortrait?) {
        ListenerPortrait.now(records, liked)
    }
    ListeningProfileBody(portrait, contentPadding, still, onBack)
}

/** The page for [portrait]; just the header while it's worked out. */
@Composable
internal fun ListeningProfileBody(portrait: ListenerPortrait?, contentPadding: PaddingValues, still: Boolean, onBack: () -> Unit) {
    val ink = MaterialTheme.colorScheme.primary
    LazyColumn(Modifier.fillMaxSize(), contentPadding = contentPadding) {
        item(key = "head") {
            PageHeader("Your listening", onBack = onBack)
            Text(
                Tr.f("The last {0} days, worked out on this phone", ListenerPortrait.DAYS),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 8.dp),
            )
        }
        val p = portrait ?: return@LazyColumn
        val l = p.listening
        item(key = "you") { YouCard(p, ink, Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) }
        if (l.plays > 0) {
            item(key = "figures") { Figures(l, Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) }
            item(key = "hours") {
                val peak = l.byHour.indices.maxByOrNull { l.byHour[it] } ?: 0
                Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    ChartCard(Tr.t("When you listen"), Tr.f("Most at {0}", hourName(peak)), l.byHour.map { it.toLong() }, listOf("12a", "6a", "12p", "6p"), 6, ink, still)
                }
            }
            item(key = "habits-head") { Heading("Habits") }
            item(key = "habits") { Habits(l, ink, Modifier.padding(horizontal = 16.dp)) }
            if (l.topArtists.isNotEmpty()) {
                item(key = "artists-head") { Heading("Artists you come back to") }
                item(key = "artists") { TopArtists(l, ink, Modifier.padding(horizontal = 16.dp)) }
            }
            p.sound?.let { sound ->
                item(key = "sound-head") { Heading("How your music sounds") }
                item(key = "sound") { SoundCard(sound, ink, Modifier.padding(horizontal = 16.dp)) }
            }
        }
        item(key = "engine-head") { Heading("Recommendation engine") }
        item(key = "engine") { EngineCard(p.engine, ink, Modifier.padding(horizontal = 16.dp)) }
        item(key = "foot") {
            Text(
                "Your history, likes and the engine's weights stay on this phone. Nothing here is sent anywhere.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 24.dp),
            )
        }
    }
}

private fun percent(x: Double) = "${(x * 100).roundToInt()}%"

@Composable
private fun Heading(title: String) {
    Text(
        title,
        style = type(22.sp, FontWeight.Bold, MaterialTheme.colorScheme.onSurface),
        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 26.dp, bottom = 10.dp).semantics { heading() },
    )
}

@Composable
private fun Panel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.fillMaxWidth().clip(AppShapes.large).background(MaterialTheme.colorScheme.surfaceContainer).padding(18.dp),
        content = content,
    )
}

/** A trait's name, and the figure behind it. */
private fun describe(t: Trait, l: ListenerPortrait.Listening, sound: ListenerPortrait.Sound?): Pair<String, String> = when (t) {
    Trait.NIGHT_OWL -> Tr.t("Night owl") to Tr.f("{0} of your plays are between midnight and 6 am", percent(l.byPart[0]))
    Trait.EARLY_BIRD -> Tr.t("Morning listener") to Tr.f("{0} of your plays are between 6 am and noon", percent(l.byPart[1]))
    Trait.AFTERNOON -> Tr.t("Afternoon listener") to Tr.f("{0} of your plays are between noon and 6 pm", percent(l.byPart[2]))
    Trait.EVENING -> Tr.t("Evening listener") to Tr.f("{0} of your plays are after 6 pm", percent(l.byPart[3]))
    Trait.EXPLORER -> Tr.t("Explorer") to Tr.f("{0} of your plays were a song you'd never heard", percent(l.firstListenShare ?: 0.0))
    Trait.COMFORT -> Tr.t("Comfort listener") to Tr.f("Only {0} of your plays were songs new to you", percent(l.firstListenShare ?: 0.0))
    Trait.DEVOTED -> Tr.t("Devoted") to Tr.f("{0} of your plays go to your top {1} artists", percent(l.topArtistShare ?: 0.0), ListenerPortrait.TOP)
    Trait.WIDE -> Tr.t("All over the map") to Tr.f("{0} in {1} plays", artistsWord(l.artists), grouped(l.plays.toLong()))
    Trait.ON_REPEAT -> Tr.t("On repeat") to Tr.f("{0} of your plays are songs you've played {1} times or more", percent(l.repeatShare ?: 0.0), ListenerPortrait.REPEAT_PLAYS)
    Trait.SKIPPER -> Tr.t("Quick to skip") to Tr.f("You skip {0} of songs in the first 30 seconds", percent(l.skipShare ?: 0.0))
    Trait.FINISHER -> Tr.t("Hears songs out") to Tr.f("You hear {0} of songs to the end", percent(l.finishShare ?: 0.0))
    Trait.WEEKENDER -> Tr.t("Weekend listener") to Tr.f("{0} of your plays fall on Saturday and Sunday", percent(l.weekendShare ?: 0.0))
    Trait.HIGH_ENERGY -> Tr.t("Loud and busy") to Tr.t("The songs you let play are high in energy")
    Trait.CALM -> Tr.t("Quiet and sparse") to Tr.t("The songs you let play are low in energy")
    Trait.MINOR_KEYS -> Tr.t("Minor keys") to Tr.f("{0} of what you play is in a minor key", percent(sound?.minorShare ?: 0.0))
}

/** What stands out: the strongest trait big, a few more under it. */
@Composable
private fun YouCard(p: ListenerPortrait, ink: Color, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth().clip(AppShapes.large).background(scheme.primaryContainer).padding(20.dp)) {
        if (p.traits.isEmpty()) {
            Text("Still getting to know you", style = type(24.sp, FontWeight.Bold, scheme.onPrimaryContainer))
            Spacer(Modifier.height(6.dp))
            Text(
                Tr.f("Your profile fills in after about {0} plays. {1} so far.", ListenerPortrait.MIN_PLAYS, p.listening.plays),
                style = MaterialTheme.typography.bodyMedium, color = scheme.onPrimaryContainer.copy(alpha = 0.8f),
            )
            return@Column
        }
        val (lead, why) = describe(p.traits.first(), p.listening, p.sound)
        Text("What stands out", style = MaterialTheme.typography.labelLarge, color = scheme.onPrimaryContainer.copy(alpha = 0.75f))
        Text(lead, style = type(32.sp, FontWeight.ExtraBold, scheme.onPrimaryContainer), modifier = Modifier.padding(top = 2.dp))
        Text(why, style = MaterialTheme.typography.bodyMedium, color = scheme.onPrimaryContainer.copy(alpha = 0.8f), modifier = Modifier.padding(top = 4.dp))
        val more = p.traits.drop(1).take(4)
        if (more.isNotEmpty()) Spacer(Modifier.height(14.dp))
        more.forEach { t ->
            val (name, line) = describe(t, p.listening, p.sound)
            Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.Top) {
                Box(Modifier.padding(top = 6.dp).size(8.dp).clip(CircleShape).background(ink))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(name, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = scheme.onPrimaryContainer)
                    Text(line, style = MaterialTheme.typography.bodySmall, color = scheme.onPrimaryContainer.copy(alpha = 0.78f))
                }
            }
        }
    }
}

/** Four figures for the window, in one panel. */
@Composable
private fun Figures(l: ListenerPortrait.Listening, modifier: Modifier) {
    val hours = l.listenedMs / 3_600_000.0
    val figures = listOf(
        (if (hours >= 10) grouped(hours.roundToInt().toLong()) else "%.1f".format(hours)) to Tr.t("hours listened"),
        Tr.f("{0} of {1}", l.activeDays, ListenerPortrait.DAYS) to Tr.t("days with music"),
        grouped(l.songs.toLong()) to Tr.t("different songs"),
        grouped(l.artists.toLong()) to Tr.t("artists"),
    )
    Panel(modifier) {
        figures.chunked(2).forEachIndexed { row, pair ->
            if (row > 0) Spacer(Modifier.height(16.dp))
            Row(Modifier.fillMaxWidth()) {
                pair.forEach { (value, label) ->
                    Column(Modifier.weight(1f)) {
                        Text(value, style = type(26.sp, FontWeight.Bold, MaterialTheme.colorScheme.onSurface), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    }
                }
            }
        }
    }
}

/** A label, its share, and a thin bar for it. */
@Composable
private fun Meter(label: String, share: Double, ink: Color, line: String? = null) {
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(label, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
            Text(percent(share), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), color = MaterialTheme.colorScheme.onSurface)
        }
        if (line != null) Text(line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
        Bar(share.toFloat(), ink, Modifier.fillMaxWidth())
    }
}

@Composable
private fun Bar(fraction: Float, ink: Color, modifier: Modifier) {
    val track = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f)
    Canvas(modifier.height(6.dp)) {
        val r = CornerRadius(size.height / 2f)
        drawRoundRect(track, cornerRadius = r)
        if (fraction > 0f) drawRoundRect(ink, size = Size(size.width * fraction.coerceIn(0.03f, 1f), size.height), cornerRadius = r)
    }
}

@Composable
private fun Habits(l: ListenerPortrait.Listening, ink: Color, modifier: Modifier) {
    Panel(modifier) {
        l.finishShare?.let { Meter(Tr.t("Heard to the end"), it, ink) }
        l.skipShare?.let { Meter(Tr.t("Skipped in the first 30 seconds"), it, ink) }
        l.repeatShare?.let { Meter(Tr.f("Songs you've played {0} times or more", ListenerPortrait.REPEAT_PLAYS), it, ink, Tr.t("Share of your plays")) }
        l.firstListenShare?.let { Meter(Tr.t("First listens"), it, ink, Tr.t("Plays of a song you'd never heard before")) }
        l.weekendShare?.let { Meter(Tr.t("At the weekend"), it, ink) }
        if (l.sessions > 0) {
            Spacer(Modifier.height(8.dp))
            val minutes = (l.averageSessionMs / 60_000).toInt()
            Text(
                Tr.f("{0} listening sessions, about {1} minutes and {2} songs each", grouped(l.sessions.toLong()), minutes, "%.0f".format(l.averageSessionSongs)),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        l.newArtists?.let {
            Spacer(Modifier.height(6.dp))
            Text(
                if (it == 1) Tr.t("1 artist new to you in this time") else Tr.f("{0} artists new to you in this time", it),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun TopArtists(l: ListenerPortrait.Listening, ink: Color, modifier: Modifier) {
    val top = l.topArtists.first().plays.coerceAtLeast(1)
    Panel(modifier) {
        l.topArtists.forEachIndexed { i, a ->
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("${i + 1}", style = type(18.sp, FontWeight.Bold, ink), modifier = Modifier.widthIn(min = 26.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(a.name, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Text(
                            if (a.plays == 1) Tr.t("1 play") else Tr.f("{0} plays", grouped(a.plays.toLong())),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Bar(a.plays.toFloat() / top, ink.copy(alpha = 0.4f + 0.6f * a.plays / top), Modifier.fillMaxWidth())
                }
            }
        }
        l.topArtistShare?.let {
            Text(
                Tr.f("These {0} take {1} of your plays", l.topArtists.size, percent(it)),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
}

@Composable
private fun SoundCard(sound: ListenerPortrait.Sound, ink: Color, modifier: Modifier) {
    Panel(modifier) {
        Text("Energy", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.height(8.dp))
        Bar(sound.energy.toFloat(), ink, Modifier.fillMaxWidth())
        Row(Modifier.fillMaxWidth().padding(top = 4.dp)) {
            Text("Quiet, sparse", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            Text("Loud, busy", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        sound.bpm?.let { Line(Tr.t("Tempo"), Tr.f("About {0} BPM", it.roundToInt())) }
        sound.minorShare?.let { Line(Tr.t("In a minor key"), percent(it)) }
        Text(
            "Read from the songs you let play, as they play.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 10.dp),
        )
    }
}

/** A label and its value on one line. */
@Composable
private fun Line(label: String, value: String, line: String? = null) {
    Column(Modifier.fillMaxWidth().padding(top = 14.dp)) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(label, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
            Text(value, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), color = MaterialTheme.colorScheme.onSurface)
        }
        if (line != null) Text(line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp))
    }
}

/** How far the engine has come, in words. */
internal fun engineStage(e: ListenerPortrait.Engine): String = when {
    e.moved < 0.05 && e.learned < 25 -> Tr.t("Starting out")
    e.moved < 0.2 -> Tr.t("Learning your taste")
    else -> Tr.t("Tuned to you")
}

/** Which way a weight has gone since the start. */
internal fun shiftText(s: ListenerPortrait.Shift): String = when {
    s.start > 0 && s.now < 0 -> Tr.t("Now holds a song back")
    s.start < 0 && s.now > 0 -> Tr.t("Now lifts a song")
    s.now >= 0 -> if (s.stronger) Tr.t("Lifts a song more than at first") else Tr.t("Lifts a song less than at first")
    else -> if (s.stronger) Tr.t("Holds a song back more than at first") else Tr.t("Holds a song back less than at first")
}

@Composable
private fun EngineCard(e: ListenerPortrait.Engine, ink: Color, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    Panel(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp).clip(CircleShape).background(scheme.secondaryContainer), contentAlignment = Alignment.Center) {
                Icon(ImageVector.vectorResource(AppIcons.AutoAwesome), null, Modifier.size(22.dp), tint = scheme.onSecondaryContainer)
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(engineStage(e), style = type(20.sp, FontWeight.Bold, scheme.onSurface))
                Text(
                    listOfNotNull(
                        if (e.learned > 0) (if (e.learned == 1) Tr.t("Learned from 1 song") else Tr.f("Learned from {0} songs", grouped(e.learned.toLong()))) else null,
                        if (e.moved < 0.005) Tr.t("Still on its starting weights") else Tr.f("{0} moved from where it started", percent(e.moved.coerceAtMost(1.0))),
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Meter(
            Tr.t("New artists in AutoPlay"), e.discovery, ink,
            Tr.f("You let new artists play {0} of the time, ones you know {1}", percent(e.newArtistRate), percent(e.knownArtistRate)),
        )
        Line(
            Tr.t("Smooth transitions"),
            "×" + "%.1f".format(e.smoothness),
            when {
                e.smoothness > 1.15 -> Tr.t("Matter more to you than at the start: songs that flow get played through")
                e.smoothness < 0.85 -> Tr.t("Matter less to you than at the start")
                else -> Tr.t("Matter as much as at the start")
            },
        )
        Line(
            Tr.t("Songs whose sound is read"),
            grouped(e.songsRead.toLong()),
            if (e.soundReady) Tr.t("Used to pick songs that sound like yours") else Tr.t("Not used yet: it needs a few more of the songs you play"),
        )
        Line(Tr.t("What it knows"), artistsWord(e.artistsKnown), if (e.liked == 1) Tr.t("and 1 liked song") else Tr.f("and {0} liked songs", grouped(e.liked.toLong())))
        if (e.shifts.isNotEmpty()) {
            Text(
                "What it weighs differently now",
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = scheme.onSurface,
                modifier = Modifier.padding(top = 20.dp, bottom = 2.dp),
            )
            e.shifts.forEach { s ->
                Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.Top) {
                    val up = s.now >= s.start
                    Icon(
                        ImageVector.vectorResource(if (up) AppIcons.KeyboardArrowUp else AppIcons.KeyboardArrowDown), null,
                        Modifier.size(20.dp), tint = if (up) ink else scheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(Tr.t(s.feature), style = MaterialTheme.typography.bodyMedium, color = scheme.onSurface)
                        Text(shiftText(s), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                    }
                }
            }
        }
        e.session?.let { s ->
            Text(
                "This session",
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = scheme.onSurface,
                modifier = Modifier.padding(top = 20.dp),
            )
            Text(
                Tr.f("{0}, {1} played through, {2} skipped", songsWord(s.songs), s.through, s.skipped),
                style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp),
            )
            Text(
                Tr.f("New artists right now: {0}", percent(s.discovery)) +
                    if (s.autoplaySkipStreak >= 2) " · " + Tr.f("{0} AutoPlay skips in a row, so its radio now starts from the last song you played through", s.autoplaySkipStreak) else "",
                style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}
