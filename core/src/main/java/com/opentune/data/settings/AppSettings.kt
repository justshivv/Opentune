package com.opentune.data.settings

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Stream quality ceilings [StreamResolver][com.opentune.data.innertube.StreamResolver]
 * ranks YouTube's formats against. YouTube's audio is lossy: Opus at about
 * 130-160 kbps is the best most accounts get, AAC 256 only with Premium.
 */
@Serializable
enum class AudioQuality(val label: String, val summary: String, val maxKbps: Int) {
    LOW("Low", "About 64 kbps", 64),
    NORMAL("Normal", "About 128 kbps", 128),
    HIGH("High", "Opus up to 160 kbps", 160),
    MAX("Lossless", "Best available lossless from add-ons, with a lossy fallback", Int.MAX_VALUE),
}

@Serializable
enum class ThemeMode(val label: String) { SYSTEM("System"), LIGHT("Light"), DARK("Dark") }

/**
 * Mirrors com.materialkolor.PaletteStyle by name, so this layer stays free of UI types.
 *
 * Two of its styles aren't offered: each made nearly the same scheme as one that is.
 * Content is Fidelity with the third colour taken from next door on the wheel rather
 * than across it (every other role is identical), and Rainbow is Tonal with grey
 * surfaces and a slightly stronger first colour. One saved under either reads back as
 * the style it copied ([fromSaved]).
 */
@Serializable(with = PaletteStyleOptionSerializer::class)
enum class PaletteStyleOption(val label: String, val summary: String) {
    TonalSpot("Tonal", "Calm: the colour softened, with quiet companions"),
    Vibrant("Vibrant", "Bold, saturated colours"),
    Expressive("Expressive", "Playful: hues pulled away from the colour"),
    Fidelity("Fidelity", "True to the colour, with its opposite beside it"),
    FruitSalad("Fruit salad", "Bright, every hue turned round the wheel"),
    Neutral("Neutral", "Muted, almost grey"),
    Monochrome("Monochrome", "Greys only"),
    ;

    companion object {
        /** Styles no longer offered, and the kept one whose scheme each nearly matched. */
        val dropped: Map<String, PaletteStyleOption> = mapOf("Content" to Fidelity, "Rainbow" to TonalSpot)

        /** The style saved as [name]: itself, the one a dropped style moved to, or Tonal for anything else. */
        fun fromSaved(name: String?): PaletteStyleOption =
            entries.firstOrNull { it.name == name } ?: dropped[name] ?: TonalSpot
    }
}

/** Saves a palette style by name, and reads back a dropped one as the style it moved to (not the default). */
object PaletteStyleOptionSerializer : kotlinx.serialization.KSerializer<PaletteStyleOption> {
    override val descriptor = kotlinx.serialization.descriptors.PrimitiveSerialDescriptor(
        "com.opentune.data.settings.PaletteStyleOption", kotlinx.serialization.descriptors.PrimitiveKind.STRING,
    )
    override fun serialize(encoder: kotlinx.serialization.encoding.Encoder, value: PaletteStyleOption) = encoder.encodeString(value.name)
    override fun deserialize(decoder: kotlinx.serialization.encoding.Decoder): PaletteStyleOption =
        PaletteStyleOption.fromSaved(decoder.decodeString())
}

/**
 * How hard Automix works reading songs ahead of a blend: how many songs it reads at
 * once, how early it starts, and how long a reading may take. More reads sooner and
 * surer, at the cost of a warmer phone and some battery.
 */
@Serializable
enum class AutomixPerformance(val label: String, val summary: String, val threads: Int) {
    EFFICIENT("Efficient", "1 thread · lowest heat and battery use · reading a song may take longer", 1),
    BALANCED("Balanced", "2 threads · reads both songs at once · the recommended balance", 2),
    PERFORMANCE("Performance", "4 threads · starts sooner and reads the most · warmer and uses more battery", 4),
}

/**
 * How far Automix may bend the next song's tempo, through the blend, to keep the two
 * songs' beats in step; [maxStretch] is the furthest apart two tempos may be. Off never
 * changes a song's speed, so only songs already at the same tempo are kept in step.
 */
@Serializable
enum class TempoMatch(val label: String, val summary: String, val maxStretch: Double) {
    OFF("Off", "Songs keep their own speed; only songs already at one tempo are kept in step", 0.004),
    GENTLE("Gentle", "Tempos up to 3% apart are brought together, too little to hear", 0.03),
    FULL("Full", "Tempos up to 8% apart are brought together while the songs blend", 0.08),
}

/** Fixed Automix lengths offered beside Auto (0), in seconds. */
val AUTOMIX_LENGTHS = listOf(0, 4, 6, 8, 12)

/** The choices for how many songs ahead Preload more songs readies. */
val PRELOAD_MORE_COUNTS = listOf(5, 10, 15, 20)

/** The pause, play and skip fade's shortest and longest length, in ms. */
const val TRANSPORT_FADE_MIN_MS = 300
const val TRANSPORT_FADE_MAX_MS = 3_000

/**
 * How much OpenTune spends on smoothness and moving extras, against battery. Choosing one
 * sets the switches behind it at once ([performanceApplied]); any of them can be changed after.
 */
@Serializable
enum class PerformanceProfile(val label: String, val summary: String) {
    BATTERY_SAVER("Battery saver", "60 Hz screen, still player backgrounds and covers, no Canvas or animated covers, plain lyrics, and Automix reading one song at a time"),
    BALANCED("Balanced", "The screen at the phone's own rate, moving backgrounds, animated covers on Wi-Fi only"),
    PERFORMANCE("High performance", "The fastest refresh rate and everything moving, at the cost of battery"),
}

/** [ui] and [pb] as [profile] sets them; everything it doesn't touch is kept. */
/** The switches Battery saver turns off, kept so leaving it gives them back as they were. */
@Serializable
data class SaverSwitches(
    val animatedCovers: Boolean,
    val spotifyCanvas: Boolean,
    val movingCover: Boolean,
    val homeMovingCovers: Boolean,
    val blurLyrics: Boolean,
    // Null in one saved before these were among them: left as they are then.
    val seekbarWaveform: Boolean? = null,
    val coverGlow: Boolean? = null,
)

/** [ui] with Battery saver's switches given back, if it turned them off. */
private fun InterfaceSettings.withSaverRestored(): InterfaceSettings {
    val s = saverSnapshot
    if (s != null) return copy(
        saverSnapshot = null,
        animatedCovers = s.animatedCovers, spotifyCanvas = s.spotifyCanvas,
        movingCover = s.movingCover, homeMovingCovers = s.homeMovingCovers, blurLyrics = s.blurLyrics,
        seekbarWaveform = s.seekbarWaveform ?: seekbarWaveform, coverGlow = s.coverGlow ?: coverGlow,
    )
    // Battery saver was turned on before snapshots existed: the defaults are all there is to go back to.
    if (performanceProfile == PerformanceProfile.BATTERY_SAVER) {
        val d = InterfaceSettings()
        return copy(
            animatedCovers = d.animatedCovers, spotifyCanvas = d.spotifyCanvas,
            movingCover = d.movingCover, homeMovingCovers = d.homeMovingCovers, blurLyrics = d.blurLyrics,
        )
    }
    return this
}

fun performanceApplied(ui: InterfaceSettings, pb: PlaybackSettings, profile: PerformanceProfile): Pair<InterfaceSettings, PlaybackSettings> {
    return when (profile) {
        PerformanceProfile.BATTERY_SAVER -> ui.copy(
            performanceProfile = profile, highRefreshRate = false, stillBackdrops = true,
            saverSnapshot = ui.saverSnapshot ?: SaverSwitches(
                animatedCovers = ui.animatedCovers, spotifyCanvas = ui.spotifyCanvas,
                movingCover = ui.movingCover, homeMovingCovers = ui.homeMovingCovers, blurLyrics = ui.blurLyrics,
                seekbarWaveform = ui.seekbarWaveform, coverGlow = ui.coverGlow,
            ),
            animatedCovers = false, spotifyCanvas = false, movingCover = false, homeMovingCovers = false, blurLyrics = false,
            // The waves are drawn every frame, from the sound measured some 45 times a second.
            seekbarWaveform = false, coverGlow = false,
        ) to pb.copy(automixPerformance = AutomixPerformance.EFFICIENT)
        PerformanceProfile.BALANCED -> ui.withSaverRestored().copy(
            performanceProfile = profile, highRefreshRate = false, stillBackdrops = false,
            animatedCoversWifiOnly = true,
        ) to pb.copy(automixPerformance = AutomixPerformance.BALANCED)
        PerformanceProfile.PERFORMANCE -> ui.withSaverRestored().copy(
            performanceProfile = profile, highRefreshRate = true, stillBackdrops = false,
        ) to pb.copy(automixPerformance = AutomixPerformance.PERFORMANCE)
    }
}

/** How music reaches the DAC unchanged. */
@Serializable
enum class BitPerfectOutput(val label: String, val summary: String) {
    OFF("Off", "Audio goes through Android's mixer and NepTune's effects"),
    USB_ANDROID("USB DAC", "Android 14 opens the DAC at each track's own rate and bit depth, without mixing or resampling"),
    USB_DIRECT("USB DAC (direct driver)", "NepTune drives the DAC itself, on any Android version, at each track's own rate. Asks for USB permission"),
    BUILT_IN("Built-in DAC (exclusive)", "For phones and players with their own DAC: the headphone or line output opened exclusively at each track's rate. Not every device allows it"),
    HEADPHONE_JACK("Headphone jack", "The phone's own 3.5 mm jack at each track's rate and bit depth: Android 14's bit-perfect path where the phone offers it for the jack, otherwise the jack opened exclusively. Not every phone allows it"),
}

/** The bit-perfect path in use: the chosen one, or the Android 14 switch from before there was a choice. */
val PlaybackSettings.bitPerfectMode: BitPerfectOutput
    get() = if (bitPerfectOutput != BitPerfectOutput.OFF) bitPerfectOutput else if (bitPerfectUsb) BitPerfectOutput.USB_ANDROID else BitPerfectOutput.OFF

@Serializable
enum class PlayerBackground(val label: String) {
    /** The cover itself, blurred smooth and drifting slowly, as the album and playlist pages' headers. */
    BLUR("Cover blur"),
    /** Soft patches of several of the cover's colours, drifting into each other. */
    MESH("Mesh"),
    /** The cover's main colour at the top, deepening to dark, with a faint glow under the controls. */
    GRADIENT("Gradient"),
    ECHO_GLOW("Echo glow"),
    AMOLED("AMOLED black"),
}

/** How the full-screen player is laid out. */
@Serializable
enum class PlayerStyle(val label: String, val summary: String) {
    APPLE_MUSIC("Apple Music inspired", "Edge-to-edge artwork, quiet surfaces and crisp white controls"),
    CLASSIC("Classic", "Big cover, title, lyric preview and every control"),
    VINYL("Vinyl", "The cover turns as a record while the song plays"),
    LYRICS_FIRST("Lyrics first", "A small cover on top and the lyrics taking the rest"),
    MINIMAL("Minimal", "Cover, title, seek bar and controls; lyrics and queue a tap away"),
    CASSETTE("Cassette", "A tape whose reels turn and wind on as the song plays"),
    HALO("Halo", "A round cover inside a ring of moving bars"),
    POLAROID("Polaroid", "The cover as an instant photo, swaying gently"),
}

@Serializable
enum class AppFont(val label: String) {
    SYSTEM("System sans"), OUTFIT("Outfit"), SERIF("Serif"), MONO("Monospace"), CUSTOM("Imported font"),
}

@Serializable
enum class TextWeight(val label: String, val minimum: Int) {
    REGULAR("Regular", 400), MEDIUM("Medium", 500), BOLD("Bold", 700),
}

@Serializable
data class ThemeSettings(
    val mode: ThemeMode = ThemeMode.SYSTEM,
    /** Material You wallpaper colors, on Android 12 and later. */
    val dynamicColor: Boolean = false,
    /** ARGB seed for the generated scheme when [dynamicColor] is off. */
    val seedColor: Int = SEED_COLORS.first(),
    val paletteStyle: PaletteStyleOption = PaletteStyleOption.TonalSpot,
    /** True black surfaces in dark mode, for OLED screens. */
    val pureBlack: Boolean = true,
    /** Re-seed the whole app from the playing track's artwork. */
    val colorFromArtwork: Boolean = true,
    val playerBackground: PlayerBackground = PlayerBackground.BLUR,
    val font: AppFont = AppFont.SYSTEM,
    val textWeight: TextWeight = TextWeight.MEDIUM,
    /** Private copied file ID, never an external storage path or URI. */
    val customFontId: String = "",
    val customFontName: String = "",

    )

/**
 * Reverb levels, rung on the room's own tail engine
 * ([com.opentune.playback.dsp.RoomSim] with no placing): one reverb in
 * the app, not Android's PresetReverb beside the room's. The numbers
 * mean what [RoomPreset]'s mean — [size] scales the early echoes'
 * arrival, [wet] their level, [damping] how much treble they lose,
 * [decay] how many seconds the late tail rings, [tail] how much of it
 * is heard — tuned a touch wetter than the room presets, because the
 * direct sound here stands untouched in front of them instead of
 * being placed in the room with them. A small room is close, dry and
 * stops soon after the note; a large hall answers late and keeps
 * ringing; a plate is bright, its damping low, the way a plate is.
 * Entry names are what is saved, so they do not change.
 */
