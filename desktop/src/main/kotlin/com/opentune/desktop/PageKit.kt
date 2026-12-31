package com.opentune.desktop

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import com.opentune.data.model.PlaylistPrivacy
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import com.opentune.ui.theme.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/**
 * The content pages' own measures: a 28dp gutter, bold 24sp section titles with a quiet subtitle
 * in sentence case, 15sp rows, round buttons by a list's head, rows that only fill under the
 * pointer. Shared by Home, Explore, the Library and the album and playlist pages, so they read as
 * one. A 1.2 step between sizes, as product type wants: no tiny spaced-out capitals anywhere.
 */
internal object PageType {
    val heading @Composable get() = Type.title2
    val pageTitle @Composable get() = Type.largeTitle
    /** The quiet line over a list's title ("Playlist"), in sentence case. */
    val kicker @Composable get() = Type.subhead
    @Composable fun bigTitle(size: Float) = Type.display(size)
    val owner @Composable get() = Type.title3
    /** A section's subtitle and a list's facts: quiet, never shouting in capitals. */
    val meta @Composable get() = Type.callout
    val rowTitle @Composable get() = Type.bodyEmph
    val row @Composable get() = Type.body
    val small @Composable get() = Type.callout
    val cardTitle @Composable get() = Type.bodyEmph
    val cardLine @Composable get() = Type.callout
    val tab @Composable get() = Type.headline
    val field @Composable get() = Type.body
    val emptyTitle @Composable get() = Type.title2
    val emptyLine @Composable get() = Type.body
    val button @Composable get() = Type.headline
}

/** The pages' ink and fills, from the theme's own text colour so a light theme works too. */
internal object PageInk {
    private val on @Composable get() = MaterialTheme.colorScheme.onSurface
    val text @Composable get() = Ink.primary
    /** Grey lines, at least 4.5:1 on the page. */
    val grey @Composable get() = Ink.secondary
    /** A row's artist column, between the text and the grey. */
    val soft @Composable get() = on.copy(alpha = 0.8f)
    /** What a track list's rows stand on at rest: nothing, so the list reads as one calm column. */
    val stripe @Composable get() = on.copy(alpha = 0f)
    /** A row under the pointer. */
    val hover @Composable get() = Ink.hover
    /** The row playing now: a breath of the key colour. */
    val current @Composable get() = MaterialTheme.colorScheme.primary.copy(alpha = 0.1f)
    /** A round button at rest, and under the pointer. */
    val button @Composable get() = Ink.control
    val buttonHover @Composable get() = Ink.controlHover
    /** A text field's fill. */
    val field @Composable get() = Ink.control
    val hairline @Composable get() = Ink.hairline
}

/** A tooltip's label: small, on a raised surface with a hairline rim, as a system tooltip is. */
@Composable
internal fun Tooltip(label: String) {
    Text(
        label, style = Type.subhead, color = Ink.primary, maxLines = 1,
        modifier = Modifier.shadow(8.dp, Radius.small, ambientColor = Color.Black.copy(alpha = 0.3f), spotColor = Color.Black.copy(alpha = 0.3f))
            .clip(Radius.small).background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .border(0.5.dp, Ink.rim, Radius.small)
            .padding(horizontal = 8.dp, vertical = 4.dp),
    )
}

/**
 * A page's scroll bar, at its right edge below the top bar: a thin rounded thumb (the theme's
 * ScrollbarStyle, see DesktopTheme) that darkens under the pointer, shown only when the list is
 * longer than the window.
 */
@Composable
internal fun androidx.compose.foundation.layout.BoxScope.PageScrollbar(state: androidx.compose.foundation.lazy.LazyListState, top: Dp = LocalPageTop.current) {
    androidx.compose.foundation.VerticalScrollbar(
        androidx.compose.foundation.rememberScrollbarAdapter(state),
        Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(top = top + 4.dp, bottom = 4.dp, end = 3.dp),
    )
}

/** A choice among a few, as a chip: a soft fill, the chosen one in the accent with its own ink; ringed while it has the keyboard. */
@Composable
internal fun Chip(label: String, selected: Boolean, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val accent = railAccent()
    val fill by animateColorAsState(
        when { selected -> accent; hovered -> PageInk.buttonHover; else -> PageInk.button }, tween(PAGE_HOVER_MS), label = "chip fill",
    )
    Text(
        label, style = Type.calloutEmph, color = if (selected) inkOn(accent) else PageInk.text, maxLines = 1,
        modifier = Modifier.pressScale(source).height(28.dp).clip(Radius.medium).background(fill).hoverable(source)
            .clickable(interactionSource = source, indication = com.opentune.ui.components.FocusRing(Radius.medium), role = Role.RadioButton, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = 12.dp, vertical = 5.dp),
    )
}

