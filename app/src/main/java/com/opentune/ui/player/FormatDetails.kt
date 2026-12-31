package com.opentune.ui.player

import com.opentune.ui.theme.AppShapes

import android.content.ClipData
import android.media.AudioManager
import android.provider.OpenableColumns
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import com.opentune.ui.theme.Icon
import androidx.compose.material3.MaterialTheme
import com.opentune.ui.theme.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.opentune.data.NerdStats
import com.opentune.data.local.LocalMusic
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.bitPerfectMode
import com.opentune.playback.AudioFormatInfo
import com.opentune.playback.BitPerfectUsb
import com.opentune.playback.SpectralCheck
import com.opentune.playback.SpectralDecoder
import com.opentune.ui.components.FloatingCard
import com.opentune.ui.components.SheetButton
import com.opentune.ui.components.SheetTone
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.res.vectorResource
import com.opentune.ui.theme.AppIcons

/**
 * The audio details as cards: the format the song is in, where it's going and
 * how (exclusive and bit-perfect, or through Android's mixer), and where it
 * came from. The pipeline view is a tap away at the foot.
 */
@Composable
internal fun FormatDetailsDialog(song: Song?, format: AudioFormatInfo?, onDismiss: () -> Unit, onPipeline: () -> Unit) {
    val context = LocalContext.current
    val am = remember { context.getSystemService(AudioManager::class.java) }
    val source by NerdStats.playbackSource.collectAsState()
    val addons by com.opentune.data.addons.AddonStore.addons.collectAsState()
    // The names the provider may be badged for: only AerTune itself, proven by its origin.
    val officialNames = remember(addons) { addons.filter { com.opentune.data.addons.FirstPartyAddonAuth.isAerTune(it.base) }.map { it.manifest.name }.toSet() }
    val pipe by NerdStats.pipeline.collectAsState()
    val pb by AppSettings.playback.collectAsState()
    val bitPerfect by BitPerfectUsb.status.collectAsState()
    val direct by com.opentune.playback.nativeout.UsbDirect.status.collectAsState()
    val device = rememberOutputDeviceName()
    val route = rememberOutputRoute()
    val mixerRate = am?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull()

    val lossless = isHighestQuality(source, format)
    val bits = format?.bitDepth ?: source?.bits
    val rate = format?.sampleRateHz ?: source?.sampleRate
    val measured by com.opentune.playback.MeasuredBitrate.kbps.collectAsState()
    val kbps = com.opentune.playback.bestKbps(format, measured, source?.kbps)
    val channels = format?.channels
    val trackRate = pipe.outputSampleRateHz ?: rate
    val dolby = com.opentune.playback.dolbyName(format)
    val quality = when {
        dolby != null -> dolby.uppercase(java.util.Locale.ROOT)
        lossless && (bits ?: 0) >= 24 -> "HI-RES LOSSLESS"
        lossless -> "LOSSLESS"
        (kbps ?: 0) >= 256 -> "HIGH QUALITY"
        format == null -> "WAITING FOR THE STREAM"
        else -> "STANDARD QUALITY"
    }
    // A song from this phone's music: its size and where it lives.
    val local = song?.videoId?.takeIf { it.startsWith(LocalMusic.PREFIX) }?.let(LocalMusic::contentUri)
    // The spectral verdict on a downloaded lossless file: clean, suspect,
    // or an upscaled lossy file in a FLAC coat. Decoded off-thread.
    val downloaded = remember(song?.videoId) { song?.videoId?.let { com.opentune.data.download.Downloads.fileFor(it) } }
    val spectral by produceState<SpectralCheck.Report?>(null, downloaded, lossless) {
        value = if (lossless && downloaded != null) SpectralDecoder.check(downloaded) else null
    }
    // The other downloaded copy of this song, when one exists: the A/B
    // comparison lives where the question is asked, one tap, no picking.
    // Over every download's title, so off the main thread.
    val otherCopy = produceState<java.io.File?>(null, song?.videoId, song?.title) {
        value = withContext(Dispatchers.Default) {
            val title = song?.title?.let { com.opentune.data.library.Duplicates.normalize(it) }
            // Chapters of different books share a title; so can a chapter and a song.
            if (title == null || com.opentune.data.download.spokenDownload(song.videoId)) null
            else com.opentune.data.download.Downloads.entries.value.values
                .filter { entry ->
                    entry.song.videoId != song?.videoId && !com.opentune.data.download.isSpoken(entry) &&
                            com.opentune.data.library.Duplicates.normalize(entry.song.title) == title
                }.firstNotNullOfOrNull { entry -> com.opentune.data.download.Downloads.fileFor(entry.song.videoId)?.takeIf { it != downloaded } }
        }
    }.value
    var compareVerdict by remember(song?.videoId) { mutableStateOf<String?>(null) }
    var comparing by remember(song?.videoId) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val size by produceState<Long?>(null, local) {
        value = local?.let { uri ->
            withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c -> if (c.moveToFirst()) c.getLong(0) else null }
                }.getOrNull()
            }
        }
    }

    FloatingCard(
        onDismiss = onDismiss,
        expandable = true,
        startExpanded = false,
        fullFraction = 1f,
        header = {
            Row(Modifier.padding(start = 8.dp, end = 8.dp, top = 6.dp, bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(52.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center,
                ) { Icon(ImageVector.vectorResource(if (dolby != null) AppIcons.Dolby else AppIcons.GraphicEq), null, Modifier.size(28.dp), tint = MaterialTheme.colorScheme.primary) }
                Spacer(Modifier.width(14.dp))
                Column {
                    Text("Audio Format Details", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text(quality, style = MaterialTheme.typography.labelLarge.copy(letterSpacing = 0.8.sp), fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary)
                }
            }
        },
        actions = {
            Box(Modifier.weight(1f)) { SheetButton("Pipeline view", onClick = onPipeline, tone = SheetTone.Neutral, icon = ImageVector.vectorResource(AppIcons.Timeline)) }
            Box(Modifier.weight(1f)) { SheetButton("Close", onClick = onDismiss, tone = SheetTone.Primary, closes = true) }
        },
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (song != null) DetailsCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(ImageVector.vectorResource(AppIcons.MusicNote), null, Modifier.size(26.dp), tint = MaterialTheme.colorScheme.primary)
                    Column(Modifier.padding(start = 14.dp)) {
                        Text(song.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(song.artist, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            DetailsCard("Audio specifications") {
                DetailRow(ImageVector.vectorResource(AppIcons.AudioFile), "Codec / Format", format?.codec ?: "—")
                DetailRow(ImageVector.vectorResource(AppIcons.GraphicEq), "Resolution", listOfNotNull(bits?.takeIf { lossless }?.let { "$it-bit" }, rate?.let(::kiloHertz)).joinToString(" • ").ifEmpty { "—" })
                if (lossless && downloaded != null) {
                    DetailRow(ImageVector.vectorResource(AppIcons.GraphicEq), "Spectral Check", when (spectral?.grade) {
                        SpectralCheck.Grade.CLEAN -> "Clean · ${(spectral!!.cutoffHz / 100) / 10.0} kHz"
                        SpectralCheck.Grade.SUSPECT -> "Suspect · ${(spectral!!.cutoffHz / 100) / 10.0} kHz"
                        SpectralCheck.Grade.UPSCALED -> "Upscaled lossy · ${(spectral!!.cutoffHz / 100) / 10.0} kHz"
                        SpectralCheck.Grade.INCONCLUSIVE -> "Inconclusive"
                        null -> "Checking…"
                    })
                }
                DetailRow(ImageVector.vectorResource(AppIcons.GraphicEq), "Spatial Audio", when (
                    com.opentune.playback.SpatialCheck.state(context, channels ?: 2, rate ?: 48_000)
                ) {
                    com.opentune.playback.SpatialCheck.State.ACTIVE -> "On"
                    com.opentune.playback.SpatialCheck.State.SYSTEM_OFF -> "Off in system settings"
                    com.opentune.playback.SpatialCheck.State.UNAVAILABLE -> "Not available on this output"
                })
                if (downloaded != null && otherCopy != null) {
                    Box(Modifier.clickable(enabled = !comparing) {
                        comparing = true
                        scope.launch {
                            compareVerdict = SpectralDecoder.compare(downloaded, otherCopy)?.second
                                ?: "Could not compare these copies"
                            comparing = false
                        }
                    }) {
                        DetailRow(
                            ImageVector.vectorResource(AppIcons.GraphicEq), "Compare copies",
                            compareVerdict ?: if (comparing) "Comparing…" else "Tap to compare",
                        )
                    }
                }
                DetailRow(ImageVector.vectorResource(AppIcons.Speed), "Bitrate", kbps?.takeIf { it > 0 }?.let { com.opentune.i18n.Tr.f("{0} kbps", it) } ?: "—")
                DetailRow(ImageVector.vectorResource(AppIcons.CheckCircle), "Channels", when (channels) {
                    null -> "—"
                    1 -> "Mono (1 Channel)"
                    2 -> "Stereo (2 Channels)"
                    else -> com.opentune.i18n.Tr.f("{0} Channels", channels)
                })
            }
            DetailsCard("Output & routing") {
                DetailRow(if (route == OutputRoute.PHONE) ImageVector.vectorResource(AppIcons.VolumeUp) else route.icon, "Active Device", device)
                DetailRow(ImageVector.vectorResource(AppIcons.Speed), "Hi-Fi Mode", when (val bp = bitPerfect) {
                    is BitPerfectUsb.Status.Active -> com.opentune.i18n.Tr.f("Exclusive USB · {0}", bp.format.ifEmpty { "${bp.bits}-bit" })
                    is BitPerfectUsb.Status.NoMatch -> com.opentune.i18n.Tr.f("On · DAC has no bit-perfect {0}", kiloHertz(bp.sampleRate))
                    BitPerfectUsb.Status.NoDac -> "On · waiting for a USB DAC"
                    BitPerfectUsb.Status.Unsupported -> "Needs Android 14"
                    // Off here can still mean a bit-perfect path is chosen and this track fell back to
                    // Android's mixer: said why, not "off", so it isn't mistaken for the setting.
                    BitPerfectUsb.Status.Off -> when (pb.bitPerfectMode) {
                        com.opentune.data.settings.BitPerfectOutput.OFF ->
                            if (BitPerfectUsb.supported && route == OutputRoute.USB) "Supported on device · off" else "Off"
                        com.opentune.data.settings.BitPerfectOutput.USB_DIRECT -> when (val d = direct) {
                            com.opentune.playback.nativeout.UsbDirect.Status.NoDac -> "On · waiting for a USB DAC"
                            is com.opentune.playback.nativeout.UsbDirect.Status.NeedsPermission -> "On · allow NepTune to use the DAC"
                            is com.opentune.playback.nativeout.UsbDirect.Status.Failed -> com.opentune.i18n.Tr.f("On · not in use: {0}", d.why)
                            else -> "On · this track went through Android"
                        }
                        else -> "On · this track went through Android"
                    }
                })
                DetailRow(ImageVector.vectorResource(AppIcons.Info), "Signal Path", when {
                    bitPerfect is BitPerfectUsb.Status.Active -> com.opentune.i18n.Tr.f("Direct bit-perfect ({0})", kiloHertz((bitPerfect as BitPerfectUsb.Status.Active).sampleRate))
                    trackRate != null && mixerRate != null && trackRate != mixerRate -> com.opentune.i18n.Tr.f("Resampled by Android to {0}", kiloHertz(mixerRate))
                    trackRate != null -> com.opentune.i18n.Tr.f("Native rate ({0})", kiloHertz(trackRate))
                    else -> "—"
                })
                DetailRow(ImageVector.vectorResource(AppIcons.GraphicEq), "Output Format", pipe.outputEncoding ?: if (pb.floatOutput) "Float32" else "16-bit PCM")
            }
            DetailsCard("Source & storage") {
                val provider = when {
                    local != null -> "Local Storage"
                    else -> source?.provider?.removePrefix("YouTube · ") ?: "—"
                }
                DetailRow(ImageVector.vectorResource(AppIcons.Info), "Provider", provider, badge = local == null && provider in officialNames)
                size?.let { DetailRow(ImageVector.vectorResource(AppIcons.Storage), "File Size", String.format(Locale.ROOT, "%.1f MB", it / 1_048_576.0)) }
                local?.let { uri -> LocationRow(uri.toString()) }
            }
        }
    }
}

/** A rounded card with a small spaced-out heading, as the screenshot lays them out. */
@Composable
private fun DetailsCard(title: String? = null, content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(AppShapes.large)
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f))
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (title != null) Text(title.uppercase(Locale.ROOT), style = MaterialTheme.typography.labelLarge.copy(letterSpacing = 1.2.sp),
            fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
        content()
    }
}

@Composable
private fun DetailRow(icon: ImageVector, label: String, value: String, badge: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
        // The label keeps its width; the value takes the rest and wraps only when it must.
        Text(label, Modifier.padding(start = 12.dp), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        Row(Modifier.padding(start = 16.dp).weight(1f), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
            Text(value, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.End)
            if (badge) com.opentune.ui.components.OfficialBadge(Modifier.padding(start = 8.dp))
        }
    }
}

/** Where a file lives, with a button that copies it. */
@Composable
private fun LocationRow(location: String) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Location", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(location, style = MaterialTheme.typography.bodyMedium)
        }
        Box(
            Modifier.size(40.dp).clip(CircleShape).clickable(onClickLabel = "Copy location") {
                clipboard.setText(androidx.compose.ui.text.AnnotatedString(location))
                com.opentune.data.Pills.done("Location copied", context)
            },
            contentAlignment = Alignment.Center,
        ) { Icon(ImageVector.vectorResource(AppIcons.ContentCopy), "Copy location", Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary) }
    }
}

private fun kiloHertz(hz: Int): String = com.opentune.i18n.Tr.f("{0} kHz", String.format(Locale.ROOT, "%.1f", hz / 1000.0).removeSuffix(".0"))
