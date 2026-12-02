package com.opentune.desktop

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.graphics.toArgb
import coil3.SingletonImageLoader
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.toBitmap
import com.materialkolor.PaletteStyle
import com.materialkolor.ktx.themeColorOrNull
import com.materialkolor.rememberDynamicColorScheme
import com.opentune.data.subsonic.Subsonic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.foundation.isSystemInDarkTheme
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.AppFont
import com.opentune.data.settings.ThemeMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** The colour read from the playing song's cover, or null with nothing playing. */
internal val LocalArtworkSeed = staticCompositionLocalOf<Color?> { null }

/**
 * The desktop's theme: calm neutral surfaces (dark and light alike first-class), the accent as
 * the key colour for what's chosen and playing so the covers bring the rest of the colour, and
 * the chosen typeface on one type scale (see Tokens.kt). The phone's true-black setting is left to the player here: a whole desktop window
 * of black is harsh on a big screen.
 */
@Composable
fun DesktopTheme(artworkSeed: Color? = null, content: @Composable () -> Unit) {
    val settings by AppSettings.theme.collectAsState()
    val dark = when (settings.mode) { ThemeMode.DARK -> true; ThemeMode.LIGHT -> false; ThemeMode.SYSTEM -> isSystemInDarkTheme() }
    val scheme = studioScheme(dark, Color(settings.seedColor))
    val type = rememberType(settings)
    MaterialTheme(colorScheme = scheme, typography = type, shapes = AppShapes) {
        // The keyboard's ring in the accent, readable on light pages as well as dark.
        CompositionLocalProvider(
            LocalArtworkSeed provides artworkSeed,
            com.opentune.ui.components.LocalFocusRingColor provides readableKey(Color(settings.seedColor), dark),
            // Thin, rounded scroll bars in the theme's ink, a little stronger under the pointer.
            androidx.compose.foundation.LocalScrollbarStyle provides androidx.compose.foundation.ScrollbarStyle(
                minimalHeight = 32.dp, thickness = 6.dp, shape = RoundedCornerShape(3.dp), hoverDurationMillis = 160,
                unhoverColor = scheme.onSurface.copy(alpha = if (dark) 0.2f else 0.18f), hoverColor = scheme.onSurface.copy(alpha = if (dark) 0.4f else 0.36f),
            ),
            content = content,
        )
    }
}

/** Colours that keep their meaning in either theme. */
internal object Studio {
    val Destructive = Color(0xFFFF453A)
}

/** [base] leaning [amount] of the way toward [seed], as opentune.css's color-mix does. */
private fun lean(base: Long, seed: Color, amount: Float): Color = androidx.compose.ui.graphics.lerp(Color(base), seed, amount)

/**
 * The window's scheme from the accent [seed]: a calm neutral grey in dark (the page #1C1C1E,
 * the sidebar a step deeper, raised layers a step lighter each) and white pages on a pale grey
 * in light, leaning only a hair toward the accent so the covers bring the colour. The key
 * colour is the accent itself, lifted or deepened until it reads as text on the page.
 */