/** The pages' side margin: room to breathe, as the web's 40px gutter on a wide window. */
internal val PageGutter = 32.dp

/** Hover and press changes: quick, as the reference's are. */
internal const val PAGE_HOVER_MS = Timing.HOVER

/**
 * A round button by a list's head: [solid] is filled with the accent, its own ink on it; the
 * others a faint fill. Each brightens under the pointer, gives when pressed and is ringed in the
 * accent while it has the keyboard.
 */
@Composable
internal fun PageRoundButton(
    icon: ImageVector,
    label: String,
    solid: Boolean = false,
    size: Dp = 36.dp,
    iconSize: Dp = size * 0.45f,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val focused by source.collectIsFocusedAsState()
    val lit = (hovered || focused) && enabled
    val ink = MaterialTheme.colorScheme.onSurface
    val accent = railAccent()
    val fill by animateColorAsState(
        when {
            solid -> if (lit) lerp(accent, Color.White, 0.1f) else accent
            lit -> PageInk.buttonHover
            else -> PageInk.button
        },
        tween(PAGE_HOVER_MS), label = "round fill",
    )
    Box(
        Modifier.pressScale(source).size(size).clip(CircleShape).background(fill)
            .hoverable(source)
            .clickable(enabled = enabled, interactionSource = source, indication = com.opentune.ui.components.FocusRing(CircleShape), role = Role.Button, onClick = onClick)
            .graphicsLayer { alpha = if (enabled) 1f else 0.45f },
        contentAlignment = Alignment.Center,
    ) { Icon(icon, label, tint = if (solid) inkOn(accent) else ink, modifier = Modifier.size(iconSize)) }
}

/**
 * A bare 20dp icon that a soft disc comes up behind under the pointer, the icon brightening to
 * the text colour; [lit] keeps it in the accent (a liked heart).
 */
@Composable
internal fun PageIconButton(
    icon: ImageVector,
    label: String,
    lit: Boolean = false,
    iconSize: Dp = 18.dp,
    size: Dp = 32.dp,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val focused by source.collectIsFocusedAsState()
    val on = hovered || focused
    val ink by animateColorAsState(if (lit) keyColour() else if (on) PageInk.text else PageInk.grey, tween(PAGE_HOVER_MS), label = "icon ink")
    val fill by animateColorAsState(if (on) PageInk.hover else PageInk.hover.copy(alpha = 0f), tween(PAGE_HOVER_MS), label = "icon fill")
    Box(
        modifier.pressScale(source).size(size).clip(CircleShape).background(fill)
            .hoverable(source)
            .clickable(interactionSource = source, indication = com.opentune.ui.components.FocusRing(CircleShape), role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, label, tint = ink, modifier = Modifier.size(iconSize)) }
}

/**
 * A search box: 36dp tall, 8dp corners on a faint fill, the magnifier, the hint in grey, and a
 * cross to clear it once something's typed; ringed in the accent while it has the keyboard.
 * [focus] takes the keyboard when given.
 */
@Composable
internal fun PageSearchField(
    value: String,
    onValue: (String) -> Unit,
    hint: String,
    modifier: Modifier = Modifier,
    focus: FocusRequester? = null,
    onEnter: (() -> Unit)? = null,
    icon: Boolean = true,
) {
    val ink = PageInk.text
    var focused by remember { mutableStateOf(false) }
    val ring by animateColorAsState(keyColour().copy(alpha = if (focused) 0.75f else 0f), tween(PAGE_HOVER_MS), label = "field ring")
    Row(
        modifier.height(36.dp).clip(Radius.medium).background(PageInk.field).border(1.5.dp, ring, Radius.medium)
            .padding(start = if (icon) 11.dp else 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon) Icon(Glyph.Search, null, tint = PageInk.grey, modifier = Modifier.padding(end = 8.dp).size(16.dp))
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (value.isEmpty()) Text(hint, style = PageType.field, color = PageInk.grey, maxLines = 1)
            BasicTextField(
                value, onValue, singleLine = true,
                textStyle = PageType.field.copy(color = ink),
                cursorBrush = SolidColor(ink),
                keyboardOptions = KeyboardOptions(imeAction = if (onEnter != null) ImeAction.Done else ImeAction.Search),
                keyboardActions = KeyboardActions(onDone = { onEnter?.invoke() }),
                modifier = Modifier.fillMaxWidth().then(if (focus != null) Modifier.focusRequester(focus) else Modifier)
                    .typing().onFocusChanged { focused = it.isFocused }
                    .onPreviewKeyEvent { e ->
                        val enter = e.type == KeyEventType.KeyDown && (e.key == Key.Enter || e.key == Key.NumPadEnter)
                        if (enter && onEnter != null) { onEnter(); true } else false
                    },
            )
        }
        if (value.isNotEmpty()) PageIconButton(Glyph.Close, "Clear", iconSize = 14.dp, size = 28.dp) { onValue("") }
        else Spacer(Modifier.width(6.dp))
    }
}

