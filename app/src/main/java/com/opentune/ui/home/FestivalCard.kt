package com.opentune.ui.home

import com.opentune.ui.theme.AppShapes

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import com.opentune.ui.theme.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import com.opentune.ui.theme.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.opentune.data.Festivals
import com.opentune.data.radio.ApproxLocation
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import com.opentune.ui.theme.AppIcons

/**
 * What Home's festival corner has to show: the question about the country, today's festival,
 * or nothing. Kept by Home, which shows its other cards only while this one shows none.
 */
@androidx.compose.runtime.Stable
internal class FestivalPrompt(asking: Boolean) {
    var asking by mutableStateOf(asking)
    var festival by mutableStateOf<Festivals.Festival?>(null)
    /** Today's festival has been looked up, so an empty corner is known to stay empty. */
    var loaded by mutableStateOf(false)
    val showing: Boolean get() = asking || festival != null
}

@Composable
internal fun rememberFestivalPrompt(): FestivalPrompt {
    val context = LocalContext.current
    val prompt = remember { FestivalPrompt(asking = !Festivals.asked(context)) }
    LaunchedEffect(Unit) {
        val lookup = async {
            runCatching {
                // Location allowed since (in the phone's settings, or for Radio): the country is read without asking.
                if (Festivals.country(context) == null && ApproxLocation.granted(context)) {
                    prompt.asking = false
                    Festivals.answered(context, true)
                }
                Festivals.today(context)
            }.getOrNull()
        }
        // On a cold cache today's festival is a download. Home's other card waits for it only
        // briefly; a festival found later is in the cache for the next visit.
        prompt.festival = withTimeoutOrNull(FESTIVAL_WAIT_MS) { lookup.await() }
        prompt.loaded = true
    }
    return prompt
}

private const val FESTIVAL_WAIT_MS = 2_000L

/**
 * Home's festival corner: once, a question about using the phone's rough location
 * to know the country; after that, on a festival day there, a greeting for it.
 */
@Composable
internal fun FestivalCard(prompt: FestivalPrompt) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var asking by prompt::asking
    var festival by prompt::festival
    fun answer(allowed: Boolean) {
        asking = false
        scope.launch {
            Festivals.answered(context, allowed)
            festival = Festivals.today(context)
        }
    }
    // Android answers at once, without asking, once location has been refused for good:
    // then Allow opens the app's settings, where it can still be turned on.
    var launchedAt by remember { mutableStateOf(0L) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted && android.os.SystemClock.elapsedRealtime() - launchedAt < 400) {
            runCatching {
                context.startActivity(
                    android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:${context.packageName}")),
                )
            }
        }
        answer(granted)
    }

    AnimatedVisibility(asking, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
        Banner {
            Column(Modifier.weight(1f)) {
                Text("Festival wishes", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    "NepTune can greet you on the festivals where you live. It uses your rough location once to know your country, and keeps only that. Not now asks again in about six weeks.",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = 4.dp),
                )
                Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = {
                        if (ApproxLocation.granted(context)) answer(true)
                        else { launchedAt = android.os.SystemClock.elapsedRealtime(); permission.launch(Manifest.permission.ACCESS_COARSE_LOCATION) }
                    }) { Text("Allow") }
                    TextButton(onClick = { answer(false) }) { Text("Not now") }
                }
            }
        }
    }
    val today = festival
    AnimatedVisibility(today != null && !asking, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
        if (today != null) {
            Banner {
                Column(Modifier.weight(1f)) {
                    Text(com.opentune.i18n.Tr.f("Happy {0}", today.name), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text("Wishing you and your family a joyful day.", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 2.dp))
                }
                IconButton(onClick = { Festivals.dismiss(context, today); festival = null }) {
                    Icon(ImageVector.vectorResource(AppIcons.Close), "Close")
                }
            }
        }
    }
}

@Composable
private fun Banner(content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .fillMaxWidth()
            .clip(AppShapes.large)
            .background(Brush.linearGradient(listOf(scheme.primaryContainer, scheme.tertiaryContainer)))
            .padding(start = 18.dp, end = 6.dp, top = 16.dp, bottom = 16.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(ImageVector.vectorResource(AppIcons.Celebration), null, Modifier.size(30.dp), tint = scheme.onPrimaryContainer)
        Spacer(Modifier.width(14.dp))
        androidx.compose.runtime.CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides scheme.onPrimaryContainer) {
            content()
        }
    }
}