internal fun studioScheme(dark: Boolean, seed: Color = Color(0xFFE53935)): ColorScheme = if (dark) {
    val page = lean(0xFF1C1C1E, seed, 0.012f)
    val key = readableKey(seed, dark = true)
    val ink = Color(0xFFF5F5F7)
    darkColorScheme(
        primary = key,
        onPrimary = inkOn(key),
        primaryContainer = key.copy(alpha = 0.18f),
        onPrimaryContainer = ink,
        secondary = Color(0xFFC7C7CC),
        onSecondary = Color(0xFF1C1C1E),
        secondaryContainer = lean(0xFF2C2C2E, seed, 0.015f),
        onSecondaryContainer = ink,
        tertiary = Color(0xFFC7C7CC),
        tertiaryContainer = lean(0xFF2C2C2E, seed, 0.015f),
        onTertiaryContainer = ink,
        background = page,
        onBackground = ink,
        surface = page,
        onSurface = ink,
        surfaceVariant = lean(0xFF2C2C2E, seed, 0.015f),
        onSurfaceVariant = Color(0xFFA1A1A6),
        surfaceContainerLowest = lean(0xFF0F0F10, seed, 0.01f),
        surfaceContainerLow = lean(0xFF161618, seed, 0.012f),
        surfaceContainer = lean(0xFF232325, seed, 0.012f),
        surfaceContainerHigh = lean(0xFF2C2C2E, seed, 0.015f),
        surfaceContainerHighest = lean(0xFF3A3A3C, seed, 0.015f),
        outline = Color(0xFF545458),
        outlineVariant = Color(0xFF38383A),
        error = Studio.Destructive,
        surfaceTint = key,
    )
} else {
    val page = Color.White
    val key = readableKey(seed, dark = false)
    val ink = Color(0xFF1D1D1F)
    lightColorScheme(
        primary = key,
        onPrimary = inkOn(key),
        primaryContainer = key.copy(alpha = 0.12f),
        onPrimaryContainer = ink,
        secondary = Color(0xFF48484A),
        secondaryContainer = lean(0xFFEFEFF1, seed, 0.01f),
        onSecondaryContainer = ink,
        tertiary = Color(0xFF48484A),
        tertiaryContainer = lean(0xFFEFEFF1, seed, 0.01f),
        onTertiaryContainer = ink,
        background = page,
        onBackground = ink,
        surface = page,
        onSurface = ink,
        surfaceVariant = lean(0xFFEFEFF1, seed, 0.01f),
        onSurfaceVariant = Color(0xFF6E6E73),
        surfaceContainerLowest = Color.White,
        surfaceContainerLow = lean(0xFFF4F4F6, seed, 0.01f),
        surfaceContainer = lean(0xFFEFEFF1, seed, 0.01f),
        surfaceContainerHigh = lean(0xFFE8E8EB, seed, 0.01f),
        surfaceContainerHighest = lean(0xFFDEDEE2, seed, 0.01f),
        outline = Color(0xFFC6C6C8),
        outlineVariant = Color(0xFFE5E5EA),
        error = Color(0xFFD70015),
        surfaceTint = key,
    )
}

/**
 * The player's own dark scheme, seeded from the cover as on the phone, so it
 * reads as a dark, immersive surface whatever the app's theme is.
 */
@Composable
internal fun PlayerTheme(seed: Color?, content: @Composable () -> Unit) {
    val settings by AppSettings.theme.collectAsState()
    val scheme = rememberDynamicColorScheme(
        seedColor = seed ?: Color(settings.seedColor),
        isDark = true,
        isAmoled = settings.pureBlack,
        style = PaletteStyle.Vibrant,
    )
    val amoled = settings.playerBackground == com.opentune.data.settings.PlayerBackground.AMOLED
    MaterialTheme(
        colorScheme = if (amoled) scheme.toPureBlack() else scheme.animated(),
        typography = rememberType(settings),
        shapes = AppShapes,
        content = content,
    )
}

@Composable
private fun rememberType(settings: com.opentune.data.settings.ThemeSettings): Typography {
    val family = when (settings.font) {
        AppFont.SERIF -> FontFamily.Serif
        AppFont.MONO -> FontFamily.Monospace
        // NepTune's own typeface, the default here (the default choice, SYSTEM, and OUTFIT alike):
        // the system's sans (DejaVu on Linux, Segoe on Windows) looked unlike the rest of NepTune.
        else -> Outfit
    }
    // The weight floor a little lighter than the phone's for Medium: Outfit at 500 reads heavy at a desktop's sizes.
    val floor = when (settings.textWeight) { com.opentune.data.settings.TextWeight.REGULAR -> 400; com.opentune.data.settings.TextWeight.MEDIUM -> 450; else -> 600 }
    return remember(family, settings.textWeight) { readableType(family, floor) }
}

/** As on the phone: true black, with greys that don't lean toward the accent. */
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

/** The scheme with every colour easing to its new value, so a change of seed fades rather than snaps. */
@Composable
private fun ColorScheme.animated(): ColorScheme {
    val spec = tween<Color>(durationMillis = 600)
    @Composable
    fun Color.a() = animateColorAsState(this, spec, label = "scheme").value
    return copy(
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
    )
}

private val seedCache = java.util.concurrent.ConcurrentHashMap<String, Int>()
private const val NO_COLOR = 0

