package com.opentune.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import com.opentune.ui.theme.Icon
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import com.opentune.ui.theme.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.clickable
import androidx.compose.ui.unit.sp
import com.opentune.data.NerdStats
import com.opentune.playback.AudioFormatInfo
import java.util.Locale
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.vectorResource
import com.opentune.R
import com.opentune.ui.theme.AppIcons

@Composable
internal fun SourceQualityBadge(mediaId: String, format: AudioFormatInfo?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    // Another of the person's devices playing (Connect): how it sounds there, not here.
    val remote by com.opentune.data.connect.Connect.controlling.collectAsState()
    remote?.let { device -> RemoteQualityBadge(device.state?.quality, modifier); return }
    // While two songs blend, "Mixing" stands where the quality is, then gives way to it again.
    // Only whether a blend is on: its progress changes a hundred times a second, and read
    // here it composed the badge again on every one of them.
    val mixState = com.opentune.playback.MixState.now.collectAsState()
    val mixingNow by remember { androidx.compose.runtime.derivedStateOf { mixState.value != null } }
    var transition by remember { androidx.compose.runtime.mutableStateOf(false) }
    androidx.compose.animation.Crossfade(mixingNow, animationSpec = tween(450), label = "mixBadge") { mixing ->
        if (mixing) MixBadge(modifier, onClick = { transition = true }) else QualityBadge(mediaId, format, onClick, modifier)
    }
    if (transition) AutomixSheet(onDismiss = { transition = false })
}

/**
 * "Mixing" with a beam of light running across it, faster and brighter the
 * nearer the next song is to taking over, so the label itself shows the songs
 * moving into each other.
 */
@Composable
private fun MixBadge(modifier: Modifier, onClick: () -> Unit) {
    // The blend as it was last seen, kept through the fade out once it has ended. Its progress
    // is read only by the beam (each frame, and while drawing); composing reads only the label,
    // which changes once a blend rather than a hundred times a second.
    val mixState = com.opentune.playback.MixState.now.collectAsState()
    val lastMix = remember { arrayOf(mixState.value ?: com.opentune.playback.MixState.Mix("Mixing", 0f)) }
    val shown = remember { androidx.compose.runtime.derivedStateOf { mixState.value?.also { lastMix[0] = it } ?: lastMix[0] } }
    val label by remember { androidx.compose.runtime.derivedStateOf { shown.value.label } }
    val colors = MaterialTheme.colorScheme
    // The system's "Remove animations" holds the beam still too.
    val still = com.opentune.data.settings.AppSettings.ui.collectAsState().value.reduceAnimation ||
            !android.animation.ValueAnimator.areAnimatorsEnabled()
    // The beam's place, moved on each frame by a speed that rises with the blend.
    val beam = remember { androidx.compose.runtime.mutableFloatStateOf(-0.2f) }
    androidx.compose.runtime.LaunchedEffect(still) {
        if (still) return@LaunchedEffect
        var last = 0L
        while (true) {
            androidx.compose.runtime.withFrameNanos { now ->
                if (last != 0L) {
                    val p = shown.value.progress
                    // Slow as the next song starts coming in, racing as it takes over.
                    val sweepsPerSecond = 0.5f + 3.6f * p * p
                    beam.floatValue = ((beam.floatValue + 0.2f + sweepsPerSecond * (now - last) / 1e9f * 1.4f) % 1.4f) - 0.2f
                }
                last = now
            }
        }
    }
    androidx.compose.foundation.layout.Row(
        modifier.widthIn(max = 280.dp).fillMaxWidth().heightIn(min = 40.dp)
            .clickable(onClick = onClick)
            .semantics { contentDescription = com.opentune.i18n.Tr.f("{0}: blending into the next song. Open the transition", label) },
        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        Icon(ImageVector.vectorResource(AppIcons.AutoAwesome), null, Modifier.size(16.dp), tint = colors.primary)
        Spacer(Modifier.width(6.dp))
        Text(label, style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant,
            fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, letterSpacing = 0.6.sp,
            modifier = Modifier.graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }.drawWithCache {
                onDrawWithContent {
                    drawContent()
                    if (still) return@onDrawWithContent
                    val x = beam.floatValue * size.width
                    // Narrower and keener as it speeds up.
                    val half = size.width * (0.26f - 0.1f * shown.value.progress)
                    // The light, in the accent at its edges and white at its heart, over the letters only.
                    drawRect(androidx.compose.ui.graphics.Brush.horizontalGradient(
                        0f to colors.primary.copy(alpha = 0f),
                        0.3f to colors.primary.copy(alpha = 0.9f),
                        0.5f to colors.onSurface,
                        0.7f to colors.primary.copy(alpha = 0.9f),
                        1f to colors.primary.copy(alpha = 0f),
                        startX = x - half, endX = x + half),
                        blendMode = androidx.compose.ui.graphics.BlendMode.SrcAtop)
                }
            })
    }
}

