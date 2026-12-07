package com.opentune.ui.theme

import android.os.Build
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import com.opentune.R
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.materialkolor.PaletteStyle
import com.materialkolor.dynamiccolor.ColorSpec
import com.materialkolor.rememberDynamicColorScheme
import com.opentune.data.settings.PaletteStyleOption
import com.opentune.data.settings.ThemeMode
import com.opentune.data.settings.ThemeSettings

@Composable
fun ThemeSettings.isDark(): Boolean = when (mode) {
    ThemeMode.SYSTEM -> isSystemInDarkTheme()
    ThemeMode.LIGHT -> false
    ThemeMode.DARK -> true
}

fun PaletteStyleOption.toPaletteStyle(): PaletteStyle = PaletteStyle.valueOf(name)

/**
 * The app theme. The scheme comes from, in order: the playing track's artwork
 * (when that option is on and a color has been read from it), Material You
 * wallpaper colors (Android 12+), or the chosen accent. Color changes animate,
 * so a new track's colors ease in rather than snap.
 */
/** The colour read from the playing song's cover, or null with nothing playing; set whatever the theme follows. */
val LocalArtworkSeed = compositionLocalOf<Color?> { null }

/**
 * The playing song's own accent pair (primary, tertiary) from a scheme seeded
 * by its cover, for small touches that follow the music even when the app's
 * theme doesn't; the theme's own when nothing is playing. Eases between songs.
 */