/**
 * A cover's dominant usable colour, for seeding a scheme, read the way the
 * phone reads it (material-kolor's theme colour of a small copy). Null until
 * read and for covers without one; each cover is read once.
 */
@Composable
internal fun rememberArtworkSeed(url: String?): Color? {
    val context = LocalPlatformContext.current
    var seed by remember(url) { mutableStateOf(url?.let(seedCache::get)?.takeIf { it != NO_COLOR }?.let(::Color)) }
    LaunchedEffect(url) {
        if (url == null || seedCache.containsKey(url)) return@LaunchedEffect
        val result = SingletonImageLoader.get(context).execute(ImageRequest.Builder(context).data(Subsonic.resolveCover(url)).size(128).build())
        val bitmap = (result as? SuccessResult)?.image?.toBitmap()
        val argb = bitmap?.let {
            withContext(Dispatchers.Default) { runCatching { it.asComposeImageBitmap().themeColorOrNull()?.toArgb() }.getOrNull() }
        }
        seedCache[url] = argb ?: NO_COLOR
        seed = argb?.let(::Color)
    }
    return seed
}

private val outfitData: ByteArray by lazy {
    Thread.currentThread().contextClassLoader.getResourceAsStream("font/outfit_variable.ttf")!!.use { it.readBytes() }
}

/** Outfit, OpenTune's typeface (SIL Open Font License; see third_party/outfit), one variable file. */
private val Outfit: FontFamily by lazy {
    FontFamily(
        // Every 50 from 300 to 800, so the scale's in-between weights (450, 650) are drawn as asked.
        (300..800 step 50).map { w ->
            Font("Outfit-$w", outfitData, FontWeight(w), variationSettings = FontVariation.Settings(FontVariation.weight(w)))
        },
    )
}

private val base = Typography()

/** Material's names, set to the desktop's one scale (Tokens.kt's Type) for the places that still ask Material. */
private val BaseType: Typography by lazy {
    fun step(size: Int, line: Int, weight: Int, tracking: Float = 0f) =
        base.bodyMedium.copy(fontFamily = Outfit, fontSize = size.sp, lineHeight = line.sp, fontWeight = FontWeight(weight), letterSpacing = (tracking * size).sp)
    Typography(
        displayLarge = step(40, 46, 650, -0.026f),
        displayMedium = step(34, 40, 650, -0.024f),
        displaySmall = step(30, 36, 650, -0.022f),
        headlineLarge = step(28, 34, 650, -0.02f),
        headlineMedium = step(24, 30, 650, -0.016f),
        headlineSmall = step(20, 26, 600, -0.012f),
        titleLarge = step(17, 22, 600, -0.006f),
        titleMedium = step(15, 20, 500),
        titleSmall = step(14, 19, 600),
        bodyLarge = step(15, 21, 400),
        bodyMedium = step(14, 20, 400),
        bodySmall = step(13, 18, 400),
        labelLarge = step(14, 18, 500),
        labelMedium = step(12, 16, 500),
        labelSmall = step(11, 14, 500, 0.01f),
    )
}

private val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(6.dp),
    medium = RoundedCornerShape(10.dp),
    large = RoundedCornerShape(14.dp),
    extraLarge = RoundedCornerShape(20.dp),
)

private fun readableType(family: FontFamily, minimum: Int): Typography {
    fun TextStyle.readable() = copy(fontFamily = family, fontWeight = FontWeight(maxOf(fontWeight?.weight ?: 400, minimum)))
    return Typography(
        displayLarge = BaseType.displayLarge.readable(), displayMedium = BaseType.displayMedium.readable(), displaySmall = BaseType.displaySmall.readable(),
        headlineLarge = BaseType.headlineLarge.readable(), headlineMedium = BaseType.headlineMedium.readable(), headlineSmall = BaseType.headlineSmall.readable(),
        titleLarge = BaseType.titleLarge.readable(), titleMedium = BaseType.titleMedium.readable(), titleSmall = BaseType.titleSmall.readable(),
        bodyLarge = BaseType.bodyLarge.readable(), bodyMedium = BaseType.bodyMedium.readable(), bodySmall = BaseType.bodySmall.readable(),
        labelLarge = BaseType.labelLarge.readable(), labelMedium = BaseType.labelMedium.readable(), labelSmall = BaseType.labelSmall.readable(),
    )
}