@Composable
private fun RemoteQualityBadge(label: String?, modifier: Modifier) {
    if (label.isNullOrBlank()) return
    val lossless = label.contains("Lossless", ignoreCase = true)
    val dolby = label.contains("Dolby", ignoreCase = true)
    val colors = MaterialTheme.colorScheme
    val still = com.opentune.data.settings.AppSettings.ui.collectAsState().value.reduceAnimation
    val phase = if (still || !(lossless || dolby)) null else rememberRestingSweep()
    Box(
        modifier.widthIn(max = 280.dp).heightIn(min = 40.dp),
        contentAlignment = Alignment.Center,
    ) {
        QualityPlate {
            Row(
                Modifier.lightSweep(phase, colors.onSurface),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                when {
                    dolby -> Icon(ImageVector.vectorResource(AppIcons.Dolby), null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
                    lossless -> LosslessMark(colors.onSurfaceVariant)
                    else -> Icon(ImageVector.vectorResource(AppIcons.GraphicEq), null, Modifier.size(13.dp), tint = colors.onSurfaceVariant)
                }
                Spacer(Modifier.width(5.dp))
                Text(label, style = MaterialTheme.typography.labelMedium, fontSize = 12.sp,
                    fontWeight = FontWeight.Medium, letterSpacing = 0.2.sp,
                    color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false))
            }
        }
    }
}

/**
 * The small plate the quality wording sits in under the seek bar: a soft
 * wash of the surface colour at a 6 dp radius, hugging its words. The
 * 40 dp touch band around it stays invisible, so the plate can stay small
 * without the tap target shrinking with it.
 */
@Composable
private fun QualityPlate(pressed: Boolean = false, content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.background(
            MaterialTheme.colorScheme.onSurface.copy(alpha = if (pressed) 0.18f else 0.10f),
            RoundedCornerShape(6.dp),
        ).padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) { content() }
}

/**
 * The lossless mark: three waves wound into one, the same mark Mornye's
 * player plate carries, tinted to the plate's colour.
 */
@Composable
private fun LosslessMark(color: Color) {
    Icon(
        painterResource(R.drawable.lossless_mark), null,
        Modifier.size(width = 18.dp, height = 11.dp), tint = color,
    )
}

/** How long the light stays away between two passes. */
internal const val SWEEP_REST_MS = 5_000L

/**
 * Where the light is: one pass across, then a rest. An endless animation asks
 * for every frame even while it waits, so each pass is one that ends, and
 * nothing is drawn for the badge until the next.
 */
@Composable
internal fun rememberRestingSweep(): State<Float> {
    val at = remember { androidx.compose.animation.core.Animatable(-0.15f) }
    LaunchedEffect(at) {
        while (true) {
            at.snapTo(-0.15f)
            at.animateTo(1.15f, tween(2800, easing = LinearEasing))
            kotlinx.coroutines.delay(SWEEP_REST_MS)
        }
    }
    return at.asState()
}

/**
 * The light sweep: a narrow upright line of light crossing whatever it is
 * applied to, clipped to the drawn shapes themselves (SrcAtop over an
 * offscreen layer), so it lights the mark and the words it passes and
 * nothing of the plate behind them. Applied to the row holding both, one
 * pass crosses icon and text as a single piece.
 */
private fun Modifier.lightSweep(phase: State<Float>?, color: Color): Modifier =
    if (phase == null) this else graphicsLayer {
        compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen
    }.drawWithCache {
        val half = 9.dp.toPx()
        // Before the light comes in and after it has gone there is nothing new to draw.
        val at = androidx.compose.runtime.derivedStateOf {
            (phase.value * size.width).takeIf { it > -half && it < size.width + half }
        }
        onDrawWithContent {
            drawContent()
            val x = at.value ?: return@onDrawWithContent
            drawRect(
                androidx.compose.ui.graphics.Brush.horizontalGradient(
                    0f to color.copy(alpha = 0f),
                    0.5f to color.copy(alpha = 0.85f),
                    1f to color.copy(alpha = 0f),
                    startX = x - half,
                    endX = x + half,
                ),
                blendMode = androidx.compose.ui.graphics.BlendMode.SrcAtop,
            )
        }
    }