@Serializable
enum class ReverbLevel(
    val label: String,
    val size: Float,
    val wet: Float,
    val damping: Float,
    val decay: Float,
    val tail: Float,
) {
    OFF("Off", 1f, 0f, 0.5f, 0.1f, 0f),
    SMALL_ROOM("Small room", 0.55f, 0.32f, 0.6f, 0.7f, 0.3f),
    MEDIUM_ROOM("Room", 1f, 0.5f, 0.5f, 1.3f, 0.48f),
    LARGE_ROOM("Large room", 1.35f, 0.62f, 0.45f, 1.9f, 0.6f),
    MEDIUM_HALL("Hall", 1.7f, 0.72f, 0.4f, 2.6f, 0.7f),
    LARGE_HALL("Large hall", 2f, 0.85f, 0.38f, 3.8f, 0.85f),
    PLATE("Plate", 1.15f, 0.7f, 0.18f, 2.2f, 0.78f),
}

@Serializable
data class SoundSettings(
    val speed: Float = 1f,
    val pitch: Float = 1f,
    val reverb: ReverbLevel = ReverbLevel.OFF,
    /**
     * How much of the chosen reverb is heard: 0 none of it, 1 the level
     * as tuned, up to 1.5 for more. Scales the echoes and the tail
     * together; the gallery's amount slider drives it. A preset still
     * matches only at 1, so turning it makes the sound custom, honestly.
     */
    val reverbAmount: Float = 1f,
    /** Pre-delay in milliseconds (0..100ms) before late reverb tail begins. */
    val reverbPreDelayMs: Float = 20f,
    /** 0..1000; drives the low-shelf in [com.opentune.playback.dsp.AudioDsp]. */
    val bassBoost: Int = 0,
    /** The sound circling around the listener's head. */
    val eightD: EightD = EightD.OFF,
    /** The sound travelling all round the listener, above and below too; takes over from [eightD]. */
    val space: Space3DSpeed = Space3DSpeed.OFF,
) {
    /**
     * What of this can be heard: a reverb that is off sounds the same however its amount and
     * pre-delay were left, and 3D takes over from 8D. The page keeps those for the next time;
     * they make no remix.
     */
    val heard: SoundSettings
        get() {
            val plain = if (reverb == ReverbLevel.OFF) copy(reverbAmount = 1f, reverbPreDelayMs = 20f) else this
            return if (space != Space3DSpeed.OFF) plain.copy(eightD = EightD.OFF) else plain
        }

    val isDefault: Boolean get() = heard == SoundSettings()
}

/** How fast 8D audio circles: once around in this many seconds. */
@Serializable
enum class EightD(val label: String, val periodSeconds: Float) {
    OFF("Off", 0f),
    SLOW("Slow", 16f),
    MEDIUM("Medium", 10f),
    FAST("Fast", 6f),
}

/** How fast 3D sound goes round: once in this many seconds, tipping over and under every few turns. */
@Serializable
enum class Space3DSpeed(val label: String, val periodSeconds: Float) {
    OFF("Off", 0f),
    SLOW("Slow", 14f),
    MEDIUM("Medium", 9f),
    FAST("Fast", 5f),
}

/** One-tap remixes. Speed and pitch move together, as on a turntable. */
enum class RemixPreset(val label: String, val sound: SoundSettings) {
    NORMAL("Normal", SoundSettings()),
    SLOWED_REVERB("Slowed + reverb", SoundSettings(0.82f, 0.82f, ReverbLevel.LARGE_HALL)),
    NIGHTCORE("Nightcore", SoundSettings(1.25f, 1.25f)),
    SPED_UP("Sped up", SoundSettings(1.15f, 1.15f)),
    DAYCORE("Daycore", SoundSettings(0.9f, 0.9f, ReverbLevel.MEDIUM_ROOM)),
    VAPORWAVE("Vaporwave", SoundSettings(0.75f, 0.75f, ReverbLevel.PLATE)),
    BASS_BOOSTED("Bass boosted", SoundSettings(bassBoost = 800)),
    EIGHT_D("8D", SoundSettings(eightD = EightD.MEDIUM)),
    SPACE_3D("3D", SoundSettings(space = Space3DSpeed.MEDIUM)),
    ;

    companion object {
        fun matching(sound: SoundSettings): RemixPreset? = sound.heard.let { heard -> entries.firstOrNull { it.sound == heard } }
    }
}

/** Band centres for the 7-band equalizer, in Hz. */
/** Band centres for the 15-band equalizer: the ISO 2/3-octave series, in Hz. */
val EQ_BANDS_HZ = listOf(25f, 40f, 63f, 100f, 160f, 250f, 400f, 630f, 1_000f, 1_600f, 2_500f, 4_000f, 6_300f, 10_000f, 16_000f)

/** The seven bands older versions saved, kept to carry those curves over. */
private val SEVEN_BAND_HZ = listOf(60f, 150f, 400f, 1_000f, 2_400f, 6_000f, 15_000f)

/**
 * [gains] at [from] frequencies, redrawn at [EQ_BANDS_HZ] by interpolating
 * on a log-frequency axis, flat beyond the ends.
 */
fun resampleBands(gains: List<Float>, from: List<Float> = SEVEN_BAND_HZ): List<Float> {
    if (gains.size == EQ_BANDS_HZ.size && from.size != gains.size) return gains
    val points = from.zip(gains).sortedBy { it.first }
    if (points.isEmpty()) return List(EQ_BANDS_HZ.size) { 0f }
    return EQ_BANDS_HZ.map { f ->
        val x = kotlin.math.ln(f)
        when {
            f <= points.first().first -> points.first().second
            f >= points.last().first -> points.last().second
            else -> {
                val hi = points.indexOfFirst { it.first >= f }
                val (f0, g0) = points[hi - 1]
                val (f1, g1) = points[hi]
                val t = (x - kotlin.math.ln(f0)) / (kotlin.math.ln(f1) - kotlin.math.ln(f0))
                (g0 + (g1 - g0) * t).let { (it * 10).toInt() / 10f }
            }
        }
    }
}

@Serializable
data class EqualizerSettings(
    val enabled: Boolean = false,
    /** Gain per band in dB, -12..12, one per [EQ_BANDS_HZ]. */
    val bands: List<Float> = List(15) { 0f },
    val preampDb: Float = 0f,
    /** Tone controls: shelves at 120 Hz and 8 kHz, dB. */
    val bassDb: Float = 0f,
    val trebleDb: Float = 0f,
    /** -1 (left only) .. 1 (right only). */
    val balance: Float = 0f,
    /**
     * A correction for the listener's headphones from AutoEq. Runs on its own,
     * whether or not the equalizer above is on.
     */
    val headphone: HeadphoneEq? = null,
    /**
     * Each output keeps its own settings: wired headphones, every Bluetooth device, a USB DAC
     * and the phone's speaker. See [com.opentune.playback.OutputEqualizer].
     */
    val perOutput: Boolean = false,
    /** Those settings, by output key, while [perOutput] is on. */
    val outputs: Map<String, EqSnapshot> = emptyMap(),
) {
    /** What one output keeps: everything above but the per-output switch and the others' settings. */
    fun snapshot() = EqSnapshot(enabled, bands, preampDb, bassDb, trebleDb, balance, headphone)

    fun with(s: EqSnapshot) = copy(
        enabled = s.enabled, bands = s.bands, preampDb = s.preampDb, bassDb = s.bassDb,
        trebleDb = s.trebleDb, balance = s.balance, headphone = s.headphone,
    )

    /** The part the sound depends on, without the outputs' saved settings. */
    fun forSound() = if (outputs.isEmpty() && !perOutput) this else copy(perOutput = false, outputs = emptyMap())
}

/** One output's equalizer, as [EqualizerSettings.snapshot] takes it. */
@Serializable
data class EqSnapshot(
    val enabled: Boolean = false,
    val bands: List<Float> = List(15) { 0f },
    val preampDb: Float = 0f,
    val bassDb: Float = 0f,
    val trebleDb: Float = 0f,
    val balance: Float = 0f,
    val headphone: HeadphoneEq? = null,
)

/** One AutoEq parametric profile: its preamp and filters, as published. */
@Serializable
data class HeadphoneEq(
    val name: String,
    /** Who measured it, e.g. "oratory1990". */
    val source: String,
    val preampDb: Float,
    val filters: List<ParametricFilter>,
)

@Serializable
data class ParametricFilter(val type: FilterType, val freqHz: Float, val gainDb: Float, val q: Float)

@Serializable
enum class FilterType { PEAK, LOW_SHELF, HIGH_SHELF }

/** Where a preset sits on the equalizer page. */
enum class EqGroup(val label: String) { SIGNATURE("Signature"), SITUATION("For the moment"), GENRE("Genres") }

/**
 * Curves for the 15 bands. Gentle on purpose (no more than about 6 dB): the
 * equalizer takes the biggest boost back off the input, so a steep curve
 * mostly makes everything quieter. Matched by its bands.
 */
enum class EqPreset(val label: String, val bands: List<Float>, val summary: String = "", val group: EqGroup = EqGroup.GENRE) {
    FLAT("Flat", List(15) { 0f }, "The song as mastered", EqGroup.SIGNATURE),
    /** Deep, clean lows and open highs. */
    STUDIO("Studio", listOf(2.6f, 2.8f, 2.2f, 0.6f, -1.8f, -2.6f, -1.2f, 0f, 1.2f, 2.4f, 3.6f, 4.0f, 4.2f, 4.5f, 4.8f), "Firm lows, clear mids, open top", EqGroup.SIGNATURE),
    HIFI("Hi-Fi", listOf(2.5f, 2.2f, 1.6f, 0.8f, 0f, -0.6f, -0.8f, -0.4f, 0f, 0.4f, 1f, 1.6f, 2f, 2.4f, 2.6f), "A gentle smile: a touch more weight and sparkle", EqGroup.SIGNATURE),
    WARM("Warm", resampleBands(listOf(3f, 2f, 1f, 0f, -1f, -2f, -2f)), "Rounder, softer highs", EqGroup.SIGNATURE),
    BRIGHT("Bright", resampleBands(listOf(-1f, 0f, 0f, 1f, 2f, 4f, 5f)), "More detail and presence", EqGroup.SIGNATURE),
    TREBLE_AIR("Air", listOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0.5f, 1f, 2f, 3f, 4.5f, 5.5f), "Shimmer above 10 kHz, nothing else touched", EqGroup.SIGNATURE),
    LATE_NIGHT("Late night", listOf(5f, 4.5f, 3.5f, 2f, 0.5f, -0.5f, -1f, -1f, -0.5f, 0f, 0.5f, 1.5f, 2.5f, 3f, 3f), "Full sound at low volume, as ears hear less bass and treble when it's quiet", EqGroup.SITUATION),
    LOUDNESS("Loudness", resampleBands(listOf(5f, 3f, 0f, -1f, 0f, 3f, 4f)), "Punchy lows and highs for noisy places", EqGroup.SITUATION),
    PHONE_SPEAKER("Phone speaker", listOf(-6f, -6f, -3f, 1f, 2.5f, 2f, 1f, 0f, 0f, 1f, 2f, 2f, 1f, 0.5f, 0f), "Leaves out bass a small speaker can't play, so it doesn't rattle", EqGroup.SITUATION),
    CAR("Car", listOf(3f, 3f, 2.5f, 1f, 0f, -1f, -1f, 0f, 0.5f, 1f, 1.5f, 2f, 2f, 1.5f, 1f), "Lows and clarity that carry over road noise", EqGroup.SITUATION),
    SPEECH("Speech", listOf(-6f, -5f, -3f, -1f, 0f, 0.5f, 1f, 1.5f, 2f, 3f, 3f, 2f, 0f, -1f, -2f), "Podcasts and talk: voices forward, rumble gone", EqGroup.SITUATION),
    VOCAL_CLARITY("Vocal clarity", listOf(-1.5f, -1.5f, -1f, -0.5f, 0f, -0.5f, 0f, 1f, 2f, 3f, 3f, 2f, 1f, 0.5f, 0f), "Singers step out of the mix", EqGroup.SITUATION),
    BASS("Bass", resampleBands(listOf(6f, 4f, 1f, 0f, 0f, 0f, 0f)), "More low end", EqGroup.GENRE),
    DEEP_BASS("Deep bass", listOf(6f, 5.5f, 4.5f, 3f, 1.5f, 0f, -1f, -1f, 0f, 0f, 0f, 0f, 0f, 0f, 0f), "Sub-bass you feel", EqGroup.GENRE),
    HIPHOP("Hip-hop", listOf(5f, 5f, 4f, 2.5f, 0.5f, -1f, -1.5f, -1f, 0f, 1f, 1.5f, 1f, 1.5f, 2f, 2f), "Heavy kick, clear vocals", EqGroup.GENRE),
    VOCAL("Vocal", resampleBands(listOf(-2f, -1f, 1f, 3f, 3f, 1f, 0f)), "Warm, forward voices", EqGroup.GENRE),
    ROCK("Rock", listOf(4f, 4f, 3.5f, 2.5f, 1f, -0.5f, -1.5f, -1.5f, -0.5f, 1f, 2.5f, 3.5f, 4f, 4f, 4f), "Big drums, bite in the guitars", EqGroup.GENRE),
    POP("Pop", listOf(-1f, -0.5f, 0.5f, 1.5f, 2.5f, 3f, 2.5f, 1.5f, 0.5f, 0f, -0.5f, -0.5f, 0f, 0.5f, 1f), "Present, polished mids", EqGroup.GENRE),
    ELECTRONIC("Electronic", resampleBands(listOf(5f, 3f, 0f, -2f, 1f, 3f, 4f)), "Deep drops, crisp hats", EqGroup.GENRE),
    ACOUSTIC("Acoustic", resampleBands(listOf(3f, 2f, 1f, 1f, 2f, 2f, 1f)), "Natural body and string detail", EqGroup.GENRE),
    CLASSICAL("Classical", listOf(3f, 3f, 2.5f, 2f, 1f, 0f, 0f, 0f, 0f, 0f, 0f, -1f, -1.5f, -2f, -2.5f), "A hall's warmth, gentle highs", EqGroup.GENRE),
}