/**
 * Tabs as a segmented control, as a Mac's views switch: the choices side by side in a soft
 * track up to 560dp wide, the chosen one on a raised thumb that slides to the next one picked
 * (a cut with smooth motion off). Each is a tab to screen readers and takes the keyboard's ring.
 */
@Composable
internal fun PageTabs(labels: List<String>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    val still = stillMotion()
    val dark = darkTheme()
    val thumb = if (dark) MaterialTheme.colorScheme.surfaceContainerHighest else Color.White
    Box(modifier.fillMaxWidth()) {
        BoxWithConstraints(
            Modifier.widthIn(max = 560.dp).fillMaxWidth().height(34.dp).clip(Radius.medium).background(Ink.control).padding(2.dp),
        ) {
            val each = maxWidth / labels.size.coerceAtLeast(1)
            val at by animateDpAsState(each * selected, Timing.spec(Timing.CONTROL + 40, still), label = "tab thumb")
            Box(
                Modifier.offset(x = at).width(each).fillMaxHeight()
                    .shadow(if (dark) 0.dp else 1.dp, Radius.small).clip(Radius.small).background(thumb),
            )
            Row(Modifier.fillMaxSize()) {
                labels.forEachIndexed { i, label ->
                    val source = remember { MutableInteractionSource() }
                    val hovered by source.collectIsHoveredAsState()
                    val chosen = i == selected
                    val ink by animateColorAsState(
                        when { chosen || hovered -> PageInk.text; else -> PageInk.grey },
                        tween(PAGE_HOVER_MS), label = "tab ink",
                    )
                    Box(
                        Modifier.weight(1f).fillMaxHeight().clip(Radius.small).hoverable(source)
                            .clickable(interactionSource = source, indication = com.opentune.ui.components.FocusRing(Radius.small), role = Role.Tab) { onSelect(i) }
                            .semantics { this.selected = chosen },
                        contentAlignment = Alignment.Center,
                    ) { Text(label, style = if (chosen) Type.calloutEmph else Type.callout, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
            }
        }
    }
}

/**
 * A list with nothing in it, as a Mac says so: its glyph large and quiet, a title and a line
 * under it in the secondary ink, centred and rising in, 72dp down.
 */
@Composable
internal fun PageEmpty(icon: ImageVector, title: String, line: String?, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxWidth().padding(top = 72.dp, bottom = 40.dp, start = PageGutter, end = PageGutter).riseIn(distance = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, tint = Ink.tertiary, modifier = Modifier.size(44.dp))
        Text(title, style = Type.title3, color = PageInk.text, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 16.dp))
        line?.let { Text(it, style = Type.body, color = PageInk.grey, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 4.dp).widthIn(max = 420.dp)) }
    }
}

/** A section's heading: bold 24sp, with an optional quiet subtitle under it and [actions] at its end. */
@Composable
internal fun PageHeading(title: String, strapline: String? = null, modifier: Modifier = Modifier, actions: (@Composable () -> Unit)? = null) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = PageType.heading, color = PageInk.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { heading() })
            strapline?.takeIf { it.isNotBlank() }?.let { Text(it, style = PageType.meta, color = PageInk.grey, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp)) }
        }
        actions?.let { Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) { it() } }
    }
}

/** A small text button, as the Library's "A–Z": grey at rest, the text colour when [on] or under the pointer. */
@Composable
internal fun PageTextToggle(label: String, on: Boolean, description: String, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val ink by animateColorAsState(if (on || hovered) PageInk.text else PageInk.grey, tween(PAGE_HOVER_MS), label = "toggle ink")
    val fill by animateColorAsState(if (on) PageInk.button else if (hovered) PageInk.hover else PageInk.hover.copy(alpha = 0f), tween(PAGE_HOVER_MS), label = "toggle fill")
    Box(
        Modifier.pressScale(source).height(32.dp).clip(Radius.small).background(fill).hoverable(source)
            .clickable(interactionSource = source, indication = com.opentune.ui.components.FocusRing(Radius.small), role = Role.Switch, onClick = onClick)
            .semantics { contentDescription = description; selected = on }
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) { Text(label, style = PageType.button, color = ink, maxLines = 1) }
}