@Composable
fun songAccents(): Pair<Color, Color> {
    val seed = LocalArtworkSeed.current
    val theme = MaterialTheme.colorScheme
    if (seed == null) return theme.primary to theme.tertiary
    val scheme = rememberDynamicColorScheme(
        seedColor = seed,
        isDark = theme.background.red + theme.background.green + theme.background.blue < 1.5f,
        isAmoled = false,
        style = PaletteStyle.Vibrant,
    )
    val primary by animateColorAsState(scheme.primary, tween(600), label = "songPrimary")
    val tertiary by animateColorAsState(scheme.tertiary, tween(600), label = "songTertiary")
    return primary to tertiary
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun OpenTuneTheme(
    settings: ThemeSettings,
    artworkSeed: Color? = null,
    content: @Composable () -> Unit,
) {
    val dark = settings.isDark()
    val seed = artworkSeed?.takeIf { settings.colorFromArtwork }
    val useWallpaper = seed == null && settings.dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    // The Material look (Material 3 Expressive): the wallpaper's colour as a seed for a scheme
    // built to the 2025 spec in a more colourful style, so containers carry colour, rather than
    // the system's own calmer wallpaper scheme. Rounder shapes and springy motion with it.
    val expressive = expressiveLook()
    val context = LocalContext.current
    val wallpaperSeed = if (expressive && useWallpaper) wallpaperSeed(context) else null

    val generated = rememberDynamicColorScheme(
        seedColor = seed ?: wallpaperSeed ?: Color(settings.seedColor),
        isDark = dark,
        isAmoled = settings.pureBlack,
        style = if (expressive) expressivePalette(settings.paletteStyle) else settings.paletteStyle.toPaletteStyle(),
        specVersion = if (expressive) ColorSpec.SpecVersion.SPEC_2025 else ColorSpec.SpecVersion.Default,
    )
    val wallpaper = if (useWallpaper && !expressive) wallpaperScheme(context, dark) else null
    val base = if (wallpaper != null) {
        wallpaper
    } else {
        generated
    }
    val scheme = if (dark && settings.pureBlack) base.toPureBlack() else base
    val shapes = shapesFor(expressive)

    MaterialTheme(
        colorScheme = scheme.animated(),
        motionScheme = motionFor(expressive),
        typography = rememberAppTypography(settings),
        shapes = shapes,
    ) {
        CompositionLocalProvider(
            LocalArtworkSeed provides artworkSeed,
            LocalAppShapes provides shapes,
            com.opentune.ui.components.LocalFocusRingColor provides MaterialTheme.colorScheme.primary,
            content = content,
        )
    }
}

/**
 * A dark scheme seeded from artwork, for the full player: it always reads as
 * a dark, immersive surface whatever the app theme is.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun PlayerTheme(seed: Color?, settings: ThemeSettings, neutral: Boolean = false, active: Boolean = true, content: @Composable () -> Unit) {
    val expressive = expressiveLook()
    val scheme = rememberDynamicColorScheme(
        seedColor = seed ?: Color(settings.seedColor),
        isDark = true,
        isAmoled = settings.pureBlack,
        style = PaletteStyle.Vibrant,
        specVersion = if (expressive) ColorSpec.SpecVersion.SPEC_2025 else ColorSpec.SpecVersion.Default,
    )
    val amoled = settings.playerBackground == com.opentune.data.settings.PlayerBackground.AMOLED
    // Keep artwork-derived background tones even when the layout uses white controls.
    val playerScheme = if (neutral) scheme.copy(
        primary = Color.White, onPrimary = Color.Black, secondary = Color.White, tertiary = Color.White,
        background = Color(0xFF202023), surface = Color(0xFF202023), onSurface = Color.White,
        onBackground = Color.White, onSurfaceVariant = Color(0xFFCACACE),
        surfaceContainer = Color(0xFF2B2B2E), surfaceContainerHigh = Color(0xFF36363A),
    ) else scheme
    MaterialTheme(
        colorScheme = if (!active) MaterialTheme.colorScheme else if (amoled) rememberSteadyScheme(playerScheme.toPureBlack()) else playerScheme.animated(),
        motionScheme = motionFor(expressive),
        typography = rememberAppTypography(settings),
        shapes = shapesFor(expressive),
    ) {
        CompositionLocalProvider(LocalAppShapes provides shapesFor(expressive), content = content)
    }
}

/**
 * Black backgrounds with neutral gray cards, so color comes only from the
 * accent and the artwork, never from tinted surfaces.
 */
private fun ColorScheme.toPureBlack(): ColorScheme = copy(
    background = Color.Black,
    surface = Color.Black,
    surfaceVariant = Color(0xFF242426),
    surfaceContainerLowest = Color.Black,
    surfaceContainerLow = Color(0xFF0E0E0F),
    surfaceContainer = Color(0xFF1B1B1D),
    surfaceContainerHigh = Color(0xFF232325),
    surfaceContainerHighest = Color(0xFF2D2D30),
    onSurface = Color(0xFFF2F2F3),
    onBackground = Color(0xFFF2F2F3),
    onSurfaceVariant = Color(0xFF9A9AA0),
    outline = Color(0xFF4A4A4F),
    outlineVariant = Color(0xFF2E2E32),
)

/**
 * The scheme with every colour easing to its new value, so a change of seed fades rather than snaps.
 *
 * Material's scheme is one fixed object handed down to everything under the theme, and any new
 * one makes all of it compose again, skipping nothing (the whole app under [OpenTuneTheme], the
 * whole player under [PlayerTheme]). So the same object is handed down for as long as the
 * colours stay the same ([rememberSteadyScheme]); a fresh copy on every pass had the whole player
 * built again at each play, pause or buffering change, and the whole app at each new song.
 * While the colours fade it is still a new scheme every frame, for [SCHEME_FADE_MS]; where
 * frames are short of time ([schemeFades]) the colours change at once instead.
 */
@Composable
internal fun ColorScheme.animated(fade: Boolean = schemeFades()): ColorScheme {
    if (!fade) return rememberSteadyScheme(this)
    val spec = tween<Color>(durationMillis = SCHEME_FADE_MS)
    @Composable
    fun Color.a() = animateColorAsState(this, spec, label = "scheme").value
    return rememberSteadyScheme(copy(
        primary = primary.a(),
        onPrimary = onPrimary.a(),
        primaryContainer = primaryContainer.a(),
        onPrimaryContainer = onPrimaryContainer.a(),
        secondary = secondary.a(),
        onSecondary = onSecondary.a(),
        secondaryContainer = secondaryContainer.a(),
        onSecondaryContainer = onSecondaryContainer.a(),
        tertiary = tertiary.a(),
        tertiaryContainer = tertiaryContainer.a(),
        onTertiaryContainer = onTertiaryContainer.a(),
        background = background.a(),
        onBackground = onBackground.a(),
        surface = surface.a(),
        onSurface = onSurface.a(),
        surfaceVariant = surfaceVariant.a(),
        onSurfaceVariant = onSurfaceVariant.a(),
        surfaceContainerLowest = surfaceContainerLowest.a(),
        surfaceContainerLow = surfaceContainerLow.a(),
        surfaceContainer = surfaceContainer.a(),
        surfaceContainerHigh = surfaceContainerHigh.a(),
        surfaceContainerHighest = surfaceContainerHighest.a(),
        outline = outline.a(),
        outlineVariant = outlineVariant.a(),
    ))
}

/** How long a scheme takes to fade to a new song's colours. */
internal const val SCHEME_FADE_MS = 600

/**
 * Whether a theme's colours fade between songs, or change at once: at once with motion
 * reduced, in Lite mode, on Battery saver, and on a phone whose frames ran late under glass,
 * as each frame of the fade builds everything under the theme again.
 */
@Composable
internal fun schemeFades(): Boolean {
    val ui = com.opentune.data.settings.AppSettings.ui.collectAsState().value
    return !ui.reduceAnimation && !ui.liteMode &&
        ui.performanceProfile != com.opentune.data.settings.PerformanceProfile.BATTERY_SAVER &&
        !com.opentune.ui.components.GlassPerformance.lite
}

/**
 * [scheme], or the one returned last time when every colour in it is the same: Material
 * hands its scheme down as one fixed object compared by identity, so an equal copy would
 * still rebuild everything under the theme. Plain memory, not state.
 */
@Composable
internal fun rememberSteadyScheme(scheme: ColorScheme): ColorScheme {
    val last = remember { arrayOfNulls<ColorScheme>(1) }
    val kept = last[0]
    if (kept != null && kept.sameColorsAs(scheme)) return kept
    last[0] = scheme
    return scheme
}

/** Whether every colour of the two schemes is the same. */
internal fun ColorScheme.sameColorsAs(other: ColorScheme): Boolean = this === other || (
    primary == other.primary && onPrimary == other.onPrimary && primaryContainer == other.primaryContainer &&
        onPrimaryContainer == other.onPrimaryContainer && inversePrimary == other.inversePrimary &&
        secondary == other.secondary && onSecondary == other.onSecondary && secondaryContainer == other.secondaryContainer &&
        onSecondaryContainer == other.onSecondaryContainer && tertiary == other.tertiary && onTertiary == other.onTertiary &&
        tertiaryContainer == other.tertiaryContainer && onTertiaryContainer == other.onTertiaryContainer &&
        background == other.background && onBackground == other.onBackground && surface == other.surface &&
        onSurface == other.onSurface && surfaceVariant == other.surfaceVariant && onSurfaceVariant == other.onSurfaceVariant &&
        surfaceTint == other.surfaceTint && inverseSurface == other.inverseSurface && inverseOnSurface == other.inverseOnSurface &&
        error == other.error && onError == other.onError && errorContainer == other.errorContainer &&
        onErrorContainer == other.onErrorContainer && outline == other.outline && outlineVariant == other.outlineVariant &&
        scrim == other.scrim && surfaceBright == other.surfaceBright && surfaceDim == other.surfaceDim &&
        surfaceContainer == other.surfaceContainer && surfaceContainerHigh == other.surfaceContainerHigh &&
        surfaceContainerHighest == other.surfaceContainerHighest && surfaceContainerLow == other.surfaceContainerLow &&
        surfaceContainerLowest == other.surfaceContainerLowest &&
        primaryFixed == other.primaryFixed && primaryFixedDim == other.primaryFixedDim && onPrimaryFixed == other.onPrimaryFixed &&
        onPrimaryFixedVariant == other.onPrimaryFixedVariant && secondaryFixed == other.secondaryFixed &&
        secondaryFixedDim == other.secondaryFixedDim && onSecondaryFixed == other.onSecondaryFixed &&
        onSecondaryFixedVariant == other.onSecondaryFixedVariant && tertiaryFixed == other.tertiaryFixed &&
        tertiaryFixedDim == other.tertiaryFixedDim && onTertiaryFixed == other.onTertiaryFixed &&
        onTertiaryFixedVariant == other.onTertiaryFixedVariant
    )

private val baseType = Typography()

/**
 * Outfit, OpenTune's typeface: a geometric sans with round, open letters
 * (SIL Open Font License; see third_party/outfit). One variable font file,
 * instanced at the weights the app uses.
 */
@OptIn(ExperimentalTextApi::class)
val Outfit = FontFamily(
    listOf(300, 400, 500, 600, 700, 800).map { w ->
        Font(R.font.outfit_variable, FontWeight(w), variationSettings = FontVariation.Settings(FontVariation.weight(w)))
    },
)

private fun TextStyle.outfit(weight: FontWeight? = null, spacing: Float? = null) =
    copy(fontFamily = Outfit, fontWeight = weight ?: fontWeight, letterSpacing = spacing?.sp ?: letterSpacing)

val AppTypography = Typography(
    displayLarge = baseType.displayLarge.outfit(FontWeight.Bold, -1.2f),
    displayMedium = baseType.displayMedium.outfit(FontWeight.Bold, -1f),
    displaySmall = baseType.displaySmall.outfit(FontWeight.Bold, -0.6f),
    headlineLarge = baseType.headlineLarge.outfit(FontWeight.Bold, -0.4f),
    headlineMedium = baseType.headlineMedium.outfit(FontWeight.SemiBold, -0.3f),
    headlineSmall = baseType.headlineSmall.outfit(FontWeight.SemiBold, -0.2f),
    titleLarge = baseType.titleLarge.outfit(FontWeight.SemiBold, -0.1f),
    titleMedium = baseType.titleMedium.outfit(FontWeight.Medium),
    titleSmall = baseType.titleSmall.outfit(FontWeight.Medium),
    bodyLarge = baseType.bodyLarge.outfit(),
    bodyMedium = baseType.bodyMedium.outfit(),
    bodySmall = baseType.bodySmall.outfit(),
    labelLarge = baseType.labelLarge.outfit(FontWeight.Medium),
    labelMedium = baseType.labelMedium.outfit(FontWeight.Medium),
    labelSmall = baseType.labelSmall.outfit(FontWeight.Medium),
)

/** Large, heavy lyric lines, read at a glance from arm's length. */
val LyricsTextStyle = TextStyle(
    fontFamily = Outfit,
    fontSize = 34.sp,
    lineHeight = 41.sp,
    fontWeight = FontWeight.ExtraBold,
    letterSpacing = (-0.6).sp,
)

/** Figures of one width, for numbers that change while they're on screen (times, percentages), so they don't jiggle. */
val TextStyle.tabular: TextStyle get() = copy(fontFeatureSettings = "tnum")

@Composable
fun rememberSeedSwatches(colors: List<Int>): List<Color> = remember(colors) { colors.map { Color(it) } }

/** System sans avoids thin OEM/variable-font rendering; imported files fall back safely if removed. */
@Composable
internal fun rememberAppFont(settings: ThemeSettings): FontFamily {
    val context = LocalContext.current
    return remember(settings.font, settings.customFontId) {
        when (settings.font) {
            com.opentune.data.settings.AppFont.SYSTEM -> FontFamily.SansSerif
            com.opentune.data.settings.AppFont.OUTFIT -> Outfit
            com.opentune.data.settings.AppFont.SERIF -> FontFamily.Serif
            com.opentune.data.settings.AppFont.MONO -> FontFamily.Monospace
            com.opentune.data.settings.AppFont.CUSTOM -> runCatching {
                val file = requireNotNull(ImportedFonts.file(context, settings.customFontId))
                FontFamily(requireNotNull(android.graphics.Typeface.Builder(file).build()))
            }.getOrDefault(FontFamily.SansSerif)
        }
    }
}

@Composable
private fun rememberAppTypography(settings: ThemeSettings): Typography {
    val family = rememberAppFont(settings)
    return remember(family, settings.textWeight) {
        fun TextStyle.readable() = copy(fontFamily = family,
            fontWeight = FontWeight(maxOf(fontWeight?.weight ?: 400, settings.textWeight.minimum)))
        AppTypography.run { copy(
            displayLarge = displayLarge.readable(), displayMedium = displayMedium.readable(), displaySmall = displaySmall.readable(),
            headlineLarge = headlineLarge.readable(), headlineMedium = headlineMedium.readable(), headlineSmall = headlineSmall.readable(),
            titleLarge = titleLarge.readable(), titleMedium = titleMedium.readable(), titleSmall = titleSmall.readable(),
            bodyLarge = bodyLarge.readable(), bodyMedium = bodyMedium.readable(), bodySmall = bodySmall.readable(),
            labelLarge = labelLarge.readable(), labelMedium = labelMedium.readable(), labelSmall = labelSmall.readable(),
        ) }
    }
}

/**
 * The wallpaper's own accent, as a seed for the Material look's scheme, on Android 12 and later;
 * null before. Checked here beside the call for the same reason as [wallpaperScheme].
 */
@android.annotation.SuppressLint("NewApi")
private fun wallpaperSeed(context: android.content.Context): Color? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
    return runCatching { Color(context.getColor(android.R.color.system_accent1_500)) }.getOrNull()
}

/**
 * The wallpaper's colours, on Android 12 and later; null before. The check is here beside the
 * calls because lint under Kotlin 2.4 doesn't follow a check made in the caller.
 */
@android.annotation.SuppressLint("NewApi")
private fun wallpaperScheme(context: android.content.Context, dark: Boolean): androidx.compose.material3.ColorScheme? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
    return if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
}