/**
 * The room the 3D room effect places the music in. Each preset is its
 * own room, not a louder copy of the next: [size] scales the early
 * echoes' arrival times, [wet] their level, [damping] how much treble
 * the walls take, [decay] how many seconds the room's late tail rings
 * before it is gone, and [tail] how much of that tail is heard. A
 * studio is close and dry and stops with the note; a hall answers
 * late, bright enough to hear, and keeps ringing after it.
 */
@Serializable
enum class RoomPreset(
    val label: String,
    val summary: String,
    val size: Float,
    val wet: Float,
    val damping: Float,
    val decay: Float,
    val tail: Float,
) {
    STUDIO("Studio", "Close and dry — the room stops with the note", 0.55f, 0.3f, 0.65f, 0.5f, 0.25f),
    LIVING_ROOM("Living room", "A short warm ring around the music", 1f, 0.5f, 0.5f, 1.1f, 0.42f),
    HALL("Hall", "Answers late and keeps ringing after the note", 1.9f, 0.8f, 0.4f, 3.4f, 0.75f),
    CLUB("Club", "Bigger and brighter, hanging in the air", 1.35f, 0.65f, 0.25f, 1.9f, 0.6f),
}

/**
 * The 3D room: the music plays from [sourceX]/[sourceY] and is heard at
 * [listenerX]/[listenerY], in room coordinates from -1 (left, or the back
 * wall) to 1 (right, or the front wall) — x and y are the floor plane,
 * so height keeps its own name: [sourceHeight] and [listenerHeight]
 * run 0 at the floor to 1 at the ceiling. The listener's back is to the
 * viewer in the room picture: they face the front wall, away from us,
 * so their left is the picture's left and the front is the deep end of
 * the room. Dragging either point in Audio Lab moves the sound with
 * it; the gap between them is what the ears are given — direction,
 * distance and the room's own echoes.
 */
/** What the room's walls are made of: how much treble each echo keeps. */
@Serializable
enum class RoomWalls(val label: String, val dampingScale: Float) {
    SOFT("Soft", 1.35f),
    WOOD("Wood", 1f),
    CONCRETE("Concrete", 0.55f),
}

@Serializable
data class RoomSettings(
    val enabled: Boolean = false,
    val preset: RoomPreset = RoomPreset.LIVING_ROOM,
    val sourceX: Float = 0f,
    val sourceY: Float = 0.45f,
    val listenerX: Float = 0f,
    val listenerY: Float = -0.2f,
    /** How high the music stands, 0 floor to 1 ceiling; the picture's own height until moved. */
    val sourceHeight: Float = 0.42f,
    /** How high the listener sits, 0 floor to 1 ceiling; the picture's own height until moved. */
    val listenerHeight: Float = 0.39f,
    /** Wall material over the preset's own damping; Wood leaves it as designed. */
    val walls: RoomWalls = RoomWalls.WOOD,
    /** Room size over the preset's: 0.6 a closer room, 1.6 a larger one. */
    val sizeScale: Float = 1f,
    /** How much of the room is heard: 0 dry placement only, 1 the preset as designed. */
    val amount: Float = 1f,
) {
    /** The room as heard, preset and the listener's own shaping together. */
    val heardSize: Float get() = preset.size * sizeScale.coerceIn(0.6f, 1.6f)
    val heardWet: Float get() = preset.wet * amount.coerceIn(0f, 1f)
    val heardDamping: Float get() = (preset.damping * walls.dampingScale).coerceIn(0.05f, 0.95f)
    val heardDecay: Float get() = preset.decay * (0.7f + 0.3f * sizeScale.coerceIn(0.6f, 1.6f))
    val heardTail: Float get() = preset.tail * amount.coerceIn(0f, 1f)

    /**
     * Where the source sits from the listener: -1 at their left ear,
     * 1 at their right. The listener faces the front wall with their
     * back to the viewer, so their left hand points at smaller x —
     * the same side the picture and the Left to right slider call
     * left. A source placed at smaller x than the listener stands by
     * their left ear and must be heard on the left.
     */
    val azimuth: Float get() = (sourceX - listenerX).coerceIn(-1.6f, 1.6f) / 1.6f

    /**
     * How far in front of the listener the source is: 1 at the front
     * wall (deeper in the picture, beyond the listener), -1 behind
     * them (toward the viewer).
     */
    val front: Float get() = ((sourceY - listenerY) / 1.6f).coerceIn(-1f, 1f)

    /**
     * The ceiling the height readouts count to, in metres. It grows
     * gently with the room — a hall stands taller than a studio, but
     * no preset puts the music on a shelf nobody can reach.
     */
    val ceilingMetres: Float get() = 2.4f + heardSize * 0.8f

    /** The vertical gap in room units: the full floor-to-ceiling span counts as one. */
    private val heightGap: Float
        get() = sourceHeight.coerceIn(0f, 1f) - listenerHeight.coerceIn(0f, 1f)

    /** Source-to-listener distance in room units, height included, 0..~3. */
    val distance: Float
        get() {
            val dx = sourceX - listenerX
            val dy = sourceY - listenerY
            val dz = heightGap
            return kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
        }

    /**
     * How far above the listener's ears the music stands, as the
     * sine of its elevation angle: 1 straight overhead, -1 straight
     * underfoot, 0 level with the ears. Only the gap counts —
     * raising both points together changes nothing the ears hear.
     */
    val elevation: Float
        get() {
            val dz = heightGap
            val d = distance
            return if (d < 0.001f) 0f else (dz / d).coerceIn(-1f, 1f)
        }
}

/** How the two ears are fed for headphones; the room stands it down while it stands. */
@Serializable
enum class CrossfeedChoice(val label: String) {
    OFF("Off"),
    CROSSFEED("Crossfeed"),
    VIRTUAL_SPEAKERS("Virtual speakers"),
}

/** Which ReplayGain tag levels a song, when the song carries one. */
@Serializable
enum class ReplayGainChoice(val label: String) {
    OFF("Off"),
    TRACK("Track"),
    ALBUM("Album"),
}

/** How much machine the effects engines may spend; Auto reads the device. */
@Serializable
enum class EffectsQuality(val label: String) {
    AUTO("Auto"),
    LOW("Low"),
    MEDIUM("Medium"),
    HIGH("High"),
}

/**
 * The effects engines' settings, as one snapshot: headphone feeding,
 * the stem room, the studio rack, the mixer sends and loudness.
 * Every engine is off by default, so a saved state from before these
 * existed reads back exactly as it sounded — the whole state is one
 * JSON document and missing keys take these defaults.
 */
@Serializable
data class EngineSettings(
    val crossfeed: CrossfeedChoice = CrossfeedChoice.OFF,
    /** How much of the feeding is heard, 0..1. */
    val crossfeedAmount: Float = 1f,
    /** Where the sound crossing to the far ear starts to dull, in Hz. */
    val crossfeedCutoffHz: Float = 700f,
    /** How much of the other channel crosses, in dB. */
    val crossfeedFeedDb: Float = -6f,
    /** Where each virtual speaker stands from straight ahead, in degrees. */
    val speakerAngleDeg: Float = 30f,
    /** Sort the song into stems and stand each one in a room. */
    val stemRoom: Boolean = false,
    /** How much of the stem room's answer is heard, 0..1. */
    val stemWet: Float = 0.5f,
    /** Room size over the reference room: 1 is as designed. */
    val stemSize: Float = 1f,
    /** How much the stem room's walls swallow, 0 bare to 1 dead. */
    val stemAbsorption: Float = 0.35f,
    /** Where the voice stem stands, degrees from straight ahead. */
    val stemVoiceAzimuth: Float = 0f,
    /** How wide the left and right stems stand, in degrees each side. */
    val stemSidesAzimuth: Float = 55f,
    /** The studio rack: gate, compressor, saturation and friends, in order. */
    val studioRack: Boolean = false,
    val gate: Boolean = false,
    /** Level under which the gate closes, in dB. */
    val gateThresholdDb: Float = -40f,
    val compressor: Boolean = false,
    /** How hard the compressor works, 0 gentle to 1 firm. */
    val compressorAmount: Float = 0.5f,
    val transient: Boolean = false,
    /** Positive sharpens attacks, negative softens them, -1..1. */
    val transientAttack: Float = 0f,
    val saturation: Boolean = false,
    /** Drive into the saturation curve; 1 is clean. */
    val saturationDrive: Float = 2f,
    val filter: Boolean = false,
    /** The rack filter's cutoff, in Hz. */
    val filterCutoffHz: Float = 8000f,
    val chorus: Boolean = false,
    /** How much chorus is mixed in, 0..1. */
    val chorusMix: Float = 0.5f,
    val delay: Boolean = false,
    /** How much delay is mixed in, 0..1. */
    val delayMix: Float = 0.3f,
    /** Time between delay repeats, in milliseconds. */
    val delayTimeMs: Float = 375f,
    val stereo: Boolean = false,
    /** Stereo width: 0 mono, 1 unchanged, 2 double. */
    val stereoWidth: Float = 1f,
    /** Fold everything to mono. */
    val mono: Boolean = false,
    /** Route the rack and the room as sends beside the dry sound. */
    val mixer: Boolean = false,
    /** The dry sound's level in the mixer. */
    val mixerDry: Float = 1f,
    /** How much sound is sent through the rack. */
    val mixerRackSend: Float = 0.5f,
    /** How much sound is sent through the room. */
    val mixerRoomSend: Float = 0.5f,
    /** The rack hears mid and side instead of left and right. */
    val mixerMidSide: Boolean = false,
    val replayGain: ReplayGainChoice = ReplayGainChoice.OFF,
    /** A free level trim on top of ReplayGain, in dB. */
    val loudnessPreampDb: Float = 0f,
    /** ReplayGain never pushes a tagged peak past full scale. */
    val preventClipping: Boolean = true,
    val quality: EffectsQuality = EffectsQuality.AUTO,
    /** Pause the engines rather than stutter when the device cannot keep up. */
    val watchdog: Boolean = true,
)

@Serializable
enum class NotificationControls(val label: String) {
    LIKE_SHUFFLE("Like + Shuffle"),
    LIKE_REPEAT("Like + Repeat"),
    SHUFFLE_REPEAT("Shuffle + Repeat"),
}