/**
 * A push button for the pages and their dialogs, 32dp with 8dp corners: [primary] filled with
 * the accent, [destructive] in red, or else a faint fill; a little brighter under the pointer,
 * ringed while it has the keyboard.
 */
@Composable
internal fun PageButton(label: String, primary: Boolean = false, destructive: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val ink = MaterialTheme.colorScheme.onSurface
    val accent = railAccent()
    val base = when { destructive -> Studio.Destructive; primary -> accent; else -> PageInk.button }
    val fill by animateColorAsState(
        when {
            !hovered || !enabled -> base
            primary || destructive -> lerp(base, Color.White, 0.1f)
            else -> PageInk.buttonHover
        },
        tween(PAGE_HOVER_MS), label = "button fill",
    )
    Box(
        Modifier.pressScale(source).height(32.dp).widthIn(min = 76.dp).clip(Radius.medium).background(fill).hoverable(source)
            .clickable(enabled = enabled, interactionSource = source, indication = com.opentune.ui.components.FocusRing(Radius.medium), role = Role.Button, onClick = onClick)
            .graphicsLayer { alpha = if (enabled) 1f else 0.45f }
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) { Text(label, style = Type.calloutEmph, color = when { destructive -> Color.White; primary -> inkOn(accent); else -> ink }, maxLines = 1) }
}

/**
 * A small dialog in the pages' look rather than stock Material: a raised panel with 14dp corners,
 * a soft shadow and a hairline rim, its title in the scale's title 3, [content] under it and
 * [buttons] at its foot on the right. It fades and grows in from 0.97 (a plain fade with smooth
 * motion off); Escape or a click outside closes it.
 */
@Composable
internal fun PageDialog(title: String, onDismiss: () -> Unit, buttons: @Composable () -> Unit, content: @Composable () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val shape = Radius.xlarge
        val still = stillMotion()
        val shown = remember { androidx.compose.animation.core.Animatable(if (still) 1f else 0f) }
        LaunchedEffect(Unit) { shown.animateTo(1f, tween(Timing.CONTROL, easing = Timing.EaseOut)) }
        Column(
            Modifier.graphicsLayer {
                alpha = shown.value
                val grow = 0.97f + 0.03f * shown.value
                scaleX = grow; scaleY = grow
            }
                .padding(16.dp)
                .widthIn(min = 340.dp, max = 440.dp)
                .shadow(32.dp, shape, ambientColor = Color.Black.copy(alpha = 0.45f), spotColor = Color.Black.copy(alpha = 0.45f))
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .border(0.5.dp, Ink.rim, shape)
                .padding(22.dp),
        ) {
            Text(title, style = Type.title3, color = PageInk.text, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { heading() })
            Box(Modifier.padding(top = 12.dp)) { content() }
            Row(Modifier.fillMaxWidth().padding(top = 22.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) { buttons() }
        }
    }
}