@Composable
private fun QualityBadge(mediaId: String, format: AudioFormatInfo?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val reported by NerdStats.playbackSource.collectAsState()
    val upgrading by NerdStats.upgrading.collectAsState()
    val source = reported?.takeIf { it.mediaId == mediaId }
    val label = qualityStatusLabel(source, if (source != null) format else null, upgrading == mediaId)
    val colors = MaterialTheme.colorScheme
    val ui by com.opentune.data.settings.AppSettings.ui.collectAsState()
    // A thin light line runs across mark and label, but only for lossless, Hi-Res
    // lossless and Dolby: lossy streams keep a plain grey label.
    val dolby = source != null && com.opentune.playback.dolbyName(format) != null
    val tier = isHighestQuality(source, format)
    val lit = tier || dolby
    // Lite mode is for phones where a light that never stops is felt by everything else.
    val phase = if (ui.reduceAnimation || ui.liteMode || !lit) null else rememberRestingSweep()
    // The press lights the plate itself; a ripple across the whole touch
    // band would paint far outside the small plate the eye is on.
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(
        modifier.widthIn(max = 280.dp).fillMaxWidth().heightIn(min = 40.dp)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = com.opentune.i18n.Tr.f("{0}. Open signal path", label) },
        contentAlignment = Alignment.Center,
    ) {
        QualityPlate(pressed) {
            if (upgrading == mediaId) {
                // While the better stream is fetched, "Upgrading" stands here on
                // its own instead of trailing the quality label.
                UpgradingLabel()
            } else {
                // Lossless wears the wound-wave mark, a lossy stream the plain
                // equaliser bars, and Dolby audio Dolby's double D. The light
                // sweep crosses mark and words together as one piece.
                Row(
                    Modifier.lightSweep(phase, colors.onSurface),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    when {
                        dolby -> Icon(ImageVector.vectorResource(AppIcons.Dolby), null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
                        tier -> LosslessMark(colors.onSurfaceVariant)
                        else -> Icon(ImageVector.vectorResource(AppIcons.GraphicEq), null, Modifier.size(13.dp), tint = colors.onSurfaceVariant)
                    }
                    Spacer(Modifier.width(5.dp))
                    Text(label, style = MaterialTheme.typography.labelMedium, fontSize = 12.sp,
                        fontWeight = FontWeight.Medium, letterSpacing = 0.2.sp,
                        color = colors.onSurfaceVariant,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        modifier = Modifier.weight(1f, fill = false),
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/**
 * "Upgrading" on its own while the better stream is fetched, lit by the same
 * light sweep the lossless label wears, at a brisker pace (1100 ms against
 * its 2800), so the wait itself is what the badge shows.
 */
@Composable
private fun UpgradingLabel() {
    val colors = MaterialTheme.colorScheme
    val still = com.opentune.data.settings.AppSettings.ui.collectAsState().value.reduceAnimation
    val phase = if (still) null else rememberInfiniteTransition(label = "upgrading light")
        .animateFloat(-0.15f, 1.15f, infiniteRepeatable(tween(1100, easing = LinearEasing)), label = "upgrading sweep")
    Text("Upgrading", style = MaterialTheme.typography.labelMedium, fontSize = 12.sp,
        fontWeight = FontWeight.Medium, letterSpacing = 0.2.sp,
        color = colors.onSurfaceVariant,
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        modifier = Modifier.graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }.drawWithCache {
            onDrawWithContent {
                drawContent()
                phase?.value?.let { progress ->
                    val x = progress * size.width
                    val half = 9.dp.toPx()
                    drawRect(androidx.compose.ui.graphics.Brush.horizontalGradient(
                        0f to colors.onSurface.copy(alpha = 0f),
                        0.5f to colors.onSurface.copy(alpha = 0.85f),
                        1f to colors.onSurface.copy(alpha = 0f),
                        startX = x - half,
                        endX = x + half),
                        blendMode = androidx.compose.ui.graphics.BlendMode.SrcAtop)
                }
            }
        },
        maxLines = 1, overflow = TextOverflow.Ellipsis)
}

internal fun qualityStatusLabel(source: NerdStats.Source?, format: AudioFormatInfo?, upgrading: Boolean): String {
    if (source == null || source.provider.startsWith("Checking highest")) return if (upgrading) "Upgrading quality" else "Preparing audio"
    // Dolby: its name, and the channels it carries ("Dolby Atmos · 7.1").
    com.opentune.playback.dolbyName(format)?.let { dolby ->
        val layout = when (format?.channels) { 6 -> "5.1"; 8 -> "7.1"; 10 -> "7.1.2"; 12 -> "7.1.4"; 16 -> "9.1.6"; else -> null }
        return listOfNotNull(dolby, layout).joinToString(" · ")
    }
    // Lossless is named by its tier alone; the bit depth and rate behind it
    // are one tap away in the signal path, so the plate stays a word.
    if (isHighestQuality(source, format)) {
        val hiRes = (format?.bitDepth ?: 0) > 16 || (format?.sampleRateHz ?: 0) > 48000
        val tier = if (hiRes) "Hi-Res Lossless" else "Lossless"
        return if (upgrading) com.opentune.i18n.Tr.f("{0} · upgrading", tier) else tier
    }
    // Anything else keeps its figures, read from the decoder as it plays:
    // the codec, its sample rate and its bitrate, each shown only when it
    // is actually known, so nothing on the plate is ever invented. The
    // bitrate alone may fall back to the stream's own figure when the
    // decoder doesn't say (a WebM stream); the rate never does, as a
    // source's advertised rate can belong to a stream that didn't land.
    val kbps = format?.bitrateKbps ?: source.kbps ?: 0
    val label = listOfNotNull(
        displayCodec(format?.codec),
        format?.sampleRateHz?.takeIf { it > 0 }?.let { khzLabel(it) },
        kbps.takeIf { it > 0 }?.let { com.opentune.i18n.Tr.f("{0} kbps", it) },
    ).joinToString(" · ")
    if (label.isEmpty()) return if (upgrading) "Upgrading quality" else "Preparing audio"
    return if (upgrading) com.opentune.i18n.Tr.f("{0} · upgrading", label) else label
}

/**
 * A decoder codec name as the plate shows it: the MP4 audio family reads
 * M4A (its MP4A.40.2 object type means nothing to a listener), an MPEG
 * stream is MP3, and anything else keeps its own name, uppercased.
 */
private fun displayCodec(codec: String?): String? {
    val raw = codec?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
    return when {
        raw.startsWith("MP4A") || raw == "M4A" -> "M4A"
        raw == "MPEG" || raw.startsWith("MP3") -> "MP3"
        raw.contains("OPUS") -> "OPUS"
        raw.contains("VORBIS") -> "VORBIS"
        raw == "RAW" || raw.contains("PCM") -> "PCM"
        else -> raw.substringBefore('.')
    }
}

/** A sample rate in Hz as "44.1 kHz" or "96 kHz", trimming a trailing ".0". */
private fun khzLabel(hz: Int): String =
    com.opentune.i18n.Tr.f("{0} kHz", String.format(Locale.ROOT, "%.1f", hz / 1000.0).removeSuffix(".0"))

/** Whether [source] is the best there is: lossless, rather than a lossy stream at any bitrate. */
internal fun isHighestQuality(source: NerdStats.Source?, format: AudioFormatInfo?): Boolean {
    if (source == null || source.provider.startsWith("Checking highest")) return false
    // Some streams (an add-on's DASH or HLS FLAC) name their codec in a way that
    // doesn't say FLAC; no lossy stream runs anywhere near this bitrate, though.
    if ((format?.bitrateKbps ?: 0) >= LOSSLESS_MIN_KBPS) return true
    val codec = format?.codec ?: return false
    return LOSSLESS_CODECS.any { codec.contains(it, ignoreCase = true) }
}

/** Above any lossy codec's top rate (AAC and Opus stop near 512 kbps for stereo). */
private const val LOSSLESS_MIN_KBPS = 700

private val LOSSLESS_CODECS = listOf("FLAC", "ALAC", "WAV", "AIFF", "DSD", "WavPack", "APE")

/**
 * A glowing beam that runs round a pill's border at an even pace: a soft
 * halo in [color], blurred like real light, a bright core that fades into a
 * long tail, and a faint lit rim all the way round. With [still], just the
 * lit rim.
 */
internal fun Modifier.lightBeam(on: Boolean, still: Boolean = false, color: Color = Color.White): Modifier = if (!on) this else composed {
    val phase = if (still) null else rememberInfiniteTransition(label = "beam")
        .animateFloat(0f, 1f, infiniteRepeatable(tween(3_200, easing = LinearEasing)), label = "beamPhase")
    drawWithCache {
        val inset = 0.75.dp.toPx()
        val outline = Path().apply {
            addRoundRect(RoundRect(inset, inset, size.width - inset, size.height - inset, CornerRadius(size.height / 2 - inset)))
        }
        val measure = PathMeasure().apply { setPath(outline, false) }
        val total = measure.length
        val beam = Path()
        val tail = total * 0.32f
        val argb = color.toArgb()
        val clear = color.copy(alpha = 0f).toArgb()
        val white = android.graphics.Color.WHITE
        fun stroke(width: Float, blur: Float = 0f) = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = width
            strokeCap = android.graphics.Paint.Cap.ROUND
            strokeJoin = android.graphics.Paint.Join.ROUND
            if (blur > 0f) maskFilter = android.graphics.BlurMaskFilter(blur, android.graphics.BlurMaskFilter.Blur.NORMAL)
        }
        val rim = stroke(1.dp.toPx()).apply { this.color = color.copy(alpha = 0.28f).toArgb() }
        val halo = stroke(7.dp.toPx(), blur = 6.dp.toPx())
        val haze = stroke(3.dp.toPx(), blur = 2.dp.toPx())
        val core = stroke(1.6.dp.toPx())
        val spark = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            this.color = white
            maskFilter = android.graphics.BlurMaskFilter(3.dp.toPx(), android.graphics.BlurMaskFilter.Blur.NORMAL)
        }
        val native = outline.asAndroidPath()
        onDrawWithContent {
            drawContent()
            drawIntoCanvas { canvas ->
                val c = canvas.nativeCanvas
                c.drawPath(native, rim)
                val p = phase?.value ?: return@drawIntoCanvas
                // The beam: from its tail to its head, one piece of the outline
                // (two when it runs across the outline's start).
                val head = p * total
                val from = head - tail
                beam.reset()
                if (from >= 0f) measure.getSegment(from, head, beam, true)
                else { measure.getSegment(from + total, total, beam, true); measure.getSegment(0f, head, beam, true) }
                val t = measure.getPosition(((from % total) + total) % total)
                val h = measure.getPosition(head.coerceAtMost(total - 0.01f))
                // Light grows from nothing at the tail to full at the head.
                fun shade(start: Int, end: Int) = android.graphics.LinearGradient(t.x, t.y, h.x, h.y, start, end, android.graphics.Shader.TileMode.CLAMP)
                halo.shader = shade(clear, argb)
                haze.shader = shade(clear, argb)
                core.shader = android.graphics.LinearGradient(t.x, t.y, h.x, h.y, intArrayOf(clear, argb, white), floatArrayOf(0f, 0.7f, 1f), android.graphics.Shader.TileMode.CLAMP)
                val path = beam.asAndroidPath()
                c.drawPath(path, halo)
                c.drawPath(path, haze)
                c.drawPath(path, core)
                c.drawCircle(h.x, h.y, 2.4.dp.toPx(), spark)
            }
        }
    }
}

internal fun sourceQualityLabel(source: NerdStats.Source?, format: AudioFormatInfo?): String {
    if (source == null) return "Resolving audio…"
    val provider = source.provider.removePrefix("YouTube · ")
    if (source.provider.startsWith("Checking highest")) return "Checking highest quality…"
    val codec = format?.codec
    val bits = format?.bitDepth ?: source.bits
    val rate = format?.sampleRateHz ?: source.sampleRate
    val quality = if (codec?.contains("FLAC", ignoreCase = true) == true) {
        listOfNotNull("FLAC", bits?.let { "$it-bit" }, rate?.let { khzLabel(it) }).joinToString(" · ")
    } else listOfNotNull(codec, (format?.bitrateKbps ?: source.kbps)?.let { com.opentune.i18n.Tr.f("{0} kbps", it) }).joinToString(" · ")
    return "$provider · ${quality.ifEmpty { "quality pending" }}"
}

/** Jumps to the next chorus; shown beside the source pill while one is still to come. */
@Composable
internal fun SkipToChorus(onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    TextButton(
        onClick = onClick,
        modifier = Modifier.heightIn(min = 40.dp),
        shape = CircleShape,
        colors = ButtonDefaults.textButtonColors(
            containerColor = colors.surfaceContainerHigh.copy(alpha = 0.9f),
            contentColor = colors.onSurface,
        ),
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.6f)),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
    ) {
        Icon(ImageVector.vectorResource(AppIcons.FastForward), null, Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text("Skip to chorus", style = MaterialTheme.typography.labelMedium, maxLines = 1)
    }
}