@Serializable
data class PlaybackSettings(
    /** The sleep timer fades the music out over its last minutes instead of stopping it dead. */
    val sleepWindDown: Boolean = true,
    val wifiQuality: AudioQuality = AudioQuality.MAX,
    val mobileQuality: AudioQuality = AudioQuality.MAX,
    /**
     * Carry the signal to the output as 32-bit float. With float output on, the
     * decoder is asked for high-res PCM rather than 16-bit (Android 12+ FLAC
     * decoders oblige), so a 24-bit source keeps its precision to the mixer
     * instead of being cut to 16-bit at the decoder. On by default for
     * end-to-end hi-res; a device whose mixer dislikes float can turn it off and
     * fall back to dithered 16-bit.
     */
    val floatOutput: Boolean = true,
    val preferUsbDac: Boolean = true,
    /** Slowly level every track toward the same loudness. */
    val loudnessNormalization: Boolean = true,
    /**
     * Level songs on the phone's own speaker too. Off by default: there it
     * mostly turns loud masters down, and a small speaker needs the level.
     */
    val normalizeOnSpeaker: Boolean = false,
    /** Where normalization sets songs: below, at or above YouTube's reference level. */
    val volumeLevel: VolumeLevel = VolumeLevel.LOUD,
    /** Off by default, and saved under a new name so it goes off once for everyone. */
    @SerialName("skipSilenceOff")
    val skipSilence: Boolean = false,
    /** Mid/side stereo widening. */
    val spatialAudio: Boolean = false,
    /** Let the system's own spatial audio process songs where it can. */
    val systemSpatialAudio: Boolean = false,
    /**
     * DSD over PCM to a USB DAC. Off unless the DAC explicitly supports
     * DoP: an incompatible device plays it as noise.
     */
    val dsdOverPcm: Boolean = false,
    /** The "Clarity" tone curve in the app's DSP. */
    val clarity: Boolean = false,
    /** The 3D room the music plays in, placed by hand in Audio Lab. */
    val room: RoomSettings = RoomSettings(),
    /** The effects engines: crossfeed, stem room, studio rack, mixer, loudness. */
    val engines: EngineSettings = EngineSettings(),
    /**
     * When the queue runs out, recommended songs keep coming. On, and saved under a new name so
     * it comes on once for everyone who had turned it off.
     */
    @SerialName("autoplayOn")
    val autoplay: Boolean = true,
    /** Autoplay won't add anything already played or queued this session. */
    val noRepeatInSession: Boolean = false,
    val notificationControls: NotificationControls = NotificationControls.LIKE_SHUFFLE,
    /**
     * Radio and mixes play the song, not its music video, when YouTube Music
     * has both: its own Song/Video switch, set to Song. Never a guessed match:
     * only the version YouTube Music pairs with the video.
     */
    val songsOnly: Boolean = true,
    /** Whose suggestions autoplay and Home's "Because you played" follow. */
    val recommender: Recommender = Recommender.YOUTUBE,
    val listeningHistoryTarget: com.opentune.data.history.ListeningHistoryTarget = com.opentune.data.history.ListeningHistoryTarget.YOUTUBE_MUSIC,
    val pauseListeningHistory: Boolean = false,
    /** Listens made in YouTube Music or other apps on the account come into OpenTune's history. */
    val importAccountHistory: Boolean = true,
    /**
     * Smart shuffle can be chosen: the player's shuffle button gets a third
     * state, and a long press on a playlist or album's Shuffle starts it.
     * Plain shuffle never mixes anything in, so this is on by default; off
     * takes the extra state and the long press away.
     */
    val smartShuffle: Boolean = true,
    val stopOnTaskRemoved: Boolean = true,
    /**
     * TV: pause when NepTune leaves the screen (Home pressed, another app opened), keeping the
     * queue where it is. Off by default, so music carries on in the background as before (#137).
     */
    val pauseWhenLeaving: Boolean = false,
    /** Swiping a song row plays it next (toward the end of the line) or adds it to the queue (toward the start). */
    val swipeToQueue: Boolean = true,
    /** Buffer the next track and resolve its neighbours early, for instant skips. */
    val preloadUpcoming: Boolean = true,
    /** Deepen preloading (20s buffer, 3 neighbours resolved) when on Wi-Fi or unmetered networks. */
    val preloadBoostOnWifi: Boolean = false,
    /**
     * With [preloadUpcoming], ready [preloadMoreCount] songs ahead instead of three, and fetch the
     * first seconds of each one's audio. Uses a lot more data, so off by default.
     */
    val preloadMore: Boolean = false,
    /** How many songs ahead [preloadMore] readies: one of [PRELOAD_MORE_COUNTS]. */
    val preloadMoreCount: Int = 10,
    /**
     * With [preloadUpcoming], how much of a song ahead that starts on its FLAC is fetched before
     * it plays: its first seconds only, or as much as of a YouTube song.
     */
    val losslessPreload: LosslessPreload = LosslessPreload.START,
    /** When the player fetches less ahead to spend less data: see [com.opentune.data.DataPolicy]. */
    val dataSaver: DataSaver = DataSaver.MOBILE,
    /** A downloaded song streams in its best quality while there's internet; its file plays offline. */
    val streamDownloadsOnline: Boolean = true,
    /**
     * With [streamDownloadsOnline], mobile data streams too; off, a downloaded song streams on Wi-Fi
     * only. Off by default: a song saved to the phone shouldn't spend mobile data unasked.
     */
    val streamDownloadsOnMobile: Boolean = false,
    /** A downloaded song streams only when a stream could beat its file; otherwise the file plays. */
    val streamDownloadsOnlyIfBetter: Boolean = true,
    /** Swap to a clearly better stream mid-song when one turns up. */
    val qualityUpgrade: Boolean = true,
    /**
     * Songs that have a music video get a Song / Video switch in the player,
     * swapping the playing song onto its video and back where it stands.
     * On by default; off takes the switch away, and no song is checked for
     * a video at all.
     */
    val videoModeEnabled: Boolean = true,
    /** Music-video size on Wi-Fi, by its short side (720 is 720p); 0 is Auto, the size the connection can feed. */
    val wifiVideoQuality: Int = 0,
    /** Music-video size on mobile data; see [wifiVideoQuality]. */
    val mobileVideoQuality: Int = 0,
    /** Community FLAC lookup runs after playback starts. Downloads remain YouTube audio. */
    val losslessStreaming: Boolean = false,
    /** Liking a song downloads it at once. Off until the listener asks. */
    val downloadOnLike: Boolean = false,
    /** Machine-made songs: "HIDE", "MARK" or "ALLOW". */
    val aiShield: String = "MARK",
    /** Quality asked of add-on sources: AUTO, HI_RES, LOSSLESS or HIGH (see QualityPolicy). */
    val addonQuality: String = "AUTO",
    /** No longer read: its default let FLAC stream on mobile data. See [losslessWifiOnly]. */
    val losslessUnmeteredOnly: Boolean = false,
    /**
     * Mobile data plays YouTube's own stream even with Lossless chosen; FLAC and JioSaavn wait
     * for Wi-Fi. A hi-res FLAC is 5 to 20 times the data and kept the radio busy, which drained
     * batteries. A new name, so everyone starts with it on; it can be turned off in Settings.
     */
    val losslessWifiOnly: Boolean = true,
    /**
     * The phone's own speaker plays YouTube's stream even with Lossless chosen: it can't
     * carry the difference, so FLAC there only costs data and battery. Off by default.
     */
    val losslessOffSpeaker: Boolean = false,
    val losslessHiRes: Boolean = false,
    /**
     * Dolby audio (Atmos, Dolby Digital Plus) from add-ons that offer it, ahead of their lossless
     * files, where this device can decode it or pass it to a receiver (see DolbyOutput). Off by default.
     */
    val dolbyAtmos: Boolean = false,
    val jioSaavnQuality: Boolean = false,
    /** Optional base URL implementing Meld's /api/get-music and /api/download-music protocol. */
    val qobuzRelayUrl: String = "",
    /** Overlap the end of a song with the start of the next; 0 is off. */
    val crossfadeSeconds: Int = 0,
    /**
     * Automix: read the end of each song and the start of the next, and blend
     * them where and for as long as suits the two, on the beat when there is
     * one. Takes over from [crossfadeSeconds] while on.
     */
    val automix: Boolean = false,
    /** How hard Automix works reading the songs ahead of each blend. */
    val automixPerformance: AutomixPerformance = AutomixPerformance.BALANCED,
    /** How long Automix blends, in seconds: 0 lets it choose from the two songs. */
    val automixSeconds: Int = 0,
    /** How far Automix bends the next song's tempo to keep the two in step. */
    val tempoMatch: TempoMatch = TempoMatch.FULL,
    /**
     * Automix blends in full even where its reading of the songs is unsure (keys that clash,
     * a beat that isn't clear). Off, it plays safe there: a short blend, nothing kept in step.
     */
    val automixAlwaysMix: Boolean = false,
    /**
     * Songs of one album played in its order run into each other as recorded (a live album,
     * a continuous mix): no crossfade or Automix between them.
     */
    val gaplessAlbums: Boolean = true,
    /** Pause, play and a skip by hand fade the sound out and in instead of cutting it. */
    val transportFade: Boolean = false,
    /** How long those fades last, in ms ([TRANSPORT_FADE_MIN_MS] to [TRANSPORT_FADE_MAX_MS]). */
    val transportFadeMs: Int = 1_000,
    /** Bit-perfect output to a USB DAC (Android 14+): no mixing, effects or resampling. */
    val bitPerfectUsb: Boolean = false,
    /** Which bit-perfect path, if any (see [BitPerfectOutput]); [bitPerfectUsb] is the Android 14 one. */
    val bitPerfectOutput: BitPerfectOutput = BitPerfectOutput.OFF,
    /** Let the phone's own effects (Dolby, SoundAlive, system EQ) process playback. */
    val systemEffects: Boolean = true,
    /** Carry on playing when headphones are plugged in or a Bluetooth device connects. */
    val resumeOnConnect: Boolean = false,
    /** Pause when the media volume is turned all the way down, and resume when it comes back up. */
    val pauseAtZeroVolume: Boolean = false,
    /** Play again when another app (a Reel, a Short) that took the sound stops (see ResumeAfterOthers). */
    val resumeAfterOtherApps: Boolean = false,
    /**
     * Skip the non-music parts of music videos, from SponsorBlock. Off by default, and saved
     * under a new name so it goes off once for everyone.
     */
    @SerialName("skipNonMusicOff")
    val sponsorBlock: Boolean = false,
    /** SponsorBlock categories to skip, by API name. */
    val sponsorBlockCategories: Set<String> = DEFAULT_SPONSORBLOCK_CATEGORIES,
)

val DEFAULT_SPONSORBLOCK_CATEGORIES = setOf("music_offtopic", "sponsor", "selfpromo", "interaction")