/** Asks for a name in a [PageDialog]: the field takes the keyboard at once, Enter confirms. */
@Composable
internal fun PageNameDialog(title: String, initial: String, confirm: String, onDismiss: () -> Unit, onDone: (String) -> Unit) {
    var name by remember { mutableStateOf(initial) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    PageDialog(title, onDismiss, buttons = {
        PageButton("Cancel", onClick = onDismiss)
        PageButton(confirm, primary = true, enabled = name.isNotBlank()) { onDone(name) }
    }) {
        PageSearchField(name, { name = it }, "Name", Modifier.fillMaxWidth(), focus = focus, icon = false, onEnter = { if (name.isNotBlank()) onDone(name) })
    }
}

/** What each privacy means, in the phone's words (PlaylistPrivacy.kt). */
internal val PlaylistPrivacy.meaning: String
    get() = when (this) {
        PlaylistPrivacy.PRIVATE -> "Only you can see it"
        PlaylistPrivacy.UNLISTED -> "Anyone with the link can open it"
        PlaylistPrivacy.PUBLIC -> "Anyone can find and open it"
    }

private val PlaylistPrivacy.icon: ImageVector
    get() = when (this) {
        PlaylistPrivacy.PRIVATE -> Glyph.Lock
        PlaylistPrivacy.UNLISTED -> Glyph.Link
        PlaylistPrivacy.PUBLIC -> Glyph.Earth
    }

/**
 * Who can see a playlist on YouTube Music: the phone's three choices (Private, Unlisted, Public)
 * as pills in a row, the chosen one in the text colour, and what it means under them. Not
 * [enabled], the row is greyed and out of reach.
 */
@Composable
internal fun PagePrivacyChoice(selected: PlaylistPrivacy, onPick: (PlaylistPrivacy) -> Unit, enabled: Boolean = true) {
    Column(Modifier.graphicsLayer { alpha = if (enabled) 1f else 0.45f }) {
        Text("Who can see it", style = PageType.small, color = PageInk.grey, modifier = Modifier.padding(bottom = 8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PlaylistPrivacy.entries.forEach { p ->
                val chosen = p == selected
                val source = remember { MutableInteractionSource() }
                val hovered by source.collectIsHoveredAsState()
                val ink = MaterialTheme.colorScheme.onSurface
                val page = MaterialTheme.colorScheme.background
                val fill by animateColorAsState(
                    when { chosen -> ink; hovered && enabled -> PageInk.buttonHover; else -> PageInk.button },
                    tween(PAGE_HOVER_MS), label = "privacy fill",
                )
                Row(
                    Modifier.pressScale(source).height(32.dp).clip(Radius.medium).background(fill).hoverable(source)
                        .clickable(enabled = enabled, interactionSource = source, indication = com.opentune.ui.components.FocusRing(Radius.medium), role = Role.RadioButton) { onPick(p) }
                        .semantics { this.selected = chosen }
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(p.icon, null, tint = if (chosen) page else ink, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(p.label, style = PageType.button, color = if (chosen) page else ink, maxLines = 1)
                }
            }
        }
        Text(selected.meaning, style = PageType.small, color = PageInk.grey, modifier = Modifier.padding(top = 8.dp))
    }
}

/**
 * A playlist's name and who can see it, in a [PageDialog]: for a new playlist and for saving one
 * to YouTube Music. Not [privacyOn] (a playlist kept on this computer), the choice is greyed and
 * [note] says why. [busy] while it's being made: the buttons wait.
 */
@Composable
internal fun PagePlaylistDialog(
    title: String,
    initial: String,
    confirm: String,
    privacyOn: Boolean,
    note: String? = null,
    busy: Boolean = false,
    start: PlaylistPrivacy = PlaylistPrivacy.PRIVATE,
    onDismiss: () -> Unit,
    onDone: (String, PlaylistPrivacy) -> Unit,
) {
    var name by remember { mutableStateOf(initial) }
    var privacy by remember { mutableStateOf(start) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val ready = name.isNotBlank() && !busy
    PageDialog(title, onDismiss, buttons = {
        PageButton("Cancel", enabled = !busy, onClick = onDismiss)
        PageButton(if (busy) "Saving…" else confirm, primary = true, enabled = ready) { onDone(name, privacy) }
    }) {
        Column {
            PageSearchField(name, { name = it }, "Name", Modifier.fillMaxWidth(), focus = focus, icon = false, onEnter = { if (ready) onDone(name, privacy) })
            Spacer(Modifier.height(20.dp))
            PagePrivacyChoice(privacy, { privacy = it }, enabled = privacyOn && !busy)
            note?.let { Text(it, style = PageType.small, color = PageInk.grey, modifier = Modifier.padding(top = 12.dp)) }
        }
    }
}

/** Changes who can see a playlist on the account, in a [PageDialog]. */
@Composable
internal fun PagePrivacyDialog(current: PlaylistPrivacy?, onDismiss: () -> Unit, onPick: (PlaylistPrivacy) -> Unit) {
    var privacy by remember { mutableStateOf(current ?: PlaylistPrivacy.PRIVATE) }
    PageDialog("Who can see it", onDismiss, buttons = {
        PageButton("Cancel", onClick = onDismiss)
        PageButton("Save", primary = true, enabled = privacy != current) { onPick(privacy) }
    }) { PagePrivacyChoice(privacy, { privacy = it }) }
}

/** Asks before something goes for good, in a [PageDialog] with a red button. */
@Composable
internal fun PageConfirmDialog(title: String, message: String, confirm: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    PageDialog(title, onDismiss, buttons = {
        PageButton("Cancel", onClick = onDismiss)
        PageButton(confirm, destructive = true, onClick = onConfirm)
    }) { Text(message, style = PageType.cardLine, color = PageInk.grey) }
}