@Serializable
data class InterfaceSettings(
    // playlistGrid, read by nothing and offered nowhere, and liquidGlass, the Liquid Glass switch
    // (both glass styles left are Liquid Glass), were dropped: saved settings still carrying
    // them read as before, the keys ignored.
    /** Playlists on Library as a list down the page, grouped by where they're from, rather than a row of tiles. */
    val playlistList: Boolean = false,
    /** Playlists pinned to the top of Library, first pinned first: a local playlist's id, or a YouTube Music browse id. */
    val pinnedPlaylists: List<String> = emptyList(),
    /** The phone as a TV remote: how far the TV's cursor moves for a finger's move, 0.5 to 2.5 times. */
    val remotePointerSpeed: Float = 1f,
    /** Two fingers drag the page along with them, as on a phone; off, the other way. */
    val remoteNaturalScroll: Boolean = true,
    /** A tap on the trackpad clicks. */
    val remoteTapToClick: Boolean = true,
    /** The remote opens on the trackpad; off, on the buttons. The last one used is kept. */
    val remoteStartOnTrackpad: Boolean = true,
    /** The phone's volume buttons change the TV's volume while the remote is open. */
    val remoteVolumeKeys: Boolean = true,
    /**
     * Lite mode: the same pages and layout, without the effects a TV or an older phone
     * can't draw smoothly (glass, blur, glows, moving and animated covers, canvases),
     * and fewer shelves on Home. Turned on once by itself on those devices.
     */
    val liteMode: Boolean = false,
    /** Lite mode has been offered on this device (turned on if it suited), after which it's the listener's. */
    val liteChecked: Boolean = false,
    /** The switches Lite mode turned off, as they were just before it; given back when it's turned off. */
    val liteSnapshot: LiteSwitches? = null,
    val reduceAnimation: Boolean = false,
    /**
     * "What's this song?" from Quick Settings, the widget or the icon's shortcut listens in a
     * small card over the app on screen instead of opening NepTune, while Android lets the app
     * display over other apps.
     */
    val recognizeOverApps: Boolean = true,
    /** The song menu opens as a plain page, there at once with no animation, instead of a card rising from the bottom. */
    val liteThreeDotMenu: Boolean = false,
    /** The mark's dive into the app when it starts. */
    val openingAnimation: Boolean = true,
    /** What falls, shines or blooms round the mark as it opens: the season outside, or one chosen. */
    val openingSeason: OpeningSeason = OpeningSeason.AUTO,
    /** Small snowflakes drift down over the tab pages for a while, in winter. */
    val snowInApp: Boolean = true,
    /** Drops of sweat run off the account button now and then, in every season but winter. */
    val sweatInApp: Boolean = true,
    /** The launcher icon has snow in winter and fire the rest of the year, unless another was picked. */
    val seasonalIcon: Boolean = true,
    /** Santa looks over the account button in December and the first days of January. */
    val santa: Boolean = true,
    /**
     * A song tapped in a list flips its cover into a disc that drops into the mini player, and the
     * player's cover first fills in through a drop of glass (see LiquidStart). Off by default.
     */
    val liquidSongStart: Boolean = false,
    /** Solid fills instead of frosted glass. */
    val reduceBlur: Boolean = false,
    /**
     * The Material look: flat Material You surfaces in the wallpaper's colours, with no glass
     * or blur (see [materialLookApplied]). Lighter to draw on slower phones.
     */
    val materialLook: Boolean = false,
    /** What the Material look changed, as it was just before; given back when it's turned off. */
    val materialSnapshot: MaterialSwitches? = null,
    /** How every sheet is filled: frosted blur, or the app's own theme. */
    val sheetStyle: SheetStyle = SheetStyle.BLUR,
    val fullScreenCover: Boolean = false,
    /** Playlist and album pages open with their cover filling the top of the page, edge to edge. */
    val fullScreenListCover: Boolean = false,
    /** How album, playlist and artist pages are laid out (Settings › Page layout). */
    val pageLayout: PageLayout = PageLayout.CLASSIC,
    /** Liked Music's cover is the newest liked song's artwork; off, it is Liked Music's own heart cover. */
    val likedCoverFromLatest: Boolean = false,
    /** How round the player's cover is, in dp: 0 is a square with sharp corners. Not used with [fullScreenCover]. */
    val coverCornerDp: Int = 28,
    val coverColorBackground: Boolean = false,
    val hideVolumeBar: Boolean = false,
    /** Volume keys move the volume without Android's panel; only offered while the player's own slider is shown. */
    val hideDeviceVolumeBar: Boolean = false,
    val hideSongStatus: Boolean = false,
    val hideOutputDevice: Boolean = false,
    /** The Comments button in the player (in the pill beside the audio output) and in the song's menu. */
    val commentsButton: Boolean = true,
    /** Show the current lyric above the controls, independently of the player layout. */
    val lyricsPreview: Boolean = true,
    val syncedLyrics: Boolean = true,
    val blurLyrics: Boolean = true,
    /** On the lyrics view, the controls slide away after a few seconds untouched, leaving the lyrics. */
    val lyricsFocus: Boolean = true,
    /** The mini player's glass takes the cover's colour; off keeps it plain. */
    val miniPlayerTint: Boolean = true,
    /** An artist's page is washed with a deep shade of their photo's colour; off keeps the theme's own. */
    val artistPageTint: Boolean = true,
    /** How deep that wash is: a soft wash of the photo's colour, or the deep shade alone. */
    val artistShade: ArtistShade = ArtistShade.LIGHT,
    /** What is behind a playlist, album or Liked page: the cover's colour and blur, or the theme's plain background. */
    val listBackground: ListBackground = ListBackground.AMBIENT,
    /** What the Play, Shuffle and Save buttons in a playlist, album, Liked or artist page's header are made of. */
    val pageButtons: PageButtons = PageButtons.GLASS,
    val statsForNerds: Boolean = false,
    val recentsAsGrid: Boolean = false,
    /** Speed dial at the top of Home: the most-played songs, albums and artists. */
    val speedDial: Boolean = true,
    /** Listening streaks and small milestones under Home's greeting. */
    val homeStreaks: Boolean = true,
    /** The daylist card near the top of Home. */
    val homeDaylist: Boolean = true,
    /** The Podcasts tab in the dock and podcast rows on Home; off, both are left out. */
    val podcasts: Boolean = true,
    /** The Radio tab in the dock (the account's mixes and live stations); off, the dock is a tab shorter. */
    val radioTab: Boolean = true,
    /** The full-screen video fills the screen instead of fitting inside it; the fit/fill button and a two-finger pinch set it, and it is kept between sessions. */
    val videoCrop: Boolean = false,
    /** The fitted full-screen video's colours glow into the black around it, YouTube's ambient mode; the button beside fit/fill sets it. */
    val videoAmbient: Boolean = false,
    /** A playing video leaves its small box and stretches to the screen's edges after a few seconds; pausing shrinks it back into the box. */
    val videoGrow: Boolean = false,
    /** Draw the played part of the seek bar as a moving wave. */
    val wavySeekbar: Boolean = false,
    /** The song's own wave above the seek bar, read from the audio already on the phone. */
    val seekbarWaveform: Boolean = true,
    /** How thick the seek bar's track is. */
    val seekbarThickness: SeekbarThickness = SeekbarThickness.REGULAR,
    /** What marks the place on the seek bar. */
    val seekbarThumb: SeekbarThumb = SeekbarThumb.DOT,
    /** The played part's colour. */
    val seekbarColor: SeekbarColor = SeekbarColor.PLAIN,
    /** What the time on the right of the seek bar shows. */
    val seekbarTime: SeekbarTime = SeekbarTime.LEFT,
    /** The audio details page: cards of format, routing and source, or the live pipeline. */
    val signalPathStyle: SignalPathStyle = SignalPathStyle.DETAILS,
    /** Small dots on the seek bar where the song's parts (verse, chorus) begin. */
    val seekbarMarks: Boolean = true,
    /** A "Skip to chorus" button beside the source pill, when the lyrics mark the chorus. */
    val skipToChorus: Boolean = false,
    /** The pill under the title naming where the audio comes from and its quality. */
    val sourcePill: Boolean = true,
    /** The filled like heart (and the Apple-style star) takes the playing cover's colour. */
    val likeCoverColor: Boolean = false,
    /** A soft light in the cover's colour under the player's cover. */
    val coverGlow: Boolean = true,
    /** Double-tapping the cover's left or right side goes back or on ten seconds. */
    val doubleTapSeek: Boolean = true,
    /** While the seek bar is dragged, the lyric line at that point shows above the finger. */
    val lyricScrubPreview: Boolean = true,
    /** Sharp album covers from Apple Music, Deezer or the Cover Art Archive in the player. */
    val albumCovers: Boolean = true,
    /** Apple Music's animated album covers loop, muted, in the player's cover. */
    val animatedCovers: Boolean = true,
    /** An artist's handwritten signature over their photo on the artist page, from [signatureApi]. */
    val artistSignatures: Boolean = true,
    /** The artist-signature service asked for signatures (GET /v1/signatures?artist=…). */
    val signatureApi: String = com.opentune.data.covers.ArtistSignatures.DEFAULT_API,
    /** How sharp Apple's animated covers play; sharper uses more data. */
    val motionQuality: MotionQuality = MotionQuality.MEDIUM,
    /** Animated covers and Spotify Canvas only load on Wi-Fi or another unmetered network. */
    val animatedCoversWifiOnly: Boolean = true,
    /** With Spotify connected, its Canvas loops behind the player. */
    val spotifyCanvas: Boolean = true,
    /** How a Canvas turns from the title down, so the controls over it read. */
    val canvasLook: CanvasLook = CanvasLook.TINT,
    /** While a Canvas plays on the cover, the controls slide down after a few seconds, leaving the title. */
    val canvasFocus: Boolean = true,
    /** While a Canvas takes the screen, the song's current lyric line stays under the title. */
    val canvasLyricsLine: Boolean = true,
    /** While a video plays on the cover, the controls slide down after a few seconds, leaving the title. The video's own switch, apart from the Canvas'. */
    val videoFocus: Boolean = true,
    /** While a video takes the screen, the song's current lyric line stays under the title. The video's own switch, apart from the Canvas'. */
    val videoLyricsLine: Boolean = true,
    /** With Spotify connected, songs liked here are saved to Spotify's Liked Songs too. */
    val spotifySaveLikes: Boolean = true,
    /** With Spotify connected, Home shows Spotify's mixes made for the listener. */
    val spotifyMixes: Boolean = true,
    val lyricsAnimation: LyricsAnimation = LyricsAnimation.FLUID,
    /** Lyrics text size, as a fraction of the standard size. */
    val lyricsTextScale: Float = 1f,
    val playerStyle: PlayerStyle = PlayerStyle.CLASSIC,
    val dockMotion: DockMotion = DockMotion.MINIMIZE,
    val controlStyle: ControlStyle = ControlStyle.BLOOM,
    /** The cover drifts and zooms slowly in the player while a song plays. */
    val movingCover: Boolean = true,
    /** One or two of Home's song and album cards drift and zoom the same way while the page sits still. */
    val homeMovingCovers: Boolean = true,
    /** How strong taps and buzzes are, 0 (off) to 1. */
    val hapticStrength: Float = 0.6f,
    /** Look for a new release once a day when the app opens. */
    val checkForUpdates: Boolean = true,
    /** Add this phone to the app's anonymous usage counts (see Usage). */
    val countUsage: Boolean = true,
    /** How the glass of the dock, buttons and bars looks. */
    val glassStyle: GlassStyle = GlassStyle.WEB,
    /**
     * The version of the glass style choices [glassStyle] was saved under, [GLASS_STYLE_VERSION]
     * for anything made now. Settings saved before it was written down, when Liquid (now
     * Frosted) was the default, have their style moved to the new default once on loading;
     * see [migrateGlassStyle].
     */
    val glassStyleVersion: Int = GLASS_STYLE_VERSION,
    /** Whether a list of choices in Settings opens as a page of its own or a popup sheet. */
    val choiceMenus: ChoiceMenuStyle = ChoiceMenuStyle.SCREEN,
    /** Pages blur and fade out as they scroll under the status bar. */
    val frostedTopEdge: Boolean = true,
    /** The status bar and the navigation bar sit on the page's background colour instead of the page showing through them. */
    val solidSystemBars: Boolean = false,
    /** How the dock's highlight travels between tabs. */
    val dockLens: DockLens = DockLens.STRETCH,
    /**
     * On pages that are destinations in themselves — Liked, a playlist,
     * an artist, Settings, History — the dock and Search slide away past
     * the screen's edge and the mini player has the bottom to itself.
     */
    val dockSlidesAway: Boolean = false,
    /** The dock shows its tab icons alone, without their names under them. */
    val hideDockLabels: Boolean = false,
    /** How one page gives way to the next. */
    val pageTransition: PageTransition = PageTransition.SLIDE,
    val lyricsAlign: LyricsAlign = LyricsAlign.LEFT,
    /** A soft glow around the line being sung, whatever the lyrics animation. */
    val lyricsGlow: Boolean = false,
    /**
     * While lyrics are on screen and a song plays, the screen stays on instead of dimming and
     * locking. On by default; saved under a new name so it comes on once for everyone, as the
     * old one was off unless picked.
     */
    @SerialName("keepLyricsAwake")
    val keepScreenOnLyrics: Boolean = true,
    /** On the lyrics page the device's navigation bar is hidden, its space left empty. */
    val hideNavigationBarOnLyrics: Boolean = false,
    /** On the lyrics page the phone's status bar is hidden, its space left empty. */
    val hideStatusBarOnLyrics: Boolean = false,
    /** High performance mode: ask for a fast refresh rate while the app is open. */
    val highRefreshRate: Boolean = true,
    /** The profile last chosen (Settings › Performance profile); the switches it set may have been changed since. */
    val performanceProfile: PerformanceProfile = PerformanceProfile.PERFORMANCE,
    /** The switches Battery saver turned off, as they were just before it; given back when another profile is chosen. */
    val saverSnapshot: SaverSwitches? = null,
    /** Player backgrounds and their glow hold still instead of drifting (Battery saver). */
    val stillBackdrops: Boolean = false,
    /** The rate high performance mode asks for, in Hz; 0 (saved by older versions) counts as 60. */
    val refreshRateHz: Int = 60,
    /** How the full player rises over the page and drops away. */
    val playerMotion: PlayerMotion = PlayerMotion.SPRING,
    /** How the player's cover gives way to the next song's. */
    val coverChange: CoverChange = CoverChange.FADE,
    /** The first-run welcome: whether it's still to be shown. See [com.opentune.data.Welcome]. */
    val welcome: WelcomeState = WelcomeState.UNDECIDED,
    /** On wide windows (tablets, unfolded phones, phones on their side): the tabs in a rail and pages in a readable column. */
    val wideLayout: Boolean = true,
    /** On large screens, the player stays docked beside the page while a song is loaded. */
    val sidePlayer: Boolean = true,
    /** Your top songs play behind the Wrapped story; off is its mute button, kept for next time. */
    val wrappedMusic: Boolean = true,
)

/**
 * Where the first-run welcome stands. Settings saved before it existed read
 * back as [UNDECIDED], like a fresh install's, and the first start after
 * that decides once which of the other two it is.
 */
@Serializable
enum class WelcomeState {
    UNDECIDED,
    /** To be shown: a fresh install, or "Show the welcome again". */
    DUE,
    /** Seen, skipped, or not needed because the app was already in use. */
    SEEN,
}

/** How the cover changes when the song does. */
@Serializable
enum class CoverChange(val label: String, val summary: String) {
    FADE("Fade", "The new cover fades in as it settles to size"),
    CAROUSEL("Carousel", "Covers slide past in the direction you skipped"),
    FLIP("Flip", "The cover turns over like a card to show the next one"),
    DECK("Deck", "The next cover drops onto the pile and the old one sinks under it"),
    ZOOM("Zoom through", "The old cover rushes past you as the new one grows in from behind it"),
    DISSOLVE("Dissolve", "The old cover blurs away while the new one comes into focus"),
    CUBE("Cube", "The covers turn like two faces of a cube, hinged on the edge they share"),
    REVEAL("Reveal", "The new cover opens out of the middle as a growing circle"),
    TOSS("Toss", "The old cover is flung off to the side and the new one drops into place"),
}

/** How the full-screen player opens and closes. */
@Serializable
enum class PlayerMotion(val label: String, val summary: String) {
    SPRING("Spring", "Rises quickly and settles with a hint of give"),
    SMOOTH("Smooth", "One slow, even glide with no bounce"),
    BOUNCY("Bouncy", "Overshoots the top a little and bounces into place"),
    SNAPPY("Snappy", "Up and down in a blink"),
    ECHO("Echo", "A soft spring that settles without bouncing"),
}

/** The look of album, playlist and artist pages. */
@Serializable
enum class PageLayout(val label: String, val summary: String) {
    CLASSIC("Classic", "The page as it has always been, with the cover set as Full-screen playlist covers says"),
    POSTER("Poster", "Covers and artist photos fill the top of the page, with big titles, spaced capitals and round buttons"),
}

/** What fills every sheet in the app: a frosted blur of what's behind it, the app's own theme, or a plain fill. */
@Serializable
enum class SheetStyle(val label: String, val summary: String) {
    BLUR("Blur", "A frosted blur of the page behind the sheet"),
    THEME("Dynamic theme", "The app's own theme, changing with the page the sheet opens over"),
    SOLID("Solid", "A plain dark or light fill, with no blur and no colour from the page"),
}

/**
 * The glass the floating parts of the app are made of, in the order Settings offers them.
 * Saved by name, so the names stay whatever the styles are called on screen: [LIQUID] is the
 * one shown as Frosted. The styles once offered beside these two, saved as FROSTED, CLEAR,
 * HEAVY, TINTED and SMOKE, read back as the default, [WEB], since [AppSettings.json] coerces
 * a value it doesn't know to the setting's default.
 */
@Serializable
enum class GlassStyle(val label: String, val summary: String) {
    /** The web player's Liquid Glass, the one the Poster layout was made with. */
    WEB("Liquid Glass", "Clear glass, lightly blurred, that bends and brightens what's behind it at the edges, with a lit rim (Android 13+)"),
    /** Called Liquid once, and the default before [WEB]. */
    LIQUID("Frosted", "Softly frosted glass whose edges bend and split the light, with a bright rim (Android 13+)"),
}

/** The version of the [GlassStyle] choices; see [InterfaceSettings.glassStyleVersion]. */
const val GLASS_STYLE_VERSION = 2

/** How strongly an artist's page takes the colour of their photo. */
@Serializable
enum class ArtistShade(val label: String, val summary: String) {
    LIGHT("Light", "A soft wash of the photo's colour over the whole page"),
    DARK("Dark", "A deep shade of the photo's colour, close to black"),
}

/** What sits behind the songs on playlist, album and Liked pages. */
@Serializable
enum class ListBackground(val label: String, val summary: String) {
    AMBIENT("Ambient colours", "The cover's colours wash down the page and fade out at the very bottom, like the artist page"),
    COVER("Cover blur", "The cover's colour fades down the page, over a soft blur of the cover"),
    PLAIN("Plain", "The app's own light or dark background"),
}

/** What the buttons in a playlist, album, Liked or artist page's header (Play, Shuffle, Save, Follow) are made of. */
@Serializable
enum class PageButtons(val label: String, val summary: String) {
    GLASS("Glass", "Glass in the chosen glass style, over the cover or photo behind it, which Liquid Glass bends and frosted glass blurs"),
    ACCENT("Accent colour", "A solid fill in the colour of the page's cover or artist photo, with no blur"),
}

/** How a choice in Settings (quality, glass style, and so on) is picked from a list. */
@Serializable
enum class ChoiceMenuStyle(val label: String, val summary: String) {
    SCREEN("Full screen", "Opens a page of its own to choose from"),
    POPUP("Popup", "A sheet that slides up over the page"),
}

/** How the dock's highlight moves to the tab you pick. */
@Serializable
enum class DockLens(val label: String, val summary: String) {
    STRETCH("Hop", "Lifts off as raised glass, flies to the tab and lands as a soft pill"),
    JELLY("Jelly", "Stretches, overshoots and wobbles into place"),
    GLIDE("Glide", "Slides across in one piece"),
}

/** The season the opening shows; [season] is null for the one outside ([AUTO]) and for the mark alone. */
@Serializable
enum class OpeningSeason(val label: String, val summary: String, val season: com.opentune.data.Season? = null) {
    AUTO("Automatic", "Follows the season where you are"),
    WINTER("Winter", "Falling snow", com.opentune.data.Season.WINTER),
    SPRING("Springtime", "Flowers opening", com.opentune.data.Season.SPRING),
    SUMMER("Summer", "The sun coming up", com.opentune.data.Season.SUMMER),
    RAINY("Rainy season", "Falling raindrops", com.opentune.data.Season.RAINY),
    AUTUMN("Autumn", "Falling maple leaves", com.opentune.data.Season.AUTUMN),
    LOGO("Logo only", "Just the logo, with nothing round it"),
}

/** How pages come and go. */
@Serializable
enum class PageTransition(val label: String, val summary: String) {
    SLIDE("Push", "Pages push in from the side, as on iPhone"),
    FADE("Fade through", "The page fades out, then the next fades in and settles"),
    ZOOM("Depth", "Pages come forward from behind; going back, they sink away"),
    RISE("Rise", "Pages rise like cards over the one before, which sinks back a little"),
    GROW("Grow from cover", "Albums and playlists open out of the cover you tapped; other pages push in"),
}

@Serializable
enum class LyricsAlign(val label: String) {
    LEFT("Left"),
    CENTER("Centre"),
}

@Serializable
data class LibrarySettings(
    /** A MediaStore relative path ("Music/"), or null for every folder. */
    val localFolder: String? = null,
    /**
     * One folder the user picked through Android's folder picker (a tree uri). While set,
     * the phone's songs are read from it and its subfolders only, without access to every
     * audio file on the phone; see [com.opentune.data.local.MusicFolder].
     */
    val localTree: String? = null,
    /** [localTree]'s name, as the picker showed it. */
    val localTreeName: String? = null,
    val filterNonMusic: Boolean = true,
    val songCacheMb: Int = 512,
    val downloadQuality: AudioQuality = AudioQuality.MAX,
    val downloadWifiOnly: Boolean = true,
    val smartDownloads: Boolean = false,
    val smartDownloadLimit: Int = 250,
    val smartDownloadMinBattery: Int = 25,
    /** Smart downloads also keep the start of today's mixes (daylist, daily, genre and Discover). */
    val smartDownloadMixes: Boolean = true,
    /** Also copy each download into the phone's Music folder, in a format other apps play; see [com.opentune.data.download.DownloadExport]. */
    val exportDownloads: Boolean = false,
    /** Leave out songs and albums marked explicit; see [com.opentune.data.ContentFilter]. */
    val hideExplicit: Boolean = false,
    /** Notify about new albums and singles from followed artists. */
    val releaseAlerts: Boolean = true,
    /**
     * Keep the playlists and albums opened on this phone, whole, so they open in full at once
     * and are only checked for changes; see [com.opentune.data.library.LibraryCache].
     */
    val cachePlaylists: Boolean = true,
)

/**
 * The level loudness normalization aims for, against YouTube's reference
 * (about −14 LUFS). [offsetDb] moves every song by the same amount; [maxGainDb]
 * caps how far a quiet song is lifted. Lifts go through a limiter, so Loud
 * doesn't clip.
 */
@Serializable
enum class VolumeLevel(val label: String, val summary: String, val offsetDb: Float, val maxGainDb: Float) {
    QUIET("Quiet", "About 5 dB under YouTube's level, for quiet rooms and long listens", -5f, 3f),
    NORMAL("Normal", "YouTube's own reference level", 0f, 3f),
    LOUD("Loud", "About 5 dB over YouTube's level, held by a limiter so peaks don't clip", 5f, 9f),
}

/** How far a FLAC is fetched ahead: see [PlaybackSettings.losslessPreload]. */
@Serializable
enum class LosslessPreload(val label: String, val summary: String) {
    START("Off", "Songs ahead fetch only their first 10 seconds of FLAC, enough to start on it at once"),
    UNMETERED("Unmetered only", "On Wi-Fi, songs ahead fetch their FLAC as far as a YouTube song; on mobile data, the first 10 seconds"),
    ALWAYS("Always", "Songs ahead fetch their FLAC as far as a YouTube song, on any network"),
}

/** When Data saver is in use: see [PlaybackSettings.dataSaver] and [com.opentune.data.DataPolicy]. */
@Serializable
enum class DataSaver(val label: String, val summary: String) {
    OFF("Off", "Songs load ahead as usual on every connection"),
    MOBILE("On mobile data", "On mobile data, metered Wi-Fi or with Android's Data Saver on: a song loads at most 2 minutes ahead, stops loading soon after you pause, and less is readied ahead. Sound quality is unchanged"),
    ALWAYS("Always", "On every connection: a song loads at most 2 minutes ahead, stops loading soon after you pause, and less is readied ahead. Sound quality is unchanged"),
}

/** Whose recommendations pick the songs autoplay adds. Every song still plays from YouTube Music. */
@Serializable
enum class Recommender(val label: String, val summary: String) {
    YOUTUBE("YouTube Music", "YouTube Music's own radio for the last song"),
    SPOTIFY("Spotify", "Spotify's song radio, personalized when connected. Keeps Spotify's picks and order; no YouTube recommendation fallback"),
    JIOSAAVN("JioSaavn", "JioSaavn's picks after the last song, strong on Indian music, found on YouTube Music"),
}

/** How the player's back, play/pause and forward buttons look and move. */
@Serializable
enum class ControlStyle(val label: String, val summary: String) {
    BLOOM("Bloom", "Large bare glyphs; a soft light blooms behind each press and play folds into pause"),
    CAPSULE("Capsule", "Play stretches into a wide accent pill while it plays; the skips tilt as you tap"),
    ORBIT("Orbit", "Play sits inside the song's progress ring, with a comet of light circling while it plays"),
    MORPH("Morph", "A round button that ripples into a slowly turning wavy shape while it plays, with outlined glyphs"),
    ECHO("Echo", "An accent-coloured wavy play button that turns gently while playing"),
}

/**
 * How the dock tucks away while a page scrolls down, and comes back. Each
 * ends in a different shape and gets there a different way. A saved choice
 * that has since been dropped reads back as [MINIMIZE], the default.
 */
@Serializable
enum class DockMotion(val label: String, val summary: String) {
    MINIMIZE("Minimize", "Like iOS 26: the tabs shrink to the open one, with the song in a slim bar beside it"),
    CAPSULE("Capsule", "The tabs and the song gather into one small capsule in the middle"),
    SINK("Sink", "The tabs sink away into a blur and the song settles into their place"),
}

/** How a Canvas turns from the title down, so the title and controls over it read. */
@Serializable
enum class CanvasLook(val label: String, val summary: String) {
    TINT("Tint", "From the title down the Canvas fades into the song's own colour"),
    SHADE("Dark", "From the title down the Canvas fades to near black"),
    FROST("Frosted", "From the title down the Canvas blurs into frosted glass"),
    NONE("Plain", "Only a light darkening behind the controls"),
}

/** How sharp an animated cover plays: the largest picture and the most data a second it may use. */
@Serializable
enum class MotionQuality(val label: String, val maxPx: Int, val maxBitrate: Int) {
    LOW("Low", 768, 1_500_000),
    MEDIUM("Medium", 1080, 4_000_000),
    // Apple's sharpest are 2160 px square (up to about 15 Mbps) and 2048 × 2732 tall.
    HIGH("High", 2732, 16_000_000),
}

/** How synced lyrics move as the song plays. */
@Serializable
enum class SeekbarThickness(val label: String, val dp: Float) {
    THIN("Thin", 3f),
    REGULAR("Regular", 5f),
    THICK("Thick", 9f),
}

enum class SeekbarThumb(val label: String) {
    DOT("Dot"),
    LINE("Line"),
    TOUCH("While dragging"),
    NONE("None"),
}

enum class SeekbarColor(val label: String) {
    PLAIN("Plain"),
    ACCENT("Accent"),
    GRADIENT("Gradient"),
}

/** How the audio details from the quality label are laid out. */
enum class SignalPathStyle(val label: String) {
    DETAILS("Format details"),
    TIMELINE("Pipeline"),
}

enum class SeekbarTime(val label: String) {
    LEFT("Time left"),
    TOTAL("Length"),
    HIDDEN("Hidden"),
}

enum class LyricsAnimation(val label: String, val summary: String) {
    FLUID("Fluid", "The current line grows and the rest soften"),
    KARAOKE("Karaoke", "Words fill with a glow; lines stay still"),
    ZOOM("Focus zoom", "A big current line, the rest blurred away"),
    MINIMAL("Minimal", "Only the colour changes"),
}

/** Where lyrics can come from. */
@Serializable
enum class LyricsSource(val label: String, val summary: String) {
    LRC_RED("lrc.red", "Word-by-word lyrics filed by recording, as BitChord uses them first"),
    PAXSENIX("Paxsenix", "Apple Music's word-by-word lyrics, with duets and backing vocals"),
    LRCLIB("LRCLIB", "Community lyrics, line by line and sometimes word by word"),
    LYRICSPLUS("LyricsPlus", "Word-by-word lyrics from the servers behind YouLyPlus, as Echo Music uses them"),
    BETTERLYRICS("Better Lyrics", "Word-by-word lyrics from Better Lyrics, for songs its listeners have already looked up"),
    BETTERLYRICS_PORTATO("Better Lyrics Portato", "QQ Music's word-by-word karaoke timings, through Better Lyrics"),
    SIMPMUSIC("SimpMusic", "Community lyrics for YouTube songs, line by line and word by word"),
    KUGOU("KuGou", "Line-synced lyrics from KuGou's large catalogue, strong on Asian music"),
    NETEASE("NetEase", "Line-synced lyrics from NetEase Cloud Music, a large catalogue of every kind of music"),
    UNISON("Unison", "Better Lyrics' community lyrics, written and timed by its users, often word by word"),
    YOUTUBE_CAPTIONS("YouTube captions", "A music video's own hand-made subtitles, timed line by line to the video"),
    YOUTUBE_MUSIC("YouTube Music", "YouTube Music's own lyrics, as plain text"),
}

@Serializable
data class LyricsSourceEntry(val source: LyricsSource, val enabled: Boolean = true)

@Serializable
data class LyricsSettings(
    /** Tried in this order; the first with lyrics wins unless [preferWordSynced]. */
    val sources: List<LyricsSourceEntry> = DEFAULT_LYRICS_SOURCES,
    /** Keep looking past a line-synced match for word-by-word lyrics. */
    val preferWordSynced: Boolean = true,
    /** Per-song timing shift in ms, set from the player's "Lyrics offset". */
    val offsets: Map<String, Long> = emptyMap(),
    /** A line in Latin letters under each one in another script. */
    val romanize: Boolean = true,
    /** Lyrics are shown translated into this language, a line under each original; blank is off. */
    val translateTo: String = "",
    /** The language last picked for translation, offered first in the translate sheet. */
    val translateTarget: String = "",
    /** Per-song source picked from the player's "Lyrics source"; the others aren't asked first. */
    val chosen: Map<String, LyricsSource> = emptyMap(),
    /** The sung line and the next on the larger home-screen widgets. */
    val onWidgets: Boolean = false,
    /** A small pill over other apps with the sung line, while music plays and the app is in the background. */
    val floating: Boolean = false,
) {
    /**
     * The saved order, with any source added since appended at the end; lrc.red
     * and Paxsenix, the most exact of them, go in first when a saved order
     * hasn't met them yet.
     */
    val ordered: List<LyricsSourceEntry>
        get() {
            val missing = LyricsSource.entries.filter { s -> sources.none { it.source == s } }.map(::LyricsSourceEntry)
            val (front, back) = missing.partition { it.source == LyricsSource.LRC_RED || it.source == LyricsSource.PAXSENIX }
            return front + sources.distinctBy { it.source } + back
        }
}

val DEFAULT_LYRICS_SOURCES = LyricsSource.entries.map(::LyricsSourceEntry)

/**
 * The orbit and the room take turns. 8D and Space move the sound round
 * the listener's head; the room stands it in one placed spot. Both at
 * once fight over the same ear cues, so the settings themselves refuse
 * the pair — here, in one place every change passes through, not in
 * each screen that can flip either switch. Presets and imports obey
 * for free: an orbit preset (8D, 3D) turns the room off, every other
 * preset leaves the room exactly as it was, and a backup carrying both
 * comes in with one of them off. Reverb is not part of this: it rings
 * on the room's own tail, the room wins while it is on, and neither
 * turns the other off.
 *
 * Who wins is whoever was just switched on. When both arrive together
 * — a stored or imported state already carrying the pair — the room
 * wins: its placing is work the listener did by hand, the orbit is one
 * tap to bring back. The same goes for a state that somehow already
 * holds both: the next change settles it, for whichever side that
 * change touched, and for the room when it touched neither. Nothing
 * is ever switched back on here: turning the winner off leaves the
 * loser off, to be chosen again on purpose.
 */
fun reconcileOrbitAndRoom(old: SettingsState, new: SettingsState): SettingsState {
    val orbitOn = new.sound.eightD != EightD.OFF || new.sound.space != Space3DSpeed.OFF
    if (!orbitOn || !new.playback.room.enabled) return new
    val orbitArrived = old.sound.eightD == EightD.OFF && old.sound.space == Space3DSpeed.OFF
    val roomArrived = !old.playback.room.enabled
    val orbitTouched = new.sound.eightD != old.sound.eightD || new.sound.space != old.sound.space
    val roomTouched = new.playback.room != old.playback.room
    val orbitWins = when {
        // Just switched on, alone: the newest choice stands.
        orbitArrived && !roomArrived -> true
        // The room just arrived, alone or together with the orbit.
        roomArrived -> false
        // Both were already on: the side this change touched stands.
        orbitTouched && !roomTouched -> true
        else -> false
    }
    return if (orbitWins) {
        new.copy(playback = new.playback.copy(room = new.playback.room.copy(enabled = false)))
    } else {
        new.copy(sound = new.sound.copy(eightD = EightD.OFF, space = Space3DSpeed.OFF))
    }
}

/** Everything persisted, as one document: what's stored, exported and imported. */
@Serializable
data class SettingsState(
    val theme: ThemeSettings = ThemeSettings(),
    val sound: SoundSettings = SoundSettings(),
    val equalizer: EqualizerSettings = EqualizerSettings(),
    val playback: PlaybackSettings = PlaybackSettings(),
    val ui: InterfaceSettings = InterfaceSettings(),
    val library: LibrarySettings = LibrarySettings(),
    val lyrics: LyricsSettings = LyricsSettings(),
    /**
     * The order each list's songs were last sorted by, keyed by the page's own id (a
     * playlist's id or browse id, Liked, or the device's files), so a list opens as it
     * was left. Values are the order's name; a list with none opens in its first order.
     */
    val listOrders: Map<String, String> = emptyMap(),
    val recentSearches: List<String> = emptyList(),
    /** Searches made in Search's Add-ons tab, kept apart from the YouTube ones. */
    val recentAddonSearches: List<String> = emptyList(),
)

/** Accent choices offered when Material You is off. */
val SEED_COLORS = listOf(
    0xFFE53935.toInt(), // red
    0xFFFF6F00.toInt(), // amber
    0xFFFDD835.toInt(), // yellow
    0xFF43A047.toInt(), // green
    0xFF00897B.toInt(), // teal
    0xFF039BE5.toInt(), // sky
    0xFF3949AB.toInt(), // indigo
    0xFF8E24AA.toInt(), // purple
    0xFFD81B60.toInt(), // pink
    0xFF6D4C41.toInt(), // brown
)

/**
 * App-wide settings, stored as one JSON document in SharedPreferences and
 * exposed as StateFlows so the UI and the playback service (same process)
 * both react to changes. [init] runs from the Application.
 */
object AppSettings {
    private var prefs: SharedPreferences? = null
    private var connectivity: ConnectivityManager? = null
    private var audio: android.media.AudioManager? = null

    // coerceInputValues: a choice a later version dropped reads back as that setting's default
    // instead of failing the whole file.
    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; coerceInputValues = true }

    private val _state = MutableStateFlow(SettingsState())
    val state: StateFlow<SettingsState> = _state.asStateFlow()

    private val _theme = MutableStateFlow(ThemeSettings())
    val theme: StateFlow<ThemeSettings> = _theme.asStateFlow()
    private val _sound = MutableStateFlow(SoundSettings())
    val sound: StateFlow<SoundSettings> = _sound.asStateFlow()
    private val _equalizer = MutableStateFlow(EqualizerSettings())
    val equalizer: StateFlow<EqualizerSettings> = _equalizer.asStateFlow()
    private val _playback = MutableStateFlow(PlaybackSettings())
    val playback: StateFlow<PlaybackSettings> = _playback.asStateFlow()
    private val _ui = MutableStateFlow(InterfaceSettings())
    val ui: StateFlow<InterfaceSettings> = _ui.asStateFlow()
    private val _library = MutableStateFlow(LibrarySettings())
    val library: StateFlow<LibrarySettings> = _library.asStateFlow()
    private val _lyrics = MutableStateFlow(LyricsSettings())
    val lyrics: StateFlow<LyricsSettings> = _lyrics.asStateFlow()
    private val _recentSearches = MutableStateFlow<List<String>>(emptyList())
    val recentSearches: StateFlow<List<String>> = _recentSearches.asStateFlow()
    private val _recentAddonSearches = MutableStateFlow<List<String>>(emptyList())
    val recentAddonSearches: StateFlow<List<String>> = _recentAddonSearches.asStateFlow()

    /** Read by StreamResolver on every resolve: the ceiling for the network in use. */
    val effectiveAudioQuality: AudioQuality
        get() = _playback.value.let { if (onMeteredNetwork()) it.mobileQuality else it.wifiQuality }

    /**
     * The answers of [isOnline] and [onMeteredNetwork], kept for [NETWORK_ANSWER_MS]: each is a
     * few calls into Android's connectivity service, and a queue of downloaded songs asked them
     * for every song as it was built, which froze the screen for seconds on a long playlist.
     */
    private class NetworkAnswer(val value: Boolean, val at: Long)
    @Volatile private var onlineAnswer: NetworkAnswer? = null
    @Volatile private var meteredAnswer: NetworkAnswer? = null
    private const val NETWORK_ANSWER_MS = 2_000L

    private inline fun remembered(get: () -> NetworkAnswer?, set: (NetworkAnswer) -> Unit, ask: () -> Boolean): Boolean {
        val now = System.nanoTime() / 1_000_000
        get()?.let { if (now - it.at in 0 until NETWORK_ANSWER_MS) return it.value }
        return ask().also { set(NetworkAnswer(it, now)) }
    }

    /** Whether the phone has a working internet connection right now. */
    fun isOnline(): Boolean = remembered({ onlineAnswer }, { onlineAnswer = it }, ::askOnline)

    private fun askOnline(): Boolean {
        val cm = connectivity ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    /**
     * Whether sound goes to the phone's own speaker: no headphones, Bluetooth audio, USB,
     * HDMI, dock or line output is connected. Android routes media to any of those as
     * soon as it appears.
     */
    fun onPhoneSpeaker(): Boolean {
        val outputs = audio?.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS) ?: return false
        // What GET_DEVICES_OUTPUTS lists are all outputs: no isSink check needed.
        return outputs.none { it.type in com.opentune.playback.AudioOutputs.EXTERNAL }
    }

    /** On mobile data or another metered network; Wi-Fi under a VPN counts as Wi-Fi. */
    fun onMeteredNetwork(): Boolean = remembered({ meteredAnswer }, { meteredAnswer = it }, ::askMetered)

    /** Whether the connection there is now is Wi-Fi or the like; null with none, where [onMeteredNetwork] says no as well. */
    fun unmeteredNow(): Boolean? {
        val cm = connectivity ?: return true
        cm.getNetworkCapabilities(cm.activeNetwork) ?: return null
        return com.opentune.data.UnmeteredNetwork.available(cm)
    }

    /**
     * On mobile data, for the settings that say "on Wi-Fi only": Wi-Fi counts whatever Android makes
     * of it, a hotspot or one marked metered too, as for downloads. No with no connection at all.
     */
    fun offWifi(): Boolean {
        val cm = connectivity ?: return false
        cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return !com.opentune.data.UnmeteredNetwork.onWifi(cm)
    }

    private fun askMetered(): Boolean {
        val cm = connectivity ?: return false
        cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return !com.opentune.data.UnmeteredNetwork.available(cm)
    }

    /** The lowest video bitrate worth sustaining, in kbps: below it a picture is not worth its stalls. */
    private const val VIDEO_CEILING_MIN_KBPS = 400

    /** The highest video bitrate a connection is ever asked to sustain, in kbps. */
    private const val VIDEO_CEILING_MAX_KBPS = 12_000

    /** The video bitrate assumed when a metered connection publishes no estimate, in kbps. */
    private const val VIDEO_CEILING_FALLBACK_KBPS = 2_500

    /**
     * The video bitrate the current connection can be asked to sustain, in
     * kbps: the link's own downstream estimate, discounted by a third, so a
     * music video starts at a size the network can actually feed. When the
     * system publishes no estimate, an unmetered link is trusted without a
     * ceiling and a metered one gets the conservative fallback.
     */
    fun videoCeilingKbps(): Int {
        val cm = connectivity ?: return VIDEO_CEILING_FALLBACK_KBPS
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return VIDEO_CEILING_FALLBACK_KBPS
        val downstream = if (android.os.Build.VERSION.SDK_INT >= 29) caps.linkDownstreamBandwidthKbps else 0
        if (downstream > 0) return (downstream * 7 / 10).coerceIn(VIDEO_CEILING_MIN_KBPS, VIDEO_CEILING_MAX_KBPS)
        return if (com.opentune.data.UnmeteredNetwork.available(cm)) Int.MAX_VALUE else VIDEO_CEILING_FALLBACK_KBPS
    }

    fun init(context: Context) {
        // A change still waiting to be written goes to the store it was made against first.
        flush()
        val p = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        prefs = p
        connectivity = context.getSystemService(ConnectivityManager::class.java)
        audio = context.getSystemService(android.media.AudioManager::class.java)
        val saved = p.getString(K_STATE, null)?.let { runCatching { json.parseToJsonElement(it) }.getOrNull() }
        val migrated = saved?.let(::migrateGlassStyle)
        val stored = migrated?.let { runCatching { json.decodeFromJsonElement(SettingsState.serializer(), it) }.getOrNull() }
        // The oldest version kept the searches under a key of their own, never written since.
        p.getString(K_LEGACY_SEARCHES, null)?.split('\u001F')?.let { old ->
            if (old.any(::holdsLink)) p.edit().putString(K_LEGACY_SEARCHES, old.filterNot(::holdsLink).joinToString("\u001F")).apply()
        }
        // A state saved before the orbit and the room took turns may
        // carry both; it loads settled, the room standing.
        val loaded = stored ?: migrateLegacy(p)
        publish(reconcileOrbitAndRoom(SettingsState(), loaded))
        // Moved to the new glass style: written back at once, so it's moved only this once
        // and a later choice of the old default (now Frosted) is kept. So is a state an earlier
        // version saved with a link among its recent searches, now without it.
        if (stored != null && (migrated !== saved || loaded.withoutLinks() !== loaded)) {
            dirty.set(true)
            persistJob = persistScope.launch { persistNow() }
        }
    }

    private fun publish(stored: SettingsState) {
        // Curves saved by the seven-band equalizer are redrawn on fifteen bands.
        val fifteen = if (stored.equalizer.bands.size == EQ_BANDS_HZ.size) stored
        else stored.copy(equalizer = stored.equalizer.copy(bands = resampleBands(stored.equalizer.bands)))
        // However they came (saved by an earlier version, or from a backup), no link stays among
        // the recent searches. Looked through only when they changed: a slider's drag comes here too.
        val before = _state.value
        val s = if (fifteen.recentSearches === before.recentSearches && fifteen.recentAddonSearches === before.recentAddonSearches) fifteen
        else fifteen.withoutLinks()
        _state.value = s
        _theme.value = s.theme
        _sound.value = s.sound
        _equalizer.value = s.equalizer
        _playback.value = s.playback
        _ui.value = s.ui
        _library.value = s.library
        _lyrics.value = s.lyrics
        _recentSearches.value = s.recentSearches
        _recentAddonSearches.value = s.recentAddonSearches
    }

    // Settings arrive in bursts — a slider drag fires dozens of updates a
    // second — so a change is published at once (the UI and the sound effects
    // stay live) but the document is written out on a short delay, once the
    // burst settles, instead of the whole document being serialized and
    // stored on every single tick.
    // The write runs off the main thread, and flush() (called when the app goes to the
    // background, see Core.flush) writes a pending change at once, so a setting changed
    // just before the app is closed isn't lost with the delay.
    private val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var persistJob: Job? = null
    private val dirty = java.util.concurrent.atomic.AtomicBoolean(false)

    // One lock for update and persist: a transform and the document
    // written for it can never interleave with another writer, so a
    // toggle cannot be dropped by a concurrent update or reverted by
    // a stale document landing last.
    private val stateLock = Any()

    private fun persistNow() {
        val snapshot = synchronized(stateLock) {
            if (!dirty.getAndSet(false)) return
            _state.value
        }
        val p = prefs ?: return
        p.edit { putString(K_STATE, json.encodeToString(SettingsState.serializer(), snapshot)) }
    }

    /** Writes a change still waiting on the delay. */
    fun flush() {
        persistJob?.cancel()
        persistNow()
    }

    private fun update(transform: (SettingsState) -> SettingsState) {
        synchronized(stateLock) {
            // Every change — a switch, a preset, an import — settles the
            // orbit against the room here, against what stood before it.
            publish(reconcileOrbitAndRoom(_state.value, transform(_state.value)))
            dirty.set(true)
        }
        persistJob?.cancel()
        persistJob = persistScope.launch {
            delay(600)
            persistNow()
        }
    }

    fun updateTheme(t: (ThemeSettings) -> ThemeSettings) = update { it.copy(theme = t(it.theme)) }
    fun updateSound(t: (SoundSettings) -> SoundSettings) = update { it.copy(sound = t(it.sound)) }
    fun updateEqualizer(t: (EqualizerSettings) -> EqualizerSettings) = update { it.copy(equalizer = t(it.equalizer)) }
    fun updatePlayback(t: (PlaybackSettings) -> PlaybackSettings) = update { it.copy(playback = t(it.playback)) }
    fun updateUi(t: (InterfaceSettings) -> InterfaceSettings) = update { it.copy(ui = t(it.ui)) }
    /** A change that spans more than one group of settings, made at once. */
    fun updateAll(t: (SettingsState) -> SettingsState) = update(t)
    fun updateLibrary(t: (LibrarySettings) -> LibrarySettings) = update { it.copy(library = t(it.library)) }
    fun updateLyrics(t: (LyricsSettings) -> LyricsSettings) = update { it.copy(lyrics = t(it.lyrics)) }

    /** Sets [videoId]'s lyrics offset; 0 clears it, unless [keepZero] (a 0 that overrides the automatic shift). */
    fun setLyricsOffset(videoId: String, ms: Long, keepZero: Boolean = false) = updateLyrics { l ->
        l.copy(offsets = if (ms == 0L && !keepZero) l.offsets - videoId else (l.offsets + (videoId to ms)).entries.toList().takeLast(500).associate { it.toPair() })
    }

    /** Pins [videoId]'s lyrics to [source]; null goes back to the usual order. */
    fun setLyricsSource(videoId: String, source: LyricsSource?) = updateLyrics { l ->
        l.copy(chosen = if (source == null) l.chosen - videoId else (l.chosen - videoId + (videoId to source)).entries.toList().takeLast(500).associate { it.toPair() })
    }

    fun setAutoplay(enabled: Boolean) = updatePlayback { it.copy(autoplay = enabled) }

    /** The order saved for the list under [key], or null until one is chosen. */
    fun listOrder(key: String): String? = _state.value.listOrders[key]

    /** Saves [order] as the order the list under [key] opens in, from now on. */
    fun setListOrder(key: String, order: String) = update { s -> s.copy(listOrders = s.listOrders + (key to order)) }

    fun addRecentSearch(query: String) {
        if (holdsLink(query)) return
        update { s -> s.copy(recentSearches = (listOf(query) + s.recentSearches.filterNot { it.equals(query, true) }).take(MAX_RECENT)) }
    }

    /**
     * Whether [text] holds a web address, with its scheme or typed without ("example.com/feed?key=…",
     * "192.168.1.10:8080/feed"), or a login for one ("name:password@example.com"). One searched for
     * isn't kept as a recent search, nor so in a backup: a private feed's link can hold its access
     * key. A search that only looks like one ("will.i.am/…") isn't kept either: that costs less.
     * Nor is a text too long to be a search, which could take these patterns a while to go through.
     */
    internal fun holdsLink(text: String): Boolean = text.length > MAX_SEARCH_CHARS || LINKS.any { it.containsMatchIn(text) }

    private const val MAX_SEARCH_CHARS = 500

    private const val HOST_CHAR = """[\p{L}\p{M}\p{N}_-]"""

    private val LINKS = listOf(
        // A scheme, or a percent-encoded slash (encoded twice, too): no search has one.
        """://|%(?:25)*2F""",
        // A host, and something after it: a name with dots ending in letters, an IPv4 address…
        """(?:(?:$HOST_CHAR+\.)+\p{L}(?:$HOST_CHAR)+|(?:\d{1,3}\.){3}\d{1,3})\.?(?::\d+)?[/?#]\S""",
        // …localhost, any name with a letter in it and a port, or an IPv6 address in its brackets.
        """(?:localhost(?::\d+)?|\p{L}$HOST_CHAR*:\d{2,5}|\[[0-9a-fA-F:.]+\](?::\d+)?)[/?#]\S""",
        // Whatever the host looks like: a query, and a login.
        """\?\S+=\S""",
        """\S:\S*@\S|\S@\S+/\S""",
    ).map { Regex(it, RegexOption.IGNORE_CASE) }

    /** This state without the links among its recent searches; itself when there are none. */
    private fun SettingsState.withoutLinks(): SettingsState =
        if (recentSearches.none(::holdsLink) && recentAddonSearches.none(::holdsLink)) this
        else copy(recentSearches = recentSearches.filterNot(::holdsLink), recentAddonSearches = recentAddonSearches.filterNot(::holdsLink))

    fun removeRecentSearch(query: String) = update { it.copy(recentSearches = it.recentSearches - query) }

    fun clearRecentSearches() = update { it.copy(recentSearches = emptyList()) }

    fun addRecentAddonSearch(query: String) {
        if (holdsLink(query)) return
        update { s -> s.copy(recentAddonSearches = (listOf(query) + s.recentAddonSearches.filterNot { it.equals(query, true) }).take(MAX_RECENT)) }
    }

    fun removeRecentAddonSearch(query: String) = update { it.copy(recentAddonSearches = it.recentAddonSearches - query) }

    fun clearRecentAddonSearches() = update { it.copy(recentAddonSearches = emptyList()) }

    fun exportJson(): JsonElement = json.encodeToJsonElement(SettingsState.serializer(), _state.value)

    fun importJson(element: JsonElement) = readImport(element)()

    /** Reads [element] now (throwing if it isn't valid) and returns what applies it, for an import checked whole first. */
    internal fun readImport(element: JsonElement): () -> Unit {
        // A backup made before the glass styles were renamed moves to the new default as an update would.
        val s = json.decodeFromJsonElement(SettingsState.serializer(), migrateGlassStyle(element))
        return { update { s } }
    }

    /** Settings saved by the previous version, one key per value. */
    private fun migrateLegacy(p: SharedPreferences): SettingsState {
        fun <E : Enum<E>> enumOf(values: Array<E>, name: String?, default: E): E =
            values.firstOrNull { it.name == name } ?: default
        if (!p.contains("theme_mode")) return SettingsState()
        return SettingsState(
            theme = ThemeSettings(
                mode = enumOf(ThemeMode.entries.toTypedArray(), p.getString("theme_mode", null), ThemeMode.SYSTEM),
                dynamicColor = p.getBoolean("dynamic_color", false),
                seedColor = p.getInt("seed_color", SEED_COLORS.first()),
                paletteStyle = PaletteStyleOption.fromSaved(p.getString("palette_style", null)),
                pureBlack = p.getBoolean("pure_black", true),
                colorFromArtwork = p.getBoolean("color_from_artwork", true),
                playerBackground = enumOf(PlayerBackground.entries.toTypedArray(), p.getString("player_background", null), PlayerBackground.BLUR),
            ),
            sound = SoundSettings(
                speed = p.getFloat("sound_speed", 1f),
                pitch = p.getFloat("sound_pitch", 1f),
                reverb = enumOf(ReverbLevel.entries.toTypedArray(), p.getString("sound_reverb", null), ReverbLevel.OFF),
                bassBoost = p.getInt("sound_bass", 0),
            ),
            playback = PlaybackSettings(autoplay = p.getBoolean("autoplay", true)),
            recentSearches = p.getString(K_LEGACY_SEARCHES, null)?.split('\u001F')?.filter { it.isNotBlank() }.orEmpty(),
        )
    }

    private const val MAX_RECENT = 12
    private const val K_LEGACY_SEARCHES = "recent_searches"
    private const val K_STATE = "state_v2"
}



/**
 * Settings as saved, with the glass style moved to the new default, [GlassStyle.WEB] (Liquid
 * Glass), where it was saved before the styles changed. Then Liquid (now [GlassStyle.LIQUID],
 * shown as Frosted) was the default, and with every default written out there's no telling
 * whether it was picked; every other style saved then has since been dropped. So whatever was
 * saved then is moved, once. Saved settings that carry [InterfaceSettings.glassStyleVersion]
 * were saved since, and come back as they are (the same object), as does anything that isn't
 * settings at all. Nothing else in them is touched.
 */
fun migrateGlassStyle(saved: JsonElement): JsonElement {
    val root = saved as? JsonObject ?: return saved
    val ui = root["ui"] as? JsonObject ?: return saved
    if ("glassStyleVersion" in ui) return saved
    val movedUi = buildMap {
        putAll(ui)
        if ("glassStyle" in ui) put("glassStyle", JsonPrimitive(GlassStyle.WEB.name))
        put("glassStyleVersion", JsonPrimitive(GLASS_STYLE_VERSION))
    }
    return JsonObject(root + ("ui" to JsonObject(movedUi)))
}

/** The settings the Material look changes, kept so turning it off gives them back as they were. */
@Serializable
data class MaterialSwitches(
    val reduceBlur: Boolean,
    val frostedTopEdge: Boolean,
    val coverGlow: Boolean,
    val solidSystemBars: Boolean,
    val sheetStyle: SheetStyle,
    val listBackground: ListBackground,
    val pageButtons: PageButtons,
    val dynamicColor: Boolean,
    val colorFromArtwork: Boolean,
    /** Saved before the Material look set the wavy seek bar; absent in older saves, where it was off. */
    val wavySeekbar: Boolean = false,
    /** Saved before the Material look gave dark theme its tinted surfaces; absent in older saves, the default (on). */
    val pureBlack: Boolean = true,
)

/**
 * [s] with the Material look turned [on] or off. On: solid fills instead of glass and blur, no
 * frosted top edge or glow under the cover, solid system bars, sheets in the app's theme, plain
 * page backgrounds, filled page buttons, the wavy seek bar (not in Lite mode), dark theme's
 * tinted surfaces in place of pure black, and Material You's wallpaper colours throughout (the
 * playing song's artwork no longer re-colours the app). The app draws Material 3 Expressive's
 * shapes, colour and motion while it's on. Off: each of those back as it was.
 */
fun materialLookApplied(s: SettingsState, on: Boolean): SettingsState {
    val ui = s.ui
    val theme = s.theme
    if (on) {
        if (ui.materialLook) return s
        val kept = MaterialSwitches(
            reduceBlur = ui.reduceBlur, frostedTopEdge = ui.frostedTopEdge, coverGlow = ui.coverGlow,
            solidSystemBars = ui.solidSystemBars, sheetStyle = ui.sheetStyle, listBackground = ui.listBackground,
            pageButtons = ui.pageButtons, dynamicColor = theme.dynamicColor, colorFromArtwork = theme.colorFromArtwork,
            wavySeekbar = ui.wavySeekbar, pureBlack = theme.pureBlack,
        )
        return s.copy(
            // Dark theme's surfaces tinted with the scheme's colour, as Material 3 Expressive's are,
            // rather than pure black with grey cards.
            theme = theme.copy(dynamicColor = true, colorFromArtwork = false, pureBlack = false),
            ui = ui.copy(
                materialLook = true, materialSnapshot = kept,
                reduceBlur = true, frostedTopEdge = false, coverGlow = false, solidSystemBars = true,
                sheetStyle = SheetStyle.THEME, listBackground = ListBackground.PLAIN, pageButtons = PageButtons.ACCENT,
                // Material 3 Expressive's wavy progress, unless Lite mode has motion pared back.
                wavySeekbar = ui.wavySeekbar || !ui.liteMode,
            ),
        )
    }
    val kept = ui.materialSnapshot ?: return s.copy(ui = ui.copy(materialLook = false))
    return s.copy(
        theme = theme.copy(dynamicColor = kept.dynamicColor, colorFromArtwork = kept.colorFromArtwork, pureBlack = kept.pureBlack),
        ui = ui.copy(
            materialLook = false, materialSnapshot = null,
            reduceBlur = kept.reduceBlur, frostedTopEdge = kept.frostedTopEdge, coverGlow = kept.coverGlow,
            solidSystemBars = kept.solidSystemBars, sheetStyle = kept.sheetStyle, listBackground = kept.listBackground,
            pageButtons = kept.pageButtons, wavySeekbar = kept.wavySeekbar,
        ),
    )
}

/** [ui] as Lite mode sets it ([on]) or as it's set without it. */
/** The switches Lite mode turns off, kept so turning it off gives them back as they were. */
@Serializable
data class LiteSwitches(
    val reduceBlur: Boolean,
    val frostedTopEdge: Boolean,
    val coverGlow: Boolean,
    val movingCover: Boolean,
    val homeMovingCovers: Boolean,
    val blurLyrics: Boolean,
    val wavySeekbar: Boolean,
    val openingAnimation: Boolean,
    val animatedCovers: Boolean,
    val spotifyCanvas: Boolean,
    // Null in one saved before these were among them: left as they are then.
    val seekbarWaveform: Boolean? = null,
    val stillBackdrops: Boolean? = null,
)

fun liteModeApplied(ui: InterfaceSettings, on: Boolean): InterfaceSettings {
    return if (on) ui.copy(
        liteMode = true,
        liteSnapshot = ui.liteSnapshot ?: LiteSwitches(
            reduceBlur = ui.reduceBlur, frostedTopEdge = ui.frostedTopEdge, coverGlow = ui.coverGlow,
            movingCover = ui.movingCover, homeMovingCovers = ui.homeMovingCovers, blurLyrics = ui.blurLyrics,
            wavySeekbar = ui.wavySeekbar, openingAnimation = ui.openingAnimation,
            animatedCovers = ui.animatedCovers, spotifyCanvas = ui.spotifyCanvas,
            seekbarWaveform = ui.seekbarWaveform, stillBackdrops = ui.stillBackdrops,
        ),
        seekbarWaveform = false, stillBackdrops = true,
        reduceBlur = true, frostedTopEdge = false, coverGlow = false,
        movingCover = false, homeMovingCovers = false, blurLyrics = false, wavySeekbar = false, openingAnimation = false,
        animatedCovers = false, spotifyCanvas = false,
    ) else {
        val s = ui.liteSnapshot
        if (s != null) ui.copy(
            liteMode = false, liteSnapshot = null,
            reduceBlur = s.reduceBlur, frostedTopEdge = s.frostedTopEdge, coverGlow = s.coverGlow,
            movingCover = s.movingCover, homeMovingCovers = s.homeMovingCovers, blurLyrics = s.blurLyrics,
            wavySeekbar = s.wavySeekbar, openingAnimation = s.openingAnimation,
            animatedCovers = s.animatedCovers, spotifyCanvas = s.spotifyCanvas,
            seekbarWaveform = s.seekbarWaveform ?: ui.seekbarWaveform, stillBackdrops = s.stillBackdrops ?: ui.stillBackdrops,
        ) else if (ui.liteMode) {
            // Lite was turned on before snapshots existed: the defaults are all there is to go back to.
            val d = InterfaceSettings()
            ui.copy(
                liteMode = false, reduceBlur = d.reduceBlur, frostedTopEdge = d.frostedTopEdge, coverGlow = d.coverGlow,
                movingCover = d.movingCover, homeMovingCovers = d.homeMovingCovers, blurLyrics = d.blurLyrics,
                wavySeekbar = d.wavySeekbar, openingAnimation = d.openingAnimation,
                animatedCovers = d.animatedCovers, spotifyCanvas = d.spotifyCanvas,
            )
        } else ui.copy(liteMode = false)
    }
}
